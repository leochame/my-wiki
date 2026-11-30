# MyWiki Mobile（Xiaomi 14 · Linux + Obsidian + Syncthing + APK）

本目录将 Mac 上的 `MyWiki Studio`（前端 + 投研 + Claude Code / Gemini CLI）与 `my-wiki` 知识库完整延展到 Android（Xiaomi 14），支持 **USB / Wi-Fi / 蓝牙 PAN / 手机离线** 四种工作模式。

## 架构总览

| 组件 | 位置 | 作用 |
| --- | --- | --- |
| **MyWiki Android APK** (`mobile/android-app/`) | 手机桌面 App (`com.leocham.mywiki`) | 原生壳加载完整 `MyWiki Studio` 前端（今日与任务 / 文档 / 投研 / AI助理）并内置工具箱与连接切换 |
| **Termux** (`com.termux`) | 手机内置轻量 Linux | 本地 ARM64 Linux 环境，直接运行 `git`、`claude`（Claude Code CLI）、`gemini`（Gemini CLI）、`sshd` 和离线兜底服务 `mywiki-local` |
| **Obsidian Android** | 手机离线双链阅读/编辑器 | 直接打开 `/sdcard/Documents/my-wiki`（复用 `.obsidian/` 配置与 `[[wikilinks]]`） |
| **Syncthing + Git** | Mac + 手机（`Syncthing-Fork`） | 双向增量同步核心 Vault（通过 `.stignore` 自动跳过多 GB 构建产物，仅同步核心 ~250 MB，支持 Wi-Fi / USB / 蓝牙 PAN） |
| **Mac 互联桥接** (`mobile/scripts/bridge-mac.sh`) | Mac | 建立 `adb reverse`（8790/8787/22000）并启动 `0.0.0.0:8791 -> 127.0.0.1:8790` 代理，供 Wi-Fi 与蓝牙 PAN 访问 |

## 一、Mac 侧一键启动桥接

```bash
./mobile/scripts/bridge-mac.sh
```

- **USB 模式**：自动建立 `adb reverse tcp:8790 tcp:8790`（MyWiki Studio + Northstar 投研）、`8787`、`22000`（Syncthing）。
- **Wi-Fi / 蓝牙 PAN 模式**：启动 `mobile/scripts/lan-proxy.mjs` 监听 `0.0.0.0:8791`，手机端 `MyWiki` APK 点右下角 **「工具箱」→「Wi-Fi/蓝牙」** 填入打印出来的 Mac IP 即可连接。

## 二、手机端 Termux（内置小 Linux + Claude / Gemini CLI + Git）

在手机上打开 **Termux**，执行：

```bash
termux-setup-storage
bash /sdcard/Documents/my-wiki/mobile/scripts/termux-setup.sh
```

安装完成后可用快捷命令：

- `mywiki-claude`：在 `my-wiki` 仓库内启动 **Claude Code CLI**
- `mywiki-gemini`：在 `my-wiki` 仓库内启动 **Gemini CLI**
- `mywiki-local`：在手机本地启动离线 `MyWiki` 服务（`http://127.0.0.1:8790`），无 Mac 时也能用 `MyWiki` APK 读写文档并调用手机内 `claude` / `gemini` CLI
- `mywiki-sync`：查看 Git 状态并 `git pull --rebase`
- `mywiki-ssh`：启动 `sshd`（端口 `8022`），支持 Wi-Fi / USB / 蓝牙 PAN 双向 SSH

## 三、蓝牙 PAN 离线互联（无 Wi-Fi 环境）

1. Mac 与 Xiaomi 14 完成蓝牙配对；
2. 手机进入 `设置 → 便携式热点 → 蓝牙网络共享` 打开开关（或在 Mac 系统设置 → 共享 → 互联网共享 / 蓝牙 PAN）；
3. 蓝牙 PAN 建立私网 IP 后，**MyWiki APK**（连 `http://<Mac蓝牙IP>:8791`）、**Syncthing**（本地发现）与 **Termux SSH** 均可直接经蓝牙互通。

## 四、重新编译 MyWiki APK

```bash
./mobile/android-app/build.sh
# 输出签名 APK：mobile/android-app/build/mywiki-mobile.apk
```
