# 北极星 · MyWiki 投研模块

[MyWiki](../assistant-studio/README.md) 的投研入口为 `http://127.0.0.1:8790/#invest`。网站与 Android 使用同一份前端，行情、持仓和投研代码分别维护在 [MyWiki 前端](../assistant-studio/web/src/invest/) 和 [MyWiki 后端](../assistant-studio/server/src/invest/)。

本目录保留历史实现供查阅。原有 `./scripts/start.sh` 兼容命令已转至 MyWiki，`--init-env` 仍可初始化长桥配置。

## 存储与凭证边界

- SQLite 默认位于 `~/.local/share/northstar/terminal.sqlite3`（可用 `NORTHSTAR_DATABASE_PATH` 覆盖）。
- 长桥 OpenAPI 凭证读取自 `~/.config/northstar/runtime.env`（`chmod 600`），长桥 Agent OAuth 凭证由本地 `longbridge` CLI 管理。所有真实凭证均保存在本 Vault 之外，不写入仓库或 SQLite。
