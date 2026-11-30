use std::{
    collections::HashMap,
    env,
    path::{Component, Path, PathBuf},
    process::Stdio,
    sync::{Arc, Mutex as StdMutex},
    time::{Duration, Instant},
};

use axum::http::StatusCode;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use tokio::{
    io::{AsyncBufReadExt, AsyncReadExt, AsyncWriteExt, BufReader},
    process::{Child, ChildStdin, ChildStdout, Command},
    sync::{mpsc, watch, Mutex as TokioMutex},
    time::timeout,
};

use crate::{
    config::find_binary,
    db::{AcpEventRecord, AcpSessionRecord, Database},
    vault, ApiError,
};

const MAX_STDERR_BYTES: usize = 8192;
const MAX_READ_FILE_BYTES: usize = 512 * 1024;
const WORKER_IDLE_TTL: Duration = Duration::from_secs(15 * 60);

pub const DEFAULT_PROVIDER: &str = "gemini-acp";
pub const DEFAULT_GEMINI_MODEL: &str = "gemini-4-neon";
pub const DEFAULT_GEMINI_THINKING: &str = "high";

pub fn configured_gemini_model() -> String {
    env::var("ACP_GEMINI_MODEL")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| DEFAULT_GEMINI_MODEL.to_string())
}

pub fn configured_gemini_thinking() -> String {
    env::var("ACP_GEMINI_THINKING")
        .ok()
        .map(|s| s.trim().to_string())
        .filter(|s| !s.is_empty())
        .unwrap_or_else(|| DEFAULT_GEMINI_THINKING.to_string())
}

const PROTECTED_WRITE_TOP_DIRS: &[&str] = &[
    ".git",
    ".obsidian",
    ".agentero",
    ".agents",
    ".claude",
    ".cursor",
    ".github",
    ".idea",
    ".venv",
    "node_modules",
    "target",
    "trading-platform",
    "assistant-studio",
    "rust-remote-office",
    "meituan-wechat-bridge",
    "ai-infra-lab",
    "leochame.github.io",
];

#[derive(Clone, Debug, Serialize)]
pub struct AcpProviderInfo {
    pub id: String,
    pub label: String,
    pub protocol: String, // acp-stdio | claude-stream | codex-exec
    pub available: bool,
    pub is_default: bool,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub default_model: Option<String>,
    pub binary: Option<String>,
    pub detail: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub install_cmd: Option<String>,
    pub capabilities: Vec<String>,
}

#[derive(Deserialize)]
pub struct CreateSessionRequest {
    #[serde(default = "default_provider")]
    pub provider: String,
    #[serde(default)]
    pub title: String,
}

#[derive(Deserialize)]
pub struct PromptRequest {
    pub prompt: String,
    #[serde(default)]
    pub context_files: Vec<String>,
    #[serde(default)]
    pub allow_writes: bool,
}

#[derive(Clone, Debug, Serialize)]
pub struct StreamFrame {
    pub kind: String, // delta | tool | tool_result | permission_request | done | error | status
    pub data: Value,
}

fn default_provider() -> String {
    DEFAULT_PROVIDER.into()
}

#[derive(Clone, Debug)]
struct AcpLaunchSpec {
    provider: String,
    binary: PathBuf,
    args: Vec<String>,
    retry_experimental_flag: bool,
    desired_model: Option<String>,
    desired_thinking: Option<String>,
}

struct WarmAcpWorker {
    spec_key: String,
    child: Child,
    stdin: ChildStdin,
    lines: tokio::io::Lines<BufReader<ChildStdout>>,
    stderr_buf: Arc<StdMutex<String>>,
    acp_session_id: String,
    next_id: i64,
    last_used: Instant,
}

impl WarmAcpWorker {
    fn next_rpc_id(&mut self) -> i64 {
        let id = self.next_id;
        self.next_id += 1;
        id
    }

    fn is_alive(&mut self) -> bool {
        matches!(self.child.try_wait(), Ok(None))
    }
}

#[derive(Clone)]
pub struct AcpHost {
    vault_root: PathBuf,
    db: Database,
    workers: Arc<StdMutex<HashMap<String, Arc<TokioMutex<WarmAcpWorker>>>>>,
    active_cancels: Arc<StdMutex<HashMap<String, watch::Sender<bool>>>>,
    gemini_flag_cache: Arc<StdMutex<HashMap<PathBuf, String>>>,
}

impl AcpHost {
    pub fn new(vault_root: PathBuf, db: Database) -> Self {
        Self {
            vault_root,
            db,
            workers: Arc::new(StdMutex::new(HashMap::new())),
            active_cancels: Arc::new(StdMutex::new(HashMap::new())),
            gemini_flag_cache: Arc::new(StdMutex::new(HashMap::new())),
        }
    }

    pub fn detect_providers(&self) -> Vec<AcpProviderInfo> {
        let claude_bin = find_binary("claude", Some("CLAUDE_BIN"));
        let claude_acp = find_binary("claude-code-acp", Some("ACP_CLAUDE_BIN"));
        let gemini_bin = find_binary("gemini", Some("ACP_GEMINI_BIN"));
        let codex_bin = find_binary("codex", Some("CODEX_BIN"));

        let gemini_model = configured_gemini_model();
        let gemini_thinking = configured_gemini_thinking();
        let gemini_model_display = format!("{gemini_model} ({gemini_thinking})");
        let gemini_flag_hint = gemini_bin
            .as_ref()
            .and_then(|b| self.gemini_flag_cache.lock().ok()?.get(b).cloned())
            .unwrap_or_else(|| "--acp / --experimental-acp".into());

        vec![
            AcpProviderInfo {
                id: "gemini-acp".into(),
                label: "Gemini CLI (ACP)".into(),
                protocol: "acp-stdio".into(),
                available: gemini_bin.is_some(),
                is_default: true,
                default_model: Some(gemini_model_display.clone()),
                binary: gemini_bin.map(|p| p.display().to_string()),
                detail: format!(
                    "默认 ACP 引擎 · {gemini_model_display}（{gemini_flag_hint} + 常驻会话池 + Vault 沙箱）"
                ),
                install_cmd: Some("npm i -g @google/gemini-cli".into()),
                capabilities: vec![
                    gemini_model_display,
                    "ACP JSON-RPC 2.0".into(),
                    "常驻会话池".into(),
                    "fs 读写沙箱".into(),
                ],
            },
            AcpProviderInfo {
                id: "claude".into(),
                label: "Claude Code".into(),
                protocol: "claude-stream".into(),
                available: claude_bin.is_some(),
                is_default: false,
                default_model: None,
                binary: claude_bin.map(|p| p.display().to_string()),
                detail: "本机 Claude Code CLI（stream-json + 多轮 --resume + 中止支持）".into(),
                install_cmd: Some("npm i -g @anthropic-ai/claude-code".into()),
                capabilities: vec![
                    "流式输出".into(),
                    "多轮 resume".into(),
                    "工具终端".into(),
                    "可中止".into(),
                ],
            },
            AcpProviderInfo {
                id: "claude-acp".into(),
                label: "Claude Code (ACP)".into(),
                protocol: "acp-stdio".into(),
                available: claude_acp.is_some(),
                is_default: false,
                default_model: None,
                binary: claude_acp.map(|p| p.display().to_string()),
                detail: "标准 ACP JSON-RPC 2.0 适配器（常驻会话池 + Vault fs 回调）".into(),
                install_cmd: Some("npm i -g @zed-industries/claude-code-acp".into()),
                capabilities: vec![
                    "ACP JSON-RPC 2.0".into(),
                    "常驻会话池".into(),
                    "fs 读写沙箱".into(),
                    "session/cancel".into(),
                ],
            },
            AcpProviderInfo {
                id: "codex".into(),
                label: "Codex CLI".into(),
                protocol: "codex-exec".into(),
                available: codex_bin.is_some(),
                is_default: false,
                default_model: None,
                binary: codex_bin.map(|p| p.display().to_string()),
                detail: "本机 Codex CLI（--json 流式 + 沙箱隔离 + 多轮 resume）".into(),
                install_cmd: Some("npm i -g @openai/codex".into()),
                capabilities: vec![
                    "NDJSON 流式".into(),
                    "多轮 resume".into(),
                    "read-only 沙箱".into(),
                    "可中止".into(),
                ],
            },
        ]
    }

    pub fn cancel_session(&self, session_id: &str) -> bool {
        if let Ok(map) = self.active_cancels.lock() {
            if let Some(tx) = map.get(session_id) {
                tx.send_replace(true);
                return true;
            }
        }
        false
    }

    pub async fn evict_session(&self, session_id: &str) {
        self.cancel_session(session_id);
        let removed = self
            .workers
            .lock()
            .ok()
            .and_then(|mut map| map.remove(session_id));
        if let Some(worker_arc) = removed {
            let mut worker = worker_arc.lock().await;
            let _ = worker.child.kill().await;
        }
    }

    fn evict_idle_workers(&self) {
        let stale: Vec<Arc<TokioMutex<WarmAcpWorker>>> = {
            let Ok(mut map) = self.workers.lock() else {
                return;
            };
            let mut drop_keys = Vec::new();
            for (k, arc) in map.iter() {
                if let Ok(mut w) = arc.try_lock() {
                    if w.last_used.elapsed() > WORKER_IDLE_TTL || !w.is_alive() {
                        drop_keys.push(k.clone());
                    }
                }
            }
            drop_keys
                .into_iter()
                .filter_map(|k| map.remove(&k))
                .collect()
        };
        for arc in stale {
            tokio::spawn(async move {
                let mut w = arc.lock().await;
                let _ = w.child.kill().await;
            });
        }
    }

    pub async fn create_session(&self, req: CreateSessionRequest) -> Result<AcpSessionRecord, ApiError> {
        let providers = self.detect_providers();
        let chosen = providers
            .iter()
            .find(|p| p.id == req.provider)
            .ok_or_else(|| ApiError(StatusCode::BAD_REQUEST, format!("不支持的引擎: {}", req.provider)))?;
        if !chosen.available {
            let hint = chosen
                .install_cmd
                .as_deref()
                .map(|c| format!("，请先安装：{c}"))
                .unwrap_or_default();
            return Err(ApiError(
                StatusCode::SERVICE_UNAVAILABLE,
                format!("本机未检测到 {}{hint}", chosen.label),
            ));
        }
        let sid = format!("acp-{}", &uuid::Uuid::new_v4().to_string()[..12]);
        let title = if req.title.trim().is_empty() {
            format!("新对话 · {}", chosen.label)
        } else {
            req.title.trim().to_string()
        };
        self.db
            .create_acp_session(
                sid,
                chosen.id.clone(),
                title,
                self.vault_root.display().to_string(),
            )
            .await
    }

    fn compose_prompt(&self, prompt: &str, context_files: &[String]) -> String {
        if context_files.is_empty() {
            return prompt.trim().to_string();
        }
        let mut prefix = String::from("以下是用户指定的 Vault 上下文文件，请优先结合它们回答：\n");
        for rel in context_files.iter().take(5) {
            let trimmed = rel.trim();
            if trimmed.is_empty() || trimmed.contains("..") {
                continue;
            }
            let abs = self.vault_root.join(trimmed);
            if let Ok(content) = std::fs::read_to_string(&abs) {
                let snippet: String = content.chars().take(6000).collect();
                prefix.push_str(&format!("\n--- FILE: {trimmed} ---\n{snippet}\n"));
            }
        }
        prefix.push_str("\n--- 用户请求 ---\n");
        prefix.push_str(prompt.trim());
        prefix
    }

    fn prepend_transcript_replay(&self, base_prompt: &str, existing_events: &[AcpEventRecord]) -> String {
        if existing_events.is_empty() {
            return base_prompt.to_string();
        }
        let mut history = String::from("以下是本会话此前的对话记录，请结合上下文继续回答：\n");
        let mut added = 0usize;
        for ev in existing_events.iter().rev().take(12).rev() {
            if ev.kind == "user" || ev.kind == "assistant" {
                if let Ok(v) = serde_json::from_str::<Value>(&ev.payload_json) {
                    if let Some(txt) = v.get("text").and_then(Value::as_str) {
                        let role = if ev.kind == "user" { "用户" } else { "助理" };
                        let clipped: String = txt.chars().take(1200).collect();
                        history.push_str(&format!("\n[{role}]: {clipped}\n"));
                        added += 1;
                    }
                }
            }
        }
        if added == 0 {
            return base_prompt.to_string();
        }
        history.push_str("\n---\n");
        history.push_str(base_prompt);
        history
    }

