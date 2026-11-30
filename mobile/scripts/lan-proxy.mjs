#!/usr/bin/env node
// Zero-dependency TCP proxy exposing local MyWiki Studio (127.0.0.1:8790)
// to Wi-Fi LAN and Bluetooth PAN interfaces (0.0.0.0:8791).
// Preserves HTTP, SSE, and WebSocket (/ws/acp/*) transparently.

import net from "node:net";
import os from "node:os";

const LISTEN_HOST = process.env.MYWIKI_PROXY_HOST || "0.0.0.0";
const LISTEN_PORT = Number(process.env.MYWIKI_PROXY_PORT || 8791);
const TARGET_HOST = process.env.MYWIKI_TARGET_HOST || "127.0.0.1";
const TARGET_PORT = Number(process.env.MYWIKI_TARGET_PORT || 8790);

const server = net.createServer((client) => {
  const upstream = net.connect({ host: TARGET_HOST, port: TARGET_PORT });
  client.pipe(upstream);
  upstream.pipe(client);

  const cleanup = () => {
    client.destroy();
    upstream.destroy();
  };
  client.on("error", cleanup);
  upstream.on("error", cleanup);
});

server.on("error", (err) => {
  console.error(`[mywiki-lan-proxy] listen error: ${err.message}`);
  process.exit(1);
});

server.listen(LISTEN_PORT, LISTEN_HOST, () => {
  console.log(
    `[mywiki-lan-proxy] forwarding ${LISTEN_HOST}:${LISTEN_PORT} -> ${TARGET_HOST}:${TARGET_PORT}`
  );
  const nets = os.networkInterfaces();
  for (const [name, addrs] of Object.entries(nets)) {
    for (const addr of addrs || []) {
      if (addr.family === "IPv4" && !addr.internal) {
        console.log(`  http://${addr.address}:${LISTEN_PORT}  (${name})`);
      }
    }
  }
});
