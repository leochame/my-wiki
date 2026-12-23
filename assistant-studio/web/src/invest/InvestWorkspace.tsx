import { useEffect, useState } from "react";
import {
  Compass,
  BookOpen,
  Bot,
  TrendingUp,
  Newspaper,
  Plus,
  RefreshCw,
  Settings2,
  Sparkles,
  Wallet,
  X,
} from "lucide-react";
import { Badge } from "@/components/ui/badge";
import { Button } from "@/components/ui/button";
import { Dialog, DialogContent } from "@/components/ui/dialog";
import { Input } from "@/components/ui/input";
import { Switch } from "@/components/ui/switch";
import { Tip } from "@/components/ui/tooltip";
import { cn } from "@/lib/utils";
import type { VaultFileRecord } from "@/types";
import { AgentHub } from "./AgentHub";
import * as api from "./api";
import { Connections } from "./Connections";
import { errorMessage } from "./format";
import { MarketPanel } from "./MarketPanel";
import { AccountStrip, HoldingsQuickCard, PortfolioView } from "./Portfolio";
import type { AgentStatus } from "./types";
import { useWorkspace } from "./useWorkspace";
import { Watchlist } from "./Watchlist";

const SUB_TABS = [
  { id: "portfolio", label: "持仓", icon: Wallet },
  { id: "terminal", label: "行情", icon: Compass },
  { id: "agent", label: "AI 投研", icon: Sparkles },
  { id: "connections", label: "连接", icon: Settings2 },
] as const;

export type InvestSubView = (typeof SUB_TABS)[number]["id"];

interface InvestWorkspaceProps {
  initialSubView?: InvestSubView;
  initialSymbol?: string | null;
  onViewChange: (view: InvestSubView) => void;
  onSymbolChange: (symbol: string) => void;
  onWatchlistChange: (symbols: string[]) => void;
  onOpenWiki: (path: string) => void;
  onAskAi: (prompt: string, paths?: string[]) => void;
  files: VaultFileRecord[];
  onOpenFinanceFeeds: () => void;
}

