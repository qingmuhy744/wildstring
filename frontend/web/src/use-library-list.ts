import { useCallback, useEffect, useRef, useState, type SetStateAction } from 'react';

export function useLibraryList<Library>(read: (signal: AbortSignal) => Promise<Library[]>) {
  const [libraries, setLibraries] = useState<Library[]>([]);
  const [loading, setLoading] = useState(true);
  const [readError, setReadError] = useState('');
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);

  const load = useCallback(
    async (afterRead?: (items: Library[]) => void) => {
      request.current?.abort();
      const controller = new AbortController();
      request.current = controller;
      setLoading(true);
      setReadError('');
      try {
        const items = await read(controller.signal);
        if (!controller.signal.aborted) {
          setLibraries(items);
          afterRead?.(items);
        }
      } catch (cause) {
        if (!controller.signal.aborted) setReadError((cause as Error).message);
      } finally {
        if (!controller.signal.aborted) setLoading(false);
      }
    },
    [read],
  );

  function updateLibraries(update: SetStateAction<Library[]>) {
    // A read begun before a successful write cannot overwrite that write.
    request.current?.abort();
    setLoading(false);
    setLibraries(update);
  }

  return { libraries, load, loading, readError, updateLibraries };
}