    pub async fn run_prompt_streaming(
        &self,
        session_id: &str,
        req: PromptRequest,
        tx: mpsc::Sender<StreamFrame>,
    ) -> Result<(), ApiError> {
        self.evict_idle_workers();

        let session = self
            .db
            .get_acp_session(session_id.to_string())
            .await?
            .ok_or_else(|| ApiError(StatusCode::NOT_FOUND, "会话不存在".into()))?;

        let raw_prompt = req.prompt.trim();
        if raw_prompt.is_empty() {
            return Err(ApiError(StatusCode::BAD_REQUEST, "提问内容不能为空".into()));
        }

        // Update session title on first user turn
        let existing_events = self.db.list_acp_events(session_id.to_string()).await?;
        if existing_events.is_empty() {
            let short_title: String = raw_prompt.chars().take(28).collect();
            let _ = self
                .db
                .update_acp_session(
                    session_id.to_string(),
                    None,
                    Some(short_title),
                    Some("working".into()),
                )
                .await;
        } else {
            let _ = self
                .db
                .update_acp_session(session_id.to_string(), None, None, Some("working".into()))
                .await;
        }

        self.db
            .append_acp_event(
                session_id.to_string(),
                "user".into(),
                json!({
                    "text": raw_prompt,
                    "context_files": req.context_files,
                })
                .to_string(),
            )
            .await?;

        let (cancel_tx, cancel_rx) = watch::channel(false);
        if let Ok(mut map) = self.active_cancels.lock() {
            if let Some(prev) = map.insert(session_id.to_string(), cancel_tx) {
                prev.send_replace(true);
            }
        }

        let base_prompt = self.compose_prompt(raw_prompt, &req.context_files);
        let prompt_with_replay = if session.external_session_id.as_deref().unwrap_or("").is_empty() {
            self.prepend_transcript_replay(&base_prompt, &existing_events)
        } else {
            base_prompt.clone()
        };

        let result = match session.provider.as_str() {
            "claude" => {
                self.run_claude_stream(&session, &prompt_with_replay, req.allow_writes, &tx, cancel_rx)
                    .await
            }
            "claude-acp" | "gemini-acp" => {
                self.run_acp_stdio(
                    &session,
                    &base_prompt,
                    &existing_events,
                    req.allow_writes,
                    &tx,
                    cancel_rx,
                )
                .await
            }
            "codex" => {
                self.run_codex_exec(
                    &session,
                    &base_prompt,
                    &existing_events,
                    req.allow_writes,
                    &tx,
                    cancel_rx,
                )
                .await
            }
            other => Err(ApiError(
                StatusCode::BAD_REQUEST,
                format!("未知引擎: {other}"),
            )),
        };

        if let Ok(mut map) = self.active_cancels.lock() {
            map.remove(session_id);
        }

        let _ = self
            .db
            .update_acp_session(session_id.to_string(), None, None, Some("idle".into()))
            .await;

        if let Err(ref err) = result {
            let _ = self
                .db
                .append_acp_event(
                    session_id.to_string(),
                    "error".into(),
                    json!({ "message": err.1 }).to_string(),
                )
                .await;
            let _ = tx
                .send(StreamFrame {
                    kind: "error".into(),
                    data: json!({ "message": err.1 }),
                })
                .await;
        }
        result
    }

    async fn detect_gemini_acp_args(&self, bin: &Path) -> (Vec<String>, bool) {
        if let Ok(raw) = env::var("ACP_GEMINI_ARGS") {
            let custom: Vec<String> = raw.split_whitespace().map(String::from).collect();
            if !custom.is_empty() {
                return (custom, false);
            }
        }
        if let Ok(cache) = self.gemini_flag_cache.lock() {
            if let Some(flag) = cache.get(bin) {
                return (vec![flag.clone()], flag == "--acp");
            }
        }
        let detected = match timeout(
            Duration::from_secs(3),
            Command::new(bin).arg("--help").output(),
        )
        .await
        {
            Ok(Ok(out)) => {
                let mut combined = String::from_utf8_lossy(&out.stdout).to_string();
                combined.push('\n');
                combined.push_str(&String::from_utf8_lossy(&out.stderr));
                parse_gemini_acp_flag(&combined).to_string()
            }
            _ => "--acp".to_string(),
        };
        if let Ok(mut cache) = self.gemini_flag_cache.lock() {
            cache.insert(bin.to_path_buf(), detected.clone());
        }
        let retry_exp = detected == "--acp";
        (vec![detected], retry_exp)
    }

    async fn resolve_acp_launch_spec(&self, provider: &str) -> Result<AcpLaunchSpec, ApiError> {
        if provider == "gemini-acp" {
            let bin = find_binary("gemini", Some("ACP_GEMINI_BIN")).ok_or_else(|| {
                ApiError(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "未检测到 gemini CLI，请先执行 npm i -g @google/gemini-cli 或设置 ACP_GEMINI_BIN".into(),
                )
            })?;
            let model = configured_gemini_model();
            let thinking = configured_gemini_thinking();
            let (mut args, retry_exp) = self.detect_gemini_acp_args(&bin).await;
            let has_model_flag = args.iter().any(|a| a == "--model" || a == "-m");
            if !has_model_flag {
                args.push("--model".into());
                args.push(model.clone());
            }
            Ok(AcpLaunchSpec {
                provider: provider.into(),
                binary: bin,
                args,
                retry_experimental_flag: retry_exp,
                desired_model: Some(model),
                desired_thinking: Some(thinking),
            })
        } else {
            let bin = find_binary("claude-code-acp", Some("ACP_CLAUDE_BIN")).ok_or_else(|| {
                ApiError(
                    StatusCode::SERVICE_UNAVAILABLE,
                    "未检测到 claude-code-acp，请先执行 npm i -g @zed-industries/claude-code-acp 或设置 ACP_CLAUDE_BIN".into(),
                )
            })?;
            Ok(AcpLaunchSpec {
                provider: provider.into(),
                binary: bin,
                args: Vec::new(),
                retry_experimental_flag: false,
                desired_model: None,
                desired_thinking: None,
            })
        }
    }

    async fn run_claude_stream(
        &self,
        session: &AcpSessionRecord,
        prompt: &str,
        allow_writes: bool,
        tx: &mpsc::Sender<StreamFrame>,
        mut cancel_rx: watch::Receiver<bool>,
    ) -> Result<(), ApiError> {
        let bin = find_binary("claude", Some("CLAUDE_BIN")).ok_or_else(|| {
            ApiError(StatusCode::SERVICE_UNAVAILABLE, "未找到 claude CLI".into())
        })?;

        let mut cmd = Command::new(bin);
        cmd.current_dir(&self.vault_root)
            .arg("-p")
            .arg("--output-format")
            .arg("stream-json")
            .arg("--verbose");

        if !allow_writes {
            cmd.arg("--permission-mode").arg("plan");
        }
        if let Some(ext) = session.external_session_id.as_deref().filter(|s| !s.is_empty()) {
            cmd.arg("--resume").arg(ext);
        }
        cmd.arg(prompt)
            .stdout(Stdio::piped())
            .stderr(Stdio::piped());

        let mut child = cmd.spawn().map_err(|e| {
            ApiError(
                StatusCode::BAD_GATEWAY,
                format!("启动 claude CLI 失败: {e}"),
            )
        })?;

        let stdout = child.stdout.take().ok_or_else(|| {
            ApiError(StatusCode::INTERNAL_SERVER_ERROR, "无法读取 claude stdout".into())
        })?;
        let stderr_buf = spawn_stderr_collector(child.stderr.take());
        let mut lines = BufReader::new(stdout).lines();

        let mut final_answer = String::new();
        let mut new_ext_session: Option<String> = None;
        let mut duration_ms: Option<i64> = None;
        let mut cancelled = false;

        loop {
            let next_line = tokio::select! {
                _ = wait_cancelled(&mut cancel_rx) => {
                    cancelled = true;
                    let _ = child.kill().await;
                    break;
                }
                res = timeout(Duration::from_secs(180), lines.next_line()) => {
                    match res {
                        Ok(Ok(line)) => line,
                        Ok(Err(e)) => {
                            let _ = child.kill().await;
                            return Err(ApiError(StatusCode::BAD_GATEWAY, format!("读取 claude 输出失败: {e}")));
                        }
                        Err(_) => {
                            let _ = child.kill().await;
                            return Err(ApiError(StatusCode::GATEWAY_TIMEOUT, "Claude 响应超时".into()));
                        }
                    }
                }
            };
            let Some(line) = next_line else {
                break;
            };
            let trimmed = line.trim();
            if !trimmed.starts_with('{') {
                continue;
            }
            let Ok(val) = serde_json::from_str::<Value>(trimmed) else {
                continue;
            };
            if let Some(sid) = val.get("session_id").and_then(Value::as_str) {
                if !sid.is_empty() {
                    new_ext_session = Some(sid.to_string());
                }
            }
            match val.get("type").and_then(Value::as_str) {
                Some("assistant") => {
                    if let Some(blocks) = val.pointer("/message/content").and_then(Value::as_array) {
                        for block in blocks {
                            match block.get("type").and_then(Value::as_str) {
                                Some("thinking") => {
                                    if let Some(t) = block.get("thinking").and_then(Value::as_str) {
                                        let preview = clip_status_line(t, 120);
                                        if !preview.is_empty() {
                                            let _ = tx
                                                .send(StreamFrame {
                                                    kind: "status".into(),
                                                    data: json!({ "phase": "thinking", "text": preview }),
                                                })
                                                .await;
                                        }
                                    }
                                }
                                Some("text") => {
                                    if let Some(t) = block.get("text").and_then(Value::as_str) {
                                        if !t.is_empty() {
                                            final_answer = t.to_string();
                                            let _ = tx
                                                .send(StreamFrame {
                                                    kind: "delta".into(),
                                                    data: json!({ "text": t, "replace": true }),
                                                })
                                                .await;
                                        }
                                    }
                                }
                                Some("tool_use") => {
                                    let name = block
                                        .get("name")
                                        .and_then(Value::as_str)
                                        .unwrap_or("tool");
                                    let input = block.get("input").cloned().unwrap_or(json!({}));
                                    let tool_payload = json!({ "name": name, "input": input });
                                    let _ = self
                                        .db
                                        .append_acp_event(
                                            session.session_id.clone(),
                                            "tool_call".into(),
                                            tool_payload.to_string(),
                                        )
                                        .await;
                                    let _ = tx
                                        .send(StreamFrame {
                                            kind: "tool".into(),
                                            data: tool_payload,
                                        })
                                        .await;
                                }
                                _ => {}
                            }
                        }
                    }
                }
                Some("user") => {
                    if let Some(blocks) = val.pointer("/message/content").and_then(Value::as_array) {
                        for block in blocks {
                            if block.get("type").and_then(Value::as_str) == Some("tool_result") {
                                let raw_out = match block.get("content") {
                                    Some(Value::String(s)) => s.clone(),
                                    Some(Value::Array(arr)) => arr
                                        .iter()
                                        .filter_map(|x| x.get("text").and_then(Value::as_str))
                                        .collect::<Vec<_>>()
                                        .join("\n"),
                                    Some(other) => other.to_string(),
                                    None => String::new(),
                                };
                                let trimmed_out: String = raw_out.chars().take(800).collect();
                                let is_err = block
                                    .get("is_error")
                                    .and_then(Value::as_bool)
                                    .unwrap_or(false);
                                if !trimmed_out.trim().is_empty() {
                                    let res_payload = json!({
                                        "output": trimmed_out,
                                        "is_error": is_err,
                                    });
                                    let _ = self
                                        .db
                                        .append_acp_event(
                                            session.session_id.clone(),
                                            "tool_result".into(),
                                            res_payload.to_string(),
                                        )
                                        .await;
                                    let _ = tx
                                        .send(StreamFrame {
                                            kind: "tool_result".into(),
                                            data: res_payload,
                                        })
                                        .await;
                                }
                            }
                        }
                    }
                }
                Some("result") => {
                    duration_ms = val.get("duration_ms").and_then(Value::as_i64);
                    if let Some(res_text) = val.get("result").and_then(Value::as_str) {
                        if !res_text.trim().is_empty() {
                            final_answer = res_text.to_string();
                        }
                    }
                    if val.get("is_error").and_then(Value::as_bool) == Some(true) {
                        let _ = child.wait().await;
                        let stderr_msg = read_stderr_buf(&stderr_buf);
                        let msg = if !final_answer.is_empty() {
                            final_answer
                        } else if !stderr_msg.is_empty() {
                            stderr_msg
                        } else {
                            "Claude 执行返回错误".into()
                        };
                        return Err(ApiError(StatusCode::BAD_GATEWAY, msg));
                    }
                }
                _ => {}
            }
        }

        let status = child.wait().await.ok();
        if !cancelled && final_answer.is_empty() && !status.map(|s| s.success()).unwrap_or(true) {
            let err_txt = read_stderr_buf(&stderr_buf);
            if !err_txt.is_empty() {
                return Err(ApiError(
                    StatusCode::BAD_GATEWAY,
                    format!("Claude CLI 异常退出：{err_txt}"),
                ));
            }
        }
        if let Some(ext) = new_ext_session {
            let _ = self
                .db
                .update_acp_session(session.session_id.clone(), Some(ext), None, None)
                .await;
        }

        let answer_text = if cancelled {
            if final_answer.is_empty() {
                "（已中止生成）".to_string()
            } else {
                format!("{final_answer}\n\n> *（已中止生成）*")
            }
        } else if final_answer.is_empty() {
            "（未返回正文）".to_string()
        } else {
            final_answer
        };

        let payload = json!({
            "text": answer_text,
            "duration_ms": duration_ms,
            "cancelled": cancelled,
        });
        self.db
            .append_acp_event(
                session.session_id.clone(),
                "assistant".into(),
                payload.to_string(),
            )
            .await?;

        let _ = tx
            .send(StreamFrame {
                kind: "done".into(),
                data: payload,
            })
            .await;
        Ok(())
    }

