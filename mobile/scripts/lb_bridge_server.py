#!/usr/bin/env python3
"""
Persistent Longbridge OpenAPI HTTP bridge (127.0.0.1:8791) for MatePad Alpine Linux.
Keeps a warm QuoteContext + ContentContext authenticated via ~/.config/northstar/runtime.env
so MyWiki's Node backend gets sub-50ms live US/HK/CN quotes, K-lines, valuation, capital flow,
market temperature, SEC/HKEX filings, and news without per-request cold starts.
"""

from __future__ import annotations

import datetime as dt
import json
import os
import threading
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, List, Optional
from urllib.parse import parse_qs, urlparse


def load_runtime_env() -> bool:
    candidates = [
        Path(os.environ.get("LONGBRIDGE_ENV_FILE", "")),
        Path.home() / ".config" / "northstar" / "runtime.env",
        Path("/root/.config/northstar/runtime.env"),
    ]
    loaded = False
    for p in candidates:
        if not str(p) or not p.is_file():
            continue
        for raw in p.read_text(encoding="utf-8").splitlines():
            line = raw.strip()
            if not line or line.startswith("#") or "=" not in line:
                continue
            k, v = line.split("=", 1)
            k = k.strip()
            v = v.strip().strip('"').strip("'")
            if k and v:
                os.environ[k] = v
                loaded = True
        if loaded:
            break
    # Default to global endpoints (compatible with Clash Global TUN / non-mainland routes)
    if os.environ.get("LONGBRIDGE_REGION", "global").lower() != "cn":
        os.environ.setdefault("LONGBRIDGE_HTTP_URL", "https://openapi.longbridge.com")
        os.environ.setdefault("LONGBRIDGE_QUOTE_WS_URL", "wss://openapi-quote.longbridge.com/v2")
        os.environ.setdefault("LONGBRIDGE_TRADE_WS_URL", "wss://openapi-trade.longbridge.com/v2")
    return loaded


ENV_LOADED = load_runtime_env()

from longbridge.openapi import (  # noqa: E402
    AdjustType,
    CalcIndex,
    Config,
    ContentContext,
    Market,
    Period,
    QuoteContext,
    TradeSessions,
)

PORT = int(os.environ.get("LB_BRIDGE_PORT", "8791"))
HOST = os.environ.get("LB_BRIDGE_HOST", "127.0.0.1")

_LOCK = threading.Lock()
_QUOTE_CTX: Optional[QuoteContext] = None
_CONTENT_CTX: Optional[ContentContext] = None
_STATIC_CACHE: Dict[str, Dict[str, Optional[str]]] = {}


def _iso(val: Any) -> Optional[str]:
    if val is None:
        return None
    if isinstance(val, (dt.datetime, dt.date)):
        if isinstance(val, dt.datetime) and val.tzinfo is None:
            return val.isoformat() + "Z"
        return val.isoformat()
    return str(val)


def _dec(val: Any) -> Optional[str]:
    if val is None:
        return None
    s = str(val).strip()
    return s if s else None


def get_contexts():
    global _QUOTE_CTX, _CONTENT_CTX
    with _LOCK:
        if _QUOTE_CTX is None or _CONTENT_CTX is None:
            cfg = Config.from_apikey_env()
            if _QUOTE_CTX is None:
                _QUOTE_CTX = QuoteContext(cfg)
            if _CONTENT_CTX is None:
                _CONTENT_CTX = ContentContext(cfg)
        return _QUOTE_CTX, _CONTENT_CTX


def reset_contexts():
    global _QUOTE_CTX, _CONTENT_CTX
    with _LOCK:
        _QUOTE_CTX = None
        _CONTENT_CTX = None


def ensure_static_meta(qctx: QuoteContext, symbols: List[str]) -> Dict[str, Dict[str, Optional[str]]]:
    missing = [s for s in symbols if s not in _STATIC_CACHE]
    if missing:
        try:
            infos = qctx.static_info(missing)
            for info in infos:
                sym = str(getattr(info, "symbol", "")).upper()
                if not sym:
                    continue
                _STATIC_CACHE[sym] = {
                    "name_en": getattr(info, "name_en", None) or None,
                    "name_cn": getattr(info, "name_cn", None) or getattr(info, "name_hk", None) or None,
                    "exchange": getattr(info, "exchange", None) or None,
                }
        except Exception:
            pass
    return {s: _STATIC_CACHE.get(s, {}) for s in symbols}


