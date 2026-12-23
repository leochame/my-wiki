import type { Candle } from "./types";

function dailyCloses(symbol: string, bars: Candle[]) {
  const date = new Intl.DateTimeFormat("sv-SE", {
    timeZone: symbol.endsWith(".HK") ? "Asia/Hong_Kong" : "America/New_York",
    year: "numeric",
    month: "2-digit",
    day: "2-digit",
  });
  const prices = new Map<string, { time: number; close: number }>();
  for (const bar of bars) {
    const time = Date.parse(bar.timestamp);
    const close = Number(bar.close);
    if (!Number.isFinite(time) || !Number.isFinite(close) || close <= 0) continue;
    const day = date.format(time);
    const prev = prices.get(day);
    if (!prev || time >= prev.time) prices.set(day, { time, close });
  }
  return prices;
}

export function compareDays(
  symbol: string, bars: Candle[], peer: string, peerBars: Candle[], days: number,
) {
  const a = dailyCloses(symbol, bars);
  const b = dailyCloses(peer, peerBars);
  // N daily changes require N + 1 common observations, including the baseline.
  const dates = [...a.keys()].filter((day) => b.has(day)).sort().slice(-days - 1);
  if (dates.length < 2) return [];
  const baseA = a.get(dates[0])!.close;
  const baseB = b.get(dates[0])!.close;
  return dates.map((date) => ({
    date,
    primary: (a.get(date)!.close / baseA - 1) * 100,
    peer: (b.get(date)!.close / baseB - 1) * 100,
  }));
}

export type ComparisonPoint = ReturnType<typeof compareDays>[number];