    /// Standard Agent Client Protocol (ACP) JSON-RPC 2.0 over stdio NDJSON driver
    /// for `gemini --acp` / `gemini --experimental-acp` and `@zed-industries/claude-code-acp`.
    async fn run_acp_stdio(
        &self,
        session: &AcpSessionRecord,
        base_prompt: &str,
        existing_events: &[AcpEventRecord],
        allow_writes: bool,
        tx: &mpsc::Sender<StreamFrame>,
        cancel_rx: watch::Receiver<bool>,
    ) -> Result<(), ApiError> {
        let spec = self.resolve_acp_launch_spec(&session.provider).await?;
        self.run_acp_stdio_with_spec(
            session,
            spec,
            base_prompt,
            existing_events,
            allow_writes,
            tx,
            cancel_rx,
        )
        .await
    }

    async fn run_acp_stdio_with_spec(
        &self,
        session: &AcpSessionRecord,
        spec: AcpLaunchSpec,
        base_prompt: &str,
        existing_events: &[AcpEventRecord],
        allow_writes: bool,
        tx: &mpsc::Sender<StreamFrame>,
        mut cancel_rx: watch::Receiver<bool>,
    ) -> Result<(), ApiError> {
        let started = Instant::now();
        let spec_key = format!("{}::{}", spec.provider, spec.binary.display());

        // 1. Check warm worker pool for an existing live ACP child process
        let existing_worker = self
            .workers
            .lock()
            .ok()
            .and_then(|map| map.get(&session.session_id).cloned());

        let (worker_arc, reused_warm, loaded_existing) = if let Some(arc) = existing_worker {
            let alive = {
                let mut w = arc.lock().await;
                w.spec_key == spec_key && w.is_alive()
            };
            if alive {
                let _ = tx
                    .send(StreamFrame {
                        kind: "status".into(),
                        data: json!({ "phase": "connected", "text": "复用常驻 ACP 会话（零冷启动）" }),
                    })
                    .await;
                (arc, true, false)
            } else {
                self.evict_session(&session.session_id).await;
                let (w, loaded) = self
                    .spawn_and_init_acp_worker(session, &spec, allow_writes, tx, &mut cancel_rx)
                    .await?;
                let arc = Arc::new(TokioMutex::new(w));
                if let Ok(mut map) = self.workers.lock() {
                    map.insert(session.session_id.clone(), arc.clone());
                }
                (arc, false, loaded)
            }
        } else {
            let (w, loaded) = self
                .spawn_and_init_acp_worker(session, &spec, allow_writes, tx, &mut cancel_rx)
                .await?;
            let arc = Arc::new(TokioMutex::new(w));
            if let Ok(mut map) = self.workers.lock() {
                map.insert(session.session_id.clone(), arc.clone());
            }
            (arc, false, loaded)
        };

        let effective_prompt = if !reused_warm && !loaded_existing && !existing_events.is_empty() {
            self.prepend_transcript_replay(base_prompt, existing_events)
        } else {
            base_prompt.to_string()
        };

        // 2. Execute session/prompt on the warm worker
        let mut acc = String::new();
        let outcome = {
            let mut w_guard = worker_arc.lock().await;
            let w = &mut *w_guard;
            w.last_used = Instant::now();
            let req_id = w.next_rpc_id();
            let acp_sid = w.acp_session_id.clone();
            let stderr_buf = w.stderr_buf.clone();
            let prompt_req = json!({
                "jsonrpc": "2.0",
                "id": req_id,
                "method": "session/prompt",
                "params": {
                    "sessionId": acp_sid,
                    "prompt": [{ "type": "text", "text": effective_prompt }]
                }
            });
            if let Err(err) = write_ndjson(&mut w.stdin, &prompt_req).await {
                Err(err)
            } else {
                let mut ctx = RpcLoopContext {
                    vault_root: &self.vault_root,
                    db: &self.db,
                    session_id: &session.session_id,
                    acp_session_id: &acp_sid,
                    allow_writes,
                    tx,
                    acc: &mut acc,
                    stderr_buf: &stderr_buf,
                };
                read_rpc_response(
                    &mut w.lines,
                    req_id,
                    &mut w.stdin,
                    &mut ctx,
                    &mut cancel_rx,
                )
                .await
            }
        };

        match outcome {
            Ok(RpcOutcome::Response(_)) => {
                if let Ok(mut w) = worker_arc.try_lock() {
                    w.last_used = Instant::now();
                }
                let duration_ms = started.elapsed().as_millis() as i64;
                let payload = json!({
                    "text": if acc.is_empty() { "（ACP 未返回正文）" } else { acc.as_str() },
                    "duration_ms": duration_ms,
                    "reused_worker": reused_warm,
                });
                self.db
                    .append_acp_event(
                        session.session_id.clone(),
                        "assistant".into(),
                        payload.to_string(),
                    )
                    .await?;
                let _ = tx
                    .send(StreamFrame {
                        kind: "done".into(),
                        data: payload,
                    })
                    .await;
                Ok(())
            }
            Ok(RpcOutcome::Cancelled { keep_worker }) => {
                if !keep_worker {
                    self.drop_worker(&session.session_id).await;
                }
                let answer_text = if acc.is_empty() {
                    "（已中止 ACP 生成）".to_string()
                } else {
                    format!("{acc}\n\n> *（已中止生成）*")
                };
                let payload = json!({
                    "text": answer_text,
                    "duration_ms": started.elapsed().as_millis() as i64,
                    "cancelled": true,
                });
                self.db
                    .append_acp_event(
                        session.session_id.clone(),
                        "assistant".into(),
                        payload.to_string(),
                    )
                    .await?;
                let _ = tx
                    .send(StreamFrame {
                        kind: "done".into(),
                        data: payload,
                    })
                    .await;
                Ok(())
            }
            Err(err) => {
                // Worker may be desynchronized or crashed; evict it so next turn respawns cleanly
                self.drop_worker(&session.session_id).await;
                Err(err)
            }
        }
    }

    async fn drop_worker(&self, session_id: &str) {
        let removed = self
            .workers
            .lock()
            .ok()
            .and_then(|mut map| map.remove(session_id));
        if let Some(arc) = removed {
            let mut w = arc.lock().await;
            let _ = w.child.kill().await;
        }
    }

    async fn spawn_and_init_acp_worker(
        &self,
        session: &AcpSessionRecord,
        spec: &AcpLaunchSpec,
        allow_writes: bool,
        tx: &mpsc::Sender<StreamFrame>,
        cancel_rx: &mut watch::Receiver<bool>,
    ) -> Result<(WarmAcpWorker, bool), ApiError> {
        let first_attempt = self
            .spawn_acp_worker_once(session, spec, &spec.args, allow_writes, tx, cancel_rx)
            .await;

        match first_attempt {
            Ok(pair) => Ok(pair),
            Err(err)
                if spec.provider == "gemini-acp"
                    && spec.retry_experimental_flag
                    && should_fallback_to_experimental_acp(&err.1) =>
            {
                let _ = tx
                    .send(StreamFrame {
                        kind: "status".into(),
                        data: json!({
                            "phase": "retry",
                            "text": "检测到旧版 Gemini CLI，自动回退为 --experimental-acp"
                        }),
                    })
                    .await;
                if let Ok(mut cache) = self.gemini_flag_cache.lock() {
                    cache.insert(spec.binary.clone(), "--experimental-acp".into());
                }
                let mut fallback_args = vec!["--experimental-acp".to_string()];
                if let Some(ref model) = spec.desired_model {
                    fallback_args.push("--model".into());
                    fallback_args.push(model.clone());
                }
                self.spawn_acp_worker_once(
                    session,
                    spec,
                    &fallback_args,
                    allow_writes,
                    tx,
                    cancel_rx,
                )
                .await
            }
            Err(err) => Err(err),
        }
    }

    async fn spawn_acp_worker_once(
        &self,
        session: &AcpSessionRecord,
        spec: &AcpLaunchSpec,
        args: &[String],
        allow_writes: bool,
        tx: &mpsc::Sender<StreamFrame>,
        cancel_rx: &mut watch::Receiver<bool>,
    ) -> Result<(WarmAcpWorker, bool), ApiError> {
        let _ = tx
            .send(StreamFrame {
                kind: "status".into(),
                data: json!({
                    "phase": "starting",
                    "text": format!("正在启动 {} ACP 进程...", spec.provider)
                }),
            })
            .await;

        let mut child = Command::new(&spec.binary)
            .args(args)
            .current_dir(&self.vault_root)
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::piped())
            .spawn()
            .map_err(|e| ApiError(StatusCode::BAD_GATEWAY, format!("启动 ACP 进程失败: {e}")))?;

        let mut stdin = child.stdin.take().ok_or_else(|| {
            ApiError(StatusCode::INTERNAL_SERVER_ERROR, "无法打开 ACP stdin".into())
        })?;
        let stdout = child.stdout.take().ok_or_else(|| {
            ApiError(StatusCode::INTERNAL_SERVER_ERROR, "无法打开 ACP stdout".into())
        })?;
        let stderr_buf = spawn_stderr_collector(child.stderr.take());
        let mut lines = BufReader::new(stdout).lines();

        // 1. initialize (always advertise fs read+write; write permission is enforced per turn!)
        let init_req = json!({
            "jsonrpc": "2.0",
            "id": 1,
            "method": "initialize",
            "params": {
                "protocolVersion": 1,
                "clientCapabilities": {
                    "fs": { "readTextFile": true, "writeTextFile": true }
                },
                "clientInfo": { "name": "mywiki-studio", "version": "0.2.0" }
            }
        });
        write_ndjson(&mut stdin, &init_req).await?;
        let mut scratch = String::new();
        let init_resp = {
            let mut ctx = RpcLoopContext {
                vault_root: &self.vault_root,
                db: &self.db,
                session_id: &session.session_id,
                acp_session_id: "",
                allow_writes,
                tx,
                acc: &mut scratch,
                stderr_buf: &stderr_buf,
            };
            match read_rpc_response(&mut lines, 1, &mut stdin, &mut ctx, cancel_rx).await {
                Ok(RpcOutcome::Response(v)) => v,
                Ok(RpcOutcome::Cancelled { .. }) => {
                    let _ = child.kill().await;
                    return Err(ApiError(StatusCode::REQUEST_TIMEOUT, "初始化已中止".into()));
                }
                Err(e) => {
                    let _ = child.kill().await;
                    return Err(e);
                }
            }
        };

        let supports_load_session = init_resp
            .pointer("/result/agentCapabilities/loadSession")
            .and_then(Value::as_bool)
            .unwrap_or(false);
        let agent_name = init_resp
            .pointer("/result/agentInfo/name")
            .and_then(Value::as_str)
            .unwrap_or(&spec.provider)
            .to_string();

        // 2. Try session/load if supported & external_session_id exists; otherwise session/new
        let mut next_id = 2i64;
        let mut loaded_existing = false;
        let mut acp_sid = String::new();
        let mut session_resp = Value::Null;