def _ext_session(obj: Any) -> Optional[Dict[str, Any]]:
    if obj is None:
        return None
    last = _dec(getattr(obj, "last_done", None))
    if not last:
        return None
    return {
        "last": last,
        "prev_close": _dec(getattr(obj, "prev_close", None)),
        "high": _dec(getattr(obj, "high", None)),
        "low": _dec(getattr(obj, "low", None)),
        "volume": int(getattr(obj, "volume", 0) or 0),
        "timestamp": _iso(getattr(obj, "timestamp", None)),
    }


def handle_quotes(symbols: List[str]) -> List[Dict[str, Any]]:
    clean = [s.strip().upper() for s in symbols if s.strip()]
    if not clean:
        return []
    qctx, _ = get_contexts()
    meta_map = ensure_static_meta(qctx, clean)
    quotes = qctx.quote(clean)
    out = []
    for q in quotes:
        sym = str(q.symbol).upper()
        last = _dec(q.last_done) or "0"
        prev = _dec(q.prev_close)
        pct = None
        try:
            if prev and float(prev) > 0:
                pct = f"{((float(last) - float(prev)) / float(prev)) * 100:.2f}"
        except Exception:
            pass
        meta = meta_map.get(sym, {})
        out.append(
            {
                "symbol": sym,
                "name_en": meta.get("name_en") or sym,
                "name_cn": meta.get("name_cn"),
                "exchange": meta.get("exchange") or ("HK" if sym.endswith(".HK") else "US"),
                "last": last,
                "prev_close": prev,
                "open": _dec(getattr(q, "open", None)),
                "high": _dec(getattr(q, "high", None)),
                "low": _dec(getattr(q, "low", None)),
                "volume": int(getattr(q, "volume", 0) or 0),
                "turnover": _dec(getattr(q, "turnover", None)),
                "change_percentage": pct,
                "post_market": _ext_session(getattr(q, "post_market_quote", None)),
                "pre_market": _ext_session(getattr(q, "pre_market_quote", None)),
                "overnight": _ext_session(getattr(q, "overnight_quote", None)),
                "timestamp": _iso(getattr(q, "timestamp", None)) or dt.datetime.now(dt.timezone.utc).isoformat(),
            }
        )
    return out


PERIOD_MAP = {
    "1m": (Period.Min_1, TradeSessions.All),
    "5m": (Period.Min_5, TradeSessions.All),
    "15m": (Period.Min_15, TradeSessions.All),
    "30m": (Period.Min_30, TradeSessions.All),
    "60m": (Period.Min_60, TradeSessions.All),
    "1h": (Period.Min_60, TradeSessions.All),
    "day": (Period.Day, TradeSessions.Intraday),
    "1d": (Period.Day, TradeSessions.Intraday),
    "week": (Period.Week, TradeSessions.Intraday),
    "1w": (Period.Week, TradeSessions.Intraday),
    "month": (Period.Month, TradeSessions.Intraday),
    "1mo": (Period.Month, TradeSessions.Intraday),
}


def handle_kline(symbol: str, period: str, count: int) -> List[Dict[str, Any]]:
    sym = symbol.strip().upper()
    lb_period, sessions = PERIOD_MAP.get(period.lower(), (Period.Day, TradeSessions.Intraday))
    safe_count = max(1, min(count, 500))
    qctx, _ = get_contexts()
    candles = qctx.candlesticks(sym, lb_period, safe_count, AdjustType.NoAdjust, sessions)
    return [
        {
            "timestamp": _iso(c.timestamp),
            "open": _dec(c.open) or "0",
            "high": _dec(c.high) or "0",
            "low": _dec(c.low) or "0",
            "close": _dec(c.close) or "0",
            "volume": int(getattr(c, "volume", 0) or 0),
        }
        for c in candles
    ]


