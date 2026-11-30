#!/data/data/com.termux/files/usr/bin/bash
# Termux Linux bootstrap + Termux:Boot auto-start daemon for Xiaomi 14
# Installs git, openssh, nodejs-lts, python, sqlite, ripgrep, tmux, Claude Code CLI, Gemini CLI
# and launches MyWiki Studio Phone Local Server on http://127.0.0.1:8790 permanently.
set -e

VAULT_DIR="${MYWIKI_VAULT_DIR:-/sdcard/Documents/my-wiki}"
BIN_DIR="$HOME/bin"
BOOT_DIR="$HOME/.termux/boot"
mkdir -p "$BIN_DIR" "$HOME/.termux" "$BOOT_DIR" "$HOME/.local/share/mywiki-phone"

export DEBIAN_FRONTEND=noninteractive
APT_OPTS=(-y -o Dpkg::Options::="--force-confdef" -o Dpkg::Options::="--force-confold")

echo "==> [1/7] Configuring Termux properties & shared storage..."
if ! grep -q '^allow-external-apps' "$HOME/.termux/termux.properties" 2>/dev/null; then
  echo "allow-external-apps = true" >> "$HOME/.termux/termux.properties"
fi
if [[ ! -d "$HOME/storage/shared" && ! -r "$VAULT_DIR/Home.md" ]]; then
  termux-setup-storage || true
  sleep 2
fi

echo "==> [2/7] Updating Termux packages (non-interactive)..."
apt-get update -y || pkg update -y || true
apt-get "${APT_OPTS[@]}" upgrade || true

echo "==> [3/7] Installing Linux toolchain (git, node, python, ssh, sqlite, rg, tmux, proot-distro)..."
apt-get "${APT_OPTS[@]}" install git openssh nodejs-lts python sqlite ripgrep tmux curl jq proot-distro python-yaml || \
  apt-get "${APT_OPTS[@]}" install git openssh nodejs-lts python sqlite ripgrep tmux curl jq proot-distro

echo "==> [4/7] Installing Python libs for MyWiki task/script/*.py..."
pip install --no-input --break-system-packages pyyaml requests beautifulsoup4 google-api-python-client google-auth-oauthlib google-auth-httplib2 2>/dev/null || \
  pip install --no-input pyyaml requests beautifulsoup4 google-api-python-client google-auth-oauthlib google-auth-httplib2 2>/dev/null || true

echo "==> [5/7] Installing Claude Code CLI (pure-JS Termux-compatible 2.1.90) and Gemini CLI..."
npm install -g @anthropic-ai/claude-code@2.1.90 @google/gemini-cli
for b in claude gemini; do
  p=$(command -v "$b" || true)
  [ -n "$p" ] && termux-fix-shebang "$(readlink -f "$p")" || true
done

echo "==> [6/7] Configuring Git, CLI helpers, and Termux:Boot permanent daemon..."
git config --global user.name "leochame"
git config --global user.email "leocham.cn@gmail.com"
git config --global init.defaultBranch master
git config --global pull.rebase true
git config --global --add safe.directory "$VAULT_DIR"
git config --global --add safe.directory "$HOME/my-wiki"

cat > "$BIN_DIR/mywiki-claude" <<'EOF'
#!/data/data/com.termux/files/usr/bin/bash
cd "${MYWIKI_VAULT_DIR:-/sdcard/Documents/my-wiki}" 2>/dev/null || cd "$HOME/my-wiki"
exec claude "$@"
EOF

cat > "$BIN_DIR/mywiki-gemini" <<'EOF'
#!/data/data/com.termux/files/usr/bin/bash
cd "${MYWIKI_VAULT_DIR:-/sdcard/Documents/my-wiki}" 2>/dev/null || cd "$HOME/my-wiki"
exec gemini "$@"
EOF

cat > "$BIN_DIR/mywiki-sync" <<'EOF'
#!/data/data/com.termux/files/usr/bin/bash
set -e
cd "${MYWIKI_VAULT_DIR:-/sdcard/Documents/my-wiki}" 2>/dev/null || cd "$HOME/my-wiki"
git status -sb
git pull --rebase || true
EOF

