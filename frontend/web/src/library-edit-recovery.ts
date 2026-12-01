import { useCallback, useEffect, useRef, useState } from 'react';
import type { Recovery } from './edit-recovery';

export function useLibraryEditRecovery<T extends { id: string; version: number }>(
  read: (signal: AbortSignal) => Promise<T[]>,
) {
  const [recovery, setRecovery] = useState<Recovery<T>>();
  const [checking, setChecking] = useState(false);
  const [checkAgain, setCheckAgain] = useState<() => void>();
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);

  const reset = useCallback(() => {
    request.current?.abort();
    setChecking(false);
    setRecovery(undefined);
    setCheckAgain(undefined);
  }, []);

  async function inspect(
    base: T,
    uncertain: boolean,
    matches: (current: T) => boolean,
    onRead: (items: T[]) => void,
    onMissing: () => void,
    onSaved: (current: T) => void,
    onRetry: () => void,
    wasResolving = recovery?.kind === 'conflict',
  ) {
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    setChecking(true);
    try {
      const items = await read(controller.signal);
      if (controller.signal.aborted) return;
      const current = items.find((item) => item.id === base.id);
      onRead(items);
      setCheckAgain(undefined);
      if (!current) {
        onMissing();
      } else if (uncertain && matches(current)) {
        onSaved(current);
      } else if (uncertain && current.version === base.version) {
        setRecovery(wasResolving ? { kind: 'conflict', latest: current } : undefined);
        onRetry();
      } else {
        setRecovery({ kind: 'conflict', latest: current });
      }
    } catch (reason) {
      if (controller.signal.aborted) return;
      setRecovery({ kind: 'unchecked' });
      setCheckAgain(
        () => () =>
          void inspect(base, uncertain, matches, onRead, onMissing, onSaved, onRetry, wasResolving),
      );
    } finally {
      if (!controller.signal.aborted) setChecking(false);
    }
  }
  return {
    latest: recovery?.kind === 'conflict' ? recovery.latest : undefined,
    recovery,
    checking,
    checkAgain,
    reset,
    inspect,
  };
}

export function sourceStates(sources: { root: string; watch_enabled?: number }[]) {
  return sources
    .map(({ root, watch_enabled }) => ({
      root,
      watching: watch_enabled !== 0,
    }))
    .sort((left, right) => left.root.localeCompare(right.root));
}
