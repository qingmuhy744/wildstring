import { useCallback, useEffect, useRef, useState } from 'react';
import { claimAudioFocus, releaseAudioFocus } from './audio-focus';
import {
  classifyNarrationError,
  DEFAULT_TTS_PREFERENCES,
  fetchParagraphAudioSrc,
  fetchTtsPreferences,
  requestParagraphTranslation,
  requestParagraphTts,
  saveTtsPreferences,
  type BookTtsPreferences,
  type EbookTargetLang,
  type EbookVoiceId,
} from './book-narration';

export type NarrationStatus =
  | 'idle'
  | 'loading'
  | 'queued'
  | 'playing'
  | 'paused'
  | 'unavailable'
  | 'viewOnly'
  | 'castBlocked'
  | 'tooLarge'
  | 'empty'
  | 'quota'
  | 'failed';

export interface NarrationBlock {
  block_index: number;
  text: string;
  image_key?: string | null;
}

export interface TranslationEntry {
  text: string;
  source: 'cache' | 'worker' | 'model';
}

export function useBookNarration({
  bookId,
  bookTitle,
  spine,
  blocks,
  canEdit,
  casting,
  pauseAudiobook,
  onAdvanceChapter,
  onActiveBlock,
}: {
  bookId: string;
  bookTitle: string;
  spine: number;
  blocks: NarrationBlock[];
  canEdit: boolean;
  casting: boolean;
  pauseAudiobook: () => void;
  onAdvanceChapter: () => number | null;
  onActiveBlock?: (spine: number, blockIndex: number) => void;
}) {
  const audioRef = useRef<HTMLAudioElement | null>(null);
  const abortRef = useRef<AbortController | null>(null);
  const translationAbortRef = useRef<AbortController | null>(null);
  const blobUrlRef = useRef<string | null>(null);
  const pendingAutoStartRef = useRef<number | null>(null);
  const blocksRef = useRef(blocks);
  blocksRef.current = blocks;
  const spineRef = useRef(spine);
  spineRef.current = spine;

  const [open, setOpen] = useState(false);
  const [prefs, setPrefs] = useState<BookTtsPreferences>(DEFAULT_TTS_PREFERENCES);
  const [prefsUnsynced, setPrefsUnsynced] = useState(false);
  const prefsRef = useRef(prefs);
  prefsRef.current = prefs;
  const [status, setStatus] = useState<NarrationStatus>('idle');
  const [source, setSource] = useState<'cache' | 'worker' | null>(null);
  const [active, setActive] = useState<{ spine: number; blockIndex: number } | null>(null);
  const activeRef = useRef(active);
  activeRef.current = active;
  const [stopAfterParagraph, setStopAfterParagraph] = useState(false);
  const stopAfterRef = useRef(stopAfterParagraph);
  stopAfterRef.current = stopAfterParagraph;
  const [translationOpen, setTranslationOpen] = useState(false);
  const translationOpenRef = useRef(translationOpen);
  translationOpenRef.current = translationOpen;
  const [translations, setTranslations] = useState<Record<string, TranslationEntry>>({});
  const [translationError, setTranslationError] = useState<NarrationStatus | null>(null);
  const [translationBusy, setTranslationBusy] = useState(false);
  const [followPaused, setFollowPaused] = useState(false);

  const revokeBlob = useCallback(() => {
    if (blobUrlRef.current) {
      URL.revokeObjectURL(blobUrlRef.current);
      blobUrlRef.current = null;
    }
  }, []);

  const pause = useCallback(() => {
    abortRef.current?.abort();
    abortRef.current = null;
    audioRef.current?.pause();
    releaseAudioFocus('ebook-narration');
    setStatus((current) =>
      current === 'playing' || current === 'loading' || current === 'queued' ? 'paused' : current,
    );
  }, []);

  const stop = useCallback(() => {
    abortRef.current?.abort();
    abortRef.current = null;
    translationAbortRef.current?.abort();
    translationAbortRef.current = null;
    const el = audioRef.current;
    if (el) {
      el.pause();
      el.removeAttribute('src');
      el.load();
    }
    revokeBlob();
    releaseAudioFocus('ebook-narration');
    setStatus('idle');
    setSource(null);
    setActive(null);
    setFollowPaused(false);
  }, [revokeBlob]);

  useEffect(() => {
    if (!open) return;
    const controller = new AbortController();
    void fetchTtsPreferences(bookId, controller.signal)
      .then((loaded) => {
        if (!controller.signal.aborted) {
          setPrefs(loaded);
          setPrefsUnsynced(false);
        }
      })
      .catch(() => {
        if (!controller.signal.aborted) setPrefsUnsynced(true);
      });
    return () => controller.abort();
  }, [bookId, open]);

  useEffect(() => () => stop(), [stop]);

  const updatePrefs = useCallback(
    (patch: Partial<BookTtsPreferences>) => {
      const next: BookTtsPreferences = { ...prefsRef.current, ...patch };
      setPrefs(next);
      prefsRef.current = next;
      if (patch.speed !== undefined && audioRef.current) {
        audioRef.current.playbackRate = patch.speed;
        audioRef.current.preservesPitch = true;
      }
      void saveTtsPreferences(bookId, next)
        .then(() => setPrefsUnsynced(false))
        .catch(() => setPrefsUnsynced(true));
    },
    [bookId],
  );

  const translateBlock = useCallback(
    async (targetSpine: number, blockIndex: number, langOverride?: EbookTargetLang) => {
      const lang: EbookTargetLang = langOverride ?? prefsRef.current.target_lang ?? 'zh-CN';
      const key = `${targetSpine}:${blockIndex}:${lang}`;
      if (translations[key]) return;
      translationAbortRef.current?.abort();
      const controller = new AbortController();
      translationAbortRef.current = controller;
      setTranslationBusy(true);
      setTranslationError(null);
      try {
        const result = await requestParagraphTranslation(
          bookId,
          targetSpine,
          blockIndex,
          lang,
          controller.signal,
        );
        if (controller.signal.aborted) return;
        setTranslations((prev) => ({
          ...prev,
          [key]: { text: result.translation, source: result.source },
        }));
      } catch (cause) {
        if (cause instanceof DOMException && cause.name === 'AbortError') return;
        if (controller.signal.aborted) return;
        setTranslationError(classifyNarrationError(cause));
      } finally {
        if (translationAbortRef.current === controller) {
          translationAbortRef.current = null;
          setTranslationBusy(false);
        }
      }
    },
    [bookId, translations],
  );

  const findNextReadable = useCallback((fromBlockIndex: number, step: 1 | -1) => {
    const list = blocksRef.current.filter((b) => !b.image_key && b.text.trim().length > 0);
    if (!list.length) return null;
    if (step > 0) return list.find((b) => b.block_index > fromBlockIndex) ?? null;
    for (let i = list.length - 1; i >= 0; i--) {
      if (list[i].block_index < fromBlockIndex) return list[i];
    }
    return null;
  }, []);

  const startAt = useCallback(
    async (targetSpine: number, blockIndex: number, skipLimit = 4) => {
      if (casting) {
        setOpen(true);
        setStatus('castBlocked');
        return;
      }
      setOpen(true);
      setFollowPaused(false);
      pauseAudiobook();
      claimAudioFocus('ebook-narration', pause);
      abortRef.current?.abort();
      const controller = new AbortController();
      abortRef.current = controller;
      setActive({ spine: targetSpine, blockIndex });
      activeRef.current = { spine: targetSpine, blockIndex };
      setStatus('loading');
      setSource(null);
      onActiveBlock?.(targetSpine, blockIndex);
      if (translationOpenRef.current) {
        void translateBlock(targetSpine, blockIndex);
      }

      try {
        const res = await requestParagraphTts(
          bookId,
          targetSpine,
          blockIndex,
          prefsRef.current.voice_id,
          canEdit ? 2 : 0,
          controller.signal,
          () => {
            if (!controller.signal.aborted) setStatus('queued');
          },
        );
        if (controller.signal.aborted) return;
        const src = await fetchParagraphAudioSrc(res.cacheKey, res.audioUrl, controller.signal);
        if (controller.signal.aborted) {
          if (src.revoke) URL.revokeObjectURL(src.url);
          return;
        }
        const el = audioRef.current;
        if (!el) {
          if (src.revoke) URL.revokeObjectURL(src.url);
          return;
        }
        revokeBlob();
        if (src.revoke) blobUrlRef.current = src.url;
        el.src = src.url;
        el.playbackRate = prefsRef.current.speed;
        el.preservesPitch = true;
        setSource(res.source);
        await el.play();
        if (!controller.signal.aborted) setStatus('playing');
      } catch (cause) {
        if (cause instanceof DOMException && cause.name === 'AbortError') return;
        if (controller.signal.aborted) return;
        const kind = classifyNarrationError(cause);
        if (kind === 'empty' && skipLimit > 0) {
          const next = findNextReadable(blockIndex, 1);
          if (next) {
            await startAt(targetSpine, next.block_index, skipLimit - 1);
            return;
          }
        }
        releaseAudioFocus('ebook-narration');
        setStatus(kind);
      }
    },
    [
      bookId,
      canEdit,
      casting,
      findNextReadable,
      onActiveBlock,
      pause,
      pauseAudiobook,
      revokeBlob,
      translateBlock,
    ],
  );

  const handleEnded = useCallback(() => {
    const current = activeRef.current;
    if (!current || stopAfterRef.current) {
      releaseAudioFocus('ebook-narration');
      setStatus('paused');
      return;
    }
    const next = findNextReadable(current.blockIndex, 1);
    if (next) {
      void startAt(current.spine, next.block_index);
      return;
    }
    const nextSpine = onAdvanceChapter();
    if (nextSpine !== null) {
      pendingAutoStartRef.current = nextSpine;
      setStatus('loading');
    } else {
      releaseAudioFocus('ebook-narration');
      setStatus('paused');
    }
  }, [findNextReadable, onAdvanceChapter, startAt]);

  useEffect(() => {
    if (pendingAutoStartRef.current === null || pendingAutoStartRef.current !== spine) return;
    const first = blocks.find((b) => !b.image_key && b.text.trim().length > 0);
    if (!first) return;
    pendingAutoStartRef.current = null;
    void startAt(spine, first.block_index);
  }, [blocks, spine, startAt]);

  const togglePlay = useCallback(() => {
    if (status === 'playing' || status === 'loading' || status === 'queued') {
      pause();
      return;
    }
    const current = activeRef.current;
    if (status === 'paused' && current && audioRef.current?.getAttribute('src')) {
      if (casting) {
        setStatus('castBlocked');
        return;
      }
      pauseAudiobook();
      claimAudioFocus('ebook-narration', pause);
      audioRef.current.playbackRate = prefsRef.current.speed;
      audioRef.current.preservesPitch = true;
      void audioRef.current
        .play()
        .then(() => setStatus('playing'))
        .catch(() => void startAt(current.spine, current.blockIndex));
      return;
    }
    const first =
      (current && current.spine === spineRef.current
        ? blocksRef.current.find((b) => b.block_index === current.blockIndex && !b.image_key)
        : undefined) ?? blocksRef.current.find((b) => !b.image_key && b.text.trim().length > 0);
    if (first) void startAt(spineRef.current, first.block_index);
    else setStatus('empty');
  }, [casting, pause, pauseAudiobook, startAt, status]);

  const step = useCallback(
    (delta: 1 | -1) => {
      const current = activeRef.current;
      const base = current && current.spine === spineRef.current ? current.blockIndex : -1;
      const next = findNextReadable(base, delta);
      if (next) void startAt(spineRef.current, next.block_index);
    },
    [findNextReadable, startAt],
  );

  const toggleTranslation = useCallback(() => {
    const nextOpen = !translationOpenRef.current;
    setTranslationOpen(nextOpen);
    translationOpenRef.current = nextOpen;
    setTranslationError(null);
    if (nextOpen) {
      const targetLang = prefsRef.current.target_lang ?? 'zh-CN';
      if (!prefsRef.current.target_lang) updatePrefs({ target_lang: targetLang });
      const target =
        activeRef.current && activeRef.current.spine === spineRef.current
          ? activeRef.current.blockIndex
          : blocksRef.current.find((b) => !b.image_key && b.text.trim().length > 0)?.block_index;
      if (target !== undefined) void translateBlock(spineRef.current, target, targetLang);
    }
  }, [translateBlock, updatePrefs]);

  useEffect(() => {
    if (!('mediaSession' in navigator) || !active || (status !== 'playing' && status !== 'paused'))
      return;
    navigator.mediaSession.metadata = new MediaMetadata({ title: bookTitle });
    navigator.mediaSession.playbackState = status === 'playing' ? 'playing' : 'paused';
    const actions: Array<[MediaSessionAction, MediaSessionActionHandler]> = [
      ['play', () => togglePlay()],
      ['pause', () => pause()],
      ['previoustrack', () => step(-1)],
      ['nexttrack', () => step(1)],
    ];
    for (const [action, handler] of actions) {
      try {
        navigator.mediaSession.setActionHandler(action, handler);
      } catch {
        // Ignore unsupported media session actions.
      }
    }
    return () => {
      for (const [action] of actions) {
        try {
          navigator.mediaSession.setActionHandler(action, null);
        } catch {
          // Ignore cleanup errors.
        }
      }
    };
  }, [active, bookTitle, pause, status, step, togglePlay]);

  return {
    audioRef,
    handleEnded,
    open,
    setOpen,
    prefs,
    prefsUnsynced,
    setVoice: (voice_id: EbookVoiceId) => updatePrefs({ voice_id }),
    setSpeed: (speed: number) => updatePrefs({ speed }),
    setTargetLang: (target_lang: EbookTargetLang) => {
      updatePrefs({ target_lang });
      if (translationOpenRef.current) {
        const target =
          activeRef.current && activeRef.current.spine === spineRef.current
            ? activeRef.current.blockIndex
            : blocksRef.current.find((b) => !b.image_key && b.text.trim().length > 0)?.block_index;
        if (target !== undefined) void translateBlock(spineRef.current, target, target_lang);
      }
    },
    status,
    source,
    active,
    stopAfterParagraph,
    setStopAfterParagraph,
    translationOpen,
    toggleTranslation,
    translations,
    translationError,
    translationBusy,
    followPaused,
    setFollowPaused,
    startAt,
    togglePlay,
    pause,
    stop,
    step,
  };
}