cat > "$BIN_DIR/mywiki-local" <<'EOF'
#!/data/data/com.termux/files/usr/bin/bash
VAULT="${MYWIKI_VAULT_DIR:-/sdcard/Documents/my-wiki}"
[[ -d "$VAULT" ]] || VAULT="$HOME/my-wiki"
export MYWIKI_VAULT_ROOT="$VAULT"
export MYWIKI_PORT="${MYWIKI_PORT:-8790}"
exec node "$VAULT/mobile/scripts/termux-mywiki-server.mjs"
EOF

cat > "$BIN_DIR/mywiki-daemon-start" <<'EOF'
#!/data/data/com.termux/files/usr/bin/bash
termux-wake-lock || true
sshd 2>/dev/null || true
for pid in $(ps -ef | grep -E "termux-mywiki-server\.mjs|lb_bridge_server\.py" | grep -v grep | awk '{print $2}'); do
  kill "$pid" 2>/dev/null || true
done
sleep 1
VAULT="${MYWIKI_VAULT_DIR:-/sdcard/Documents/my-wiki}"
[[ -d "$VAULT" ]] || VAULT="$HOME/my-wiki"
export MYWIKI_VAULT_ROOT="$VAULT"
export MYWIKI_PORT="${MYWIKI_PORT:-8790}"
export LONGBRIDGE_REGION="${LONGBRIDGE_REGION:-global}"
mkdir -p "$HOME/.local/share/mywiki-phone"
if [ -f "$VAULT/mobile/scripts/lb_bridge_server.py" ] && [ -f "$HOME/.config/northstar/runtime.env" ] && command -v proot-distro >/dev/null 2>&1; then
  nohup proot-distro login alpine \
    --bind "$HOME/.config/northstar:/root/.config/northstar" \
    --bind "$VAULT:/vault" \
    -- env PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin LONGBRIDGE_REGION="$LONGBRIDGE_REGION" \
    /usr/bin/python3 /vault/mobile/scripts/lb_bridge_server.py \
    > "$HOME/.local/share/mywiki-phone/lb-bridge.log" 2>&1 &
  sleep 2
fi
nohup node "$VAULT/mobile/scripts/termux-mywiki-server.mjs" > "$HOME/.local/share/mywiki-phone/server.log" 2>&1 &
sleep 1
echo "MyWiki Tablet Local Server started on http://127.0.0.1:${MYWIKI_PORT} (PID $!)"
EOF

cat > "$BIN_DIR/mywiki-ssh" <<'EOF'
#!/data/data/com.termux/files/usr/bin/bash
sshd
echo "SSH daemon started on port 8022. User: $(whoami)"
ip -4 addr show 2>/dev/null | grep -E "inet " | grep -v "127.0.0.1" || ifconfig | grep "inet " | grep -v "127.0.0.1"
EOF

# Termux:Boot permanent auto-start script (survives reboots, independent of Mac)
cat > "$BOOT_DIR/start-mywiki.sh" <<'EOF'
#!/data/data/com.termux/files/usr/bin/bash
termux-wake-lock
sleep 3
"$HOME/bin/mywiki-daemon-start"
EOF

chmod +x "$BIN_DIR"/mywiki-* "$BOOT_DIR/start-mywiki.sh"

if ! grep -q 'export PATH="$HOME/bin:$PATH"' "$HOME/.bashrc" 2>/dev/null; then
  cat >> "$HOME/.bashrc" <<'EOF'

# MyWiki Termux Linux environment
export PATH="$HOME/bin:$PATH"
export MYWIKI_VAULT_DIR="/sdcard/Documents/my-wiki"
alias mw='cd "$MYWIKI_VAULT_DIR" 2>/dev/null || cd "$HOME/my-wiki"'
EOF
fi

echo "==> [7/7] Starting permanent phone-local MyWiki server & verifying..."
"$BIN_DIR/mywiki-daemon-start"
sleep 1
{
  echo "git:    $(git --version 2>&1)"
  echo "node:   $(node --version 2>&1)"
  echo "python: $(python --version 2>&1)"
  echo "claude: $(command -v claude || echo missing)"
  echo "gemini: $(command -v gemini || echo missing)"
  echo "health: $(curl -fsS http://127.0.0.1:8790/api/health 2>&1 | head -c 260)"
  echo "status: OK $(date)"
} | tee /sdcard/Download/termux-setup-summary.txt
echo ""
echo "[OK] Termux Linux + MyWiki permanent daemon ready!"
