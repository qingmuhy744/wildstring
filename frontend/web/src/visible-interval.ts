import { useEffect, useEffectEvent, useReducer, useRef } from 'react';

// Poll only the visible UI. Audio checkpoints and retries must keep their own clocks.
export function visibleInterval(
  refresh: () => void,
  delay: number | null,
  { refreshOnResume = true } = {},
) {
  let timer: number | undefined;
  const schedule = () => {
    window.clearInterval(timer);
    if (!document.hidden && delay !== null) timer = window.setInterval(refresh, delay);
  };
  const resume = () => {
    schedule();
    if (refreshOnResume && !document.hidden) refresh();
  };
  schedule();
  document.addEventListener('visibilitychange', resume);
  return () => {
    window.clearInterval(timer);
    document.removeEventListener('visibilitychange', resume);
  };
}

// Read on entry and resume, even when idle. Changing the interval only
// reschedules the next read, avoiding a duplicate request on completion.
export function useVisiblePoll(
  scope: string | null,
  delay: number | null,
  load: (signal: AbortSignal) => Promise<void>,
) {
  const [revision, reload] = useReducer((n: number) => n + 1, 0);
  const pending = useRef<AbortController | null>(null);
  const refresh = useEffectEvent(async () => {
    if (document.hidden || pending.current) return;
    const request = new AbortController();
    pending.current = request;
    try {
      await load(request.signal);
    } finally {
      if (!request.signal.aborted) pending.current = null;
    }
  });
  useEffect(() => {
    if (!scope) return;
    void refresh();
    return () => {
      pending.current?.abort();
      pending.current = null;
    };
  }, [scope, revision]);
  useEffect(() => {
    if (scope) return visibleInterval(refresh, delay);
  }, [scope, delay]);
  return reload;
}
