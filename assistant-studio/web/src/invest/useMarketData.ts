import { useEffect, useState } from "react";
import { errorMessage } from "./format";

type Result<T> = { key: string; data?: T; error?: string };

// Hide the previous selection during render, before the old effect is cleaned up.
export function useMarketData<T>(
  key: string,
  load: () => Promise<T>,
  reloadTick: number,
  poll: boolean,
) {
  const [result, setResult] = useState<Result<T>>();
  useEffect(() => {
    if (!key) {
      setResult(undefined);
      return;
    }
    let active = true;
    let pending = false;
    const run = async () => {
      if (pending) return;
      pending = true;
      try {
        const data = await load();
        if (active) setResult({ key, data });
      } catch (e) {
        if (active) setResult({ key, error: errorMessage(e) });
      } finally {
        pending = false;
      }
    };
    void run();
    const timer = poll ? window.setInterval(() => {
      if (document.visibilityState === "visible") void run();
    }, 15000) : undefined;
    return () => {
      active = false;
      window.clearInterval(timer);
    };
  }, [key, load, reloadTick, poll]);

  const current = key && result?.key === key ? result : undefined;
  return { data: current?.data, error: current?.error, loading: !!key && !current };
}
