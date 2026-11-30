import { useState } from "react";
import { Check, CircleAlert, Download, ExternalLink, Image as ImageIcon, RefreshCw, Sparkles } from "lucide-react";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Card, CardContent, CardHeader, CardTitle } from "@/components/ui/card";
import { Input } from "@/components/ui/input";
import type { Workspace } from "./useWorkspace";
import * as api from "./api";
import { errorMessage } from "./format";
import type { AgentStatus } from "./types";

declare global {
  interface Window {
    MyWikiBridge?: {
      setKLineWallpaper?: (mode: string, includeLockscreen: boolean) => void;
    };
  }
}

const LONGBRIDGE_KEYS = [
  "LONGBRIDGE_APP_KEY",
  "LONGBRIDGE_APP_SECRET",
  "LONGBRIDGE_ACCESS_TOKEN",
];

export function Connections({
  workspace: w,
  agentStatus,
  onRefreshAgent,
}: {
  workspace: Workspace;
  agentStatus: AgentStatus | null;
  onRefreshAgent: () => void;
}) {
  const [agentCode, setAgentCode] = useState("");
  const [agentErr, setAgentErr] = useState("");
  const [agentBusy, setAgentBusy] = useState(false);
  const [wpBusy, setWpBusy] = useState(false);
  const [wpVer, setWpVer] = useState(() => Date.now());
  const [wpMsg, setWpMsg] = useState("");

  const hasNativeWallpaper = Boolean(window.MyWikiBridge?.setKLineWallpaper);

  const refreshWallpaper = async () => {
    if (wpBusy) return;
    setWpBusy(true);
    setWpMsg("");
    try {
      const res = await fetch("/api/wallpaper/kline", { method: "POST" });
      if (!res.ok) throw new Error(`生成失败 (${res.status})`);
      setWpVer(Date.now());
      setWpMsg("已用长桥最新行情刷新纳指 / 标普 500 / 伯克希尔 K 线壁纸");
    } catch (e) {
      setWpMsg(errorMessage(e));
    } finally {
      setWpBusy(false);
    }
  };

  const missing = new Set(w.health?.longbridge_missing ?? []);

  const redeemAgentCode = async () => {
    if (!agentCode.trim() || agentBusy) return;
    setAgentBusy(true);
    setAgentErr("");
    try {
      await api.loginAgentWithCode(agentCode.trim());
      setAgentCode("");
      onRefreshAgent();
    } catch (e) {
      setAgentErr(errorMessage(e));
    } finally {
      setAgentBusy(false);
    }
  };

  return (
    <div className="grid grid-cols-1 lg:grid-cols-2 gap-px bg-border border-b border-border rb-enter">
      {/* Longbridge OpenAPI */}
      <Card>
        <CardHeader>
          <CardTitle>长桥 OpenAPI（实时行情源）</CardTitle>
          <Badge variant={w.quoteReady ? "up" : "warn"}>
            {w.quoteReady ? "已连接" : "待配置"}
          </Badge>
        </CardHeader>
        <CardContent className="divide-y divide-border/70 py-1">
          {LONGBRIDGE_KEYS.map((key) => {
            const ok = w.health ? !missing.has(key) : false;
            return (
              <div key={key} className="flex items-center justify-between gap-3 py-2.5 text-xs">
                <code className="font-mono text-[11px] text-muted-foreground">{key}</code>
                <span
                  className={
                    ok
                      ? "inline-flex items-center gap-1 text-up font-medium"
                      : "inline-flex items-center gap-1 text-muted-foreground"
                  }
                >
                  {ok ? <Check size={12} /> : <CircleAlert size={12} />}
                  {ok ? "已配置" : "缺失"}
                </span>
              </div>
            );
          })}
          <div className="flex items-center justify-between gap-3 py-2.5 text-xs">
            <span className="text-muted-foreground shrink-0">外部配置</span>
            <code className="font-mono text-[11px] text-foreground break-all text-right">
              {w.health?.env_file_path ?? "~/.config/northstar/runtime.env"}
            </code>
          </div>
        </CardContent>
      </Card>

      {/* Longbridge Agent CLI */}
      <Card>
        <CardHeader>
          <CardTitle>
            <Sparkles size={13} className="text-up" />
            长桥 Agent（AI 投研）
          </CardTitle>
          <Badge variant={agentStatus?.authenticated ? "up" : "warn"}>
            {agentStatus?.authenticated ? "已认证" : "待授权"}
          </Badge>
        </CardHeader>
        <CardContent className="divide-y divide-border/70 py-1">
          <div className="flex items-center justify-between gap-3 py-2.5 text-xs">
            <span className="text-muted-foreground">CLI 状态</span>
            <span className="font-medium">
              {agentStatus?.authenticated
                ? `有效 · ${agentStatus.dc_region ?? "AP"} (${agentStatus.packages_count} 项行情包)`
                : agentStatus?.cli_available
                  ? "未登录"
                  : "未检测到 CLI"}
            </span>
          </div>
          <div className="flex items-center justify-between gap-3 py-2.5 text-xs">
            <span className="text-muted-foreground">续期机制</span>
            <span className="text-right text-[11px]">Access 14天 / Refresh 30天（活跃自动续期）</span>
          </div>
        </CardContent>
        <div className="border-t border-border bg-muted/35 p-3 space-y-2">
          <div className="flex items-center justify-between text-[11px] text-muted-foreground">
            <span>用新 Auth Code 登录 / 续期</span>
            <a
              href="https://open.longbridge.cn/connect"
              target="_blank"
              rel="noreferrer"
              className="inline-flex items-center gap-0.5 text-primary hover:underline"
            >
              获取授权码 <ExternalLink size={10} />
            </a>
          </div>
          <form
            className="flex gap-1.5"
            onSubmit={(e) => {
              e.preventDefault();
              void redeemAgentCode();
            }}
          >
            <Input
              placeholder="粘贴长桥 Auth Code"
              value={agentCode}
              onChange={(e) => setAgentCode(e.target.value)}
              disabled={agentBusy}
              className="h-7"
            />
            <Button type="submit" variant="outline" size="sm" disabled={agentBusy || !agentCode.trim()}>
              登录
            </Button>
          </form>
          {agentErr && (
            <div className="rounded-md bg-down-soft px-2.5 py-1.5 text-[11px] text-down">
              {agentErr}
            </div>
          )}
        </div>
      </Card>

      {/* Live NASDAQ / S&P 500 / Berkshire K-Line Wallpaper Studio */}
      <Card className="lg:col-span-2">
        <CardHeader>
          <CardTitle>
            <ImageIcon size={13} className="text-primary" />
            桌面壁纸 · 纳指 (.IXIC) / 标普 500 (.SPX) / 伯克希尔 (BRK.B) 实时 K 线
          </CardTitle>
          <div className="flex items-center gap-1.5">
            <Button
              type="button"
              variant="outline"
              size="sm"
              disabled={wpBusy}
              onClick={() => void refreshWallpaper()}
            >
              <RefreshCw size={12} className={wpBusy ? "animate-spin" : ""} />
              刷新最新 K 线
            </Button>
            {hasNativeWallpaper && (
              <Button
                type="button"
                size="sm"
                onClick={() => window.MyWikiBridge?.setKLineWallpaper?.("landscape", true)}
              >
                一键设为平板桌面+锁屏
              </Button>
            )}
            <a
              href={`/api/wallpaper/kline.png?mode=landscape&v=${wpVer}`}
              download="kline-wallpaper-landscape.png"
              className="inline-flex h-7 items-center gap-1 rounded-md border border-border px-2.5 text-xs text-muted-foreground hover:text-foreground"
            >
              <Download size={12} /> 横屏 PNG
            </a>
            <a
              href={`/api/wallpaper/kline.png?mode=portrait&v=${wpVer}`}
              download="kline-wallpaper-portrait.png"
              className="inline-flex h-7 items-center gap-1 rounded-md border border-border px-2.5 text-xs text-muted-foreground hover:text-foreground"
            >
              <Download size={12} /> 竖屏 PNG
            </a>
          </div>
        </CardHeader>
        <CardContent className="space-y-2.5 py-3">
          <div className="overflow-hidden rounded-lg border border-border bg-[#05080F]">
            <img
              src={`/api/wallpaper/kline.png?mode=landscape&v=${wpVer}`}
              alt="NASDAQ / S&P 500 / Berkshire Hathaway K-Line Wallpaper"
              className="block w-full max-h-[360px] object-contain"
              loading="lazy"
            />
          </div>
          {wpMsg && <div className="text-[11px] text-muted-foreground">{wpMsg}</div>}
        </CardContent>
      </Card>
    </div>
  );
}
