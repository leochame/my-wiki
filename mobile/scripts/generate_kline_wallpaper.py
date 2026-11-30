#!/usr/bin/env python3
"""
generate_kline_wallpaper.py

Generates an ultra-crisp, dark-mode institutional candlestick K-line wallpaper featuring:
  - NASDAQ Composite (.IXIC.US / 纳斯达克)
  - S&P 500 (.SPX.US / 标普 500)
  - Berkshire Hathaway B (BRK.B.US / 伯克希尔哈撒韦)

Data priority (100% live real market data, zero fabrication):
  1. Tablet persistent Longbridge OpenAPI bridge (http://127.0.0.1:8791)
  2. Local Longbridge CLI (LONGBRIDGE_REGION=global longbridge ...)
  3. Yahoo Finance chart API fallback (^IXIC, ^GSPC, BRK-B)

Renders pure vector SVG with zero Python third-party dependencies, and rasterizes
to native MatePad 11.5"S PNG (2800x1840 landscape & 1840x2800 portrait) via rsvg-convert.
"""

from __future__ import annotations

import argparse
import datetime as dt
import html
import json
import math
import os
import shutil
import subprocess
import sys
import urllib.parse
import urllib.request
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

VAULT_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_OUT_DIR = VAULT_ROOT / "mobile" / "cache" / "wallpapers"
LB_BRIDGE_URL = os.environ.get("LB_BRIDGE_URL", "http://127.0.0.1:8791")

SERIES_SPECS = [
    {
        "symbol": ".IXIC.US",
        "yahoo": "^IXIC",
        "code": "IXIC",
        "name_en": "NASDAQ COMPOSITE",
        "name_cn": "纳斯达克综合指数",
        "accent": "#38BDF8",
        "count_land": 120,
        "count_port": 100,
    },
    {
        "symbol": ".SPX.US",
        "yahoo": "^GSPC",
        "code": "SPX",
        "name_en": "S&P 500 INDEX",
        "name_cn": "标普 500 指数",
        "accent": "#818CF8",
        "count_land": 120,
        "count_port": 100,
    },
    {
        "symbol": "BRK.B.US",
        "yahoo": "BRK-B",
        "code": "BRK.B",
        "name_en": "BERKSHIRE HATHAWAY",
        "name_cn": "伯克希尔 · 哈撒韦 B",
        "accent": "#F59E0B",
        "count_land": 180,
        "count_port": 110,
    },
]


def _http_json(url: str, timeout: int = 12) -> Any:
    req = urllib.request.Request(url, headers={"User-Agent": "MyWikiWallpaper/2.0"})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8"))


def _find_lb_bin() -> Optional[str]:
    for cand in [
        shutil.which("longbridge"),
        str(Path.home() / ".local" / "bin" / "longbridge"),
        "/data/data/com.termux/files/usr/bin/longbridge",
    ]:
        if cand and os.path.isfile(cand) and os.access(cand, os.X_OK):
            return cand
    return None


def _run_lb_cli(args: List[str]) -> Any:
    lb = _find_lb_bin()
    if not lb:
        raise RuntimeError("longbridge CLI not found")
    env = dict(os.environ)
    env.setdefault("LONGBRIDGE_REGION", "global")
    env["NO_COLOR"] = "1"
    res = subprocess.run([lb, *args], capture_output=True, text=True, timeout=18, env=env)
    if res.returncode != 0:
        raise RuntimeError(res.stderr.strip() or f"longbridge exit {res.returncode}")
    return json.loads(res.stdout.strip())