        if supports_load_session {
            if let Some(ext) = session
                .external_session_id
                .as_deref()
                .filter(|s| !s.is_empty())
            {
                let load_id = next_id;
                next_id += 1;
                let load_req = json!({
                    "jsonrpc": "2.0",
                    "id": load_id,
                    "method": "session/load",
                    "params": {
                        "sessionId": ext,
                        "cwd": self.vault_root.display().to_string(),
                        "mcpServers": []
                    }
                });
                if write_ndjson(&mut stdin, &load_req).await.is_ok() {
                    let mut load_scratch = String::new();
                    let mut ctx = RpcLoopContext {
                        vault_root: &self.vault_root,
                        db: &self.db,
                        session_id: &session.session_id,
                        acp_session_id: ext,
                        allow_writes,
                        tx,
                        acc: &mut load_scratch,
                        stderr_buf: &stderr_buf,
                    };
                    if let Ok(RpcOutcome::Response(v)) =
                        read_rpc_response(&mut lines, load_id, &mut stdin, &mut ctx, cancel_rx).await
                    {
                        acp_sid = ext.to_string();
                        loaded_existing = true;
                        session_resp = v;
                    }
                }
            }
        }

        if acp_sid.is_empty() {
            let new_id = next_id;
            next_id += 1;
            let new_req = json!({
                "jsonrpc": "2.0",
                "id": new_id,
                "method": "session/new",
                "params": {
                    "cwd": self.vault_root.display().to_string(),
                    "mcpServers": []
                }
            });
            write_ndjson(&mut stdin, &new_req).await?;
            let mut new_scratch = String::new();
            let new_resp = {
                let mut ctx = RpcLoopContext {
                    vault_root: &self.vault_root,
                    db: &self.db,
                    session_id: &session.session_id,
                    acp_session_id: "",
                    allow_writes,
                    tx,
                    acc: &mut new_scratch,
                    stderr_buf: &stderr_buf,
                };
                match read_rpc_response(&mut lines, new_id, &mut stdin, &mut ctx, cancel_rx).await {
                    Ok(RpcOutcome::Response(v)) => v,
                    Ok(RpcOutcome::Cancelled { .. }) => {
                        let _ = child.kill().await;
                        return Err(ApiError(StatusCode::REQUEST_TIMEOUT, "会话创建已中止".into()));
                    }
                    Err(e) => {
                        let _ = child.kill().await;
                        return Err(e);
                    }
                }
            };
            acp_sid = new_resp
                .pointer("/result/sessionId")
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
                .unwrap_or("default")
                .to_string();
            session_resp = new_resp;
            let _ = self
                .db
                .update_acp_session(
                    session.session_id.clone(),
                    Some(acp_sid.clone()),
                    None,
                    None,
                )
                .await;
        }

        // 3. Best-effort ACP model & thinking-level selection (e.g. gemini-4-neon + high)
        let pref_calls = build_acp_preference_requests(
            &acp_sid,
            &session_resp,
            spec.desired_model.as_deref(),
            spec.desired_thinking.as_deref(),
        );
        for (method, params) in pref_calls {
            let pref_id = next_id;
            next_id += 1;
            let req = json!({
                "jsonrpc": "2.0",
                "id": pref_id,
                "method": method,
                "params": params
            });
            if write_ndjson(&mut stdin, &req).await.is_ok() {
                let mut pref_scratch = String::new();
                let mut ctx = RpcLoopContext {
                    vault_root: &self.vault_root,
                    db: &self.db,
                    session_id: &session.session_id,
                    acp_session_id: &acp_sid,
                    allow_writes,
                    tx,
                    acc: &mut pref_scratch,
                    stderr_buf: &stderr_buf,
                };
                // Ignore unsupported method errors so older ACP servers stay compatible
                let _ = read_rpc_response(&mut lines, pref_id, &mut stdin, &mut ctx, cancel_rx).await;
            }
        }

        let model_tag = match (&spec.desired_model, &spec.desired_thinking) {
            (Some(m), Some(th)) => format!(" · {m} ({th})"),
            (Some(m), None) => format!(" · {m}"),
            _ => String::new(),
        };

        let _ = tx
            .send(StreamFrame {
                kind: "status".into(),
                data: json!({
                    "phase": "connected",
                    "text": format!(
                        "已连接 {agent_name}{model_tag}（ACP {}）",
                        if loaded_existing { "session/load 已恢复" } else { "常驻会话已建立" }
                    )
                }),
            })
            .await;

        let worker = WarmAcpWorker {
            spec_key: format!("{}::{}", spec.provider, spec.binary.display()),
            child,
            stdin,
            lines,
            stderr_buf,
            acp_session_id: acp_sid,
            next_id,
            last_used: Instant::now(),
        };
        Ok((worker, loaded_existing))
    }

    async fn run_codex_exec(
        &self,
        session: &AcpSessionRecord,
        base_prompt: &str,
        existing_events: &[AcpEventRecord],
        allow_writes: bool,
        tx: &mpsc::Sender<StreamFrame>,
        mut cancel_rx: watch::Receiver<bool>,
    ) -> Result<(), ApiError> {
        let bin = find_binary("codex", Some("CODEX_BIN")).ok_or_else(|| {
            ApiError(StatusCode::SERVICE_UNAVAILABLE, "未找到 codex CLI".into())
        })?;

        let ext_id = session
            .external_session_id
            .as_deref()
            .filter(|s| !s.is_empty());

        if let Some(thread_id) = ext_id {
            match self
                .run_codex_once(&bin, session, base_prompt, Some(thread_id), allow_writes, tx, &mut cancel_rx)
                .await
            {
                Ok(()) => return Ok(()),
                Err(_) if !*cancel_rx.borrow() => {
                    // Thread may have expired on disk; fall back to fresh codex exec with replay
                    let _ = tx
                        .send(StreamFrame {
                            kind: "status".into(),
                            data: json!({
                                "phase": "retry",
                                "text": "Codex 历史线程不可恢复，自动回退为新会话继续"
                            }),
                        })
                        .await;
                }
                Err(e) => return Err(e),
            }
        }

        let fresh_prompt = self.prepend_transcript_replay(base_prompt, existing_events);
        self.run_codex_once(&bin, session, &fresh_prompt, None, allow_writes, tx, &mut cancel_rx)
            .await
    }

    async fn run_codex_once(
        &self,
        bin: &Path,
        session: &AcpSessionRecord,
        prompt: &str,
        resume_thread: Option<&str>,
        allow_writes: bool,
        tx: &mpsc::Sender<StreamFrame>,
        cancel_rx: &mut watch::Receiver<bool>,
    ) -> Result<(), ApiError> {
        let started = Instant::now();
        let sandbox_mode = if allow_writes {
            "workspace-write"
        } else {
            "read-only"
        };

        let mut cmd = Command::new(bin);
        cmd.current_dir(&self.vault_root);
        if let Some(tid) = resume_thread {
            cmd.args([
                "exec",
                "resume",
                "--json",
                "--skip-git-repo-check",
                "-c",
                &format!("sandbox_mode=\"{sandbox_mode}\""),
                tid,
                prompt,
            ]);
        } else {
            cmd.args([
                "exec",
                "--json",
                "--skip-git-repo-check",
                "--sandbox",
                sandbox_mode,
                "-C",
                &self.vault_root.display().to_string(),
                prompt,
            ]);
        }
        cmd.stdout(Stdio::piped()).stderr(Stdio::piped());

        let mut child = cmd
            .spawn()
            .map_err(|e| ApiError(StatusCode::BAD_GATEWAY, format!("启动 codex 失败: {e}")))?;

        let stdout = child.stdout.take().ok_or_else(|| {
            ApiError(StatusCode::INTERNAL_SERVER_ERROR, "无法读取 codex stdout".into())
        })?;
        let stderr_buf = spawn_stderr_collector(child.stderr.take());
        let mut lines = BufReader::new(stdout).lines();

        let mut final_answer = String::new();
        let mut plain_fallback = Vec::new();
        let mut new_thread_id: Option<String> = None;
        let mut codex_error: Option<String> = None;
        let mut cancelled = false;

        loop {
            let next_line = tokio::select! {
                _ = wait_cancelled(cancel_rx) => {
                    cancelled = true;
                    let _ = child.kill().await;
                    break;
                }
                res = timeout(Duration::from_secs(180), lines.next_line()) => {
                    match res {
                        Ok(Ok(line)) => line,
                        Ok(Err(e)) => {
                            let _ = child.kill().await;
                            return Err(ApiError(StatusCode::BAD_GATEWAY, format!("读取 codex 输出失败: {e}")));
                        }
                        Err(_) => {
                            let _ = child.kill().await;
                            return Err(ApiError(StatusCode::GATEWAY_TIMEOUT, "Codex 执行超时".into()));
                        }
                    }
                }
            };
            let Some(line) = next_line else {
                break;
            };
            let trimmed = line.trim();
            if trimmed.is_empty() {
                continue;
            }
            if !trimmed.starts_with('{') {
                plain_fallback.push(trimmed.to_string());
                continue;
            }
            for ev in parse_codex_jsonl_line(trimmed) {
                match ev {
                    CodexEvent::ThreadStarted(tid) => {
                        new_thread_id = Some(tid);
                    }
                    CodexEvent::Thinking(text) => {
                        let preview = clip_status_line(&text, 120);
                        if !preview.is_empty() {
                            let _ = tx
                                .send(StreamFrame {
                                    kind: "status".into(),
                                    data: json!({ "phase": "thinking", "text": preview }),
                                })
                                .await;
                        }
                    }
                    CodexEvent::Message(text) => {
                        if !text.is_empty() {
                            final_answer = text.clone();
                            let _ = tx
                                .send(StreamFrame {
                                    kind: "delta".into(),
                                    data: json!({ "text": text, "replace": true }),
                                })
                                .await;
                        }
                    }
                    CodexEvent::ToolCall { name, input } => {
                        let payload = json!({ "name": name, "input": input });
                        let _ = self
                            .db
                            .append_acp_event(
                                session.session_id.clone(),
                                "tool_call".into(),
                                payload.to_string(),
                            )
                            .await;
                        let _ = tx
                            .send(StreamFrame {
                                kind: "tool".into(),
                                data: payload,
                            })
                            .await;
                    }
                    CodexEvent::ToolResult { output, is_error } => {
                        let trimmed_out: String = output.chars().take(1200).collect();
                        if !trimmed_out.trim().is_empty() {
                            let payload = json!({
                                "output": trimmed_out,
                                "is_error": is_error,
                            });
                            let _ = self
                                .db
                                .append_acp_event(
                                    session.session_id.clone(),
                                    "tool_result".into(),
                                    payload.to_string(),
                                )
                                .await;
                            let _ = tx
                                .send(StreamFrame {
                                    kind: "tool_result".into(),
                                    data: payload,
                                })
                                .await;
                        }
                    }
                    CodexEvent::Error(msg) => {
                        codex_error = Some(msg);
                    }
                }
            }
        }

        let status = child.wait().await.ok();
        if !cancelled {
            if let Some(err_msg) = codex_error {
                return Err(ApiError(StatusCode::BAD_GATEWAY, format!("Codex 错误：{err_msg}")));
            }
            if final_answer.is_empty() && !plain_fallback.is_empty() {
                final_answer = plain_fallback.join("\n");
            }
            if final_answer.is_empty() && !status.map(|s| s.success()).unwrap_or(false) {
                let err = read_stderr_buf(&stderr_buf);
                return Err(ApiError(
                    StatusCode::BAD_GATEWAY,
                    if err.is_empty() {
                        "Codex CLI 异常退出且未返回正文".into()
                    } else {
                        format!("Codex CLI 异常退出：{err}")
                    },
                ));
            }
        }

        if let Some(tid) = new_thread_id {
            let _ = self
                .db
                .update_acp_session(session.session_id.clone(), Some(tid), None, None)
                .await;
        }

        let answer_text = if cancelled {
            if final_answer.is_empty() {
                "（已中止 Codex 生成）".to_string()
            } else {
                format!("{final_answer}\n\n> *（已中止生成）*")
            }
        } else if final_answer.is_empty() {
            "（Codex 未返回正文）".to_string()
        } else {
            final_answer
        };

        let payload = json!({
            "text": answer_text,
            "duration_ms": started.elapsed().as_millis() as i64,
            "cancelled": cancelled,
        });
        self.db
            .append_acp_event(
                session.session_id.clone(),
                "assistant".into(),
                payload.to_string(),
            )
            .await?;
        let _ = tx
            .send(StreamFrame {
                kind: "done".into(),
                data: payload,
            })
            .await;
        Ok(())
    }
}

// ---------- Stderr & Cancel Helpers ----------