export function InvestWorkspace({
  initialSubView = "portfolio",
  initialSymbol,
  onViewChange: setSubView,
  onSymbolChange,
  onWatchlistChange,
  onOpenWiki,
  onAskAi,
  files,
  onOpenFinanceFeeds,
}: InvestWorkspaceProps) {
  const w = useWorkspace(initialSymbol);
  const subView = initialSubView;
  const ticker = w.symbol.replace(/^\.|\.(HK|US)$/g, "").toLowerCase();
  const name = w.snapshots[w.symbol]?.name_cn;
  const related = files.filter((file) => {
    const text = [file.path, file.title, ...(file.tags ?? [])].join(" ").toLowerCase();
    return (ticker && text.split(/[^a-z0-9.-]+/).some((part) =>
      part.replace(/\.md$/, "").split(/[-.]/).includes(ticker) || part === ticker))
      || (name && name.length >= 2 && text.includes(name.toLowerCase()));
  }).slice(0, 4);
  const [addOpen, setAddOpen] = useState(false);
  const [symbolInput, setSymbolInput] = useState("");
  const [symbolErr, setSymbolErr] = useState("");
  const [agentStatus, setAgentStatus] = useState<AgentStatus | null>(null);
  const [pendingPrompt, setPendingPrompt] = useState<{ text: string; key: number } | null>(null);

  useEffect(() => {
    if (initialSymbol) w.setSymbol(initialSymbol);
  }, [initialSymbol, w.setSymbol]);

  useEffect(() => {
    if (w.symbol) onSymbolChange(w.symbol);
  }, [w.symbol, onSymbolChange]);

  useEffect(() => {
    if (w.online) onWatchlistChange(w.watchlist);
  }, [w.online, w.watchlist, onWatchlistChange]);

  const loadAgentStatus = () => {
    void api
      .getAgentStatus()
      .then(setAgentStatus)
      .catch(() => setAgentStatus(null));
  };

  useEffect(() => {
    loadAgentStatus();
  }, []);

  const openAddModal = () => {
    setSymbolInput("");
    setSymbolErr("");
    setAddOpen(true);
  };

  const openSymbol = (sym: string) => {
    w.setSymbol(sym);
    setSubView("terminal");
  };

  const submitSymbol = async (raw?: string) => {
    setSymbolErr("");
    try {
      await w.addSymbol(raw ?? symbolInput);
      setAddOpen(false);
    } catch (e) {
      setSymbolErr(errorMessage(e));
    }
  };

  return (
    <div className="w-full pb-4 rb-enter">
      {/* Sub-navigation bar flush against topbar */}
      <div className="flex flex-wrap items-center justify-between gap-2 border-b border-border bg-card px-3 py-1.5">
        <div className="flex items-center gap-2 min-w-0 max-sm:w-full">
          <div className="hidden sm:flex items-center gap-1.5 text-xs font-semibold shrink-0 pr-2">
            <TrendingUp size={15} className="text-up" /> 北极星
          </div>

          <nav className="flex items-center gap-0.5 max-sm:w-full max-sm:justify-between" aria-label="投研子视图">
            {SUB_TABS.map(({ id, label, icon: Icon }) => (
              <button
                key={id}
                onClick={() => setSubView(id)}
                aria-current={subView === id ? "page" : undefined}
                className={cn(
                  "inline-flex h-8 items-center gap-1 sm:gap-1.5 rounded-md px-1.5 sm:px-2.5 text-xs font-medium whitespace-nowrap transition-colors cursor-pointer",
                  subView === id
                    ? "bg-accent text-foreground font-semibold"
                    : "text-muted-foreground hover:bg-muted/70 hover:text-foreground",
                )}
              >
                <Icon size={13} />
                <span>{label}</span>
                {id === "agent" && agentStatus?.authenticated && (
                  <i className="h-1.5 w-1.5 rounded-full bg-up" />
                )}
                {id === "connections" && !w.quoteReady && (
                  <i className="h-1.5 w-1.5 rounded-full bg-warn" />
                )}
              </button>
            ))}
          </nav>
        </div>

        <div className="flex flex-wrap items-center gap-2">
          <Button
            size="xs"
            variant="outline"
            onClick={onOpenFinanceFeeds}
            title="打开 MyWiki 财经资讯"
          >
            <Newspaper size={12} /> 财经资讯
          </Button>

          <Tip label={w.health?.snapshot_only ? "本地快照只读" : w.autoRefresh ? "每 15 秒自动刷新报价" : "自动刷新已暂停"}>
            <Badge variant={w.health?.snapshot_only ? "default" : w.quoteReady ? "up" : "warn"} className="cursor-default">
              <span
                className={cn(
                  "h-1.5 w-1.5 rounded-full",
                  w.health?.snapshot_only ? "bg-muted-foreground" : w.quoteReady ? (w.autoRefresh ? "bg-up animate-pulse" : "bg-up") : "bg-warn",
                )}
              />
              {w.health?.snapshot_only ? "本地快照" : w.quoteReady ? "长桥已连接" : "行情未配"}
            </Badge>
          </Tip>

          {!w.health?.snapshot_only && <label className="hidden sm:inline-flex items-center gap-1.5 text-[11px] text-muted-foreground cursor-pointer">
            <span>自动刷新</span>
            <Switch checked={w.autoRefresh} onCheckedChange={w.setAutoRefresh} />
          </label>}

          {!w.health?.snapshot_only && <Button size="xs" variant="outline" onClick={openAddModal}>
            <Plus size={12} /> 自选
          </Button>}

          <Tip label="手动刷新行情与持仓">
            <Button
              variant="ghost"
              size="icon"
              aria-label="刷新投研数据"
              disabled={w.refreshing}
              onClick={() => void w.refresh()}
            >
              <RefreshCw size={13} className={w.refreshing ? "animate-spin" : ""} />
            </Button>
          </Tip>
        </div>
      </div>

      {w.online === false && (
        <div className="flex items-center justify-between rounded-lg bg-down-soft px-3 py-2 text-xs text-down">
          <span>投研模块离线</span>
          <Button size="xs" variant="outline" onClick={() => void w.refresh()}>
            重连
          </Button>
        </div>
      )}

      {subView === "terminal" && w.health?.snapshot_only && !w.symbol ? (
        <div className="flex flex-col items-center justify-center gap-3 min-h-64 bg-card px-4 text-center">
          <TrendingUp size={24} className="text-muted-foreground" />
          <h2 className="font-semibold text-sm">北极星 · 暂无本地快照</h2>
          <p className="text-xs text-muted-foreground">设备上尚无自选标的或持仓行情。</p>
          <div className="flex gap-2">
            <Button size="sm" variant="outline" onClick={() => setSubView("connections")}><Settings2 size={14} />连接设置</Button>
            <Button size="sm" onClick={onOpenFinanceFeeds}><Newspaper size={14} />财经资讯</Button>
          </div>
        </div>
      ) : subView === "terminal" && (
        <div className="w-full">
          <div className="border-b border-border">
            <AccountStrip workspace={w} onOpenPortfolio={() => setSubView("portfolio")} />
          </div>
          <div className="grid grid-cols-1 lg:grid-cols-[276px_minmax(0,1fr)] gap-px bg-border border-b border-border items-stretch">
            <div className="order-2 lg:order-1 bg-card">
              <Watchlist
                workspace={w}
                onAdd={openAddModal}
                onSelect={(sym) => w.setSymbol(sym)}
              />
            </div>
            <div className="order-1 lg:order-2 flex flex-col gap-px bg-border min-w-0">
              <MarketPanel
                workspace={w}
                onAdd={openAddModal}
                onConnect={() => setSubView("connections")}
                onOpenAgent={() => setSubView("agent")}
              />
              {w.symbol && (
                <section aria-label="投研资料" className="flex items-center flex-wrap gap-2 px-3 py-2 bg-card text-xs">
                  <BookOpen size={14} className="text-muted-foreground" />
                  <span className="font-medium">相关文档</span>
                  {related.length === 0 && <span className="text-muted-foreground">暂无匹配</span>}
                  {related.map((file) => (
                    <button key={file.path} title={file.path} onClick={() => onOpenWiki(file.path)}
                      className="max-w-52 truncate hover:underline cursor-pointer">{file.title || file.path}</button>
                  ))}
                  <Button variant="outline" size="sm" className="ml-auto"
                    onClick={() => onAskAi(`请梳理 ${w.symbol} 的投资逻辑、反面证据和待核实事项，区分事实与判断并注明数据日期。`, related.map((f) => f.path))}>
                    <Bot size={14} />问助理
                  </Button>
                </section>
              )}
              <HoldingsQuickCard
                workspace={w}
                onSelectSymbol={(sym) => w.setSymbol(sym)}
                onOpenPortfolio={() => setSubView("portfolio")}
              />
            </div>
          </div>
        </div>
      )}

      {subView === "portfolio" && (
        <PortfolioView workspace={w} onSelectSymbol={(sym) => openSymbol(sym)} />
      )}

      {subView === "agent" && (
        <AgentHub
          workspace={w}
          agentStatus={agentStatus}
          pendingPrompt={pendingPrompt}
          onConsumedPrompt={() => setPendingPrompt(null)}
          onRefreshStatus={loadAgentStatus}
          onOpenConnections={() => setSubView("connections")}
        />
      )}

      {subView === "connections" && (
        <Connections
          workspace={w}
          agentStatus={agentStatus}
          onRefreshAgent={loadAgentStatus}
        />
      )}

      {/* Add Symbol Dialog */}
      <Dialog open={addOpen} onOpenChange={(open) => !open && setAddOpen(false)}>
        <DialogContent title="添加自选">
          <form
            className="space-y-3"
            onSubmit={(e) => {
              e.preventDefault();
              void submitSymbol();
            }}
          >
            <Input
              autoFocus
              placeholder="输入代码，如 AAPL.US、700.HK、.VIX.US"
              value={symbolInput}
              onChange={(e) => {
                setSymbolInput(e.target.value);
                setSymbolErr("");
              }}
              maxLength={30}
            />
            {symbolErr && (
              <div className="rounded-md bg-down-soft px-2.5 py-1.5 text-[11px] text-down">
                {symbolErr}
              </div>
            )}
            <Button type="submit" className="w-full" disabled={!symbolInput.trim()}>
              <Plus size={13} /> 加入自选
            </Button>
          </form>
        </DialogContent>
      </Dialog>

      {/* Invest Toast */}
      {w.notice && (
        <div
          role="status"
          className={cn(
            "fixed right-4 bottom-4 z-50 flex items-center gap-2 rounded-lg border px-3 py-2 text-xs shadow-lg rb-enter",
            w.notice.tone === "err"
              ? "border-down/40 bg-down-soft text-down"
              : "border-border bg-popover text-popover-foreground",
          )}
        >
          <span>{w.notice.text}</span>
          <button
            onClick={w.clearNotice}
            aria-label="关闭提示"
            className="text-muted-foreground hover:text-foreground cursor-pointer"
          >
            <X size={12} />
          </button>
        </div>
      )}
    </div>
  );
}
