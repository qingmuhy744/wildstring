import { LoadingPlaceholder } from './ui/feedback';
import { ControlRow, Select } from './ui/controls';
import {
  useCallback,
  useEffect,
  useEffectEvent,
  useMemo,
  useRef,
  useState,
  type RefObject,
} from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, time } from './api';
import { claimAudioFocus, releaseAudioFocus } from './audio-focus';
import { playbackSyncMode } from './sync-mode';
import type { CastController, CastDevice } from './cast';
import { CastFixedRate, CastOutputControl, castHint } from './cast-output';
import { playbackPosition, usePlaybackPosition, type PositionSource } from './playback-state';
import { AudioChapterDrawer } from './book-chapter-list';
import './book-audio.css';
import { BookTimeline } from './book-timeline';
import { preferencesChanged, readPreference, writePreference } from './user-preferences';

export interface Book {
  role: import('./sharing').Role;
  can_withdraw: boolean;
  can_delete?: boolean;
  id: string;
  library_id: string;
  metadata_version: number;
  locked_fields?: string[];
  overrides?: Record<string, unknown>;
  title: string;
  subtitle?: string;
  authors?: string[];
  narrators?: string[];
  series_name?: string | null;
  series_index?: number | null;
  description?: string | null;
  publisher?: string | null;
  published_year?: number | null;
  language?: string | null;
  isbn10?: string | null;
  isbn13?: string | null;
  tags?: string[];
  ebook_summary?: {
    format: string;
    chapter_count: number;
    spine_count: number;
    total_chars: number;
  } | null;
  audiobook_summary?: {
    total_duration_ms: number;
    chapter_count: number;
    codec_summary: string;
  } | null;
  has_cover?: boolean;
  has_ebook: boolean;
  has_audiobook: boolean;
  progress_status?: 'unread' | 'in_progress' | 'finished';
  resume_kind?: 'reading' | 'listening' | null;
  reading_progress?: (CarrierProgress & { spine_index: number }) | null;
  listening_progress?:
    | (CarrierProgress &
        Listening & {
          book_position_ms: number;
          total_duration_ms: number;
        })
    | null;
}

export const BOOK_SERIES_AUTOPLAY_KEY = 'wildstring:book-series-autoplay';

function readSeriesAutoplay(): boolean {
  return readPreference(BOOK_SERIES_AUTOPLAY_KEY) !== '0';
}

function normalizedNarratorKey(narrators?: string[]): string {
  if (!narrators?.length) return '';
  return [
    ...new Set(
      narrators.map((name) => name.normalize('NFKC').trim().toLocaleLowerCase()).filter(Boolean),
    ),
  ]
    .sort()
    .join('\0');
}

export function selectNextSeriesAudiobook(current: Book, candidates: Book[]): Book | null {
  const currentSeries = current.series_name?.normalize('NFKC').trim();
  const currentIndex = current.series_index;
  if (!currentSeries || typeof currentIndex !== 'number') {
    return null;
  }
  const seriesKey = currentSeries.toLocaleLowerCase();
  const currentNarrators = normalizedNarratorKey(current.narrators);
  let minIndex = Number.POSITIVE_INFINITY;
  let nextBook: Book | null = null;
  let tied = false;
  for (const candidate of candidates) {
    const index = candidate.series_index;
    const candidateSeries = candidate.series_name?.normalize('NFKC').trim().toLocaleLowerCase();
    if (
      candidate.id === current.id ||
      candidate.library_id !== current.library_id ||
      !candidate.has_audiobook ||
      candidateSeries !== seriesKey ||
      typeof index !== 'number' ||
      index <= currentIndex ||
      normalizedNarratorKey(candidate.narrators) !== currentNarrators
    ) {
      continue;
    }
    if (index < minIndex) {
      minIndex = index;
      nextBook = candidate;
      tied = false;
    } else if (index === minIndex) {
      tied = true;
    }
  }
  return tied ? null : nextBook;
}

export interface CarrierProgress {
  chapter_title: string | null;
  overall_ratio: number;
  completed: boolean;
  updated_at: number;
}

interface Listening {
  chapter_index: number;
  chapter_position_ms: number;
  playback_rate: number;
}
interface Checkpoint {
  version: number;
  completed?: boolean;
  updated_at?: number;
  chapter_title?: string | null;
  overall_ratio?: number;
  book_position_ms?: number;
}
function key(): string {
  if (globalThis.crypto?.randomUUID) return globalThis.crypto.randomUUID();
  const bytes = new Uint32Array(4);
  globalThis.crypto.getRandomValues(bytes);
  return `ws-${Array.from(bytes, (part) => part.toString(16).padStart(8, '0')).join('')}`;
}

export function bookDeviceId() {
  const saved = localStorage.getItem('wildstring:book-device');
  if (saved) return saved;
  const id = key();
  localStorage.setItem('wildstring:book-device', id);
  return id;
}