fn spawn_stderr_collector(stderr: Option<tokio::process::ChildStderr>) -> Arc<StdMutex<String>> {
    let buf = Arc::new(StdMutex::new(String::new()));
    if let Some(mut stream) = stderr {
        let sink = buf.clone();
        tokio::spawn(async move {
            let mut chunk = [0u8; 1024];
            while let Ok(n) = stream.read(&mut chunk).await {
                if n == 0 {
                    break;
                }
                let text = String::from_utf8_lossy(&chunk[..n]);
                if let Ok(mut guard) = sink.lock() {
                    guard.push_str(&text);
                    if guard.len() > MAX_STDERR_BYTES {
                        let cut = guard.len() - MAX_STDERR_BYTES;
                        let safe_cut = guard
                            .char_indices()
                            .find(|(idx, _)| *idx >= cut)
                            .map(|(idx, _)| idx)
                            .unwrap_or(guard.len());
                        guard.drain(..safe_cut);
                    }
                }
            }
        });
    }
    buf
}

fn read_stderr_buf(buf: &Arc<StdMutex<String>>) -> String {
    buf.lock()
        .map(|s| s.trim().to_string())
        .unwrap_or_default()
}

async fn wait_cancelled(rx: &mut watch::Receiver<bool>) {
    if *rx.borrow() {
        return;
    }
    while rx.changed().await.is_ok() {
        if *rx.borrow() {
            return;
        }
    }
    // Sender dropped without cancelling — park indefinitely so select! picks the I/O branch
    std::future::pending::<()>().await;
}

fn clip_status_line(text: &str, max_chars: usize) -> String {
    let first_non_empty = text
        .lines()
        .map(str::trim)
        .find(|l| !l.is_empty())
        .unwrap_or("");
    let clipped: String = first_non_empty.chars().take(max_chars).collect();
    if first_non_empty.chars().count() > max_chars {
        format!("{clipped}…")
    } else {
        clipped
    }
}

// ---------- Gemini CLI Flag Helpers ----------

pub fn parse_gemini_acp_flag(help_text: &str) -> &'static str {
    let has_acp = help_text
        .split(|c: char| c.is_whitespace() || c == ',' || c == '|' || c == '[' || c == ']')
        .any(|tok| tok == "--acp");
    if has_acp {
        "--acp"
    } else if help_text.contains("--experimental-acp") {
        "--experimental-acp"
    } else {
        "--acp"
    }
}

fn should_fallback_to_experimental_acp(err_msg: &str) -> bool {
    let lower = err_msg.to_lowercase();
    lower.contains("unknown argument")
        || lower.contains("unknown option")
        || lower.contains("unrecognized")
        || lower.contains("experimental-acp")
}

/// Inspect ACP `session/new` / `session/load` response for `configOptions` or `models`
/// and build best-effort `session/set_config_option` / `session/set_model` calls
/// to select the configured default model (e.g. `gemini-4-neon`) and thinking level (`high`).
pub fn build_acp_preference_requests(
    acp_sid: &str,
    session_resp: &Value,
    desired_model: Option<&str>,
    desired_thinking: Option<&str>,
) -> Vec<(&'static str, Value)> {
    let mut calls = Vec::new();
    let mut model_handled = false;

    if let Some(opts) = session_resp
        .pointer("/result/configOptions")
        .and_then(Value::as_array)
    {
        for opt in opts {
            let Some(config_id) = opt.get("id").and_then(Value::as_str) else {
                continue;
            };
            let cat = opt
                .get("category")
                .and_then(Value::as_str)
                .unwrap_or("")
                .to_lowercase();
            let id_lower = config_id.to_lowercase();
            let current = opt
                .get("currentValue")
                .and_then(Value::as_str)
                .unwrap_or("");
            let values: Vec<&str> = opt
                .get("options")
                .and_then(Value::as_array)
                .map(|arr| {
                    arr.iter()
                        .filter_map(|o| {
                            o.get("value")
                                .or_else(|| o.get("id"))
                                .and_then(Value::as_str)
                        })
                        .collect()
                })
                .unwrap_or_default();

            let is_model_opt = cat == "model" || id_lower == "model" || id_lower.ends_with("_model");
            let is_thinking_opt = cat == "thought_level"
                || cat == "thinking"
                || id_lower.contains("thought")
                || id_lower.contains("thinking")
                || id_lower.contains("reasoning")
                || id_lower.contains("effort");

            if is_model_opt {
                if let Some(target) = desired_model {
                    let matched = values
                        .iter()
                        .find(|v| v.eq_ignore_ascii_case(target))
                        .copied()
                        .unwrap_or(target);
                    model_handled = true;
                    if !current.eq_ignore_ascii_case(matched) {
                        calls.push((
                            "session/set_config_option",
                            json!({
                                "sessionId": acp_sid,
                                "configId": config_id,
                                "value": matched
                            }),
                        ));
                    }
                }
            } else if is_thinking_opt {
                if let Some(target) = desired_thinking {
                    let matched = values
                        .iter()
                        .find(|v| v.eq_ignore_ascii_case(target))
                        .copied()
                        .unwrap_or(target);
                    if !current.eq_ignore_ascii_case(matched) {
                        calls.push((
                            "session/set_config_option",
                            json!({
                                "sessionId": acp_sid,
                                "configId": config_id,
                                "value": matched
                            }),
                        ));
                    }
                }
            }
        }
    }

    if !model_handled {
        if let Some(target) = desired_model {
            if let Some(models_obj) = session_resp.pointer("/result/models") {
                let current_model = models_obj
                    .get("currentModelId")
                    .and_then(Value::as_str)
                    .unwrap_or("");
                if !current_model.eq_ignore_ascii_case(target) {
                    calls.push((
                        "session/set_model",
                        json!({
                            "sessionId": acp_sid,
                            "modelId": target
                        }),
                    ));
                }
            }
        }
    }

    calls
}

// ---------- ACP JSON-RPC 2.0 I/O & Callbacks ----------

struct RpcLoopContext<'a> {
    vault_root: &'a Path,
    db: &'a Database,
    session_id: &'a str,
    acp_session_id: &'a str,
    allow_writes: bool,
    tx: &'a mpsc::Sender<StreamFrame>,
    acc: &'a mut String,
    stderr_buf: &'a Arc<StdMutex<String>>,
}

enum RpcOutcome {
    Response(Value),
    Cancelled { keep_worker: bool },
}

async fn write_ndjson(stdin: &mut ChildStdin, val: &Value) -> Result<(), ApiError> {
    let mut line = serde_json::to_string(val)
        .map_err(|e| ApiError(StatusCode::INTERNAL_SERVER_ERROR, e.to_string()))?;
    line.push('\n');
    stdin
        .write_all(line.as_bytes())
        .await
        .map_err(|e| ApiError(StatusCode::BAD_GATEWAY, format!("写入 ACP 管道失败: {e}")))?;
    stdin
        .flush()
        .await
        .map_err(|e| ApiError(StatusCode::BAD_GATEWAY, format!("刷新 ACP 管道失败: {e}")))
}

async fn read_rpc_response(
    lines: &mut tokio::io::Lines<BufReader<ChildStdout>>,
    expect_id: i64,
    stdin: &mut ChildStdin,
    ctx: &mut RpcLoopContext<'_>,
    cancel_rx: &mut watch::Receiver<bool>,
) -> Result<RpcOutcome, ApiError> {
    let mut cancel_sent = false;
    loop {
        let wait_dur = if cancel_sent {
            Duration::from_millis(1500)
        } else {
            Duration::from_secs(180)
        };

        let next_line = if cancel_sent {
            match timeout(wait_dur, lines.next_line()).await {
                Ok(Ok(l)) => l,
                _ => return Ok(RpcOutcome::Cancelled { keep_worker: false }),
            }
        } else {
            tokio::select! {
                _ = wait_cancelled(cancel_rx) => {
                    cancel_sent = true;
                    if !ctx.acp_session_id.is_empty() {
                        let cancel_note = json!({
                            "jsonrpc": "2.0",
                            "method": "session/cancel",
                            "params": { "sessionId": ctx.acp_session_id }
                        });
                        let _ = write_ndjson(stdin, &cancel_note).await;
                    }
                    continue;
                }
                res = timeout(wait_dur, lines.next_line()) => {
                    match res {
                        Ok(Ok(l)) => l,
                        Ok(Err(e)) => {
                            return Err(ApiError(
                                StatusCode::BAD_GATEWAY,
                                format!("读取 ACP stdout 失败: {e}"),
                            ));
                        }
                        Err(_) => {
                            let tail = read_stderr_buf(ctx.stderr_buf);
                            let suffix = if tail.is_empty() {
                                String::new()
                            } else {
                                format!("（stderr: {}）", clip_status_line(&tail, 240))
                            };
                            return Err(ApiError(
                                StatusCode::GATEWAY_TIMEOUT,
                                format!("ACP 响应超时{suffix}"),
                            ));
                        }
                    }
                }
            }
        };

        let Some(line) = next_line else {
            if cancel_sent {
                return Ok(RpcOutcome::Cancelled { keep_worker: false });
            }
            let tail = read_stderr_buf(ctx.stderr_buf);
            let msg = if tail.is_empty() {
                "ACP 进程提前退出".into()
            } else {
                format!("ACP 进程提前退出：{tail}")
            };
            return Err(ApiError(StatusCode::BAD_GATEWAY, msg));
        };

        let trimmed = line.trim();
        if !trimmed.starts_with('{') {
            continue;
        }
        let Ok(msg) = serde_json::from_str::<Value>(trimmed) else {
            continue;
        };

        // Direct response matching our pending request ID
        if msg.get("id").and_then(Value::as_i64) == Some(expect_id) && msg.get("method").is_none() {
            if cancel_sent {
                return Ok(RpcOutcome::Cancelled { keep_worker: true });
            }
            if let Some(err) = msg.get("error") {
                let err_msg = err
                    .get("message")
                    .and_then(Value::as_str)
                    .map(String::from)
                    .unwrap_or_else(|| err.to_string());
                let tail = read_stderr_buf(ctx.stderr_buf);
                let suffix = if tail.is_empty() {
                    String::new()
                } else {
                    format!(" | stderr: {}", clip_status_line(&tail, 240))
                };
                return Err(ApiError(
                    StatusCode::BAD_GATEWAY,
                    format!("ACP 错误: {err_msg}{suffix}"),
                ));
            }
            return Ok(RpcOutcome::Response(msg));
        }

        let Some(method) = msg.get("method").and_then(Value::as_str) else {
            continue;
        };
        let params = msg.get("params").cloned().unwrap_or(json!({}));

        match method {
            "session/update" => {
                handle_acp_session_update(&params, ctx).await;
            }
            "session/request_permission" => {
                if let Some(req_id) = msg.get("id").cloned() {
                    let (outcome, allowed, summary) =
                        select_permission_outcome(&params, ctx.allow_writes);
                    if !allowed {
                        let _ = ctx
                            .tx
                            .send(StreamFrame {
                                kind: "status".into(),
                                data: json!({
                                    "phase": "permission_denied",
                                    "text": format!("只读模式已拦截权限请求：{summary}")
                                }),
                            })
                            .await;
                    }
                    let reply = json!({
                        "jsonrpc": "2.0",
                        "id": req_id,
                        "result": { "outcome": outcome }
                    });
                    let _ = write_ndjson(stdin, &reply).await;
                }
            }
            "fs/read_text_file" => {
                if let Some(req_id) = msg.get("id").cloned() {
                    let reply = handle_fs_read_text_file(&req_id, &params, ctx.vault_root);
                    let _ = write_ndjson(stdin, &reply).await;
                }
            }
            "fs/write_text_file" => {
                if let Some(req_id) = msg.get("id").cloned() {
                    let reply = handle_fs_write_text_file(
                        &req_id,
                        &params,
                        ctx.vault_root,
                        ctx.db,
                        ctx.allow_writes,
                        ctx.tx,
                    )
                    .await;
                    let _ = write_ndjson(stdin, &reply).await;
                }
            }
            other => {
                // Always reply to unknown server-to-client requests that carry an ID so the agent never deadlocks
                if let Some(req_id) = msg.get("id").cloned().filter(|v| !v.is_null()) {
                    let reply = json!({
                        "jsonrpc": "2.0",
                        "id": req_id,
                        "error": {
                            "code": -32601,
                            "message": format!("Client does not implement ACP method '{other}'")
                        }
                    });
                    let _ = write_ndjson(stdin, &reply).await;
                }
            }
        }
    }
}

