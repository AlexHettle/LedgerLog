import {
  createContext,
  useContext,
  useEffect,
  useState,
  type ReactNode,
} from "react";
import { useQueryClient } from "@tanstack/react-query";
import { useScope } from "./console";

type State = "Connecting" | "Live" | "Reconnecting" | "Paused";
const LiveState = createContext<{
  state: State;
  paused: boolean;
  toggle: () => void;
}>({ state: "Connecting", paused: false, toggle: () => {} });
export const useLive = () => useContext(LiveState);
export function LiveProvider({ children }: { children: ReactNode }) {
  const { org } = useScope(),
    cache = useQueryClient();
  const [paused, setPaused] = useState(false),
    [state, setState] = useState<State>("Connecting");
  useEffect(() => {
    if (paused) {
      setState("Paused");
      return;
    }
    let closed = false,
      source: EventSource | undefined,
      retryTimer: ReturnType<typeof setTimeout>,
      refresh: ReturnType<typeof setTimeout> | undefined;
    let delay = 1000;
    let refreshing = false;
    let dirty = false;
    const resync = () => {
      if (closed) return;
      dirty = true;
      if (refresh === undefined && !refreshing)
        refresh = setTimeout(async () => {
          refresh = undefined;
          dirty = false;
          refreshing = true;
          try {
            await cache.invalidateQueries({ queryKey: ["workspace", org] }, {cancelRefetch:false});
          } finally {
            refreshing = false;
            if (dirty) resync();
          }
        }, 350);
    };
    const connect = () => {
      if (closed) return;
      source = new EventSource(
        "/api/v1/logs/live?organization=" + encodeURIComponent(org),
      );
      source.onopen = () => {
        setState("Live");
        delay = 1000;
        resync();
      };
      source.addEventListener("refresh", resync);
      source.onerror = () => {
        source?.close();
        if (closed) return;
        setState("Reconnecting");
        retryTimer = setTimeout(connect, delay);
        delay = Math.min(15000, delay * 2);
      };
    };
    setState("Connecting");
    resync();
    connect();
    return () => {
      closed = true;
      source?.close();
      clearTimeout(retryTimer);
      clearTimeout(refresh);
    };
  }, [org, paused, cache]);
  return (
    <LiveState.Provider
      value={{ state, paused, toggle: () => setPaused((v) => !v) }}
    >
      {children}
    </LiveState.Provider>
  );
}