export function useCheckpoint<T>(
  path: string,
  onLoad: (value: T & Checkpoint) => void,
  initialIntent: 'resume' | 'restart' = 'resume',
  revision = 0,
  onCommit?: (value: T & Checkpoint) => void,
  initialCheckpoint?: T & Checkpoint,
) {
  const [error, setError] = useState<{
    kind: 'load' | 'save' | 'conflict';
    message: string;
  } | null>(null);
  const [attempt, setAttempt] = useState(0);
  const retryIntent = useRef(initialIntent);
  const requestKey = path ? `${path}|${initialIntent}|${attempt}|${revision}` : '';
  const [settledKey, setSettledKey] = useState('');
  const load = useRef(onLoad);
  load.current = onLoad;
  const commit = useRef(onCommit);
  commit.current = onCommit;
  const session = useRef({
    id: key(),
    version: 0,
    sequence: 0,
    ready: false,
    blocked: false,
    intent: initialIntent,
  });
  const requests = useRef(Promise.resolve());
  useEffect(() => {
    const active = {
      id: key(),
      version: 0,
      sequence: 0,
      ready: false,
      blocked: false,
      intent: attempt ? retryIntent.current : initialIntent,
    };
    session.current = active;
    setError(null);
    if (!path) {
      setSettledKey('');
      return;
    }
    const controller = new AbortController();
    const read =
      initialCheckpoint && !attempt
        ? Promise.resolve(initialCheckpoint)
        : api<T & Checkpoint>(path, { signal: controller.signal });
    void read
      .then((value) => {
        if (controller.signal.aborted) return;
        active.version = value.version;
        active.ready = true;
        load.current(value);
        setSettledKey(requestKey);
      })
      .catch((cause: Error) => {
        if (!controller.signal.aborted) {
          setError({ kind: 'load', message: cause.message });
          setSettledKey(requestKey);
        }
      });
    return () => controller.abort();
  }, [path, initialIntent, requestKey, attempt]);
  const savedChapter = useRef<string>('');
  const save = useCallback(
    (fields: T, completed = false, onSaved?: () => void, handoff?: string): Promise<boolean> => {
      const current = session.current;
      if (!path || !current.ready || current.blocked) return Promise.resolve(false);
      const onCommit = commit.current;
      const sequence = ++current.sequence;
      const intent = current.intent;
      current.intent = 'resume';
      const result = requests.current.then(async () => {
        if (current.blocked) return false;
        try {
          const value = await api<T & Checkpoint>(path, {
            keepalive: !!handoff,
            headers: handoff ? { 'X-Wildstring-Handoff': handoff } : undefined,
            method: 'PUT',
            body: JSON.stringify({
              ...fields,
              completed,
              session_id: current.id,
              device_id: bookDeviceId(),
              base_version: current.version,
              sequence,
              intent,
            }),
          });
          current.version = value.version;
          onCommit?.(value);
          const point = value as { chapter_index?: number; spine_index?: number };
          const key = `${path}/${point.chapter_index ?? point.spine_index}`;
          if (key !== savedChapter.current || completed) {
            savedChapter.current = key;
            window.dispatchEvent(new CustomEvent('book-chapter-saved', { detail: path }));
          }
          if (session.current === current) {
            setError((previous) => (previous?.kind === 'save' ? null : previous));
            onSaved?.();
          }
          return true;
        } catch (cause) {
          const conflict = cause instanceof ApiError && cause.status === 409;
          if (conflict) current.blocked = true;
          if (session.current === current) {
            setError({ kind: conflict ? 'conflict' : 'save', message: (cause as Error).message });
          }
          return false;
        }
      });
      requests.current = result.then(
        () => undefined,
        () => undefined,
      );
      return result;
    },
    [path],
  );
  return {
    save,
    error,
    ready: !path || settledKey === requestKey,
    started: () => session.current.version > 0 || session.current.sequence > 0,
    retry: () => {
      retryIntent.current = session.current.blocked ? 'resume' : session.current.intent;
      setAttempt((value) => value + 1);
    },
  };
}

export interface AudioChapter {
  chapter_index: number;
  file_index: number;
  title: string;
  duration_ms: number;
  start_file_ms: number;
  start_book_ms: number;
  end_file_ms: number;
  section_title: string | null;
  hidden: boolean;
}

export interface AudioManifest {
  total_duration_ms: number;
  chapters: AudioChapter[];
  files: {
    file_index: number;
    relative_name: string;
    duration_ms: number;
    codec: string | null;
    file_size: number;
    start_book_ms: number;
  }[];
}

export function audioRemainingMs(chapters: AudioChapter[], index: number, positionMs: number) {
  const current = chapters[index];
  return (
    (current ? Math.max(0, current.duration_ms - positionMs) : 0) +
    chapters.reduce(
      (sum, chapter) =>
        chapter.chapter_index > index && !chapter.hidden ? sum + chapter.duration_ms : sum,
      0,
    )
  );
}

interface AudioAlignment {
  position: number;
  onAligned?: (previous: Listening) => void;
}

export type BookHandoff = { book: Book; manifest: AudioManifest; progress: Listening & Checkpoint };
export interface BookAudioSession {
  restorePaused: (saved: BookHandoff) => void;
  pendingPlay: () => boolean;
  cast: CastController;
  canSeek: boolean;
  book: Book | null;
  savedProgress: { bookId: string; progress: NonNullable<Book['listening_progress']> } | null;
  chapters: AudioChapter[] | null;
  current: AudioChapter | undefined;
  audioReady: boolean;
  buffering: boolean;
  streamFailed: boolean;
  index: number;
  rate: number;
  timer: number;
  seriesAutoplay: boolean;
  hasSeries: boolean;
  wholeBook: boolean;
  setWholeBook: (enabled: boolean) => void;
  playing: boolean;
  positionMs: PositionSource;
  error: string;
  audio: RefObject<HTMLAudioElement | null>;
  open: (
    nextBook: Book,
    autoplayNow?: boolean,
    targetChapterIndex?: number,
    align?: AudioAlignment,
  ) => void;
  discard: () => void;
  choose: (next: number, play?: boolean, position?: number) => void;
  seekBy: (seconds: number) => void;
  seekToChapterMs: (chapterMs: number) => void;
  togglePlay: () => void;
  setRate: (rate: number) => void;
  setTimer: (minutes: number) => void;
  setSeriesAutoplay: (enabled: boolean) => void;
  refreshChapters: (bookId: string, manifest: AudioManifest, structural?: boolean) => void;
  next: () => void;