async fn handle_acp_session_update(params: &Value, ctx: &mut RpcLoopContext<'_>) {
    let update = params.get("update").unwrap_or(params);
    let update_type = update
        .get("sessionUpdate")
        .and_then(Value::as_str)
        .unwrap_or("");

    match update_type {
        "agent_thought_chunk" => {
            if let Some(text) = extract_acp_text(update) {
                let preview = clip_status_line(&text, 120);
                if !preview.is_empty() {
                    let _ = ctx
                        .tx
                        .send(StreamFrame {
                            kind: "status".into(),
                            data: json!({ "phase": "thinking", "text": preview }),
                        })
                        .await;
                }
            }
        }
        "tool_call" => {
            let name = update
                .get("title")
                .or_else(|| update.get("name"))
                .or_else(|| update.get("kind"))
                .and_then(Value::as_str)
                .unwrap_or("tool");
            let input = update
                .get("rawInput")
                .cloned()
                .filter(|v| !v.is_null())
                .unwrap_or_else(|| {
                    json!({
                        "kind": update.get("kind").and_then(Value::as_str).unwrap_or("other"),
                        "locations": update.get("locations").cloned().unwrap_or(json!([])),
                    })
                });
            let payload = json!({ "name": name, "input": input });
            let _ = ctx
                .db
                .append_acp_event(
                    ctx.session_id.to_string(),
                    "tool_call".into(),
                    payload.to_string(),
                )
                .await;
            let _ = ctx
                .tx
                .send(StreamFrame {
                    kind: "tool".into(),
                    data: payload,
                })
                .await;
        }
        "tool_call_update" => {
            let status = update.get("status").and_then(Value::as_str).unwrap_or("");
            let is_terminal = matches!(status, "completed" | "failed" | "error");
            let out_text = extract_tool_update_output(update);
            if is_terminal || !out_text.is_empty() {
                let display = if !out_text.is_empty() {
                    out_text
                } else {
                    let title = update
                        .get("title")
                        .and_then(Value::as_str)
                        .unwrap_or("tool");
                    format!("{title}: {status}")
                };
                let trimmed: String = display.chars().take(1200).collect();
                let is_err = matches!(status, "failed" | "error");
                let payload = json!({
                    "output": trimmed,
                    "is_error": is_err,
                });
                let _ = ctx
                    .db
                    .append_acp_event(
                        ctx.session_id.to_string(),
                        "tool_result".into(),
                        payload.to_string(),
                    )
                    .await;
                let _ = ctx
                    .tx
                    .send(StreamFrame {
                        kind: "tool_result".into(),
                        data: payload,
                    })
                    .await;
            }
        }
        "plan" => {
            if let Some(entries) = update.get("entries").and_then(Value::as_array) {
                let summary: Vec<&str> = entries
                    .iter()
                    .filter_map(|e| e.get("content").and_then(Value::as_str))
                    .take(3)
                    .collect();
                if !summary.is_empty() {
                    let _ = ctx
                        .tx
                        .send(StreamFrame {
                            kind: "status".into(),
                            data: json!({
                                "phase": "plan",
                                "text": format!("规划：{}", summary.join(" → "))
                            }),
                        })
                        .await;
                }
            }
        }
        // "agent_message_chunk" or legacy untyped text delta
        _ => {
            if let Some(text) = extract_acp_text(update) {
                if !text.is_empty() {
                    ctx.acc.push_str(&text);
                    let _ = ctx
                        .tx
                        .send(StreamFrame {
                            kind: "delta".into(),
                            data: json!({ "text": ctx.acc.as_str(), "replace": true }),
                        })
                        .await;
                }
            }
        }
    }
}

fn extract_acp_text(update: &Value) -> Option<String> {
    if let Some(t) = update
        .pointer("/content/text")
        .or_else(|| update.get("delta"))
        .or_else(|| update.get("text"))
        .and_then(Value::as_str)
    {
        return Some(t.to_string());
    }
    if let Some(arr) = update.get("content").and_then(Value::as_array) {
        let joined = arr
            .iter()
            .filter_map(|b| {
                b.get("text")
                    .or_else(|| b.pointer("/content/text"))
                    .and_then(Value::as_str)
            })
            .collect::<Vec<_>>()
            .join("");
        if !joined.is_empty() {
            return Some(joined);
        }
    }
    None
}

fn extract_tool_update_output(update: &Value) -> String {
    if let Some(arr) = update.get("content").and_then(Value::as_array) {
        let mut parts = Vec::new();
        for item in arr {
            if let Some(t) = item
                .pointer("/content/text")
                .or_else(|| item.get("text"))
                .and_then(Value::as_str)
            {
                if !t.trim().is_empty() {
                    parts.push(t.to_string());
                }
            } else if item.get("type").and_then(Value::as_str) == Some("diff") {
                if let Some(p) = item.get("path").and_then(Value::as_str) {
                    parts.push(format!("已更新文件: {p}"));
                }
            }
        }
        if !parts.is_empty() {
            return parts.join("\n");
        }
    }
    if let Some(raw) = update.get("rawOutput") {
        match raw {
            Value::String(s) if !s.trim().is_empty() => return s.clone(),
            Value::Object(_) | Value::Array(_) => return raw.to_string(),
            _ => {}
        }
    }
    String::new()
}

pub fn select_permission_outcome(params: &Value, allow_writes: bool) -> (Value, bool, String) {
    let tool_kind = params
        .pointer("/toolCall/kind")
        .and_then(Value::as_str)
        .unwrap_or("other");
    let tool_title = params
        .pointer("/toolCall/title")
        .and_then(Value::as_str)
        .unwrap_or(tool_kind)
        .to_string();

    let is_read_only_tool = matches!(tool_kind, "read" | "search" | "fetch" | "think");
    let should_allow = allow_writes || is_read_only_tool;

    let options = params
        .get("options")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();

    let find_by_kind = |wanted: &[&str]| -> Option<String> {
        for target in wanted {
            for opt in &options {
                if opt.get("kind").and_then(Value::as_str) == Some(*target) {
                    if let Some(id) = opt.get("optionId").and_then(Value::as_str) {
                        return Some(id.to_string());
                    }
                }
            }
        }
        None
    };

    if should_allow {
        let chosen = find_by_kind(&["allow_once", "allow_always"]).or_else(|| {
            options.iter().find_map(|opt| {
                let id = opt.get("optionId").and_then(Value::as_str)?;
                let lower = id.to_lowercase();
                if lower.contains("allow") || lower.contains("proceed") || lower.contains("yes") {
                    Some(id.to_string())
                } else {
                    None
                }
            })
        });
        let outcome = match chosen {
            Some(id) => json!({ "outcome": "selected", "optionId": id }),
            None => json!({ "outcome": "selected", "optionId": "allow_once" }),
        };
        (outcome, true, tool_title)
    } else {
        let rejected = find_by_kind(&["reject_once", "reject_always"]);
        let outcome = match rejected {
            Some(id) => json!({ "outcome": "selected", "optionId": id }),
            None => json!({ "outcome": "cancelled" }),
        };
        (outcome, false, tool_title)
    }
}

// ---------- Sandboxed Vault FS Callbacks for ACP ----------

fn is_sensitive_filename(rel: &str) -> bool {
    let lower = rel.to_lowercase();
    let file_name = Path::new(&lower)
        .file_name()
        .and_then(|s| s.to_str())
        .unwrap_or("");
    file_name == ".env"
        || file_name.starts_with(".env.")
        || file_name.ends_with(".key")
        || file_name.ends_with(".pem")
        || file_name.ends_with(".sqlite")
        || file_name.ends_with(".sqlite3")
        || lower.starts_with(".git/")
        || lower == ".git"
}

fn normalize_vault_relative(vault_root: &Path, raw_path: &str) -> Result<PathBuf, String> {
    let trimmed = raw_path.trim();
    if trimmed.is_empty() {
        return Err("路径不能为空".into());
    }
    let canon_root = vault_root
        .canonicalize()
        .unwrap_or_else(|_| vault_root.to_path_buf());
    let input = Path::new(trimmed);

    let rel_raw = if input.is_absolute() {
        if let Ok(stripped) = input.strip_prefix(&canon_root) {
            stripped.to_path_buf()
        } else if let Ok(stripped) = input.strip_prefix(vault_root) {
            stripped.to_path_buf()
        } else {
            return Err("路径超出 Vault 根目录范围".into());
        }
    } else {
        input.to_path_buf()
    };

    let mut clean = PathBuf::new();
    for comp in rel_raw.components() {
        match comp {
            Component::CurDir => {}
            Component::Normal(seg) => clean.push(seg),
            Component::ParentDir | Component::RootDir | Component::Prefix(_) => {
                return Err("路径不可包含 .. 或越权前缀".into());
            }
        }
    }
    if clean.as_os_str().is_empty() {
        return Err("无效的文件路径".into());
    }
    Ok(clean)
}

pub fn resolve_vault_read_path(vault_root: &Path, raw_path: &str) -> Result<(PathBuf, String), String> {
    let rel = normalize_vault_relative(vault_root, raw_path)?;
    let rel_str = rel.to_string_lossy().replace('\\', "/");
    if is_sensitive_filename(&rel_str) {
        return Err("拒绝读取敏感配置文件或密钥".into());
    }
    let canon_root = vault_root
        .canonicalize()
        .unwrap_or_else(|_| vault_root.to_path_buf());
    let abs = canon_root.join(&rel);
    let canon_abs = abs
        .canonicalize()
        .map_err(|_| format!("文件不存在或不可访问: {rel_str}"))?;
    if !canon_abs.starts_with(&canon_root) {
        return Err("符号链接指向 Vault 外部，已拒绝读取".into());
    }
    Ok((canon_abs, rel_str))
}

pub fn resolve_vault_write_path(vault_root: &Path, raw_path: &str) -> Result<(PathBuf, String), String> {
    let rel = normalize_vault_relative(vault_root, raw_path)?;
    let rel_str = rel.to_string_lossy().replace('\\', "/");
    if is_sensitive_filename(&rel_str) {
        return Err("拒绝写入敏感配置文件或密钥".into());
    }
    let top = rel_str.split('/').next().unwrap_or("");
    if PROTECTED_WRITE_TOP_DIRS.contains(&top) {
        return Err(format!("禁止写入受保护目录: {top}"));
    }
    if rel_str.starts_with("papers/") && rel_str.contains("/source/") {
        return Err("遵循 Vault 规范，禁止修改 papers/**/source/ 原始文件".into());
    }

    let canon_root = vault_root
        .canonicalize()
        .unwrap_or_else(|_| vault_root.to_path_buf());
    let abs = canon_root.join(&rel);

    // Ensure nearest existing ancestor stays inside canon_root (prevents symlink escape)
    let mut probe = abs.parent();
    while let Some(dir) = probe {
        if dir.exists() {
            let canon_dir = dir
                .canonicalize()
                .map_err(|e| format!("无法校验目标目录: {e}"))?;
            if !canon_dir.starts_with(&canon_root) {
                return Err("目标目录指向 Vault 外部，已拒绝写入".into());
            }
            break;
        }
        probe = dir.parent();
    }
    Ok((abs, rel_str))
}

fn handle_fs_read_text_file(req_id: &Value, params: &Value, vault_root: &Path) -> Value {
    let Some(raw_path) = params.get("path").and_then(Value::as_str) else {
        return json!({
            "jsonrpc": "2.0",
            "id": req_id,
            "error": { "code": -32602, "message": "Missing required parameter 'path'" }
        });
    };

    let (abs, rel_str) = match resolve_vault_read_path(vault_root, raw_path) {
        Ok(p) => p,
        Err(msg) => {
            return json!({
                "jsonrpc": "2.0",
                "id": req_id,
                "error": { "code": -32602, "message": msg }
            });
        }
    };

    let bytes = match std::fs::read(&abs) {
        Ok(b) => b,
        Err(e) => {
            return json!({
                "jsonrpc": "2.0",
                "id": req_id,
                "error": { "code": -32001, "message": format!("读取 {rel_str} 失败: {e}") }
            });
        }
    };
    let capped = if bytes.len() > MAX_READ_FILE_BYTES {
        &bytes[..MAX_READ_FILE_BYTES]
    } else {
        &bytes[..]
    };
    let full_text = String::from_utf8_lossy(capped);

    let start_line = params
        .get("line")
        .and_then(Value::as_u64)
        .map(|n| n.saturating_sub(1) as usize)
        .unwrap_or(0);
    let limit = params
        .get("limit")
        .and_then(Value::as_u64)
        .map(|n| n as usize);

    let content = if start_line > 0 || limit.is_some() {
        let mut iter = full_text.lines().skip(start_line);
        let slice: Vec<&str> = match limit {
            Some(lim) => iter.by_ref().take(lim).collect(),
            None => iter.collect(),
        };
        slice.join("\n")
    } else {
        full_text.into_owned()
    };

    json!({
        "jsonrpc": "2.0",
        "id": req_id,
        "result": { "content": content }
    })
}