def fetch_series(spec: Dict[str, Any], count: int) -> Tuple[List[Dict[str, Any]], Dict[str, Any], str]:
    sym = spec["symbol"]

    # 1. Try local persistent Longbridge OpenAPI bridge (:8791)
    try:
        candles = _http_json(
            f"{LB_BRIDGE_URL}/kline?symbol={urllib.parse.quote(sym)}&period=day&count={count}",
            timeout=10,
        )
        quotes = _http_json(
            f"{LB_BRIDGE_URL}/quotes?symbols={urllib.parse.quote(sym)}",
            timeout=10,
        )
        if isinstance(candles, list) and len(candles) >= 20:
            q = quotes[0] if isinstance(quotes, list) and quotes else {}
            return _normalize_candles(candles), q, "LONGBRIDGE OPENAPI"
    except Exception:
        pass

    # 2. Try local Longbridge CLI
    try:
        candles = _run_lb_cli(["kline", sym, "--period", "day", "--count", str(count), "--format", "json"])
        quotes = _run_lb_cli(["quote", sym, "--format", "json"])
        if isinstance(candles, list) and len(candles) >= 20:
            q = quotes[0] if isinstance(quotes, list) and quotes else {}
            return _normalize_candles(candles), q, "LONGBRIDGE CLI"
    except Exception:
        pass

    # 3. Yahoo Finance fallback
    ysym = spec["yahoo"]
    rng = "1y" if count >= 140 else "6mo"
    data = _http_json(
        f"https://query1.finance.yahoo.com/v8/finance/chart/{urllib.parse.quote(ysym)}?interval=1d&range={rng}",
        timeout=12,
    )
    r = (data.get("chart") or {}).get("result", [{}])[0]
    meta = r.get("meta") or {}
    ts = r.get("timestamp") or []
    q0 = ((r.get("indicators") or {}).get("quote") or [{}])[0]
    candles = []
    for i, t in enumerate(ts):
        cl = (q0.get("close") or [None])[i]
        if cl is None:
            continue
        candles.append(
            {
                "timestamp": dt.datetime.fromtimestamp(t, dt.timezone.utc).strftime("%Y-%m-%d"),
                "open": float((q0.get("open") or [cl])[i] or cl),
                "high": float((q0.get("high") or [cl])[i] or cl),
                "low": float((q0.get("low") or [cl])[i] or cl),
                "close": float(cl),
                "volume": float((q0.get("volume") or [0])[i] or 0),
            }
        )
    candles = candles[-count:]
    last = float(meta.get("regularMarketPrice") or (candles[-1]["close"] if candles else 0))
    prev = float(meta.get("chartPreviousClose") or (candles[-2]["close"] if len(candles) >= 2 else last))
    pct = ((last - prev) / prev * 100.0) if prev else 0.0
    q_obj = {"last": f"{last:.2f}", "prev_close": f"{prev:.2f}", "change_percentage": f"{pct:.2f}"}
    return candles, q_obj, "YAHOO FINANCE"


def _normalize_candles(raw: List[Dict[str, Any]]) -> List[Dict[str, Any]]:
    out = []
    for c in raw:
        try:
            o = float(c["open"])
            h = float(c["high"])
            l = float(c["low"])
            cl = float(c["close"])
            if cl <= 0:
                continue
            out.append(
                {
                    "timestamp": str(c.get("timestamp") or c.get("time") or "")[:10],
                    "open": o,
                    "high": h,
                    "low": l,
                    "close": cl,
                    "volume": float(c.get("volume") or 0),
                }
            )
        except Exception:
            continue
    return out


def sma(values: List[float], period: int) -> List[Optional[float]]:
    res: List[Optional[float]] = []
    acc = 0.0
    for i, v in enumerate(values):
        acc += v
        if i >= period:
            acc -= values[i - period]
        if i + 1 >= period:
            res.append(acc / period)
        else:
            res.append(None)
    return res


def fmt_price(v: float) -> str:
    if v >= 1000:
        return f"{v:,.2f}"
    return f"{v:.2f}"


def fmt_vol(v: float) -> str:
    if v >= 1e9:
        return f"{v/1e9:.2f}B"
    if v >= 1e6:
        return f"{v/1e6:.1f}M"
    if v >= 1e3:
        return f"{v/1e3:.0f}K"
    return str(int(v))


def build_smooth_path(pts: List[Tuple[float, float]]) -> str:
    if len(pts) < 2:
        return ""
    d = [f"M {pts[0][0]:.1f} {pts[0][1]:.1f}"]
    for i in range(1, len(pts)):
        x0, y0 = pts[i - 1]
        x1, y1 = pts[i]
        cx = (x0 + x1) * 0.5
        d.append(f"C {cx:.1f} {y0:.1f}, {cx:.1f} {y1:.1f}, {x1:.1f} {y1:.1f}")
    return " ".join(d)