  streamRevision: number;
  bindHandlers: {
    onLoadStart: () => void;
    onWaiting: () => void;
    onCanPlay: () => void;
    onError: () => void;
    onLoadedMetadata: () => void;
    onPlay: () => void;
    onPause: () => void;
    onSeeked: () => void;
    onEnded: () => void;
    onTimeUpdate: () => void;
  };
}

export function useBookAudioSession({
  activeBookId,
  setActiveBookId,
  onNotice,
  cast,
  activeElsewhere,
  onPlay,
  userId,
  volume,
}: {
  activeBookId: string | null;
  setActiveBookId: (id: string | null) => void;
  onNotice: (message: string) => void;
  cast: CastController;
  activeElsewhere: boolean;
  onPlay: () => void;
  userId: string;
  volume: number;
}): BookAudioSession {
  const audio = useRef<HTMLAudioElement>(null);
  const [book, setBook] = useState<Book | null>(null);
  const [handoff, setHandoff] = useState<(BookHandoff & { revision: number }) | null>(null);
  const [savedProgress, setSavedProgress] = useState<BookAudioSession['savedProgress']>(null);
  const [chapters, setChapters] = useState<AudioChapter[] | null>(null);
  const [index, setIndex] = useState(0);
  const [rate, setRate] = useState(1);
  const [timer, setTimer] = useState(0);
  const [wholeBook, setWholeBook] = useState(false);
  const [seriesAutoplay, setSeriesAutoplayState] = useState(() => readSeriesAutoplay());
  const seriesAutoplayRef = useRef(seriesAutoplay);
  seriesAutoplayRef.current = seriesAutoplay;
  const { t } = useTranslation();
  const [streamState, setStreamState] = useState<'loading' | 'ready' | 'failed' | 'unseekable'>(
    'loading',
  );
  const [localPlaying, setPlaying] = useState(false);
  const [localMs] = useState(() => playbackPosition(0));
  const setPositionMs = localMs.set;
  const [error, setError] = useState('');
  const [manualStart, setManualStart] = useState(false);
  const [restartRevision, restartAudio] = useState(0);
  const [streamRevision, setStreamRevision] = useState(0);
  // Keep the chapter-relative bookmark until the decoder confirms the file position.
  const restore = useRef<number | null>(0);
  const restoreAttempts = useRef(0);
  const touched = useRef(false);
  const autoplay = useRef(false);
  const sessionGen = useRef(0);
  const sessionBookId = useRef<string | null>(null);
  const continuing = useRef(false);
  const pendingChapter = useRef<number | null>(null);
  const alignment = useRef<
    (AudioAlignment & { bookId: string; index: number; previous?: Listening }) | null
  >(null);
  const volumeRef = useRef(volume);
  volumeRef.current = volume;
  const prevElsewhere = useRef(activeElsewhere);
  const lastSavedAt = useRef(0);
  const current = chapters?.[index];
  const nextIndex = chapters?.find(
    (chapter) => chapter.chapter_index > index && !chapter.hidden,
  )?.chapter_index;
  const prefix = book ? `/books/${book.id}` : '';
  const casting = cast.activeTargetId !== null;
  const trackId = book && current ? `book_ch_${book.id}_${current.chapter_index}` : '';
  const sentChapter = useRef('');
  const [boundChapter, setBoundChapter] = useState('');
  const pauseOnCast = useRef(false);
  const remote =
    casting && boundChapter === trackId && cast.activeState?.track_id === trackId
      ? cast.activeState
      : null;
  const playing = casting
    ? remote?.state === 'playing' || remote?.state === 'buffering'
    : localPlaying;
  const remoteDuration = remote && current ? current.duration_ms : null;
  const positionMs = useMemo<PositionSource>(
    () =>
      remoteDuration === null
        ? localMs
        : {
            subscribe: cast.position.subscribe,
            read: () => Math.min(remoteDuration, Math.round(cast.position.read() * 1000)),
          },
    [cast.position, localMs, remoteDuration],
  );
  const streamFailed =
    !casting && !!current && (streamState === 'failed' || streamState === 'unseekable');
  const canSeek = !casting || !!cast.activeDevice?.capabilities.can_seek;
  const playbackRate = casting ? 1 : rate;

  const checkpoint = useCheckpoint<Listening>(
    prefix ? `${prefix}/listening-progress` : '',
    (value) => {
      const target = alignment.current;
      if (target?.onAligned && target.bookId === book?.id) {
        target.previous = value;
        setRate(value.playback_rate);
      } else if (!touched.current && pendingChapter.current === null) {
        restore.current = value.version ? value.chapter_position_ms : 0;
        setPositionMs(restore.current);
        setIndex((previous) => (value.version ? value.chapter_index : previous));
        if (value.version) setRate(value.playback_rate);
      }
    },
    book?.listening_progress?.completed ? 'restart' : 'resume',
    restartRevision,
    (saved) => {
      if (!book || saved.updated_at === undefined) return;
      const chapter = chapters?.[saved.chapter_index];
      const total =
        book.audiobook_summary?.total_duration_ms ??
        chapters?.reduce((sum, item) => sum + item.duration_ms, 0) ??
        0;
      const position =
        saved.book_position_ms ?? (chapter?.start_book_ms ?? 0) + saved.chapter_position_ms;
      setSavedProgress({
        bookId: book.id,
        progress: {
          chapter_index: saved.chapter_index,
          chapter_title: chapter?.title ?? null,
          chapter_position_ms: saved.chapter_position_ms,
          book_position_ms: position,
          total_duration_ms: total,
          overall_ratio: total > 0 ? Math.min(1, position / total) : 0,
          completed: Boolean(saved.completed),
          playback_rate: saved.playback_rate,
          updated_at: saved.updated_at,
        },
      });
    },
    handoff?.revision === restartRevision ? handoff.progress : undefined,
  );

  useEffect(() => {
    const target = alignment.current;
    if (
      !target ||
      target.bookId !== book?.id ||
      target.index !== current?.chapter_index ||
      !checkpoint.ready ||
      checkpoint.error
    )
      return;
    alignment.current = null;
    checkpoint.save(
      {
        chapter_index: target.index,
        chapter_position_ms: target.position,
        playback_rate: playbackRate,
      },
      false,
      () => {
        if (target.previous) target.onAligned?.(target.previous);
      },
    );
  }, [book?.id, current?.chapter_index, checkpoint, playbackRate]);

  const setSeriesAutoplay = useCallback((enabled: boolean) => {
    seriesAutoplayRef.current = enabled;
    setSeriesAutoplayState(enabled);
    writePreference(BOOK_SERIES_AUTOPLAY_KEY, enabled ? '1' : '0');
  }, []);

  useEffect(() => {
    const sync = () => setSeriesAutoplayState(readSeriesAutoplay());
    sync();
    window.addEventListener(preferencesChanged, sync);
    window.addEventListener('storage', sync);
    return () => {
      window.removeEventListener(preferencesChanged, sync);
      window.removeEventListener('storage', sync);
    };
  }, [userId]);

  useEffect(() => {
    sessionGen.current += 1;
    sessionBookId.current = null;
    sentChapter.current = '';
    setBoundChapter('');
    continuing.current = false;
    touched.current = false;
    audio.current?.pause();
    setPlaying(false);
    setTimer(0);
    setManualStart(false);
    setHandoff(null);
    setBook(null);
    setSavedProgress(null);
    setChapters(null);
  }, [userId]);

  useEffect(() => {
    setChapters(null);
    setStreamState('loading');
    setIndex(0);
    setRate(1);
    setPositionMs(0);
    setError('');
    setPlaying(false);
    setManualStart(false);
    restore.current = 0;
    touched.current = false;
    if (!prefix) {
      pendingChapter.current = null;
      return;
    }
    const request = new AbortController();
    const manifest = handoff
      ? Promise.resolve(handoff.manifest)
      : api<AudioManifest>(prefix + '/audiobook', { signal: request.signal });
    void manifest
      .then((value) => {
        if (request.signal.aborted) return;
        setChapters(value.chapters);
        if (pendingChapter.current !== null && value.chapters?.[pendingChapter.current]) {
          restore.current =
            alignment.current?.bookId === book?.id ? (alignment.current?.position ?? 0) : 0;
          touched.current = true;
          setManualStart(true);
          setPositionMs(restore.current);
          setIndex(pendingChapter.current);
          pendingChapter.current = null;
        } else if (value.chapters.length > 0) {
          setIndex((prev) => Math.min(prev, value.chapters.length - 1));
        }
      })
      .catch((cause: Error) => {
        if (!request.signal.aborted) setError(cause.message);
      });
    return () => request.abort();
  }, [prefix, handoff]);

  useEffect(() => {
    if (audio.current) audio.current.playbackRate = rate;
  }, [rate]);

  useEffect(() => {
    if (audio.current) audio.current.volume = volume;
  }, [volume]);

  const readPosition = () =>
    current && restore.current === null && audio.current?.readyState
      ? Math.max(0, Math.round(audio.current.currentTime * 1000 - current.start_file_ms))
      : positionMs.read();

  const save = (completed = false, ms = readPosition(), event = 'seek'): Promise<boolean> => {
    if (
      !current ||
      !touched.current ||
      sessionBookId.current !== book?.id ||
      (!casting && restore.current !== null)
    )
      return Promise.resolve(false);
    return checkpoint.save(
      {
        chapter_index: index,
        chapter_position_ms: completed ? current.duration_ms : ms,
        playback_rate: playbackRate,
      },
      completed,
      undefined,
      casting || playbackSyncMode(userId) === 'off' ? 'off' : completed ? 'ended' : event,
    );
  };

  const saveOnLeave = useEffectEvent(() => {
    if (audio.current?.paused === false) void save(false, readPosition(), 'paused');
  });
  useEffect(() => {
    const leave = () => saveOnLeave();
    window.addEventListener('pagehide', leave);
    return () => window.removeEventListener('pagehide', leave);
  }, []);

  const pause = useRef<() => void>(() => {});
  pause.current = () => {
    autoplay.current = false;
    releaseAudioFocus('audiobook');
    if (remote && current && playing) {
      void cast.bookCommand('pause', trackId, positionMs.read(), current.duration_ms);
    } else {
      audio.current?.pause();
    }
  };
  useEffect(() => {
    if (!timer) return;
    const timeout = window.setTimeout(() => {
      pause.current();
      setTimer(0);
    }, timer * 60_000);
    return () => window.clearTimeout(timeout);
  }, [timer]);

  const close = (saveProgress = true, stop = true) => {
    if (saveProgress) void save();
    if (
      stop &&
      casting &&
      (sentChapter.current || cast.activeState?.track_id?.startsWith('book_ch_'))
    )
      void cast.selectBookOutput(null);
    sentChapter.current = '';
    setBoundChapter('');
    sessionGen.current += 1;
    sessionBookId.current = null;
    continuing.current = false;
    touched.current = false;
    audio.current?.pause();
    releaseAudioFocus('audiobook');
    pendingChapter.current = null;
    alignment.current = null;
    autoplay.current = false;
    restore.current = 0;
    lastSavedAt.current = 0;
    setManualStart(false);
    setPlaying(false);
    setPositionMs(0);
    setIndex(0);
    setError('');
    setTimer(0);
    setHandoff(null);
    setActiveBookId(null);
    setBook(null);
    setChapters(null);
  };

  useEffect(() => {
    const rising = activeElsewhere && !prevElsewhere.current;
    prevElsewhere.current = activeElsewhere;
    const replaced = boundChapter && cast.remoteQueue && !remote;
    if (book && (rising || replaced)) close(true, false);
  }, [activeElsewhere, book, close, cast.remoteQueue, remote, boundChapter]);

  const playAudio = useCallback(() => {
    claimAudioFocus('audiobook', () => pause.current());
    setError('');
    void audio.current?.play().catch((cause: Error) => {
      if (cause.name !== 'AbortError' && !audio.current?.error) setError(cause.message);
    });
  }, []);

  const playChapter = async (chapter: AudioChapter, ms: number, paused = false) => {
    if (!book) return;
    const id = `book_ch_${book.id}_${chapter.chapter_index}`;
    setBoundChapter('');
    sentChapter.current = id;
    touched.current = true;
    setPositionMs(ms);
    onPlay();
    const started = await cast.bookCommand('play_queue', id, ms, chapter.duration_ms);
    if (!started || sentChapter.current !== id) return;
    setBoundChapter(id);
    if (paused) await cast.bookCommand('pause', id, ms, chapter.duration_ms);
  };

  function finishRestore() {
    const element = audio.current;
    if (
      !element ||
      !current ||
      sessionBookId.current !== book?.id ||
      !element.readyState ||
      element.seeking
    )
      return;
    if (restore.current !== null) {
      const target = current.start_file_ms + restore.current;
      const atTarget = () => Math.abs(element.currentTime * 1000 - target) < 100;
      if (!atTarget() && restoreAttempts.current < 2) {
        restoreAttempts.current++;
        element.currentTime = target / 1000;
        if (element.seeking) return;
        // Metadata may precede the seekable range. Give canplay one more attempt.
        if (!atTarget() && restoreAttempts.current === 1) return;
      }
      if (!atTarget()) {
        autoplay.current = false;
        setStreamState('unseekable');
        return;
      }
      restore.current = null;
      if (touched.current && !autoplay.current && element.paused) void save();
    }
    setStreamState('ready');
    if (autoplay.current) {
      autoplay.current = false;
      onPlay();
      playAudio();
    }
  }

  const togglePlay = () => {
    if (playing || (!casting && (autoplay.current || audio.current?.paused === false))) {
      pause.current();
    } else if (casting && current) {
      if (remote?.state === 'paused') {
        claimAudioFocus('audiobook', () => pause.current());
        onPlay();
        void cast.bookCommand('resume', trackId, positionMs.read(), current.duration_ms);
      } else {
        claimAudioFocus('audiobook', () => pause.current());
        playChapter(current, positionMs.read() >= current.duration_ms ? 0 : positionMs.read());
      }
    } else {
      autoplay.current = true;
      // A click while the progress request is in flight must not claim chapter zero.
      if (!audioReady) {
        if (checkpoint.error?.kind === 'load') checkpoint.retry();
        return;
      }
      if (streamFailed) {
        restore.current = positionMs.read();
        setStreamState('loading');
        audio.current?.load();
      } else if (audio.current?.readyState) {
        if (!touched.current && restore.current === null) {
          restore.current = positionMs.read();
          restoreAttempts.current = 0;
        }
        finishRestore();
      }
    }
  };

  const choose = (next: number, play = false, position = 0, recordPrevious = true) => {
    if (!chapters?.[next]) return;
    continuing.current = false;
    if (play && !casting) onPlay();
    if (recordPrevious) save();
    restore.current = position;
    touched.current = true;
    setManualStart(true);
    autoplay.current = play;
    setPositionMs(position);
    setError('');
    if (casting) {
      autoplay.current = false;
      if (play || remote) void playChapter(chapters[next], position, !play);
    } else if (chapters[next].file_index !== current?.file_index || streamFailed) {
      setPlaying(false);
      setStreamState('loading');
      if (chapters[next].file_index === current?.file_index) audio.current?.load();
    } else if (audio.current?.readyState) {
      restore.current = null;
      audio.current.currentTime = (chapters[next].start_file_ms + position) / 1000;
      if (play) {
        autoplay.current = false;
        playAudio();
      }
    }
    setIndex(next);
  };

  const open = (
    nextBook: Book,
    autoplayNow = false,
    targetChapterIndex?: number,
    align?: AudioAlignment,
    recordPrevious = true,
    paused?: BookHandoff,
  ) => {
    setActiveBookId(nextBook.id);
    if (autoplayNow || activeElsewhere) onPlay();
    if (!paused && book?.id === nextBook.id) {
      sessionBookId.current = nextBook.id;
      const restarting =
        autoplayNow && targetChapterIndex === 0 && nextBook.listening_progress?.completed;
      if (restarting) {
        setBook(nextBook);
        restartAudio((revision) => revision + 1);
      }
      if (targetChapterIndex !== undefined && chapters?.[targetChapterIndex]) {
        const previous = {
          chapter_index: index,
          chapter_position_ms: positionMs.read(),
          playback_rate: rate,
        };
        if (align)
          alignment.current = {
            bookId: nextBook.id,
            index: targetChapterIndex,
            previous,
            ...align,
          };
        choose(
          targetChapterIndex,
          autoplayNow || Boolean(align && playing),
          align?.position,
          !restarting,
        );
        if (targetChapterIndex === index && align && checkpoint.ready && !checkpoint.error) {
          alignment.current = null;
          checkpoint.save(
            {
              chapter_index: index,
              chapter_position_ms: align.position,
              playback_rate: playbackRate,
            },
            false,
            () => align.onAligned?.(previous),
          );
        }
      } else if (autoplayNow) {
        togglePlay();
      }
      return;
    }
    if (recordPrevious) void save();
    if (remote && current && !autoplayNow) {
      void cast.bookCommand('stop', trackId, positionMs.read(), current.duration_ms);
    }
    sentChapter.current = '';
    setBoundChapter('');
    sessionGen.current += 1;
    sessionBookId.current = nextBook.id;
    continuing.current = false;
    touched.current = false;
    autoplay.current = autoplayNow;
    pendingChapter.current = targetChapterIndex ?? null;
    alignment.current =
      targetChapterIndex !== undefined && align
        ? { bookId: nextBook.id, index: targetChapterIndex, ...align }
        : null;
    restore.current = 0;
    lastSavedAt.current = 0;
    audio.current?.pause();
    setPlaying(false);
    setManualStart(false);
    setChapters(null);
    setIndex(0);
    setPositionMs(0);
    setError('');
    setHandoff(paused ? { ...paused, revision: restartRevision + 1 } : null);
    setBook(nextBook);
    if (paused) {
      setTimer(0);
      restartAudio((revision) => revision + 1);
      setStreamRevision((revision) => revision + 1);
    }
  };

  useEffect(() => {
    if (!activeBookId || book) return;
    if (activeElsewhere) {
      setActiveBookId(null);
      return;
    }
    const request = new AbortController();
    void api<Book>('/books/' + encodeURIComponent(activeBookId), { signal: request.signal })
      .then((saved) => {
        if (request.signal.aborted) return;
        if (saved.has_audiobook && !saved.listening_progress?.completed) open(saved);
        else setActiveBookId(null);
      })
      .catch((cause: Error) => {
        if (request.signal.aborted) return;
        if (cause instanceof ApiError && [403, 404].includes(cause.status)) setActiveBookId(null);
        onNotice(t('bookshelf.audioRestoreFailed'));
      });
    return () => request.abort();
  }, [activeBookId, book, activeElsewhere]);

  const seekToChapterMs = (chapterMs: number) => {
    if (!current || !canSeek) return;
    touched.current = true;
    const clamped = Math.max(0, Math.min(current.duration_ms, chapterMs));
    if (remote) {
      void cast.bookCommand('seek', trackId, clamped, current.duration_ms).then((ok) => {
        if (ok && remote.state !== 'paused' && sentChapter.current === trackId)
          void save(false, clamped);
      });
    } else {
      if (!audio.current?.readyState || restore.current !== null) {
        restore.current = clamped;
        restoreAttempts.current = 0;
        finishRestore();
      } else audio.current.currentTime = (current.start_file_ms + clamped) / 1000;
      setPositionMs(clamped);
    }
  };

  const refreshChapters = (bookId: string, manifest: AudioManifest, structural = false) => {
    if (book?.id !== bookId) return;
    if (structural) {
      autoplay.current = playing;
      if (remote && current)
        void cast.bookCommand('stop', trackId, positionMs.read(), current.duration_ms);
      sentChapter.current = '';
      setBoundChapter('');
      touched.current = false;
      audio.current?.pause();
      setManualStart(false);
      setPlaying(false);
      setPositionMs(0);
      setIndex(0);
      restartAudio((revision) => revision + 1);
      setStreamRevision((revision) => revision + 1);
    }
    setChapters(manifest.chapters);
  };

  const findNextSeriesBook = async (currentBook: Book): Promise<Book | null> => {
    const seriesName = currentBook.series_name?.trim();
    if (!seriesName || typeof currentBook.series_index !== 'number') return null;
    const candidates: Book[] = [];
    for (let offset = 0; ; offset += 100) {
      const query = new URLSearchParams({
        series_name: seriesName,
        library_id: currentBook.library_id,
        format: 'audiobook',
        limit: '100',
        offset: String(offset),
      });
      const page = await api<{ items: Book[]; has_more: boolean }>(`/books?${query.toString()}`);
      candidates.push(...page.items);
      if (!page.has_more || page.items.length === 0) break;
    }
    return selectNextSeriesAudiobook(currentBook, candidates);
  };

  const advance = async (ended: boolean) => {
    if (nextIndex !== undefined) {
      if (ended && current) void save(false, current.duration_ms);
      choose(nextIndex, ended || playing, 0, !ended);
      return;
    }
    if (!current) return;
    const activeGen = sessionGen.current;
    const finishedBook = book;
    const canContinue =
      ended &&
      seriesAutoplayRef.current &&
      Boolean(finishedBook?.series_name?.trim()) &&
      typeof finishedBook?.series_index === 'number';
    const completionSave = save(true);
    if (remote && !ended) {
      sentChapter.current = '';
      setBoundChapter('');
      void cast.bookCommand('stop', trackId, positionMs.read(), current.duration_ms);
    }
    // Clear touched before pausing/clamping so late pause/seeked events do not overwrite completed=true.
    touched.current = false;
    if (audio.current) {
      audio.current.currentTime = current.end_file_ms / 1000;
      audio.current.pause();
    }
    setPositionMs(current.duration_ms);
    setPlaying(false);
    if (!canContinue || !finishedBook || continuing.current) return;
    continuing.current = true;
    try {
      const saved = await completionSave;
      if (sessionGen.current !== activeGen || !saved) return;
      const nextBook = await findNextSeriesBook(finishedBook);
      if (sessionGen.current !== activeGen || !seriesAutoplayRef.current || !nextBook) return;
      open(
        nextBook,
        true,
        nextBook.listening_progress?.completed ? 0 : undefined,
        undefined,
        false,
      );
    } catch {
      // Stop quietly when series lookup fails at book completion.
    } finally {
      if (sessionGen.current === activeGen) {
        continuing.current = false;
      }
    }
  };

  const audioReady = Boolean(chapters && current && (checkpoint.ready || manualStart));

  const selectOutput = async (device: CastDevice | null) => {
    if (cast.activeTargetId === (device?.target_id ?? null)) return;
    const ms = readPosition();
    if (current) {
      void save(false, ms);
      restore.current = ms;
      setPositionMs(ms);
      pauseOnCast.current = !!device && !playing;
      autoplay.current = !!device || playing;
      audio.current?.pause();
    }
    await cast.selectBookOutput(device);
  };

  useEffect(() => {
    if (!casting) {
      sentChapter.current = '';
      setBoundChapter('');
      return;
    }
    if (!audioReady || !current || !autoplay.current || !cast.activeDevice) return;
    autoplay.current = false;
    void playChapter(current, restore.current ?? positionMs.read(), pauseOnCast.current);
    pauseOnCast.current = false;
  }, [cast.activeTargetId, audioReady, trackId]);

  useEffect(() => {
    if (!remote || !current || sentChapter.current !== trackId) return;
    const ms = Math.min(remote.position_ms, current.duration_ms);
    setPositionMs(ms);
    if (remote.state === 'stopped' && remote.stop_reason === 'ended') {
      sentChapter.current = '';
      setBoundChapter('');
      void advance(true);
    } else if (
      remote.state === 'paused' ||
      (remote.state === 'playing' && Date.now() - lastSavedAt.current > 10_000)
    ) {
      lastSavedAt.current = Date.now();
      void save(false, ms);
    }
  }, [remote, checkpoint.ready]);

  return {
    cast: { ...cast, selectLocal: () => selectOutput(null), selectDevice: selectOutput },
    canSeek,
    book,
    savedProgress,
    chapters,
    current,
    audioReady,
    index,
    rate: playbackRate,
    timer,
    seriesAutoplay,
    hasSeries: Boolean(book?.series_name?.trim()) && typeof book?.series_index === 'number',
    wholeBook,
    setWholeBook,
    playing,
    positionMs,
    buffering: casting
      ? remote?.state === 'buffering'
      : !error && !checkpoint.error && (!audioReady || streamState === 'loading'),
    streamFailed,
    error: streamFailed
      ? t(streamState === 'unseekable' ? 'bookshelf.audioSeekFailed' : 'bookshelf.audioLoadFailed')
      : error || checkpoint.error?.message || cast.error,
    audio,
    open,
    pendingPlay: () => autoplay.current || audio.current?.paused === false,
    restorePaused: (saved) => open(saved.book, false, undefined, undefined, false, saved),
    discard: () => close(false),
    choose,
    seekBy: (seconds) => seekToChapterMs(readPosition() + seconds * 1000),
    seekToChapterMs,
    togglePlay,
    setRate,
    setTimer,
    setSeriesAutoplay,
    refreshChapters,
    next: () => void advance(false),

    streamRevision,
    bindHandlers: {
      onLoadStart: () => setStreamState('loading'),
      onWaiting: () => setStreamState('loading'),
      onCanPlay: finishRestore,
      onError: () => {
        autoplay.current = false;
        setPlaying(false);
        setStreamState('failed');
      },
      onLoadedMetadata: () => {
        if (sessionBookId.current !== book?.id || !audio.current || !current) return;
        audio.current.playbackRate = rate;
        audio.current.volume = volumeRef.current;
        restore.current ??= positionMs.read();
        restoreAttempts.current = 0;
        finishRestore();
      },
      onPlay: () => {
        if (sessionBookId.current !== book?.id) return;
        claimAudioFocus('audiobook', () => pause.current());
        touched.current = true;
        setPlaying(true);
        lastSavedAt.current = Date.now();
        void save(false, readPosition(), 'playing');
        onPlay();
      },
      onPause: () => {
        if (sessionBookId.current !== book?.id) return;
        releaseAudioFocus('audiobook');
        setPlaying(false);
        void save(false, readPosition(), audio.current?.ended ? 'ended' : 'paused');
      },
      onSeeked: () => {
        if (sessionBookId.current !== book?.id) return;
        if (restore.current !== null || autoplay.current) {
          finishRestore();
          return;
        }
        void save();
      },
      onEnded: () => {
        if (sessionBookId.current !== book?.id) return;
        void advance(true);
      },
      onTimeUpdate: () => {
        if (
          sessionBookId.current !== book?.id ||
          !audio.current?.readyState ||
          !current ||
          restore.current !== null ||
          (!touched.current && audio.current.paused)
        )
          return;
        const ms = Math.max(
          0,
          Math.round(audio.current.currentTime * 1000 - current.start_file_ms),
        );
        setPositionMs(ms);
        if (
          !audio.current.paused &&
          chapters?.[index + 1]?.file_index === current.file_index &&
          ms >= current.duration_ms
        ) {
          void advance(true);
        } else if (Date.now() - lastSavedAt.current > 10_000) {
          lastSavedAt.current = Date.now();
          void save();
        }
      },
    },
  };
}

