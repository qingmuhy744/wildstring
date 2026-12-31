import { useEffect, useEffectEvent, useReducer, useRef } from 'react';
import { accountStreamOpen, accountUpdates, type AccountUpdate } from './event-stream';

// Poll only the visible UI. Audio checkpoints and retries must keep their own clocks.
export function visibleInterval(
  refresh: () => void,
  delay: number | null,
  { refreshOnResume = true, topic }: { refreshOnResume?: boolean; topic?: AccountUpdate } = {},
) {
  let timer: number | undefined;
  const schedule = () => {
    window.clearInterval(timer);
    if (!document.hidden && delay !== null && !(topic && accountStreamOpen))
      timer = window.setInterval(refresh, delay);
  };
  const update = () => {
    if (!document.hidden) refresh();
  };
  const resume = () => {
    schedule();
    if (refreshOnResume) update();
  };
  if (topic) {
    accountUpdates.addEventListener(topic, update);
    accountUpdates.addEventListener('reconnected', update);
    accountUpdates.addEventListener('connection', schedule);
  }
  schedule();
  document.addEventListener('visibilitychange', resume);
  return () => {
    window.clearInterval(timer);
    document.removeEventListener('visibilitychange', resume);
    if (topic) {
      accountUpdates.removeEventListener(topic, update);
      accountUpdates.removeEventListener('reconnected', update);
      accountUpdates.removeEventListener('connection', schedule);
    }
  };
}

// Read on entry and resume, even when idle. Changing the interval only
// reschedules the next read, avoiding a duplicate request on completion.
export function useVisiblePoll(
  scope: string | null,
  delay: number | null,
  load: (signal: AbortSignal) => Promise<void>,
  topic?: AccountUpdate,
) {
  const [revision, reload] = useReducer((n: number) => n + 1, 0);
  const pending = useRef<AbortController | null>(null);
  const changed = useRef(false);
  const refresh = useEffectEvent(async () => {
    if (document.hidden) return;
    if (pending.current) {
      // A signal arriving during a read requires one follow-up snapshot.
      if (topic) changed.current = true;
      return;
    }
    const request = new AbortController();
    pending.current = request;
    try {
      do {
        changed.current = false;
        await load(request.signal);
      } while (changed.current && !request.signal.aborted && !document.hidden);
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
    if (scope) return visibleInterval(refresh, delay, { topic });
  }, [scope, delay, topic]);
  return reload;
}
