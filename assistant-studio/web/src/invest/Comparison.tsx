import { useCallback, useMemo, useState } from "react";
import { Loader2, RefreshCw, X } from "lucide-react";
import { Button } from "@/components/ui/button";
import { useMarketData } from "./useMarketData";
import type { Workspace } from "./useWorkspace";
import { getCandles } from "./api";
import { compareDays, type ComparisonPoint } from "./compareDays";
import { pctText } from "./format";

const series = [
  { field: "primary", color: "var(--chart-1)" },
  { field: "peer", color: "var(--chart-2)" },
] as const;

function ComparisonPlot({ points, symbol, peer }: {
  points: ComparisonPoint[];
  symbol: string;
  peer: string;
}) {
  const [cursor, setCursor] = useState<number | null>(null);
  const last = points.length - 1;
  const index = Math.min(last, cursor ?? last);
  const point = points[index];
  const gap = point.primary - point.peer;
  const values = points.flatMap((p) => [p.primary, p.peer]);
  const lo = Math.min(...values);
  const hi = Math.max(...values);
  const scale = Math.max(0.1, hi - lo);
  const y = (value: number) => 50 + (((lo + hi) / 2 - value) / scale) * 88;
  const left = (index / last) * 100;
  const summary = `${point.date}，${symbol} ${pctText(point.primary)}，${peer} ${pctText(point.peer)}`;
  const inspect = (el: HTMLDivElement, clientX: number) => {
    const rect = el.getBoundingClientRect();
    setCursor(Math.max(0, Math.min(last, Math.round(((clientX - rect.left) / rect.width) * last))));
  };

  return (
    <div className="text-xs tabular-nums">
      <div className="flex flex-wrap items-center gap-x-5 gap-y-2 pb-3">
        {series.map(({ color, field }) => (
          <div key={field} className="inline-flex items-center gap-1.5">
            <span className="w-4 border-t-2" style={{ borderColor: color, borderStyle: field === "peer" ? "dashed" : "solid" }} />
            {field === "primary" ? symbol : peer}
            <b style={{ color }}>{pctText(point[field])}</b>
          </div>
        ))}
        <span>涨跌幅差 <b>{gap > 0 ? "+" : ""}{gap.toFixed(2)}</b> 个百分点</span>
        <span className="sm:ml-auto text-muted-foreground">{point.date}</span>
      </div>
      <div className="mr-14 ml-1">
        <div
          className="relative h-52 sm:h-64 cursor-crosshair touch-pan-y focus-visible:outline-ring"
          role="slider" tabIndex={0} aria-label="区间涨跌幅对比"
          aria-valuemin={0} aria-valuemax={last} aria-valuenow={index} aria-valuetext={summary}
          onPointerDown={(e) => inspect(e.currentTarget, e.clientX)}
          onPointerMove={(e) => inspect(e.currentTarget, e.clientX)}
          onPointerLeave={(e) => { if (e.pointerType === "mouse") setCursor(null); }}
          onBlur={() => setCursor(null)}
          onKeyDown={(e) => {
            const positions: Record<string, number> = {
              ArrowLeft: index - 1, ArrowDown: index - 1, ArrowRight: index + 1, ArrowUp: index + 1,
              Home: 0, End: last,
            };
            if (typeof positions[e.key] !== "number") return;
            e.preventDefault();
            setCursor(Math.max(0, Math.min(last, positions[e.key])));
          }}
        >
          {[0, 1, 2, 3, 4].map((i) => {
            const tick = (lo + hi) / 2 + (2 - i) * scale / 4;
            return (
              <div key={i} className="absolute inset-x-0 border-t border-border/60" style={{ top: y(tick) + "%" }}>
                <span className="absolute left-full ml-1.5 -translate-y-1/2 text-[10px] text-muted-foreground">
                  {tick.toFixed(scale < 1 ? 2 : 1)}%
                </span>
              </div>
            );
          })}
          <div className="absolute inset-x-0 border-t border-muted-foreground/50" style={{ top: y(0) + "%" }} />
          <svg viewBox="0 0 100 100" preserveAspectRatio="none" className="absolute inset-0 h-full w-full" aria-hidden>
            {series.map(({ field, color }) => (
              <polyline
                key={field} fill="none" stroke={color} strokeWidth="2" strokeLinejoin="round"
                vectorEffect="non-scaling-stroke" strokeDasharray={field === "peer" ? "6 4" : undefined}
                points={points.map((p, i) => `${100 * i / last},${y(p[field])}`).join(" ")}
              />
            ))}
          </svg>
          <div className="absolute inset-y-0 border-l border-dashed border-muted-foreground/70" style={{ left: left + "%" }} />
          {series.map(({ field, color }) => (
            <span key={field} className="absolute h-2 w-2 rounded-full border border-card -translate-x-1/2 -translate-y-1/2"
              style={{ backgroundColor: color, top: y(point[field]) + "%", left: left + "%" }} />
          ))}
        </div>
        <div className="mt-1 flex justify-between text-[10px] text-muted-foreground">
          <span>{points[0].date}</span>
          {last >= 4 && <span className="hidden sm:block">{points[Math.floor(last / 2)].date}</span>}
          <span>{points[last].date}</span>
        </div>
      </div>
    </div>
  );
}