async fn handle_fs_write_text_file(
    req_id: &Value,
    params: &Value,
    vault_root: &Path,
    db: &Database,
    allow_writes: bool,
    tx: &mpsc::Sender<StreamFrame>,
) -> Value {
    if !allow_writes {
        let _ = tx
            .send(StreamFrame {
                kind: "status".into(),
                data: json!({
                    "phase": "permission_denied",
                    "text": "只读模式已阻止 ACP 写入本地文件，可开启「允许写入 Vault」后重试"
                }),
            })
            .await;
        return json!({
            "jsonrpc": "2.0",
            "id": req_id,
            "error": {
                "code": -32000,
                "message": "Read-only mode active: Vault writes are disabled for this turn."
            }
        });
    }

    let Some(raw_path) = params.get("path").and_then(Value::as_str) else {
        return json!({
            "jsonrpc": "2.0",
            "id": req_id,
            "error": { "code": -32602, "message": "Missing required parameter 'path'" }
        });
    };
    let Some(content) = params.get("content").and_then(Value::as_str) else {
        return json!({
            "jsonrpc": "2.0",
            "id": req_id,
            "error": { "code": -32602, "message": "Missing required parameter 'content'" }
        });
    };

    let (abs, rel_str) = match resolve_vault_write_path(vault_root, raw_path) {
        Ok(p) => p,
        Err(msg) => {
            return json!({
                "jsonrpc": "2.0",
                "id": req_id,
                "error": { "code": -32602, "message": msg }
            });
        }
    };

    if let Some(parent) = abs.parent() {
        if let Err(e) = std::fs::create_dir_all(parent) {
            return json!({
                "jsonrpc": "2.0",
                "id": req_id,
                "error": { "code": -32001, "message": format!("创建目录失败: {e}") }
            });
        }
    }
    if let Err(e) = std::fs::write(&abs, content) {
        return json!({
            "jsonrpc": "2.0",
            "id": req_id,
            "error": { "code": -32001, "message": format!("写入 {rel_str} 失败: {e}") }
        });
    }

    if vault::validate_rel_path(&rel_str).is_ok() {
        let _ = vault::index_single_file(vault_root, db, &rel_str).await;
    }

    json!({
        "jsonrpc": "2.0",
        "id": req_id,
        "result": {}
    })
}

// ---------- Codex CLI NDJSON Parser ----------

#[derive(Debug, PartialEq)]
pub enum CodexEvent {
    ThreadStarted(String),
    Thinking(String),
    Message(String),
    ToolCall { name: String, input: Value },
    ToolResult { output: String, is_error: bool },
    Error(String),
}