export function BookAudioElement({ session }: { session: BookAudioSession }) {
  if (!session.book || session.cast.activeTargetId) return null;
  const src =
    session.audioReady && session.current
      ? `/api/v1/books/${session.book.id}/audiobook/files/${session.current.file_index}/stream${session.streamRevision ? `?revision=${session.streamRevision}` : ''}`
      : undefined;
  return (
    <audio
      ref={session.audio}
      title={session.current?.title ?? session.book.title}
      preload="metadata"
      src={src}
      {...session.bindHandlers}
    />
  );
}

export function BookAudio({
  book,
  session,
  expanded = false,
}: {
  book: Book;
  session: BookAudioSession;
  expanded?: boolean;
}) {
  const { t } = useTranslation();
  const positionMs = usePlaybackPosition(session.positionMs);
  const openedBookId = useRef<string | null>(null);

  useEffect(() => {
    if (openedBookId.current === book.id) return;
    openedBookId.current = book.id;
    if (session.book?.id !== book.id) {
      session.open(book);
    }
  }, [book, session]);

  const current = session.book?.id === book.id ? session.current : undefined;
  const chapters = session.book?.id === book.id ? session.chapters : null;
  if (session.book && session.book.id !== book.id && openedBookId.current === book.id) {
    return null;
  }
  if (!current || !session.audioReady) {
    if (session.error) return <p role="alert">{session.error}</p>;
    return (
      <LoadingPlaceholder as="p" role="status">
        {t('bookshelf.loading')}
      </LoadingPlaceholder>
    );
  }
  let previous = session.index - 1;
  while (previous >= 0 && chapters?.[previous]?.hidden) previous--;
  const skip = (control: Element, seconds: number) => {
    if (session.canSeek) session.seekBy(seconds);
    else castHint(control, t('cast.noSeek'));
  };
  return (
    <section className="book-audio">
      <ControlRow className="book-audio-transport-buttons">
        <button
          type="button"
          className="book-skip-pill tnum"
          aria-disabled={!session.canSeek}
          onClick={(event) => skip(event.currentTarget, -15)}
        >
          -15s
        </button>
        <button
          type="button"
          className="primary book-play-pill"
          aria-busy={session.buffering}
          aria-pressed={session.playing}
          onClick={session.togglePlay}
        >
          {t(
            session.buffering
              ? 'bookshelf.loading'
              : session.playing
                ? 'bookshelf.pause'
                : 'bookshelf.play',
          )}
        </button>
        <button
          type="button"
          className="book-skip-pill tnum"
          aria-disabled={!session.canSeek}
          onClick={(event) => skip(event.currentTarget, 30)}
        >
          +30s
        </button>
      </ControlRow>
      <BookTimeline session={session} positionMs={positionMs} reader={!expanded} />
      <div className="book-audio-bar-options">
        <div className="book-chapter-navigation">
          {!expanded && chapters && (
            <AudioChapterDrawer
              bookId={book.id}
              positionMs={positionMs}
              chapters={chapters}
              currentIndex={session.index}
              onChoose={(index, position) => session.choose(index, true, position)}
            />
          )}
          {expanded && (
            <button
              type="button"
              disabled={previous < 0}
              onClick={() => session.choose(previous, session.playing)}
            >
              {t('bookshelf.prevChapter')}
            </button>
          )}
          <span className="muted tnum">
            {t('bookshelf.timeRemaining', {
              time: time(
                audioRemainingMs(session.chapters ?? [], session.index, positionMs) / 1000,
              ),
            })}
          </span>
          <button
            type="button"
            disabled={session.index >= (chapters?.length ?? 0) - 1}
            onClick={session.next}
          >
            {t('bookshelf.nextChapter')}
          </button>
        </div>
        <div className="book-playback-settings">
          <CastOutputControl cast={session.cast} />
          {session.cast.activeTargetId ? (
            <CastFixedRate label={t('bookshelf.speed')} />
          ) : (
            <Select
              aria-label={t('bookshelf.speed')}
              value={String(session.rate)}
              onValueChange={(selectedValue) => session.setRate(Number(selectedValue))}
              items={[0.75, 1, 1.25, 1.5, 1.75, 2, 2.5].map((value) => ({
                value: String(value),
                label: `${value}×`,
              }))}
            />
          )}
          <Select
            aria-label={t('bookshelf.sleep')}
            value={String(session.timer)}
            onValueChange={(selectedValue) => session.setTimer(Number(selectedValue))}
            items={[
              { value: String(0), label: t('bookshelf.sleep') },
              ...[15, 30, 45, 60].map((minutes) => ({
                value: String(minutes),
                label: t('bookshelf.minutes', { minutes }),
              })),
            ]}
          />
          {session.hasSeries && (
            <label className="book-series-autoplay-toggle">
              <input
                type="checkbox"
                checked={session.seriesAutoplay}
                onChange={(event) => session.setSeriesAutoplay(event.target.checked)}
              />
              <span>{t('bookshelf.seriesAutoplay')}</span>
            </label>
          )}
        </div>
      </div>
      {session.error && (
        <div className="book-audio-error" role="alert">
          {session.error}
          {session.streamFailed && (
            <button type="button" onClick={session.togglePlay}>
              {t('bookshelf.retry')}
            </button>
          )}
        </div>
      )}
    </section>
  );
}

export function readingBookId() {
  return /^\/books\/([a-zA-Z0-9_-]+)\/read\/?$/.exec(window.location.pathname)?.[1];
}