export function Comparison({ workspace: w, onClose, onAdd }: {
  workspace: Workspace;
  onClose: () => void;
  onAdd: () => void;
}) {
  const [days, setDays] = useState(60);
  const [choice, setChoice] = useState("");
  const [retry, setRetry] = useState(0);
  const options = [...new Set([...w.watchlist, ...(w.account?.positions.map((p) => p.symbol) ?? [])])]
    .filter((s) => s !== w.symbol);
  const peer = options.includes(choice) ? choice : options.find((s) => s.startsWith(".")) ?? options[0];
  const symbol = w.symbol;
  const load = useCallback(async () => {
    // Fetch once for all four windows, allowing for different market holidays.
    const [primary, other] = await Promise.all([
      getCandles(symbol, "day", 300), getCandles(peer, "day", 300),
    ]);
    return { primary, other };
  }, [symbol, peer]);
  const key = peer && w.quoteReady ? symbol + ":" + peer : "";
  const { data, error, loading } = useMarketData(key, load, w.reloadTick + retry, false);
  const points = useMemo(() => data
    ? compareDays(symbol, data.primary, peer, data.other, days)
    : [], [data, days, symbol, peer]);

  return (
    <>
      <div className="flex flex-wrap items-center gap-2 border-y border-border/80 bg-muted/35 px-3 py-1.5">
        {peer && (
          <select aria-label="对比标的" value={peer} onChange={(e) => setChoice(e.target.value)}
            className="h-7 max-w-[52%] rounded border border-input bg-card px-1.5 text-xs">
            {options.map((s) => <option key={s} value={s}>{s} {w.snapshots[s]?.name_cn}</option>)}
          </select>
        )}
        <div className="flex gap-0.5 max-sm:order-last" role="group" aria-label="对比区间">
          {[20, 60, 120, 250].map((n) => (
            <Button key={n} size="xs" variant={n === days ? "secondary" : "ghost"}
              aria-pressed={n === days} onClick={() => setDays(n)}>{n} 日</Button>
          ))}
        </div>
        <Button className="ml-auto" size="xs" variant="outline" onClick={onClose}><X size={12} />退出对比</Button>
      </div>
      <div className="px-3.5 py-3">
        {points.length > 0 ? (
          <>
            <ComparisonPlot key={key + days} points={points} symbol={symbol} peer={peer} />
            <div className="mt-3 text-[11px] leading-5 text-muted-foreground">
              {points.length - 1 < days && <span className="text-warn">样本不足 · </span>}
              实际区间 {points.length - 1} 日 · 按两地共同交易日对齐 · {w.health?.snapshot_only ? "设备日 K · 本币价格" : "本币未复权日 K，不含分红及汇率变化"}
            </div>
          </>
        ) : (
          <div role="status" className="flex flex-col items-center justify-center gap-3 min-h-64 text-xs text-muted-foreground break-all">
            {!peer && w.health?.snapshot_only ? "暂无第二只标的的快照" : !peer ? <Button onClick={onAdd} variant="outline" size="sm">添加对比标的至自选</Button>
              : !w.quoteReady ? "行情未连接"
              : loading ? <Loader2 className="animate-spin" aria-label="加载对比行情" size={20} />
              : <>
                  <span>{error || "有效的共同交易日不足两个，无法计算涨跌幅"}</span>
                  <Button size="sm" variant="outline" onClick={() => setRetry((n) => n + 1)}>
                    <RefreshCw size={12} />重试
                  </Button>
                </>}
          </div>
        )}
      </div>
    </>
  );
}