def render_panel(
    spec: Dict[str, Any],
    candles: List[Dict[str, Any]],
    quote: Dict[str, Any],
    x: float,
    y: float,
    w: float,
    h: float,
    hero: bool = False,
    subtitle_note: str = "",
) -> str:
    if not candles:
        return ""
    closes = [c["close"] for c in candles]
    highs = [c["high"] for c in candles]
    lows = [c["low"] for c in candles]
    vols = [c["volume"] for c in candles]

    last_price = float(quote.get("last") or closes[-1])
    prev_close = float(quote.get("prev_close") or (closes[-2] if len(closes) >= 2 else last_price))
    day_chg = last_price - prev_close
    day_pct = float(quote["change_percentage"]) if quote.get("change_percentage") not in (None, "") else (
        (day_chg / prev_close * 100.0) if prev_close else 0.0
    )
    first_close = closes[0]
    period_pct = ((last_price - first_close) / first_close * 100.0) if first_close else 0.0
    p_hi = max(highs)
    p_lo = min(lows)
    last_vol = vols[-1]

    up_color = "#22C55E"
    dn_color = "#F43F5E"
    accent = spec["accent"]
    day_color = up_color if day_pct >= 0 else dn_color
    day_sign = "+" if day_pct >= 0 else ""
    per_color = up_color if period_pct >= 0 else dn_color
    per_sign = "+" if period_pct >= 0 else ""

    cid = spec["code"].replace(".", "_")
    pad_x = 40.0
    header_h = 112.0 if hero else 104.0
    footer_h = 40.0
    chart_x = x + pad_x
    chart_y = y + header_h
    chart_w = w - pad_x * 2 - 110.0  # generous right room for Y-axis price pill
    chart_h = h - header_h - footer_h
    vol_h = chart_h * 0.16
    price_h = chart_h * 0.80

    # Price bounds with breathing room
    span = max(p_hi - p_lo, last_price * 0.01)
    y_max = p_hi + span * 0.08
    y_min = p_lo - span * 0.08
    y_span = max(y_max - y_min, 1e-6)

    def px_y(val: float) -> float:
        return chart_y + (y_max - val) / y_span * price_h

    n = len(candles)
    step = chart_w / max(n, 1)
    body_w = max(2.2, min(step * 0.62, 11.0))

    elems: List[str] = []
    # Card shell with subtle top accent highlight
    elems.append(
        f'<rect x="{x:.1f}" y="{y:.1f}" width="{w:.1f}" height="{h:.1f}" rx="26" '
        f'fill="url(#cardBg)" stroke="#1E293B" stroke-width="1.5" filter="url(#cardShadow)"/>'
    )
    elems.append(
        f'<rect x="{x+28:.1f}" y="{y:.1f}" width="110" height="3.2" rx="1.6" fill="{accent}" opacity="0.95"/>'
    )

    # Header left: Symbol Pill + Title
    elems.append(
        f'<rect x="{x+pad_x:.1f}" y="{y+26:.1f}" width="{84 if len(spec["code"])<=4 else 98}" height="30" rx="8" '
        f'fill="{accent}" fill-opacity="0.14" stroke="{accent}" stroke-opacity="0.45" stroke-width="1"/>'
    )
    elems.append(
        f'<text x="{x+pad_x+(42 if len(spec["code"])<=4 else 49):.1f}" y="{y+46:.1f}" text-anchor="middle" '
        f'font-family="SF Mono, Menlo, monospace" font-size="16" font-weight="700" fill="{accent}">{html.escape(spec["code"])}</text>'
    )
    title_x = x + pad_x + (100 if len(spec["code"]) <= 4 else 114)
    elems.append(
        f'<text x="{title_x:.1f}" y="{y+48:.1f}" font-family="-apple-system, PingFang SC, Helvetica Neue, sans-serif" '
        f'font-size="{26 if hero else 24}" font-weight="700" fill="#F8FAFC" letter-spacing="0.4">{html.escape(spec["name_cn"])}</text>'
    )
    sub_text = f'{spec["name_en"]}  ·  {n}D DAILY K-LINE' + (f'  ·  {subtitle_note}' if subtitle_note else '')
    elems.append(
        f'<text x="{x+pad_x:.1f}" y="{y+80:.1f}" font-family="SF Mono, Menlo, monospace" '
        f'font-size="14" fill="#64748B" letter-spacing="1.0">{html.escape(sub_text)}</text>'
    )

    # Header right: Live Price + 1D % + Period %
    right_x = x + w - pad_x
    elems.append(
        f'<text x="{right_x:.1f}" y="{y+52:.1f}" text-anchor="end" '
        f'font-family="SF Mono, Menlo, monospace" font-size="{40 if hero else 36}" font-weight="700" fill="#F8FAFC">{fmt_price(last_price)}</text>'
    )
    pill_txt = f"{day_sign}{day_pct:.2f}% 1D"
    per_txt = f"{per_sign}{period_pct:.1f}% {n}D"
    elems.append(
        f'<text x="{right_x:.1f}" y="{y+82:.1f}" text-anchor="end" font-family="SF Mono, Menlo, monospace" font-size="16" font-weight="600">'
        f'<tspan fill="{day_color}">{pill_txt}</tspan>'
        f'<tspan dx="10" fill="#334155">|</tspan>'
        f'<tspan dx="10" fill="{per_color}">{per_txt}</tspan>'
        f'<tspan dx="12" fill="#475569">H {fmt_price(p_hi)}  L {fmt_price(p_lo)}</tspan>'
        f'</text>'
    )

    # Horizontal price gridlines & right Y-axis ticks
    grid_levels = 4
    for i in range(grid_levels + 1):
        frac = i / grid_levels
        gy = chart_y + frac * price_h
        gval = y_max - frac * y_span
        elems.append(
            f'<line x1="{chart_x:.1f}" y1="{gy:.1f}" x2="{chart_x+chart_w:.1f}" y2="{gy:.1f}" '
            f'stroke="#1E293B" stroke-width="1" stroke-dasharray="3,6" opacity="0.85"/>'
        )
        elems.append(
            f'<text x="{chart_x+chart_w+14:.1f}" y="{gy+4.5:.1f}" font-family="SF Mono, Menlo, monospace" '
            f'font-size="13" fill="#64748B">{fmt_price(gval)}</text>'
        )

    # Subtle area gradient under close curve
    close_pts = [(chart_x + (i + 0.5) * step, px_y(c["close"])) for i, c in enumerate(candles)]
    if len(close_pts) >= 2:
        area_d = build_smooth_path(close_pts) + (
            f" L {close_pts[-1][0]:.1f} {chart_y+price_h:.1f}"
            f" L {close_pts[0][0]:.1f} {chart_y+price_h:.1f} Z"
        )
        elems.append(f'<path d="{area_d}" fill="url(#area_{cid})" opacity="0.22"/>')

    # Volume histogram at bottom of chart
    max_vol = max(vols) if vols else 1.0
    if max_vol > 0:
        vol_base = chart_y + chart_h
        for i, c in enumerate(candles):
            cx = chart_x + (i + 0.5) * step
            vh = max(1.5, (c["volume"] / max_vol) * vol_h)
            vc = up_color if c["close"] >= c["open"] else dn_color
            elems.append(
                f'<rect x="{cx - body_w*0.42:.1f}" y="{vol_base - vh:.1f}" '
                f'width="{body_w*0.84:.1f}" height="{vh:.1f}" rx="1.2" fill="{vc}" opacity="0.22"/>'
            )

    # Candlesticks (wicks + bodies)
    for i, c in enumerate(candles):
        cx = chart_x + (i + 0.5) * step
        is_up = c["close"] >= c["open"]
        col = up_color if is_up else dn_color
        yh = px_y(c["high"])
        yl = px_y(c["low"])
        yo = px_y(c["open"])
        yc = px_y(c["close"])
        top = min(yo, yc)
        bh = max(abs(yc - yo), 1.8)
        elems.append(
            f'<line x1="{cx:.1f}" y1="{yh:.1f}" x2="{cx:.1f}" y2="{yl:.1f}" '
            f'stroke="{col}" stroke-width="1.45" opacity="0.92"/>'
        )
        elems.append(
            f'<rect x="{cx - body_w*0.5:.1f}" y="{top:.1f}" width="{body_w:.1f}" height="{bh:.1f}" '
            f'rx="1.2" fill="{col}" fill-opacity="{0.92 if is_up else 0.88}"/>'
        )

    # Smooth MA20 (amber) & MA60 (cyan) overlays
    ma20 = sma(closes, 20)
    ma60 = sma(closes, 60)
    ma20_pts = [(chart_x + (i + 0.5) * step, px_y(v)) for i, v in enumerate(ma20) if v is not None]
    ma60_pts = [(chart_x + (i + 0.5) * step, px_y(v)) for i, v in enumerate(ma60) if v is not None]
    if len(ma60_pts) >= 2:
        elems.append(
            f'<path d="{build_smooth_path(ma60_pts)}" fill="none" stroke="#38BDF8" '
            f'stroke-width="2.0" stroke-linecap="round" opacity="0.82"/>'
        )
    if len(ma20_pts) >= 2:
        elems.append(
            f'<path d="{build_smooth_path(ma20_pts)}" fill="none" stroke="#F59E0B" '
            f'stroke-width="2.2" stroke-linecap="round" opacity="0.92"/>'
        )

    # Current price dashed hairline + highlighted pill on Y-axis
    last_y = px_y(last_price)
    elems.append(
        f'<line x1="{chart_x:.1f}" y1="{last_y:.1f}" x2="{chart_x+chart_w:.1f}" y2="{last_y:.1f}" '
        f'stroke="{day_color}" stroke-width="1.2" stroke-dasharray="5,5" opacity="0.75"/>'
    )
    elems.append(
        f'<rect x="{chart_x+chart_w+8:.1f}" y="{last_y-13:.1f}" width="96" height="26" rx="7" fill="{day_color}"/>'
    )
    elems.append(
        f'<text x="{chart_x+chart_w+56:.1f}" y="{last_y+4.5:.1f}" text-anchor="middle" '
        f'font-family="SF Mono, Menlo, monospace" font-size="13" font-weight="700" fill="#04100A">{fmt_price(last_price)}</text>'
    )

    # Footer: X-axis date ticks + MA legend
    tick_idxs = [0, n // 4, n // 2, (3 * n) // 4, n - 1]
    seen_x = set()
    for idx in tick_idxs:
        if 0 <= idx < n and idx not in seen_x:
            seen_x.add(idx)
            tx = chart_x + (idx + 0.5) * step
            lbl = candles[idx]["timestamp"][5:]  # MM-DD
            elems.append(
                f'<text x="{tx:.1f}" y="{y+h-14:.1f}" text-anchor="middle" '
                f'font-family="SF Mono, Menlo, monospace" font-size="12.5" fill="#475569">{lbl}</text>'
            )

    # Subtle MA legend inside chart top-left
    leg_y = chart_y + 16
    ma20_last = ma20[-1]
    ma60_last = ma60[-1]
    ma20_s = f"MA20 {fmt_price(ma20_last)}" if ma20_last else "MA20 --"
    ma60_s = f"MA60 {fmt_price(ma60_last)}" if ma60_last else "MA60 --"
    elems.append(
        f'<text x="{chart_x+4:.1f}" y="{leg_y:.1f}" font-family="SF Mono, Menlo, monospace" font-size="12.5">'
        f'<tspan fill="#F59E0B">● {ma20_s}</tspan>'
        f'<tspan dx="16" fill="#38BDF8">● {ma60_s}</tspan>'
        f'<tspan dx="16" fill="#64748B">VOL {fmt_vol(last_vol)}</tspan>'
        f'</text>'
    )

    return "\n".join(elems)


def build_svg(
    data_map: Dict[str, Tuple[List[Dict[str, Any]], Dict[str, Any], str]],
    width: int,
    height: int,
    portrait: bool = False,
) -> str:
    now_str = dt.datetime.now().strftime("%Y-%m-%d %H:%M")
    sources = sorted({v[2] for v in data_map.values()})
    src_badge = " · ".join(sources)

    defs = []
    for spec in SERIES_SPECS:
        cid = spec["code"].replace(".", "_")
        ac = spec["accent"]
        defs.append(
            f'<linearGradient id="area_{cid}" x1="0" y1="0" x2="0" y2="1">'
            f'<stop offset="0%" stop-color="{ac}" stop-opacity="0.55"/>'
            f'<stop offset="100%" stop-color="{ac}" stop-opacity="0.0"/>'
            f'</linearGradient>'
        )

    panels: List[str] = []
    if not portrait:
        # MatePad 11.5"S Landscape (2800x1840): Top safe 130px, Bottom dock safe 175px
        margin_x = 96.0
        gap = 36.0
        top_y = 148.0
        usable_w = width - margin_x * 2
        usable_h = height - top_y - 172.0
        top_h = usable_h * 0.48
        bot_h = usable_h - top_h - gap
        half_w = (usable_w - gap) / 2.0

        ixic_c, ixic_q, _ = data_map[".IXIC.US"]
        spx_c, spx_q, _ = data_map[".SPX.US"]
        brk_c, brk_q, _ = data_map["BRK.B.US"]

        panels.append(render_panel(SERIES_SPECS[0], ixic_c, ixic_q, margin_x, top_y, half_w, top_h, hero=False))
        panels.append(render_panel(SERIES_SPECS[1], spx_c, spx_q, margin_x + half_w + gap, top_y, half_w, top_h, hero=False))
        panels.append(
            render_panel(
                SERIES_SPECS[2],
                brk_c,
                brk_q,
                margin_x,
                top_y + top_h + gap,
                usable_w,
                bot_h,
                hero=True,
                subtitle_note="COMPOUNDING BENCHMARK · TIME IS THE FRIEND OF THE WONDERFUL BUSINESS",
            )
        )
        hdr_y = 92.0
    else:
        # MatePad Portrait (1840x2800): Top clock safe 280px, Bottom dock safe 220px
        margin_x = 84.0
        gap = 38.0
        top_y = 300.0
        usable_w = width - margin_x * 2
        usable_h = height - top_y - 220.0
        card_h = (usable_h - gap * 2) / 3.0
        for idx, spec in enumerate(SERIES_SPECS):
            c_list, q_obj, _ = data_map[spec["symbol"]]
            cy = top_y + idx * (card_h + gap)
            panels.append(render_panel(spec, c_list, q_obj, margin_x, cy, usable_w, card_h, hero=(idx == 2)))
        hdr_y = 232.0

    # Background architectural grid lines
    grid_lines = []
    for gx in range(0, width, 80):
        grid_lines.append(f'<line x1="{gx}" y1="0" x2="{gx}" y2="{height}" stroke="#94A3B8" stroke-opacity="0.032" stroke-width="1"/>')
    for gy in range(0, height, 80):
        grid_lines.append(f'<line x1="0" y1="{gy}" x2="{width}" y2="{gy}" stroke="#94A3B8" stroke-opacity="0.032" stroke-width="1"/>')

    svg = f'''<?xml version="1.0" encoding="UTF-8"?>
<svg xmlns="http://www.w3.org/2000/svg" width="{width}" height="{height}" viewBox="0 0 {width} {height}">
  <defs>
    <linearGradient id="bgGrad" x1="0" y1="0" x2="1" y2="1">
      <stop offset="0%" stop-color="#05080F"/>
      <stop offset="50%" stop-color="#090F1A"/>
      <stop offset="100%" stop-color="#060B13"/>
    </linearGradient>
    <radialGradient id="glowLeft" cx="18%" cy="15%" r="48%">
      <stop offset="0%" stop-color="#0EA5E9" stop-opacity="0.11"/>
      <stop offset="100%" stop-color="#0EA5E9" stop-opacity="0"/>
    </radialGradient>
    <radialGradient id="glowRight" cx="82%" cy="82%" r="50%">
      <stop offset="0%" stop-color="#F59E0B" stop-opacity="0.09"/>
      <stop offset="100%" stop-color="#F59E0B" stop-opacity="0"/>
    </radialGradient>
    <linearGradient id="cardBg" x1="0" y1="0" x2="0" y2="1">
      <stop offset="0%" stop-color="#101827" stop-opacity="0.92"/>
      <stop offset="100%" stop-color="#0B111D" stop-opacity="0.96"/>
    </linearGradient>
    <filter id="cardShadow" x="-4%" y="-4%" width="108%" height="112%">
      <feDropShadow dx="0" dy="14" stdDeviation="18" flood-color="#000000" flood-opacity="0.48"/>
    </filter>
    {"".join(defs)}
  </defs>

  <rect width="{width}" height="{height}" fill="url(#bgGrad)"/>
  <rect width="{width}" height="{height}" fill="url(#glowLeft)"/>
  <rect width="{width}" height="{height}" fill="url(#glowRight)"/>
  {"".join(grid_lines)}

  <!-- Minimalist Editorial Header -->
  <text x="{96 if not portrait else 84}" y="{hdr_y:.1f}" font-family="SF Mono, Menlo, monospace" font-size="18" font-weight="700" fill="#94A3B8" letter-spacing="3.5">MYWIKI MARKET PULSE  ·  IXIC · SPX · BRK.B</text>
  <text x="{width - (96 if not portrait else 84)}" y="{hdr_y:.1f}" text-anchor="end" font-family="SF Mono, Menlo, monospace" font-size="16" fill="#475569" letter-spacing="1.2">{html.escape(src_badge)}  ·  UPDATED {now_str}</text>

  {"".join(panels)}
</svg>
'''
    return svg


def rasterize_svg(svg_path: Path, png_path: Path, width: int, height: int) -> bool:
    rsvg = shutil.which("rsvg-convert")
    if rsvg:
        res = subprocess.run([rsvg, "-w", str(width), "-h", str(height), "-o", str(png_path), str(svg_path)], capture_output=True)
        if res.returncode == 0 and png_path.exists():
            return True
    return False


def main() -> None:
    parser = argparse.ArgumentParser(description="Generate live NASDAQ / S&P 500 / Berkshire K-line wallpaper.")
    parser.add_argument("--out-dir", default=str(DEFAULT_OUT_DIR))
    parser.add_argument("--mode", choices=["both", "landscape", "portrait"], default="both")
    args = parser.parse_args()

    out_dir = Path(args.out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)

    land_data: Dict[str, Tuple[List[Dict[str, Any]], Dict[str, Any], str]] = {}
    for spec in SERIES_SPECS:
        land_data[spec["symbol"]] = fetch_series(spec, spec["count_land"])

    results: Dict[str, Any] = {"generated_at": dt.datetime.now().isoformat(), "files": {}}

    if args.mode in ("both", "landscape"):
        svg_str = build_svg(land_data, 2800, 1840, portrait=False)
        svg_p = out_dir / "kline-wallpaper-landscape.svg"
        png_p = out_dir / "kline-wallpaper-landscape.png"
        svg_p.write_text(svg_str, encoding="utf-8")
        ok_png = rasterize_svg(svg_p, png_p, 2800, 1840)
        results["files"]["landscape_svg"] = str(svg_p)
        if ok_png:
            results["files"]["landscape_png"] = str(png_p)

    if args.mode in ("both", "portrait"):
        port_data = {
            spec["symbol"]: (land_data[spec["symbol"]][0][-spec["count_port"]:], land_data[spec["symbol"]][1], land_data[spec["symbol"]][2])
            for spec in SERIES_SPECS
        }
        svg_str = build_svg(port_data, 1840, 2800, portrait=True)
        svg_p = out_dir / "kline-wallpaper-portrait.svg"
        png_p = out_dir / "kline-wallpaper-portrait.png"
        svg_p.write_text(svg_str, encoding="utf-8")
        ok_png = rasterize_svg(svg_p, png_p, 1840, 2800)
        results["files"]["portrait_svg"] = str(svg_p)
        if ok_png:
            results["files"]["portrait_png"] = str(png_p)

    results["summary"] = {
        sym: {
            "bars": len(v[0]),
            "last": v[1].get("last"),
            "change_pct": v[1].get("change_percentage"),
            "source": v[2],
        }
        for sym, v in land_data.items()
    }
    print(json.dumps(results, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