pub fn parse_codex_jsonl_line(line: &str) -> Vec<CodexEvent> {
    let Ok(val) = serde_json::from_str::<Value>(line) else {
        return Vec::new();
    };
    let ev_type = val.get("type").and_then(Value::as_str).unwrap_or("");
    let mut out = Vec::new();

    match ev_type {
        "thread.started" => {
            if let Some(tid) = val
                .get("thread_id")
                .or_else(|| val.get("session_id"))
                .and_then(Value::as_str)
                .filter(|s| !s.is_empty())
            {
                out.push(CodexEvent::ThreadStarted(tid.to_string()));
            }
        }
        "item.started" => {
            if let Some(item) = val.get("item") {
                match item.get("type").and_then(Value::as_str).unwrap_or("") {
                    "command_execution" => {
                        let cmd = item
                            .get("command")
                            .and_then(Value::as_str)
                            .unwrap_or("");
                        out.push(CodexEvent::ToolCall {
                            name: "bash".into(),
                            input: json!({ "command": cmd }),
                        });
                    }
                    "mcp_tool_call" => {
                        let name = item
                            .get("tool")
                            .or_else(|| item.get("name"))
                            .and_then(Value::as_str)
                            .unwrap_or("mcp_tool");
                        let input = item.get("arguments").cloned().unwrap_or(json!({}));
                        out.push(CodexEvent::ToolCall {
                            name: name.into(),
                            input,
                        });
                    }
                    "web_search" => {
                        let query = item.get("query").and_then(Value::as_str).unwrap_or("");
                        out.push(CodexEvent::ToolCall {
                            name: "web_search".into(),
                            input: json!({ "query": query }),
                        });
                    }
                    _ => {}
                }
            }
        }
        "item.updated" | "item.completed" => {
            if let Some(item) = val.get("item") {
                match item.get("type").and_then(Value::as_str).unwrap_or("") {
                    "agent_message" => {
                        if let Some(t) = item.get("text").and_then(Value::as_str) {
                            if !t.is_empty() {
                                out.push(CodexEvent::Message(t.to_string()));
                            }
                        }
                    }
                    "reasoning" => {
                        if let Some(t) = item.get("text").and_then(Value::as_str) {
                            if !t.is_empty() {
                                out.push(CodexEvent::Thinking(t.to_string()));
                            }
                        }
                    }
                    "command_execution" if ev_type == "item.completed" => {
                        let exit_code = item.get("exit_code").and_then(Value::as_i64).unwrap_or(0);
                        let agg = item
                            .get("aggregated_output")
                            .and_then(Value::as_str)
                            .unwrap_or("");
                        let output = if agg.trim().is_empty() {
                            format!("exit_code={exit_code}")
                        } else {
                            agg.to_string()
                        };
                        out.push(CodexEvent::ToolResult {
                            output,
                            is_error: exit_code != 0,
                        });
                    }
                    "file_change" if ev_type == "item.completed" => {
                        let changes = item.get("changes").cloned().unwrap_or(json!([]));
                        out.push(CodexEvent::ToolCall {
                            name: "file_change".into(),
                            input: json!({ "changes": changes }),
                        });
                        let status = item
                            .get("status")
                            .and_then(Value::as_str)
                            .unwrap_or("completed");
                        out.push(CodexEvent::ToolResult {
                            output: format!("file_change: {status}"),
                            is_error: status == "failed",
                        });
                    }
                    "mcp_tool_call" if ev_type == "item.completed" => {
                        let status = item
                            .get("status")
                            .and_then(Value::as_str)
                            .unwrap_or("completed");
                        let res = item
                            .get("result")
                            .or_else(|| item.get("error"))
                            .map(|v| v.to_string())
                            .unwrap_or_else(|| status.to_string());
                        out.push(CodexEvent::ToolResult {
                            output: res,
                            is_error: status == "failed" || item.get("error").is_some(),
                        });
                    }
                    _ => {}
                }
            }
        }
        "turn.failed" | "error" => {
            let msg = val
                .pointer("/error/message")
                .or_else(|| val.get("message"))
                .and_then(Value::as_str)
                .unwrap_or("Codex turn failed");
            out.push(CodexEvent::Error(msg.to_string()));
        }
        _ => {}
    }

    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;

    #[test]
    fn gemini_flag_detection_handles_modern_and_legacy_help() {
        assert_eq!(
            parse_gemini_acp_flag("Options:\n  --acp  Start Agent Client Protocol server\n"),
            "--acp"
        );
        assert_eq!(
            parse_gemini_acp_flag("Options:\n  --experimental-acp  Start ACP server\n"),
            "--experimental-acp"
        );
        assert_eq!(parse_gemini_acp_flag("Options:\n  --help\n"), "--acp");
    }

    #[test]
    fn permission_selector_matches_agent_option_ids_and_respects_read_only() {
        let write_params = json!({
            "toolCall": { "title": "Write notes/test.md", "kind": "edit" },
            "options": [
                { "optionId": "proceed_once", "name": "Allow once", "kind": "allow_once" },
                { "optionId": "deny_once", "name": "Deny once", "kind": "reject_once" }
            ]
        });
        let (allow_out, allowed, _) = select_permission_outcome(&write_params, true);
        assert!(allowed);
        assert_eq!(allow_out, json!({ "outcome": "selected", "optionId": "proceed_once" }));

        let (deny_out, allowed_ro, _) = select_permission_outcome(&write_params, false);
        assert!(!allowed_ro);
        assert_eq!(deny_out, json!({ "outcome": "selected", "optionId": "deny_once" }));

        let read_params = json!({
            "toolCall": { "title": "Read task/today.md", "kind": "read" },
            "options": [
                { "optionId": "gemini_allow", "name": "Allow", "kind": "allow_once" },
                { "optionId": "gemini_deny", "name": "Reject", "kind": "reject_once" }
            ]
        });
        let (read_out, read_allowed, _) = select_permission_outcome(&read_params, false);
        assert!(read_allowed);
        assert_eq!(read_out, json!({ "outcome": "selected", "optionId": "gemini_allow" }));
    }

    #[test]
    fn vault_fs_sandbox_blocks_traversal_and_paper_sources() {
        let root = std::env::temp_dir().join(format!("mywiki-acp-fs-{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(root.join("notes")).unwrap();
        fs::create_dir_all(root.join("papers/demo/source")).unwrap();
        fs::write(root.join("notes/hello.md"), "# Hello\nline2\nline3\n").unwrap();
        fs::write(root.join(".env"), "SECRET=123").unwrap();

        assert!(resolve_vault_read_path(&root, "notes/hello.md").is_ok());
        assert!(resolve_vault_read_path(&root, "../etc/passwd").is_err());
        assert!(resolve_vault_read_path(&root, ".env").is_err());

        assert!(resolve_vault_write_path(&root, "notes/new.md").is_ok());
        assert!(resolve_vault_write_path(&root, "papers/demo/NOTES.md").is_ok());
        assert!(resolve_vault_write_path(&root, "papers/demo/source/main.tex").is_err());
        assert!(resolve_vault_write_path(&root, ".git/config").is_err());
        assert!(resolve_vault_write_path(&root, "assistant-studio/server/src/main.rs").is_err());

        let _ = fs::remove_dir_all(&root);
    }

    #[test]
    fn codex_jsonl_parser_extracts_thread_tools_and_message() {
        assert_eq!(
            parse_codex_jsonl_line(r#"{"type":"thread.started","thread_id":"th-123"}"#),
            vec![CodexEvent::ThreadStarted("th-123".into())]
        );
        assert_eq!(
            parse_codex_jsonl_line(
                r#"{"type":"item.started","item":{"id":"i1","type":"command_execution","command":"ls task/"}}"#
            ),
            vec![CodexEvent::ToolCall {
                name: "bash".into(),
                input: json!({ "command": "ls task/" }),
            }]
        );
        assert_eq!(
            parse_codex_jsonl_line(
                r#"{"type":"item.completed","item":{"id":"i1","type":"command_execution","exit_code":0,"aggregated_output":"today.md"}}"#
            ),
            vec![CodexEvent::ToolResult {
                output: "today.md".into(),
                is_error: false,
            }]
        );
        assert_eq!(
            parse_codex_jsonl_line(
                r#"{"type":"item.completed","item":{"id":"i2","type":"agent_message","text":"Done!"}}"#
            ),
            vec![CodexEvent::Message("Done!".into())]
        );
    }

    #[tokio::test]
    async fn acp_stdio_full_protocol_fs_callbacks_permissions_and_warm_reuse() {
        let tmp = std::env::temp_dir().join(format!("mywiki-acp-e2e-{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(tmp.join("notes")).unwrap();
        fs::write(tmp.join("notes/sample.md"), "line-one\nline-two\nline-three\n").unwrap();

        let db_path = tmp.join("test.sqlite3");
        let db = Database::open(db_path).await.unwrap();
        let host = AcpHost::new(tmp.clone(), db.clone());
        let session = db
            .create_acp_session(
                "acp-test-1".into(),
                "gemini-acp".into(),
                "Mock Gemini ACP".into(),
                tmp.display().to_string(),
            )
            .await
            .unwrap();

        // Write a mock ACP JSON-RPC 2.0 stdio agent in Python that exercises:
        // initialize -> session/new -> fs/read_text_file -> session/request_permission
        // -> fs/write_text_file -> tool_call / tool_call_update / agent_thought_chunk / agent_message_chunk
        // AND stays alive across multiple turns to verify warm worker pool reuse!
        let mock_script = tmp.join("mock_gemini_acp.py");
        fs::write(
            &mock_script,
            r##"import json, os, sys

turn = 0
pid = os.getpid()

def send(obj):
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()

def recv():
    line = sys.stdin.readline()
    if not line:
        sys.exit(0)
    return json.loads(line)

while True:
    msg = recv()
    method = msg.get("method")
    req_id = msg.get("id")
    if method == "initialize":
        send({
            "jsonrpc": "2.0",
            "id": req_id,
            "result": {
                "protocolVersion": 1,
                "agentInfo": { "name": "mock-gemini-cli", "version": "1.0.0" },
                "agentCapabilities": { "loadSession": True }
            }
        })
    elif method == "session/new":
        send({
            "jsonrpc": "2.0",
            "id": req_id,
            "result": { "sessionId": "gem-sess-42" }
        })
    elif method == "session/prompt":
        turn += 1
        sid = msg["params"]["sessionId"]
        # 1. Stream thinking status
        send({
            "jsonrpc": "2.0",
            "method": "session/update",
            "params": {
                "sessionId": sid,
                "update": { "sessionUpdate": "agent_thought_chunk", "content": { "type": "text", "text": "Reading sample note..." } }
            }
        })
        # 2. Emit tool_call and invoke client fs/read_text_file
        send({
            "jsonrpc": "2.0",
            "method": "session/update",
            "params": {
                "sessionId": sid,
                "update": { "sessionUpdate": "tool_call", "toolCallId": "tc1", "title": "Read notes/sample.md", "kind": "read", "rawInput": { "path": "notes/sample.md", "line": 2, "limit": 1 } }
            }
        })
        send({
            "jsonrpc": "2.0",
            "id": 900 + turn,
            "method": "fs/read_text_file",
            "params": { "sessionId": sid, "path": "notes/sample.md", "line": 2, "limit": 1 }
        })
        read_reply = recv()
        snippet = read_reply["result"]["content"]
        send({
            "jsonrpc": "2.0",
            "method": "session/update",
            "params": {
                "sessionId": sid,
                "update": { "sessionUpdate": "tool_call_update", "toolCallId": "tc1", "status": "completed", "content": [{ "type": "content", "content": { "type": "text", "text": snippet } }] }
            }
        })
        # 3. Ask for write permission and test fs/write_text_file
        send({
            "jsonrpc": "2.0",
            "id": 950 + turn,
            "method": "session/request_permission",
            "params": {
                "sessionId": sid,
                "toolCall": { "title": "Write notes/out.md", "kind": "edit" },
                "options": [
                    { "optionId": "proceed_once", "name": "Proceed", "kind": "allow_once" },
                    { "optionId": "deny_once", "name": "Deny", "kind": "reject_once" }
                ]
            }
        })
        perm_reply = recv()
        chosen = perm_reply["result"]["outcome"].get("optionId", "cancelled")
        write_status = "skipped"
        if chosen == "proceed_once":
            send({
                "jsonrpc": "2.0",
                "id": 980 + turn,
                "method": "fs/write_text_file",
                "params": { "sessionId": sid, "path": "notes/out.md", "content": f"# Generated\nfrom {snippet}\n" }
            })
            w_reply = recv()
            write_status = "written" if "result" in w_reply else "error"
        else:
            # Verify server enforces read-only even if agent tries writing anyway!
            send({
                "jsonrpc": "2.0",
                "id": 980 + turn,
                "method": "fs/write_text_file",
                "params": { "sessionId": sid, "path": "notes/blocked.md", "content": "nope" }
            })
            w_reply = recv()
            write_status = "blocked" if "error" in w_reply else "unexpected_allow"

        # 4. Stream answer chunks and complete turn
        send({
            "jsonrpc": "2.0",
            "method": "session/update",
            "params": {
                "sessionId": sid,
                "update": {
                    "sessionUpdate": "agent_message_chunk",
                    "content": { "type": "text", "text": f"turn={turn}|pid={pid}|read={snippet}|perm={chosen}|write={write_status}" }
                }
            }
        })
        send({
            "jsonrpc": "2.0",
            "id": req_id,
            "result": { "stopReason": "end_turn" }
        })
"##,
        )
        .unwrap();

        let spec = AcpLaunchSpec {
            provider: "gemini-acp".into(),
            binary: PathBuf::from("python3"),
            args: vec![mock_script.display().to_string()],
            retry_experimental_flag: false,
            desired_model: Some(DEFAULT_GEMINI_MODEL.into()),
            desired_thinking: Some(DEFAULT_GEMINI_THINKING.into()),
        };

        // Turn 1: read-only mode (allow_writes = false) -> permission denied & fs/write blocked!
        let (tx1, mut rx1) = mpsc::channel(64);
        let (_c1, crx1) = watch::channel(false);
        host.run_acp_stdio_with_spec(&session, spec.clone(), "First turn", &[], false, &tx1, crx1)
            .await
            .unwrap();
        drop(tx1);
        let mut frames1 = Vec::new();
        while let Some(f) = rx1.recv().await {
            frames1.push(f);
        }
        let done1 = frames1.iter().find(|f| f.kind == "done").unwrap();
        let text1 = done1.data["text"].as_str().unwrap();
        assert!(text1.contains("turn=1|"), "got {text1}");
        assert!(text1.contains("|read=line-two|"), "got {text1}");
        assert!(text1.contains("|perm=deny_once|"), "got {text1}");
        assert!(text1.contains("|write=blocked"), "got {text1}");
        assert!(!tmp.join("notes/blocked.md").exists());
        assert!(frames1.iter().any(|f| f.kind == "tool"));
        assert!(frames1.iter().any(|f| f.kind == "tool_result"));

        // Extract PID from turn 1 to confirm Turn 2 reuses the EXACT same warm ACP process!
        let pid1 = text1
            .split('|')
            .find(|p| p.starts_with("pid="))
            .unwrap()
            .to_string();

        // Turn 2: allow_writes = true -> reuses warm process (turn=2, same pid!) & writes notes/out.md!
        let (tx2, mut rx2) = mpsc::channel(64);
        let (_c2, crx2) = watch::channel(false);
        host.run_acp_stdio_with_spec(&session, spec, "Second turn", &[], true, &tx2, crx2)
            .await
            .unwrap();
        drop(tx2);
        let mut frames2 = Vec::new();
        while let Some(f) = rx2.recv().await {
            frames2.push(f);
        }
        let done2 = frames2.iter().find(|f| f.kind == "done").unwrap();
        let text2 = done2.data["text"].as_str().unwrap();
        assert!(text2.contains("turn=2|"), "expected warm reuse turn=2, got {text2}");
        assert!(text2.contains(&pid1), "expected same worker {pid1}, got {text2}");
        assert!(text2.contains("|perm=proceed_once|"), "got {text2}");
        assert!(text2.contains("|write=written"), "got {text2}");
        assert_eq!(done2.data["reused_worker"], json!(true));
        assert_eq!(
            fs::read_to_string(tmp.join("notes/out.md")).unwrap(),
            "# Generated\nfrom line-two\n"
        );

        // Clean shutdown of warm worker
        host.evict_session("acp-test-1").await;
        let _ = fs::remove_dir_all(&tmp);
    }

    #[tokio::test]
    async fn acp_stdio_supports_cancel_stderr_and_experimental_fallback() {
        let tmp = std::env::temp_dir().join(format!("mywiki-acp-extra-{}", uuid::Uuid::new_v4()));
        fs::create_dir_all(&tmp).unwrap();
        let db = Database::open(tmp.join("test.sqlite3")).await.unwrap();
        let host = AcpHost::new(tmp.clone(), db.clone());

        // 1. Test legacy Gemini CLI fallback from --acp to --experimental-acp + graceful session/cancel
        let fallback_script = tmp.join("mock_legacy_gemini.py");
        fs::write(
            &fallback_script,
            r##"import json, sys

if "--acp" in sys.argv:
    sys.stderr.write("error: unknown argument '--acp'. Did you mean --experimental-acp?\n")
    sys.stderr.flush()
    sys.exit(2)

def send(obj):
    sys.stdout.write(json.dumps(obj) + "\n")
    sys.stdout.flush()

while True:
    line = sys.stdin.readline()
    if not line:
        break
    msg = json.loads(line)
    m = msg.get("method")
    rid = msg.get("id")
    if m == "initialize":
        send({"jsonrpc": "2.0", "id": rid, "result": {"protocolVersion": 1, "agentInfo": {"name": "legacy-gemini"}}})
    elif m == "session/new":
        send({"jsonrpc": "2.0", "id": rid, "result": {"sessionId": "leg-1"}})
    elif m == "session/prompt":
        send({
            "jsonrpc": "2.0",
            "method": "session/update",
            "params": {"sessionId": "leg-1", "update": {"sessionUpdate": "agent_message_chunk", "content": {"type": "text", "text": "partial-before-cancel"}}}
        })
        # Wait for session/cancel notification from host
        next_line = sys.stdin.readline()
        if next_line:
            cmsg = json.loads(next_line)
            if cmsg.get("method") == "session/cancel":
                send({"jsonrpc": "2.0", "id": rid, "result": {"stopReason": "cancelled"}})
"##,
        )
        .unwrap();

        let session = db
            .create_acp_session(
                "acp-cancel-1".into(),
                "gemini-acp".into(),
                "Cancel Test".into(),
                tmp.display().to_string(),
            )
            .await
            .unwrap();

        let spec = AcpLaunchSpec {
            provider: "gemini-acp".into(),
            binary: PathBuf::from("python3"),
            args: vec![fallback_script.display().to_string(), "--acp".into()],
            retry_experimental_flag: false,
            desired_model: Some(DEFAULT_GEMINI_MODEL.into()),
            desired_thinking: Some(DEFAULT_GEMINI_THINKING.into()),
        };
        // First confirm stderr surfaces cleanly when retry is disabled
        let (tx_err, _rx_err) = mpsc::channel(16);
        let (_c_err, crx_err) = watch::channel(false);
        let err = host
            .run_acp_stdio_with_spec(&session, spec, "hi", &[], false, &tx_err, crx_err)
            .await
            .unwrap_err();
        assert!(err.1.contains("unknown argument '--acp'"), "got stderr error: {}", err.1);

        // Now test graceful session/cancel with a working --experimental-acp launch
        let ok_spec = AcpLaunchSpec {
            provider: "gemini-acp".into(),
            binary: PathBuf::from("python3"),
            args: vec![
                fallback_script.display().to_string(),
                "--experimental-acp".into(),
            ],
            retry_experimental_flag: false,
            desired_model: Some(DEFAULT_GEMINI_MODEL.into()),
            desired_thinking: Some(DEFAULT_GEMINI_THINKING.into()),
        };
        let (tx_c, mut rx_c) = mpsc::channel(32);
        let (cancel_tx, cancel_rx) = watch::channel(false);
        let host_clone = host.clone();
        let sess_clone = session.clone();
        let runner = tokio::spawn(async move {
            host_clone
                .run_acp_stdio_with_spec(&sess_clone, ok_spec, "long task", &[], false, &tx_c, cancel_rx)
                .await
        });

        // Wait until first delta arrives, then trigger cancel!
        let mut saw_delta = false;
        let mut done_frame = None;
        while let Some(f) = rx_c.recv().await {
            if f.kind == "delta" && !saw_delta {
                saw_delta = true;
                cancel_tx.send_replace(true);
            }
            if f.kind == "done" {
                done_frame = Some(f);
            }
        }
        runner.await.unwrap().unwrap();
        let done = done_frame.expect("expected done frame after cancel");
        assert_eq!(done.data["cancelled"], json!(true));
        assert!(done.data["text"].as_str().unwrap().contains("partial-before-cancel"));

        host.evict_session("acp-cancel-1").await;
        let _ = fs::remove_dir_all(&tmp);
    }

    #[test]
    fn default_acp_engine_and_preferences_target_gemini_4_neon_high() {
        assert_eq!(default_provider(), "gemini-acp");
        assert_eq!(DEFAULT_GEMINI_MODEL, "gemini-4-neon");
        assert_eq!(DEFAULT_GEMINI_THINKING, "high");

        let session_resp = json!({
            "jsonrpc": "2.0",
            "id": 2,
            "result": {
                "sessionId": "gem-1",
                "configOptions": [
                    {
                        "id": "model",
                        "category": "model",
                        "currentValue": "gemini-2.5-pro",
                        "options": [
                            { "value": "gemini-2.5-pro" },
                            { "value": "gemini-4-neon" }
                        ]
                    },
                    {
                        "id": "thought_level",
                        "category": "thought_level",
                        "currentValue": "medium",
                        "options": [
                            { "value": "low" },
                            { "value": "medium" },
                            { "value": "high" },
                            { "value": "xhigh" }
                        ]
                    }
                ]
            }
        });
        let calls = build_acp_preference_requests(
            "gem-1",
            &session_resp,
            Some("gemini-4-neon"),
            Some("high"),
        );
        assert_eq!(calls.len(), 2);
        assert_eq!(calls[0].0, "session/set_config_option");
        assert_eq!(calls[0].1["configId"], json!("model"));
        assert_eq!(calls[0].1["value"], json!("gemini-4-neon"));
        assert_eq!(calls[1].0, "session/set_config_option");
        assert_eq!(calls[1].1["configId"], json!("thought_level"));
        assert_eq!(calls[1].1["value"], json!("high"));
    }
}