def handle_intel(symbol: str) -> Dict[str, Any]:
    sym = symbol.strip().upper()
    is_index = sym.startswith(".")
    market_code = "HK" if sym.endswith(".HK") else ("CN" if sym.endswith((".SH", ".SZ")) else "US")
    market_enum = Market.HK if market_code == "HK" else (Market.CN if market_code == "CN" else Market.US)
    qctx, cctx = get_contexts()

    market_temp = None
    try:
        mt = qctx.market_temperature(market_enum)
        market_temp = {
            "market": market_code,
            "temperature": int(mt.temperature),
            "valuation": int(mt.valuation),
            "sentiment": int(mt.sentiment),
            "description": str(mt.description),
        }
    except Exception:
        pass

    calc = None
    if not is_index:
        try:
            ci_list = qctx.calc_indexes(
                [sym],
                [
                    CalcIndex.PeTtmRatio,
                    CalcIndex.PbRatio,
                    CalcIndex.DividendRatioTtm,
                    CalcIndex.TurnoverRate,
                    CalcIndex.TotalMarketValue,
                ],
            )
            if ci_list:
                c = ci_list[0]
                calc = {
                    "symbol": sym,
                    "pe": _dec(getattr(c, "pe_ttm_ratio", None)),
                    "pb": _dec(getattr(c, "pb_ratio", None)),
                    "dps_rate": _dec(getattr(c, "dividend_ratio_ttm", None)),
                    "turnover_rate": _dec(getattr(c, "turnover_rate", None)),
                    "mktcap": _dec(getattr(c, "total_market_value", None)),
                }
        except Exception:
            pass

    capital = None
    if not is_index:
        try:
            cap = qctx.capital_distribution(sym)
            cin = getattr(cap, "capital_in", None)
            cout = getattr(cap, "capital_out", None)
            capital = {
                "symbol": sym,
                "timestamp": _iso(getattr(cap, "timestamp", None)),
                "capital_in": {
                    "large": _dec(getattr(cin, "large", None)),
                    "medium": _dec(getattr(cin, "medium", None)),
                    "small": _dec(getattr(cin, "small", None)),
                } if cin else None,
                "capital_out": {
                    "large": _dec(getattr(cout, "large", None)),
                    "medium": _dec(getattr(cout, "medium", None)),
                    "small": _dec(getattr(cout, "small", None)),
                } if cout else None,
            }
        except Exception:
            pass

    news: List[Dict[str, Any]] = []
    try:
        items = cctx.news(sym) or []
        for it in items[:10]:
            news.append(
                {
                    "id": str(getattr(it, "id", "")),
                    "title": str(getattr(it, "title", "")),
                    "url": str(getattr(it, "url", "")),
                    "published_at": _iso(getattr(it, "published_at", None)),
                    "likes_count": int(getattr(it, "likes_count", 0) or 0),
                    "comments_count": int(getattr(it, "comments_count", 0) or 0),
                }
            )
    except Exception:
        pass

    filings: List[Dict[str, Any]] = []
    if not is_index:
        try:
            f_items = qctx.filings(sym) or []
            for f in f_items[:8]:
                filings.append(
                    {
                        "id": str(getattr(f, "id", "")),
                        "title": str(getattr(f, "title", "")),
                        "description": str(getattr(f, "description", "") or ""),
                        "file_name": str(getattr(f, "file_name", "") or ""),
                        "publish_at": _iso(getattr(f, "publish_at", None)),
                        "file_urls": list(getattr(f, "file_urls", []) or []),
                    }
                )
        except Exception:
            pass

    return {
        "symbol": sym,
        "market_temp": market_temp,
        "calc": calc,
        "capital": capital,
        "report": None,
        "news": news,
        "filings": filings,
    }


class BridgeHandler(BaseHTTPRequestHandler):
    def log_message(self, format: str, *args: Any) -> None:
        return

    def _send(self, code: int, payload: Any) -> None:
        raw = json.dumps(payload, ensure_ascii=False).encode("utf-8")
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self) -> None:
        parsed = urlparse(self.path)
        qs = parse_qs(parsed.query)
        try:
            if parsed.path == "/health":
                qctx, _ = get_contexts()
                self._send(
                    200,
                    {
                        "ok": True,
                        "sdk": "longbridge-5.5.0",
                        "region": os.environ.get("LONGBRIDGE_REGION", "global"),
                        "auth": "apikey-env",
                        "env_loaded": ENV_LOADED,
                        "ready": qctx is not None,
                    },
                )
                return
            if parsed.path == "/quotes":
                raw_syms = qs.get("symbols", [""])[0]
                syms = [s for s in raw_syms.split(",") if s.strip()]
                self._send(200, handle_quotes(syms))
                return
            if parsed.path == "/kline":
                sym = qs.get("symbol", ["AAPL.US"])[0]
                period = qs.get("period", ["day"])[0]
                count = int(qs.get("count", ["96"])[0])
                self._send(200, handle_kline(sym, period, count))
                return
            if parsed.path == "/intel":
                sym = qs.get("symbol", ["AAPL.US"])[0]
                self._send(200, handle_intel(sym))
                return
            self._send(404, {"error": "not_found"})
        except Exception as exc:
            reset_contexts()
            self._send(502, {"error": str(exc), "trace": traceback.format_exc()[-400:]})


if __name__ == "__main__":
    # Warm up QuoteContext at startup so the first UI request is instant
    try:
        get_contexts()
        print(f"[LB Bridge] Warm QuoteContext ready on http://{HOST}:{PORT}", flush=True)
    except Exception as e:
        print(f"[LB Bridge] Deferred init ({e}), listening on http://{HOST}:{PORT}", flush=True)
    ThreadingHTTPServer((HOST, PORT), BridgeHandler).serve_forever()
