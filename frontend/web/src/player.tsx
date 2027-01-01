import { ActionPopover } from './ui/overlays';
import { ControlRow, Select } from './ui/controls';
import { playbackSyncMode } from './sync-mode';
import { AudioChapterDrawer } from './book-chapter-list';
import { trackUnavailableReason } from './api';
import { hints } from './help-content';
import {
  type CSSProperties,
  type ReactNode,
  lazy,
  Suspense,
  useEffect,
  useEffectEvent,
  useId,
  useMemo,
  useRef,
  useState,
} from 'react';
import { useTranslation } from 'react-i18next';
import i18n from './i18n';
import type { Book, BookAudioSession } from './book-session';
import { BookTimeline } from './book-timeline';
import {
  api,
  eventId,
  artist,
  errorCodeMessage,
  streamUrl,
  time,
  type PlaybackPlan,
  type AlbumCoverUpdate,
  type Track,
} from './api';
import { Artwork } from './ui/artwork';
import { Cover, coverUrl } from './cover';
import { PlaybackGlyph } from './playback-glyph';
import { Icon } from './icons';
import {
  CastOutputControl,
  CastFixedRate,
  castHint,
  restrictedRange,
  VolumeRange,
} from './cast-output';
import { fineVolumeKey } from './shortcuts';
import type { CastController } from './cast';
import { FavoriteButton, type Favorites } from './favorites';
import { ListeningTracker } from './listening';
import { useSeekPreview } from './seek-preview';
import { previewingCut } from './cut-preview';
import {
  PodcastProgressStore,
  episodeId,
  episodeResumeMode,
  refreshEpisodeResumeMode,
  type PodcastProgressEvent,
} from './podcast-progress';
import type { PodcastProgressPrompt } from './podcast-progress-dialog';
import {
  modeNames,
  collectionWindow,
  sameQueueOrder,
  readPlayback,
  savePlayback,
  COLLECTION_LIMIT,
  MUSIC_QUEUE_LIMIT,
  type HeartBatch,
  PLAYBACK_RATES,
  playbackPosition,
  usePlaybackPosition,
  normalizePlaybackRate,
  type PlaybackRate,
  type PlaybackMode,
} from './playback-state';
import {
  offlineAudio,
  usingOfflineAccess,
  offlineTracks,
  removeDownload,
  activeOfflineUserId,
} from './offline';
import type { DailyRecommendation } from './recommendation-types';
import { libraryUser, selectedLibrary } from './library-context';
import type { MusicLibrary } from './music-libraries';
import { GainControls, usePlaybackGain } from './playback-gain';
import type { PodcastPlaybackOrder } from './podcast-track';
import {
  adjacentPodcastEpisode,
  nextPodcastPreview,
  podcastAutoContinues,
  readPodcastPreference,
  savePodcastPreference,
  syncPodcastPreferenceCache,
  defaultPodcastPreference,
  type PodcastPreference,
} from './podcast-continuation';
import {
  getPodcastQueue,
  getQueuePreferences,
  placeQueuedEpisode,
  putPodcastQueue,
  queueConflictVersion,
  resolveQueuedTracks,
  saveShowPlaybackPreference,
  type RemoteQueue,
  type RemoteQueueItem,
} from './podcast-remote';

let nextQueueEntryId = 0;

type QueueEntry = { id: number; track: Track; sourceIndex?: number; search?: boolean };
type MusicCollection = {
  total: number;
  offset: number;
  end: number;
  read: (offset: number, count: number, signal: AbortSignal) => Promise<Track[]>;
};

function createQueueEntries(tracks: Track[], offset?: number): QueueEntry[] {
  return tracks.map((track, index) => ({
    id: ++nextQueueEntryId,
    track,
    sourceIndex: offset === undefined ? undefined : offset + index,
  }));
}

function musicEntries(tracks: Track[], offset: number) {
  return createQueueEntries(tracks, offset).filter(({ track }) => !trackUnavailableReason(track));
}

function heartAfterCollection(total: number, end: number) {
  return total > MUSIC_QUEUE_LIMIT && end === total
    ? { library: selectedLibrary(), recommended: false }
    : null;
}

export type PodcastStartIntent =
  'user_select' | 'device_handoff' | 'active_resume' | 'auto_advance';

export type AutoAdvanceResolution =
  | { valid: true; entries: { id: number; track: Track }[]; index: number }
  | {
      valid: false;
      hasNext: boolean;
      retry: () => Promise<boolean>;
      isOwned?: () => boolean;
      markCompensated?: () => void;
    };

export interface StartOptions {
  intent?: PodcastStartIntent;
  fallbackSeconds?: number;
  podcastLine?: 'show' | 'queue';
  queueEntries?: QueueEntry[];
  skipCompleted?: boolean;
  onAutoAdvanceCompleted?: () => Promise<boolean>;
  resolveAutoAdvance?: () => AutoAdvanceResolution;
  requireLiveQueueEntry?: boolean;
  onStartIntent?: (intent: number) => void;
  onDispatchClaimed?: (dispatchEpoch: number) => void;
}

export function usePlayerVolume(initial = 0.8) {
  const [volume, setVolumeState] = useState(initial);
  const volumeRef = useRef(volume);
  const beforeMute = useRef(volume || 0.8);
  function setVolume(value: number) {
    if (!Number.isFinite(value)) return;
    const clamped = Math.max(0, Math.min(1, Math.round(value * 100) / 100));
    if (clamped > 0) beforeMute.current = clamped;
    volumeRef.current = clamped;
    setVolumeState(clamped);
  }
  return {
    volume,
    setVolume,
    stepVolume: (deltaPercent: number) => {
      const next = Math.max(0, Math.min(100, Math.round(volumeRef.current * 100) + deltaPercent));
      setVolume(next / 100);
    },
    toggleMute: () => setVolume(volumeRef.current === 0 ? beforeMute.current : 0),
  };
}

export function usePlayer(userId: string) {
  const [saved] = useState(() => readPlayback(userId));
  const [activeBookId, setActiveBookId] = useState(saved?.bookId ?? null);
  const [heart, setHeart] = useState<HeartBatch | null>(saved?.heart ?? null);
  const heartRequest = useRef<AbortController | null>(null);
  const collection = useRef<MusicCollection | null>(null);
  const collectionRequest = useRef<{
    controller: AbortController;
    offset: number;
    end: number;
  } | null>(null);
  const [collectionError, setCollectionError] = useState('');
  const [fillingQueue, setFillingQueue] = useState(false);
  const deferredStep = useRef<{
    direction: number;
    automatic: boolean;
    remote?: () => void;
  } | null>(null);
  function cancelCollection() {
    collection.current = null;
    collectionRequest.current?.controller.abort();
    setCollectionError('');
    collectionRequest.current = null;
    deferredStep.current = null;
    setFillingQueue(false);
  }
  useEffect(() => {
    const cancel = () => {
      heartRequest.current?.abort();
      cancelCollection();
    };
    const changeLibrary = () => {
      cancel();
      setHeart(null);
    };
    window.addEventListener('wildstring:library-changed', changeLibrary);
    window.addEventListener('wildstring:library-access-changed', cancel);
    return () => {
      cancel();
      window.removeEventListener('wildstring:library-changed', changeLibrary);
      window.removeEventListener('wildstring:library-access-changed', cancel);
    };
  }, []);
  const [mode, setMode] = useState<PlaybackMode>(saved?.mode || 'sequential');
  const [sleep, setSleep] = useState<number | 'track' | null>(null);
  const [clock, setClock] = useState(Date.now());
  const objectUrl = useRef<string | null>(null);
  const restored = useRef(false);
  const shuffleHistory = useRef<number[]>([]);
  const shuffleBag = useRef<number[]>([]);
  const audio = useRef<HTMLAudioElement>(null);
  const tracker = useRef(new ListeningTracker(userId));
  const [queueEntries, setQueueEntriesState] = useState(() => {
    const entries = createQueueEntries(saved?.tracks ?? []);
    entries.forEach((entry, i) => {
      if (saved?.automatic?.includes(i)) entry.sourceIndex = i;
    });
    return entries;
  });
  const queue = useMemo(() => queueEntries.map((entry) => entry.track), [queueEntries]);
  const [index, setIndexState] = useState(saved?.index ?? -1);
  const accessQueue = useRef({ queue, index, queueEntries });
  accessQueue.current = { queue, index, queueEntries };
  const setQueueEntries = (
    next: typeof queueEntries | ((items: typeof queueEntries) => typeof queueEntries),
    extending = false,
  ) => {
    const previous = accessQueue.current.queueEntries;
    const resolved = typeof next === 'function' ? next(previous) : next;
    // Moving the cursor or refreshing metadata keeps entry IDs. Editing or replacing
    // the queue takes ownership away from the outstanding collection read.
    if (previous !== resolved && !sameQueueOrder(previous, resolved)) {
      if (!extending) cancelCollection();
      // A rolling window changes relative indices but does not replace the surviving entries.
      const remap = (indices: number[]) =>
        indices
          .map((i) => resolved.findIndex((entry) => entry.id === previous[i]?.id))
          .filter((i) => i >= 0);
      shuffleHistory.current = remap(shuffleHistory.current);
      shuffleBag.current = remap(shuffleBag.current);
    }
    accessQueue.current = {
      ...accessQueue.current,
      queueEntries: resolved,
      queue: resolved.map((entry) => entry.track),
    };
    setQueueEntriesState(resolved);
  };
  const setIndex = (next: number) => {
    accessQueue.current = { ...accessQueue.current, index: next };
    setIndexState(next);
  };
  const replaceQueue = (tracks: Track[]) => setQueueEntries(createQueueEntries(tracks));
  const refreshTrack = (track: Track) => {
    setQueueEntries((items) =>
      items.map((item) => (item.track.id === track.id ? { ...item, track } : item)),
    );
  };
  const accessValidated = useRef(false);
  const [playing, setPlaying] = useState(false);
  // The catalog renders independently of the media clock. Only the transport,
  // artwork and timed lyrics subscribe to progress.
  const [position] = useState(() => playbackPosition(saved?.position || 0));
  const [duration, setDuration] = useState(0);
  const volumeControl = usePlayerVolume(saved?.volume);
  const { volume } = volumeControl;
  const [podcastPlaybackRate, setPlaybackRateState] = useState<PlaybackRate>(
    normalizePlaybackRate(saved?.playbackRate),
  );
  const playbackRateRef = useRef<PlaybackRate>(podcastPlaybackRate);
  const [error, setError] = useState('');
  useEffect(() => {
    const recheck = () => {
      void api<MusicLibrary[]>('/libraries')
        .then(async (libraries) => {
          if (libraryUser() !== userId) return;
          const { queue, index, queueEntries } = accessQueue.current;
          const allowed = new Set(libraries.map((library) => library.id));
          const permitted = (track: Track) =>
            !!track.podcast_id || (!!track.library_id && allowed.has(track.library_id));
          const filtered = queueEntries.filter((item) => permitted(item.track));
          const active = queueEntries[index];
          if (filtered.length !== queue.length) {
            if (active && !permitted(active.track)) {
              sourceRequest.current?.abort();
              loading.current = false;
              desiredPlay.current = false;
              setBuffering(false);
              audio.current?.pause();
              setPlaying(false);
            }
            setQueueEntries(filtered);
            setIndex(active ? filtered.indexOf(active) : -1);
          }
          if (activeOfflineUserId() !== userId) return;
          const records = await offlineTracks();
          for (const item of records) {
            if (activeOfflineUserId() !== userId || libraryUser() !== userId) return;
            if (!permitted(item.track)) await removeDownload(item.track.id);
          }
        })
        .catch(() => {});
    };
    if (!accessValidated.current) {
      accessValidated.current = true;
      recheck();
    }
    window.addEventListener('wildstring:library-access-changed', recheck);
    return () => window.removeEventListener('wildstring:library-access-changed', recheck);
  }, [queue, index]);
  const podcastProgress = useRef<PodcastProgressStore | null>(null);
  const castingEpisode = useRef(false);
  const localAudioOwned = useRef(false);
  const castOutput = useRef<{
    playEpisode: (
      entries: typeof queueEntries,
      index: number,
      seconds: number,
      commit: (
        dispatchEpoch: number,
        override?: { entries: typeof queueEntries; index: number },
      ) => string | undefined,
      isCurrent?: () => boolean,
      canCommit?: (dispatchEpoch: number) => boolean,
      reconcileAutoAdvance?: () => AutoAdvanceResolution,
      onDispatchClaimed?: (dispatchEpoch: number) => void,
    ) => Promise<boolean>;
    pause: () => void;
    musicPosition: (entryId: number) => number | undefined;
    takeOver: (session: string) => void;
    reconcilePendingPlayback: () => Promise<void>;
  } | null>(null);
  const podcastTrack = useRef<Track | null>(null);
  const podcastIntent = useRef(0);
  const deviceDispatchEpoch = useRef(0);
  const settledDispatchEpoch = useRef(0);
  const inFlightDispatches = useRef<Set<number>>(new Set());
  const activePreparations = useRef<Set<number>>(new Set());
  function claimDeviceDispatch() {
    const epoch = ++deviceDispatchEpoch.current;
    settledDispatchEpoch.current = epoch;
    inFlightDispatches.current.clear();
    return epoch;
  }
  function claimPendingDeviceDispatch() {
    const epoch = ++deviceDispatchEpoch.current;
    inFlightDispatches.current.add(epoch);
    return epoch;
  }
  function settleDeviceDispatch(epoch: number) {
    inFlightDispatches.current.delete(epoch);
    settledDispatchEpoch.current = Math.max(settledDispatchEpoch.current, epoch);
  }
  function abandonDeviceDispatch(epoch: number) {
    inFlightDispatches.current.delete(epoch);
  }
  function isDeviceDispatchAuthoritative(epoch: number) {
    if (settledDispatchEpoch.current > epoch) return false;
    for (const inFlight of inFlightDispatches.current) {
      if (inFlight > epoch) return false;
    }
    return true;
  }
  function hasNewerSettledDispatch(epoch: number) {
    return settledDispatchEpoch.current > epoch;
  }
  function hasActivePreparation() {
    return activePreparations.current.size > 0;
  }
  const podcastRead = useRef<AbortController | null>(null);
  const podcastStartRead = useRef<AbortController | null>(null);
  const resumeSeek = useRef<number | null>(null);
  const permissionBlocked = useRef(false);
  const podcastLine = useRef<'show' | 'queue'>('show');
  const [podcastProgressPrompt, setPodcastProgressPrompt] = useState<PodcastProgressPrompt | null>(
    null,
  );
  const [podcastProgressMessage, setPodcastProgressMessage] = useState('');
  const answerProgress = useRef<(answer: 'remote' | 'local' | null) => void>(() => {});
  function cancelPodcastIntent() {
    const next = ++podcastIntent.current;
    deferredStep.current = null;
    playAfterSeek.current = false;
    podcastRead.current?.abort();
    podcastRead.current = null;
    podcastStartRead.current?.abort();
    podcastStartRead.current = null;
    answerProgress.current(null);
    return next;
  }
  function askPodcastProgress(prompt: PodcastProgressPrompt) {
    answerProgress.current(null);
    setPodcastProgressPrompt(prompt);
    return new Promise<'remote' | 'local' | null>((resolve) => {
      answerProgress.current = (value) => {
        setPodcastProgressPrompt(null);
        resolve(value);
        answerProgress.current = () => {};
      };
    });
  }
  function checkpointPodcast(event: PodcastProgressEvent, force = false) {
    if (castOutput.current || !localAudioOwned.current) return;
    const element = audio.current;
    const id = episodeId(podcastTrack.current?.id);
    if (
      !id ||
      !element ||
      loading.current ||
      pendingSeek.current !== null ||
      element.readyState < 1
    )
      return;
    if (!element.currentSrc.includes(`/episodes/${encodeURIComponent(id)}/stream`)) return;
    podcastProgress.current?.checkpoint(id, element.currentTime, element.duration, event, force);
  }
  useEffect(() => {
    const store = new PodcastProgressStore(
      userId,
      (id, problem) => {
        if (episodeId(podcastTrack.current?.id) === id) {
          setPodcastProgressMessage(problem || '');
        }
      },
      () =>
        playbackSyncMode(userId) === 'off' || castOutput.current ? 'off' : podcastLine.current,
    );
    podcastProgress.current = store;
    const background = () =>
      checkpointPodcast(
        audio.current?.ended ? 'ended' : desiredPlay.current ? 'progress' : 'pause',
        true,
      );
    const refreshMode = () => void refreshEpisodeResumeMode(userId).catch(() => {});
    const visibility = () => {
      if (document.visibilityState === 'hidden') background();
      else {
        void store.flushAll();
        refreshMode();
      }
    };
    refreshMode();
    const online = () => void store.flushAll();
    const manual = (event: Event) => {
      const id = (event as CustomEvent<{ episode_id: string }>).detail.episode_id;
      store.adoptManualChange(id);
    };
    let lastCheckpoint = Date.now();
    const timer = setInterval(() => {
      if (audio.current && !audio.current.paused && Date.now() - lastCheckpoint >= 5000) {
        checkpointPodcast('progress');
        lastCheckpoint = Date.now();
      }
      void store.flushAll(true);
    }, 1000);
    window.addEventListener('pagehide', background);
    window.addEventListener('online', online);
    window.addEventListener('wildstring:podcast-progress-manual', manual);
    document.addEventListener('visibilitychange', visibility);
    void store.flushAll();
    return () => {
      background();
      store.dispose();
      cancelPodcastIntent();
      claimDeviceDispatch();
      clearInterval(timer);
      window.removeEventListener('pagehide', background);
      window.removeEventListener('online', online);
      window.removeEventListener('wildstring:podcast-progress-manual', manual);
      document.removeEventListener('visibilitychange', visibility);
    };
  }, [userId]);
  const [buffering, setBuffering] = useState(false);
  const generation = useRef(0);
  const [quality, setQuality] = useState(saved?.quality || 'original');
  const qualityRef = useRef(saved?.quality || 'original');
  const [plan, setPlan] = useState<PlaybackPlan | null>(null);
  const planRef = useRef<PlaybackPlan | null>(null);
  const offset = useRef(0);
  const loading = useRef(false);
  const desiredPlay = useRef(false);
  const sourceRequest = useRef<AbortController | null>(null);
  const pendingSeek = useRef<number | null>(null);
  const pendingSeekFromLoad = useRef(false);
  const playAfterSeek = useRef(false);
  const suppressSeekCheckpoint = useRef(false);
  const current = queue[index];
  const refreshCovers = useEffectEvent((event: Event) => {
    const covers: AlbumCoverUpdate['covers'] | undefined =
      event instanceof CustomEvent ? event.detail?.covers : undefined;
    if (covers) {
      if (!queue.some((track) => Object.hasOwn(covers, track.id))) return;
      setQueueEntries((items) =>
        items.map((item) =>
          Object.hasOwn(covers, item.track.id)
            ? {
                ...item,
                track: {
                  ...item.track,
                  cover_id: covers[item.track.id],
                  has_cover: covers[item.track.id] !== null,
                },
              }
            : item,
        ),
      );
    } else if (current && !current.podcast_id && !usingOfflineAccess()) {
      // Review and undo can also change text. Keep playing if the refresh fails.
      void api<Track>(`/tracks/${encodeURIComponent(current.id)}`)
        .then(refreshTrack)
        .catch(() => {});
    }
  });
  useEffect(() => {
    const update = (event: Event) => refreshCovers(event);
    window.addEventListener('wildstring:artwork-updated', update);
    return () => window.removeEventListener('wildstring:artwork-updated', update);
  }, []);

  const playbackRate = current?.podcast_id ? podcastPlaybackRate : 1;
  const [podcastDetail, setPodcastDetail] = useState<PodcastPlaybackOrder | null>(null);
  const [podcastPreference, setPodcastPreference] =
    useState<PodcastPreference>(defaultPodcastPreference);
  const [podcastQueueStatus, setPodcastQueueStatus] = useState<'loading' | 'ready' | 'error'>(
    'loading',
  );
  const dismissedEpisodes = useRef(new Set<string>());
  const [dismissedTick, setDismissedTick] = useState(0);
  const remoteQueue = useRef({
    version: 0,
    items: [] as RemoteQueueItem[],
    loaded: false,
    hold: false,
  });
  const [podcastQueueItems, setPodcastQueueItems] = useState<RemoteQueueItem[]>([]);
  const queueLoad = useRef<Promise<void> | null>(null);
  const queueSave = useRef<Promise<void> | null>(null);
  const pendingPodcastPreferences = useRef(new Map<string, PodcastPreference>());
  const [failedPodcastPreferences, setFailedPodcastPreferences] = useState<string[]>([]);
  const podcastPreferenceFailed = failedPodcastPreferences.includes(current?.podcast_id ?? '');
  const conflictVersion = useRef<number | null>(null);
  const [podcastSync, setPodcastSync] = useState<'ready' | 'error' | 'conflict'>('ready');
  const preferenceRev = useRef(0);
  const preferenceShowRef = useRef<string | null>(null);
  playbackRateRef.current = podcastPlaybackRate;
  useEffect(() => {
    const show = current?.podcast_id;
    setPodcastDetail(null);
    preferenceShowRef.current = null;
    if (!show) return;
    const revision = ++preferenceRev.current;
    const pendingPreference = pendingPodcastPreferences.current.get(show);
    setPodcastPreference(pendingPreference ?? readPodcastPreference(userId, show));
    if (pendingPreference) preferenceShowRef.current = show;
    setPodcastQueueStatus('loading');
    const controller = new AbortController();
    void api<PodcastPlaybackOrder>(`/podcasts/${encodeURIComponent(show)}/playback`, {
      signal: controller.signal,
    })
      .then((detail) => {
        if (controller.signal.aborted) return;
        setPodcastDetail(detail);
        setPodcastQueueStatus('ready');
      })
      .catch(() => {
        if (!controller.signal.aborted) setPodcastQueueStatus('error');
      });
    if (!pendingPreference) {
      void getQueuePreferences()
        .then((prefs) => {
          if (controller.signal.aborted || revision !== preferenceRev.current) return;
          const value = syncPodcastPreferenceCache(userId, show, prefs);
          preferenceShowRef.current = show;
          setPodcastPreference(value);
        })
        .catch(() => {
          if (!controller.signal.aborted && revision === preferenceRev.current) {
            preferenceShowRef.current = show;
          }
        });
    }
    return () => controller.abort();
  }, [current?.podcast_id, userId]);
  useEffect(() => {
    const updated = (event: Event) => {
      type Position = { episode_id: string; position_seconds: number; completed: boolean };
      const detail = (event as CustomEvent<Position | Position[]>).detail;
      if (!detail) return;
      const byId = new Map(
        (Array.isArray(detail) ? detail : [detail]).map((p) => [p.episode_id, p]),
      );
      setPodcastDetail(
        (current) =>
          current && {
            ...current,
            episodes: current.episodes.map((episode) => {
              const progress = byId.get(episode.id);
              return progress
                ? {
                    ...episode,
                    position_seconds: progress.position_seconds,
                    completed: progress.completed,
                  }
                : episode;
            }),
          },
      );
    };
    window.addEventListener('wildstring:podcast-progress-updated', updated);
    window.addEventListener('wildstring:podcast-progress-batch', updated);
    return () => {
      window.removeEventListener('wildstring:podcast-progress-updated', updated);
      window.removeEventListener('wildstring:podcast-progress-batch', updated);
    };
  }, []);
  const podcastPreview = useMemo(() => {
    if (!current?.podcast_id || podcastDetail?.podcast.id !== current.podcast_id) return [];
    const exclude = new Set<string>();
    for (const track of queue) {
      if (track.podcast_id && track.id !== current.id) exclude.add(track.id);
    }
    return nextPodcastPreview(
      current.id,
      podcastDetail,
      podcastPreference,
      dismissedEpisodes.current,
      {
        listOrder: current.podcast_list_order,
        excludeIds: exclude,
      },
    );
  }, [current, podcastDetail, podcastPreference, queue, dismissedTick]);
  const playbackGain = usePlaybackGain(audio, current?.id, userId, volume);

  const saveRef = useRef(() => {});
  saveRef.current = () => {
    const settings = { quality, volume, playbackRate: podcastPlaybackRate, mode };
    if (activeBookId) {
      // Store one active source only. Book position belongs to the server's chapter checkpoint.
      savePlayback(userId, {
        ...settings,
        bookId: activeBookId,
        tracks: [],
        index: -1,
        position: 0,
      });
      return;
    }
    const entries = current?.podcast_id
      ? [queueEntries[index]]
      : queueEntries.filter((entry) => !entry.track.podcast_id);
    if (entries.length || saved?.bookId)
      savePlayback(userId, {
        ...settings,
        heart: current?.podcast_id ? null : heart,
        tracks: entries.map((entry) => entry.track),
        automatic: entries.flatMap((entry, i) => (entry.sourceIndex === undefined ? [] : [i])),
        index: Math.max(0, entries.indexOf(queueEntries[index])),
        position:
          castOutput.current?.musicPosition(queueEntries[index]?.id) ??
          (audio.current?.currentTime
            ? offset.current + audio.current.currentTime
            : position.read()),
      });
  };
  useEffect(() => {
    saveRef.current();
  }, [queue, index, quality, volume, podcastPlaybackRate, mode, playing, heart, activeBookId]);
  useEffect(() => {
    const save = () => saveRef.current();
    window.addEventListener('pagehide', save);
    const timer = playing ? setInterval(save, 5000) : undefined;
    return () => {
      clearInterval(timer);
      window.removeEventListener('pagehide', save);
    };
  }, [playing]);
  useEffect(
    () => () => {
      if (objectUrl.current) URL.revokeObjectURL(objectUrl.current);
    },
    [],
  );
  useEffect(() => {
    if (restored.current) return;
    restored.current = true;
    const state = saved;
    if (!state || state.bookId) return;
    // Authorizing the saved track is part of loading its source. Play and pause
    // update the same intent, and selecting another track cancels this request.
    const controller = new AbortController();
    sourceRequest.current = controller;
    loading.current = true;
    const restore = async () => {
      let track = state.tracks[state.index];
      // A saved queue restores paused, with a fresh authorization check while online.
      if (navigator.onLine && !usingOfflineAccess() && !track.id.startsWith('podcast_ep_'))
        track = await api<Track>(`/tracks/${encodeURIComponent(track.id)}`, {
          signal: controller.signal,
        });
      if (!controller.signal.aborted) {
        if (track !== state.tracks[state.index]) refreshTrack(track);
        podcastTrack.current = track;
        tracker.current.start(track, audio.current!);
        await loadSource(track, state.position, desiredPlay.current);
      }
    };
    void restore().catch(() => {
      if (controller.signal.aborted) return;
      loading.current = false;
      desiredPlay.current = false;
      setBuffering(false);
      setError(i18n.t('playerPage.restoreFailed'));
    });
    return () => {
      controller.abort();
      restored.current = false;
    };
  }, []);
  useEffect(() => {
    if (sleep === null || sleep === 'track') return;
    const check = () => {
      const now = Date.now();
      setClock((previous) =>
        Math.ceil((sleep - previous) / 60000) === Math.ceil((sleep - now) / 60000) ? previous : now,
      );
      if (now >= sleep) {
        pauseUser();
        castOutput.current?.pause();
        setSleep(null);
      }
    };
    check();
    const timer = setInterval(check, 500);
    window.addEventListener('focus', check);
    document.addEventListener('visibilitychange', check);
    return () => {
      clearInterval(timer);
      window.removeEventListener('focus', check);
      document.removeEventListener('visibilitychange', check);
    };
  }, [sleep]);
  useEffect(() => {
    if (audio.current) {
      audio.current.defaultPlaybackRate = playbackRate;
      audio.current.playbackRate = playbackRate;
      audio.current.preservesPitch = true;
    }
  }, [playbackRate]);
  useEffect(() => {
    shuffleHistory.current = [];
    shuffleBag.current = [];
  }, [mode]);

  useEffect(() => {
    const element = audio.current;
    const currentTracker = tracker.current;
    const flush = () => {
      if (element) {
        currentTracker.sample(element);
        if (element.paused) void currentTracker.flush();
        else currentTracker.report();
      }
    };
    const timer = setInterval(flush, 5000);
    window.addEventListener('pagehide', flush);
    const visibility = () => {
      if (document.visibilityState === 'hidden') flush();
    };
    document.addEventListener('visibilitychange', visibility);
    return () => {
      sourceRequest.current?.abort();
      clearInterval(timer);
      window.removeEventListener('pagehide', flush);
      document.removeEventListener('visibilitychange', visibility);
      if (element) currentTracker.finish(element);
      element?.pause();
      element?.removeAttribute('src');
      element?.load();
      if (objectUrl.current) URL.revokeObjectURL(objectUrl.current);
    };
  }, []);

  useEffect(() => {
    if (!buffering || !current) return;
    const timer = setTimeout(() => setError(i18n.t('playerPage.slowLoadingOrDisconnected')), 15000);
    return () => clearTimeout(timer);
  }, [buffering, current]);

  function playLocal() {
    if (previewingCut) return;
    desiredPlay.current = true;
    playbackGain.prepare();
    if (podcastRead.current) return;
    if (loading.current) {
      setBuffering(true);
      return;
    }
    const element = audio.current;
    if (!element) return;
    // Starting play() during a podcast seek can briefly play the old buffer in WebKit.
    if (podcastTrack.current?.podcast_id && (pendingSeek.current !== null || element.seeking)) {
      playAfterSeek.current = true;
      setBuffering(true);
      return;
    }
    playAfterSeek.current = false;
    if (element.ended && queue[index]) {
      start(queue, index);
      return;
    }
    const attempt = generation.current;
    element
      .play()
      .then(() => {
        if (attempt !== generation.current) return;
        permissionBlocked.current = false;
        const id = episodeId(podcastTrack.current?.id);
        if (id) podcastProgress.current?.activate(id);
      })
      .catch((reason: DOMException) => {
        if (attempt !== generation.current || reason.name === 'AbortError') return;
        permissionBlocked.current = reason.name === 'NotAllowedError';
        desiredPlay.current = false;
        setBuffering(false);
        setError(
          reason.name === 'NotAllowedError'
            ? i18n.t('playerPage.clickToContinue')
            : i18n.t('playerPage.cannotPlayRetry'),
        );
      });
  }

  async function loadSource(track: Track, seconds: number, autoplay: boolean, delay = 0) {
    const element = audio.current;
    if (!element) return;
    const attempt = ++generation.current;
    sourceRequest.current?.abort();
    const controller = new AbortController();
    sourceRequest.current = controller;
    tracker.current.beforeSeek(element);
    desiredPlay.current = autoplay;
    playAfterSeek.current = false;
    loading.current = true;
    pendingSeekFromLoad.current = false;
    suppressSeekCheckpoint.current = false;
    element.pause();
    setError('');
    setPlaying(false);
    setBuffering(true);
    position.set(seconds);
    try {
      if (delay) await new Promise((resolve) => setTimeout(resolve, delay));
      if (controller.signal.aborted || attempt !== generation.current) return;
      const offline = await offlineAudio(track.id, controller.signal);
      if (!navigator.onLine && !offline) throw new Error(i18n.t('playerPage.trackNotOfflineSaved'));
      let next: PlaybackPlan | null = null;
      if (!offline && !track.podcast_id && qualityRef.current !== 'original') {
        const query = new URLSearchParams({
          format: 'aac',
          bitrate_kbps: qualityRef.current,
          start_ms: String(Math.round(seconds * 1000)),
        });
        next = await api<PlaybackPlan>(
          `/tracks/${encodeURIComponent(track.id)}/playback?${query}`,
          { signal: controller.signal },
        );
      }
      if (controller.signal.aborted || attempt !== generation.current) return;
      planRef.current = next;
      setPlan(next);
      offset.current = next?.mode === 'transcode' ? next.start_ms / 1000 : 0;
      setDuration(next ? next.duration_ms / 1000 : track.duration_ms / 1000);
      const previousUrl = objectUrl.current;
      objectUrl.current = offline ? URL.createObjectURL(offline) : null;
      const url = objectUrl.current || next?.stream_url || streamUrl(track);
      if (previousUrl) URL.revokeObjectURL(previousUrl);
      // Switching AAC preferences on a lossy source should keep the same audio element loaded.
      if (element.getAttribute('src') === url && next?.mode === 'original' && !element.error) {
        loading.current = false;
        setBuffering(false);
        if (desiredPlay.current) playLocal();
        return;
      }
      pendingSeek.current = next?.mode !== 'transcode' && seconds > 0 ? seconds : null;
      pendingSeekFromLoad.current = pendingSeek.current !== null;
      const rate = track.podcast_id ? playbackRateRef.current : 1;
      element.defaultPlaybackRate = rate;
      element.src = url;
      element.load();
      element.playbackRate = rate;
      element.preservesPitch = true;
      loading.current = false;
      if (desiredPlay.current) playLocal();
      else setBuffering(false);
    } catch (reason) {
      if (controller.signal.aborted || attempt !== generation.current) return;
      loading.current = false;
      // Never leave the previous song resumable after a failed source change.
      element.removeAttribute('src');
      element.load();
      setBuffering(false);
      setError(reason instanceof Error ? reason.message : i18n.t('playerPage.loadAudioFailed'));
    }
  }

  function startMusicEntries(entries: QueueEntry[], index: number, batch: HeartBatch | null) {
    const tracks = entries.map(({ track }) => track);
    start(tracks, index, 0, true, false, false, batch, { queueEntries: entries });
  }

  // Update just the edges. The active entry, its audio and manual inserts
  // survive even when the cursor moved while the page was in flight.
  function mergeWindow(source: MusicCollection, offset: number, tracks: Track[]) {
    const active = accessQueue.current;
    const current = active.queueEntries[active.index];
    const end = offset + tracks.length;
    const middle = active.queueEntries.filter(
      ({ sourceIndex }) =>
        sourceIndex === undefined || (sourceIndex >= offset && sourceIndex < end),
    );
    if (!middle.includes(current)) return;
    if (
      middle.some(
        ({ sourceIndex, track }) =>
          sourceIndex !== undefined && tracks[sourceIndex - offset]?.id !== track.id,
      )
    )
      throw new Error(i18n.t('playbackState.collectionOrderChanged'));
    const before = tracks.slice(0, Math.max(0, source.offset - offset));
    const after = tracks.slice(source.end - offset);
    const entries = [
      ...musicEntries(before, offset),
      ...middle,
      ...musicEntries(after, source.end),
    ];
    source.offset = offset;
    source.end = end;
    setQueueEntries(entries, true);
    setIndex(entries.indexOf(current));
    setHeart(heartAfterCollection(source.total, end));
    return entries.length;
  }

  async function startCollection(
    page: { items: Track[]; offset: number; total: number },
    selected: number | undefined,
    controller: AbortController,
    read: MusicCollection['read'],
  ) {
    const { total } = page;
    const { offset, count } = collectionWindow(total, selected ?? 0);
    const from = Math.max(offset, page.offset);
    const visible = page.items.slice(from - page.offset, Math.max(0, offset + count - page.offset));
    const target = selected === undefined ? undefined : visible[selected - from];
    if (selected !== undefined && !target)
      throw new Error(i18n.t('library.trackRemovedFromCollection'));
    const unavailable = target && trackUnavailableReason(target);
    if (unavailable)
      throw new Error(
        i18n.t('library.trackUnavailable', { title: target.title, reason: unavailable }),
      );
    const initial = musicEntries(visible, from);
    const immediate = initial.length > 0 && (!!target || from === offset);
    const source = { total, read, offset: from, end: from + visible.length };
    const batch = heartAfterCollection(total, offset + count);
    cancelCollection();
    if (immediate) {
      const index = target ? initial.findIndex(({ track }) => track === target) : 0;
      startMusicEntries(initial, index, visible.length === count ? batch : null);
      if (total > MUSIC_QUEUE_LIMIT) collection.current = source;
      if (visible.length === count) return initial.length;
    } else if (visible.length === count) throw new Error(i18n.t('library.noPlayableTracks'));

    // Once the music has started the player owns the read, even if we browse away.
    const request = immediate ? new AbortController() : controller;
    collectionRequest.current = { controller: request, offset, end: offset + count };
    setFillingQueue(immediate);
    try {
      const tracks = await read(offset, count, request.signal);
      if (request.signal.aborted) return;
      if (immediate) return mergeWindow(source, offset, tracks);
      const entries = musicEntries(tracks, offset);
      if (!entries.length) throw new Error(i18n.t('library.noPlayableTracks'));
      collectionRequest.current = null;
      startMusicEntries(entries, 0, batch);
      if (total > MUSIC_QUEUE_LIMIT)
        collection.current = { total, read, offset, end: offset + count };
      return entries.length;
    } catch (error) {
      if (!request.signal.aborted) {
        deferredStep.current = null;
        throw error;
      }
    } finally {
      if (collectionRequest.current?.controller === request) collectionRequest.current = null;
      if (!request.signal.aborted) setFillingQueue(false);
    }
  }

  function fillMusicWindow() {
    const source = collection.current;
    const { queueEntries, index } = accessQueue.current;
    if (!source) return;
    setCollectionError('');
    // An insert after the last loaded song still needs the following source page.
    const selected =
      queueEntries[index]?.sourceIndex ??
      queueEntries
        .slice(0, index)
        .reverse()
        .find((entry) => entry.sourceIndex !== undefined)?.sourceIndex;
    if (selected === undefined) return;
    const pending = collectionRequest.current;
    if (pending) {
      if (selected >= pending.offset && selected < pending.end) return;
      // The user jumped past the pending window. A reverse step must not wait on it.
      pending.controller.abort();
      collectionRequest.current = null;
      setFillingQueue(false);
    }
    const capacity =
      MUSIC_QUEUE_LIMIT - queueEntries.filter((entry) => entry.sourceIndex === undefined).length;
    const edge = Math.min(10, Math.floor(capacity / 4) - 1);
    const backwards = selected - source.offset <= edge && source.offset > 0;
    if (!backwards && (source.end === source.total || source.end - selected - 1 > edge)) return;
    const { offset, count } = collectionWindow(source.total, selected, backwards, capacity);
    const request = new AbortController();
    collectionRequest.current = { controller: request, offset, end: offset + count };
    setFillingQueue(true);
    void source
      .read(offset, count, request.signal)
      .then((tracks) => {
        if (!request.signal.aborted) mergeWindow(source, offset, tracks);
      })
      .catch((reason) => {
        if (!request.signal.aborted) {
          deferredStep.current = null;
          setCollectionError(
            reason instanceof Error ? reason.message : i18n.t('library.fullCollectionFailed'),
          );
        }
      })
      .finally(() => {
        if (collectionRequest.current?.controller !== request) return;
        collectionRequest.current = null;
        setFillingQueue(false);
      });
  }
  useEffect(fillMusicWindow, [index, queueEntries]);

  function start(
    tracks: Track[],
    target: number,
    seconds?: number,
    autoplay = true,
    automatic = false,
    restartPodcast = false,
    batch: HeartBatch | null = tracks === queue ? heart : null,
    options?: StartOptions,
  ): Promise<boolean> | undefined {
    const element = audio.current;
    const track = tracks[target];
    if (!element || !track) return;
    let localCollection: MusicCollection | undefined;
    let entries = options?.queueEntries ?? (tracks === queue ? queueEntries : undefined);
    const unavailable = trackUnavailableReason(track);
    if (unavailable) {
      setError(
        i18n.t('playerPage.trackUnavailableMessage', {
          title: track.title,
          reason: unavailable,
        }),
      );
      return;
    }
    if (
      tracks.length > MUSIC_QUEUE_LIMIT &&
      !track.podcast_id &&
      !tracks.some((item) => item.podcast_id)
    ) {
      const items = tracks;
      const total = items.length;
      const { offset, count } = collectionWindow(total, target);
      tracks = items.slice(offset, offset + count);
      entries = createQueueEntries(tracks, offset);
      target -= offset;
      batch = heartAfterCollection(total, offset + count);
      localCollection = {
        total,
        offset,
        end: offset + count,
        read: async (from, size) => items.slice(from, from + size),
      };
    }
    if (tracks.some((item) => trackUnavailableReason(item))) {
      target = tracks.slice(0, target).filter((item) => !trackUnavailableReason(item)).length;
      tracks = tracks.filter((item) => !trackUnavailableReason(item));
      entries = entries?.filter((item) => !trackUnavailableReason(item.track));
    }
    if (tracks.length > COLLECTION_LIMIT) {
      setError(i18n.t('playerPage.queueLimitMessage', { limit: COLLECTION_LIMIT }));
      return;
    }
    resumeSeek.current = null;
    permissionBlocked.current = false;
    heartRequest.current?.abort();
    const intent = cancelPodcastIntent();
    options?.onStartIntent?.(intent);
    const nextEntries = entries ?? createQueueEntries(tracks);
    const applyQueueState = (
      casting: boolean,
      commitEntries = nextEntries,
      commitTarget = target,
    ) => {
      const commitTrack = commitEntries[commitTarget]?.track ?? track;
      castingEpisode.current = casting;
      if (casting) localAudioOwned.current = false;
      podcastTrack.current = commitTrack;
      if (options?.podcastLine) podcastLine.current = options.podcastLine;
      if (!casting) tracker.current.start(commitTrack, element);
      if (!automatic && tracks !== queue) dismissedEpisodes.current.clear();
      setHeart(commitTrack.podcast_id ? null : batch);
      setQueueEntries(commitEntries);
      if (localCollection) collection.current = localCollection;
      setIndex(commitTarget);
    };
    const id = episodeId(track.id);
    if (!id || !autoplay) {
      if (!castOutput.current) claimDeviceDispatch();
      const preserveActivePodcast = !!id && !!podcastProgress.current?.isActive(id);
      if (!preserveActivePodcast) {
        checkpointPodcast(audio.current?.ended ? 'ended' : 'stop', true);
        podcastProgress.current?.leave();
        setPodcastProgressMessage('');
      }
      if (!autoplay) localAudioOwned.current = false;
      applyQueueState(false);
      void loadSource(track, seconds ?? 0, autoplay);
      return;
    }
    const startIntent: PodcastStartIntent =
      options?.intent ?? (automatic ? 'auto_advance' : 'user_select');
    const targetEntry = nextEntries[target];
    let claimedDispatch = deviceDispatchEpoch.current;
    let liveCompensated = false;
    const liveResolver =
      options?.resolveAutoAdvance ??
      ((options?.requireLiveQueueEntry ||
        (tracks === queue && !automatic && startIntent === 'user_select')) &&
      targetEntry
        ? createLiveQueueTargetResolver(targetEntry, undefined, {
            isOwned: () =>
              !liveCompensated &&
              podcastIntent.current === intent &&
              isDeviceDispatchAuthoritative(claimedDispatch),
            markCompensated: () => {
              liveCompensated = true;
            },
          })
        : undefined);
    return (async (): Promise<boolean> => {
      const store = podcastProgress.current;
      if (!store || !id) return false;
      const startOutput = castOutput.current;
      const isCast = !!startOutput;
      if (isCast) activePreparations.current.add(intent);
      let dispatched = false;
      const releasePreparation = () => {
        activePreparations.current.delete(intent);
      };
      let controller: AbortController | null = null;
      const prepareDispatch = deviceDispatchEpoch.current;
      const isCurrent = () =>
        intent === podcastIntent.current &&
        prepareDispatch === deviceDispatchEpoch.current &&
        castOutput.current === startOutput;
      const canCommit = (dispatchEpoch: number) =>
        castOutput.current === startOutput &&
        (startOutput
          ? isDeviceDispatchAuthoritative(dispatchEpoch)
          : dispatchEpoch === deviceDispatchEpoch.current);
      try {
        if (!isCast && (!audio.current?.paused || audio.current?.ended)) {
          checkpointPodcast(audio.current?.ended ? 'ended' : 'pause', true);
        }
        if (!isCast) element.pause();
        controller = new AbortController();
        podcastStartRead.current = controller;
        // Cancelling or failing a cast selection must leave the previous speaker session intact.
        const { remote, local, online } = await store.inspect(
          id,
          isCast || startIntent === 'device_handoff' || startIntent === 'active_resume',
          controller.signal,
        );
        if (!isCurrent()) return false;
        let activeEntries = nextEntries;
        let activeTarget = target;
        if (liveResolver) {
          const live = liveResolver();
          if (!live.valid) {
            releasePreparation();
            return await live.retry();
          }
          activeEntries = live.entries;
          activeTarget = live.index;
        }
        const sameSession = !!local && remote.session_id === local.session_id;
        const completed =
          remote.completed ||
          (local?.event === 'ended' && (!online || remote.version === 0 || sameSession));
        if (startIntent === 'active_resume' && seconds === undefined && completed) {
          desiredPlay.current = false;
          if (!isCast) store.leave();
          setPodcastProgressMessage(i18n.t('podcastProgress.completedElsewhere'));
          return false;
        }
        if (
          startIntent === 'auto_advance' &&
          seconds === undefined &&
          (options?.skipCompleted ?? true) &&
          completed
        ) {
          if (online && remote.completed) {
            window.dispatchEvent(
              new CustomEvent('wildstring:podcast-progress-updated', { detail: remote }),
            );
          }
          if (options?.onAutoAdvanceCompleted) {
            releasePreparation();
            return await options.onAutoAdvanceCompleted();
          }
          if (target + 1 < tracks.length) {
            releasePreparation();
            return !!(await start(tracks, target + 1, undefined, true, true, false, null, {
              ...options,
              intent: 'auto_advance',
              queueEntries: nextEntries,
            }));
          }
          desiredPlay.current = false;
          if (!isCast) store.leave();
          return false;
        }
        const fallbackSeconds =
          startIntent === 'device_handoff' || startIntent === 'active_resume'
            ? (options?.fallbackSeconds ??
              (!isCast &&
              current?.id === track.id &&
              element.readyState >= 1 &&
              localAudioOwned.current
                ? element.currentTime
                : local?.position_seconds))
            : local?.position_seconds;
        let position =
          seconds ??
          (!online ||
          remote.version === 0 ||
          (sameSession && (store.isActive(id) || local.sequence >= remote.sequence))
            ? (fallbackSeconds ?? remote.position_seconds)
            : remote.position_seconds);
        let sessionIntent: 'resume' | 'restart' = 'resume';
        const mode = episodeResumeMode(userId);
        const selecting = startIntent === 'user_select' && seconds === undefined;
        if (restartPodcast || (selecting && (remote.completed || mode === 'restart'))) {
          position = 0;
          sessionIntent = 'restart';
        } else if (selecting && position > 0 && mode === 'ask') {
          const choice = await askPodcastProgress({
            title: track.title,
            remote: position,
            local: 0,
            conflict: false,
          });
          if (choice === null || !isCurrent()) return false;
          if (choice === 'local') {
            position = 0;
            sessionIntent = 'restart';
          }
        }
        const reuse =
          (startIntent === 'device_handoff' || startIntent === 'active_resume') &&
          (sameSession || !online);
        if (!isCurrent()) return false;
        if (liveResolver) {
          const live = liveResolver();
          if (!live.valid) {
            releasePreparation();
            return await live.retry();
          }
          activeEntries = live.entries;
          activeTarget = live.index;
        }
        const output = castOutput.current;
        if (output) {
          return await output.playEpisode(
            activeEntries,
            activeTarget,
            position,
            (dispatchEpoch, override) => {
              if (!canCommit(dispatchEpoch)) return undefined;
              setError('');
              setPodcastProgressMessage('');
              const session = store.begin(
                id,
                remote,
                position,
                remote.duration_seconds || track.duration_ms / 1000,
                sessionIntent,
                online,
                reuse,
              );
              if (!session) return undefined;
              applyQueueState(
                true,
                override?.entries ?? activeEntries,
                override?.index ?? activeTarget,
              );
              if (store.conflicted(id)) {
                setPodcastProgressMessage(i18n.t('podcastProgress.conflictNotice'));
              }
              return session;
            },
            isCurrent,
            canCommit,
            liveResolver,
            (dispatchEpoch) => {
              dispatched = true;
              claimedDispatch = dispatchEpoch;
              releasePreparation();
              options?.onDispatchClaimed?.(dispatchEpoch);
            },
          );
        }
        if (!isCurrent()) return false;
        setError('');
        setPodcastProgressMessage('');
        const dispatchEpoch = claimDeviceDispatch();
        dispatched = true;
        claimedDispatch = dispatchEpoch;
        releasePreparation();
        options?.onDispatchClaimed?.(dispatchEpoch);
        const session = store.begin(
          id,
          remote,
          position,
          remote.duration_seconds || track.duration_ms / 1000,
          sessionIntent,
          online,
          reuse,
        );
        if (session) {
          applyQueueState(false, activeEntries, activeTarget);
          void loadSource(track, position, autoplay);
        }
        if (store.conflicted(id))
          setPodcastProgressMessage(i18n.t('podcastProgress.conflictNotice'));
        return !!session;
      } catch (reason: unknown) {
        if (
          intent === podcastIntent.current &&
          !(reason instanceof DOMException && reason.name === 'AbortError')
        )
          setError(i18n.t('playerPage.cannotReadPodcastProgress'));
        return false;
      } finally {
        if (controller && podcastStartRead.current === controller) podcastStartRead.current = null;
        releasePreparation();
        if (
          isCast &&
          !dispatched &&
          intent === podcastIntent.current &&
          castOutput.current === startOutput
        ) {
          await startOutput.reconcilePendingPlayback();
        }
      }
    })();
  }

  function pauseUser() {
    heartRequest.current?.abort();
    desiredPlay.current = false;
    cancelPodcastIntent();
    audio.current?.pause();
    checkpointPodcast(audio.current?.ended ? 'ended' : 'pause', true);
    setBuffering(false);
  }

  async function prepareResume(
    store: PodcastProgressStore,
    track: Track,
    id: string,
    intent: number,
    signal: AbortSignal,
    explicit: number | null,
    fallback: () => number,
  ) {
    const startOutput = castOutput.current;
    const prepareDispatch = deviceDispatchEpoch.current;
    const { remote, local, online } = await store.inspect(id, true, signal);
    if (
      intent !== podcastIntent.current ||
      prepareDispatch !== deviceDispatchEpoch.current ||
      castOutput.current !== startOutput
    )
      return;
    const same = !!local && remote.session_id === local.session_id;
    if (
      explicit === null &&
      (remote.completed || (local?.event === 'ended' && (!online || remote.version === 0 || same)))
    ) {
      desiredPlay.current = false;
      if (!castOutput.current) store.leave();
      setPodcastProgressMessage(i18n.t('podcastProgress.completedElsewhere'));
      return;
    }
    const target =
      explicit ??
      (!online ||
      remote.version === 0 ||
      (same && (store.isActive(id) || local.sequence >= remote.sequence))
        ? fallback()
        : remote.position_seconds);
    const isCurrent = () =>
      intent === podcastIntent.current &&
      prepareDispatch === deviceDispatchEpoch.current &&
      castOutput.current === startOutput;
    const canCommit = (dispatchEpoch?: number) =>
      startOutput
        ? dispatchEpoch !== undefined &&
          isDeviceDispatchAuthoritative(dispatchEpoch) &&
          castOutput.current === startOutput
        : intent === podcastIntent.current &&
          prepareDispatch === deviceDispatchEpoch.current &&
          castOutput.current === startOutput;
    return {
      target,
      isCurrent,
      canCommit,
      commit: (dispatchEpoch?: number) => {
        if (!canCommit(dispatchEpoch)) return undefined;
        setPodcastProgressMessage('');
        if (!castOutput.current) claimDeviceDispatch();
        const session = store.begin(
          id,
          remote,
          target,
          remote.duration_seconds || track.duration_ms / 1000,
          'resume',
          online,
          same || !online,
        );
        if (!session) return undefined;
        if (castOutput.current) {
          castingEpisode.current = true;
          localAudioOwned.current = false;
          podcastTrack.current = track;
          const { queue: liveTracks, index: liveIndex } = accessQueue.current;
          if (!liveTracks.length) {
            setQueueEntries(createQueueEntries([track]));
            setIndex(0);
          } else if (liveTracks[liveIndex]?.id !== track.id) {
            const found = liveTracks.findIndex((item) => item.id === track.id);
            if (found >= 0) {
              setIndex(found);
            } else if (liveTracks[liveIndex]?.podcast_id) {
              setQueueEntries(createQueueEntries([track]));
              setIndex(0);
            }
          }
        }
        if (store.conflicted(id)) {
          setPodcastProgressMessage(i18n.t('podcastProgress.conflictNotice'));
        }
        return session;
      },
    };
  }

  function resume() {
    heartRequest.current?.abort();
    const element = audio.current;
    const id = episodeId(current?.id);
    const store = podcastProgress.current;
    if (!element || !current) return;
    if (!id || !store) {
      playLocal();
      return;
    }
    if (
      desiredPlay.current &&
      (podcastRead.current || playAfterSeek.current || loading.current || !element.paused)
    )
      return;
    if (permissionBlocked.current && store.waitingForPermission(id)) {
      playLocal();
      return;
    }
    const intent = ++podcastIntent.current;
    podcastRead.current?.abort();
    const controller = new AbortController();
    podcastRead.current = controller;
    desiredPlay.current = true;
    setBuffering(true);
    setError('');
    void (async () => {
      const prepared = await prepareResume(
        store,
        current,
        id,
        intent,
        controller.signal,
        resumeSeek.current,
        () =>
          pendingSeek.current ??
          (localAudioOwned.current && store.isActive(id) && element.readyState >= 1
            ? offset.current + element.currentTime
            : (store.read(id)?.position_seconds ?? position.read())),
      );
      if (!prepared || intent !== podcastIntent.current) return;
      const session = prepared.commit();
      if (!session) return;
      const { target } = prepared;
      const explicit = resumeSeek.current !== null;
      resumeSeek.current = null;
      podcastRead.current = null;
      if (
        loading.current ||
        element.error ||
        !element.getAttribute('src') ||
        planRef.current?.mode === 'transcode'
      ) {
        await loadSource(current, target, true);
      } else {
        // Bookmarks truncate to whole seconds. Keep the local decoder's subsecond position.
        if (element.readyState < 1) {
          pendingSeek.current = target;
          pendingSeekFromLoad.current = true;
          position.set(target);
        } else {
          const here = element.currentTime;
          const keep =
            here === target ||
            (!explicit &&
              localAudioOwned.current &&
              !element.ended &&
              Math.floor(here) === Math.floor(target));
          if (!keep) {
            element.currentTime = target;
            suppressSeekCheckpoint.current = element.seeking;
          }
          position.set(keep ? here : target);
        }
        playLocal();
      }
    })()
      .catch(() => {
        if (intent === podcastIntent.current) {
          desiredPlay.current = false;
          setError(i18n.t('playerPage.cannotReadPodcastProgress'));
        }
      })
      .finally(() => {
        if (podcastRead.current === controller) podcastRead.current = null;
        if (intent === podcastIntent.current && element.paused && !playAfterSeek.current)
          setBuffering(false);
      });
  }

  function feedback(action: 'skip' | 'complete') {
    if (current && !current.podcast_id && navigator.onLine)
      void api('/recommendations/feedback', {
        method: 'POST',
        body: JSON.stringify({ event_id: eventId(), track_id: current.id, action }),
      }).catch(() => {});
  }
  function ensureRemoteQueue() {
    if (remoteQueue.current.loaded) return Promise.resolve();
    if (!queueLoad.current) {
      queueLoad.current = getPodcastQueue()
        .then((remote) => {
          if (!remoteQueue.current.loaded) {
            remoteQueue.current.version = remote.version;
            remoteQueue.current.items = remote.items;
            remoteQueue.current.loaded = true;
            setPodcastQueueItems(remote.items);
          }
        })
        .catch((error) => {
          queueLoad.current = null;
          throw error;
        });
    }
    return queueLoad.current;
  }
  useEffect(() => {
    remoteQueue.current = { version: 0, items: [], loaded: false, hold: false };
    queueLoad.current = null;
    setPodcastQueueItems([]);
    void ensureRemoteQueue().catch(() => {});
  }, [userId]);

  function persistPodcastPreference(show: string, preference: PodcastPreference) {
    pendingPodcastPreferences.current.set(show, preference);
    setFailedPodcastPreferences((failed) => failed.filter((id) => id !== show));
    void saveShowPlaybackPreference(show, preference).then(
      () => {
        if (pendingPodcastPreferences.current.get(show) === preference) {
          pendingPodcastPreferences.current.delete(show);
        }
      },
      () => {
        if (pendingPodcastPreferences.current.get(show) === preference) {
          setFailedPodcastPreferences((failed) => [...failed, show]);
        }
      },
    );
  }

  function commitQueue(items: RemoteQueueItem[]) {
    remoteQueue.current.items = items;
    remoteQueue.current.loaded = true;
    setPodcastQueueItems(items);
    if (remoteQueue.current.hold) {
      setPodcastSync('conflict');
      return;
    }
    // The active save already drains edits made while a request is in flight.
    if (queueSave.current) return queueSave.current;
    queueSave.current = Promise.resolve().then(async () => {
      try {
        while (!remoteQueue.current.hold) {
          const latest = remoteQueue.current.items;
          const snapshot = JSON.stringify(latest);
          const saved = await putPodcastQueue(remoteQueue.current.version, latest);
          remoteQueue.current.version = saved.version;
          window.dispatchEvent(
            new CustomEvent('wildstring:podcast-queue-saved', { detail: saved }),
          );
          if (JSON.stringify(remoteQueue.current.items) !== snapshot) continue;
          remoteQueue.current.items = saved.items;
          setPodcastQueueItems(saved.items);
          setPodcastSync('ready');
          return;
        }
      } catch (error) {
        const version = queueConflictVersion(error);
        if (version !== undefined) {
          conflictVersion.current = version;
          remoteQueue.current.hold = true;
          setPodcastSync('conflict');
          return;
        }
        setPodcastSync('error');
      } finally {
        queueSave.current = null;
      }
    });
    return queueSave.current;
  }

  function audibleFromItems(items: RemoteQueueItem[], tracks: Track[]) {
    const known = new Map<string, Track>();
    for (const track of accessQueue.current.queue) {
      const id = episodeId(track.id);
      if (id) known.set(id, track);
    }
    for (const track of tracks) {
      const id = episodeId(track.id);
      if (id) known.set(id, track);
    }
    return items.flatMap((item) => {
      const track = known.get(item.episode_id);
      return track ? [{ ...track, podcast_queue_origin: item.origin }] : [];
    });
  }

  function applyAudible(items: RemoteQueueItem[], tracks: Track[]) {
    const { queue: previous, index: at } = accessQueue.current;
    if (podcastLine.current === 'show' && previous[at]?.podcast_id) return;
    const audible = audibleFromItems(items, tracks);
    const currentTrack = previous[at];
    if (currentTrack?.podcast_queue_origin === 'auto') {
      replaceQueue([currentTrack, ...audible]);
      setIndex(0);
      return;
    }
    if (!currentTrack?.podcast_id) return;
    const found = audible.findIndex((track) => track.id === currentTrack.id);
    replaceQueue(found >= 0 ? audible : [currentTrack, ...audible]);
    setIndex(found >= 0 ? found : 0);
  }

  useEffect(() => {
    const synced = (event: Event) => {
      const saved = (event as CustomEvent<{ version: number; items: RemoteQueueItem[] }>).detail;
      if (!saved) return;
      remoteQueue.current = {
        version: saved.version,
        items: saved.items,
        loaded: true,
        hold: false,
      };
      conflictVersion.current = null;
      setPodcastQueueItems(saved.items);
      setPodcastSync('ready');
      // A show the user started keeps playing. Sync only reshapes the queue line.
      if (podcastLine.current !== 'queue') return;
      const { queue: audible, index: at } = accessQueue.current;
      if (!audible[at]?.podcast_id && at >= 0) return;
      if (!saved.items.length) {
        if (
          !castOutput.current &&
          (at < 0 || (audible[at]?.podcast_id && (!audio.current || audio.current.paused)))
        ) {
          audio.current?.pause();
          audio.current?.removeAttribute('src');
          audio.current?.load();
          replaceQueue([]);
          setIndex(-1);
        } else if (at >= 0 && audible[at]?.podcast_id) {
          replaceQueue([audible[at]]);
          setIndex(0);
        }
        return;
      }
      if (audibleFromItems(saved.items, []).length === saved.items.length) {
        applyAudible(saved.items, []);
        return;
      }
      void resolveQueuedTracks(saved.items)
        .then((tracks) => {
          if (remoteQueue.current.version === saved.version) {
            applyAudible(saved.items, tracks);
          }
        })
        .catch(() => {});
    };
    window.addEventListener('wildstring:podcast-queue-updated', synced);
    return () => window.removeEventListener('wildstring:podcast-queue-updated', synced);
  }, []);

  function isRemotePodcastEntryAlive(track: Track) {
    const id = episodeId(track.id);
    if (!id || track.podcast_queue_origin === 'auto' || !remoteQueue.current.loaded) return true;
    return remoteQueue.current.items.some((item) => item.episode_id === id);
  }

  function findQueueEntryIndex(
    list: { id: number; track: Track }[],
    candidate: { id: number; track: Track },
  ) {
    const byId = list.findIndex((entry) => entry.id === candidate.id);
    return byId >= 0 ? byId : list.findIndex((entry) => entry.track.id === candidate.track.id);
  }

  function createLiveQueueTargetResolver(
    candidate: { id: number; track: Track },
    exclude?: { entryId?: number; trackId?: string },
    ownership?: { isOwned?: () => boolean; markCompensated?: () => void },
  ): () => AutoAdvanceResolution {
    const wasRemoteAlive = isRemotePodcastEntryAlive(candidate.track);
    return (): AutoAdvanceResolution => {
      const { queueEntries: latestEntries } = accessQueue.current;
      const excludeStillById =
        exclude?.entryId !== undefined &&
        latestEntries.some((entry) => entry.id === exclude.entryId);
      const candidateStillById = latestEntries.some((entry) => entry.id === candidate.id);
      const isCandidate = (entry: { id: number; track: Track }) =>
        candidateStillById ? entry.id === candidate.id : entry.track.id === candidate.track.id;
      const filtered = latestEntries.filter((entry) => {
        if (exclude) {
          if (
            excludeStillById ? entry.id === exclude.entryId : entry.track.id === exclude.trackId
          ) {
            return false;
          }
        }
        if (isCandidate(entry) && !wasRemoteAlive) return true;
        return isRemotePodcastEntryAlive(entry.track);
      });
      const resolvedIdx = filtered.findIndex(isCandidate);
      if (resolvedIdx < 0) {
        return {
          valid: false,
          hasNext: false,
          retry: async () => false,
          isOwned: ownership?.isOwned,
          markCompensated: ownership?.markCompensated,
        };
      }
      return {
        valid: true,
        entries: filtered,
        index: resolvedIdx,
      };
    };
  }

  function runAutoAdvanceContinuation(
    compute: (skipped: Set<string>) => {
      entries: { id: number; track: Track }[];
      eligibleAfter: { id: number; track: Track }[];
    },
    onEmpty: () => void,
  ): Promise<boolean> {
    const skipped = new Set<string>();
    let chainIntent = podcastIntent.current;
    let chainDispatch = deviceDispatchEpoch.current;
    let compensated = false;
    const isChainOwned = () =>
      !compensated &&
      podcastIntent.current === chainIntent &&
      isDeviceDispatchAuthoritative(chainDispatch);
    const recordChainIntent = (intent: number) => {
      chainIntent = intent;
    };
    const recordChainDispatch = (dispatchEpoch: number) => {
      chainDispatch = dispatchEpoch;
    };
    const markChainCompensated = () => {
      compensated = true;
    };
    const advance = async (): Promise<boolean> => {
      const { entries, eligibleAfter } = compute(skipped);
      const candidate = eligibleAfter[0];
      if (!candidate) {
        desiredPlay.current = false;
        onEmpty();
        return false;
      }
      const candidateIdx = findQueueEntryIndex(entries, candidate);
      const tracks = entries.map((entry) => entry.track);
      if (!episodeId(candidate.track.id)) {
        return !!(await start(tracks, candidateIdx, undefined, true, true, false, null, {
          queueEntries: entries,
        }));
      }
      return !!(await start(tracks, candidateIdx, undefined, true, true, false, null, {
        intent: 'auto_advance',
        queueEntries: entries,
        onStartIntent: recordChainIntent,
        onDispatchClaimed: recordChainDispatch,
        onAutoAdvanceCompleted: async () => {
          skipped.add(candidate.track.id);
          return advance();
        },
        resolveAutoAdvance: (): AutoAdvanceResolution => {
          const latest = compute(skipped);
          const first = latest.eligibleAfter[0];
          const candidateStillById = latest.entries.some((entry) => entry.id === candidate.id);
          const isFirstCandidate =
            !!first &&
            (candidateStillById
              ? first.id === candidate.id
              : first.track.id === candidate.track.id);
          if (!isFirstCandidate) {
            return {
              valid: false,
              hasNext: latest.eligibleAfter.length > 0,
              retry: () => advance(),
              isOwned: isChainOwned,
              markCompensated: markChainCompensated,
            };
          }
          const resolvedIdx = findQueueEntryIndex(latest.entries, first);
          return {
            valid: true,
            entries: latest.entries,
            index: resolvedIdx < 0 ? 0 : resolvedIdx,
          };
        },
      }));
    };
    return advance();
  }

  useEffect(() => {
    if (fillingQueue || !deferredStep.current) return;
    const { direction, automatic, remote } = deferredStep.current;
    deferredStep.current = null;
    if (remote) remote();
    else step(direction, automatic);
  }, [fillingQueue, queueEntries]);

  function musicStep(
    tracks: Track[],
    index: number,
    direction: number,
    automatic: boolean,
    remote?: () => void,
  ) {
    const target = index + direction;
    const search = accessQueue.current.queueEntries[index]?.search;
    if (search && tracks[target]) return target;
    if (!search && automatic && mode === 'repeat_one') return index;
    const outside = target >= tracks.length || target < 0;
    if (outside && collectionError) fillMusicWindow();
    if (
      (fillingQueue || (collectionError && collectionRequest.current)) &&
      (mode === 'shuffle' || outside)
    ) {
      // A partial tail is not the end of the list. Resolve the step in the live mode.
      deferredStep.current = { direction, automatic, remote };
      return;
    }
    if (mode === 'shuffle') {
      if (direction < 0) return shuffleHistory.current.pop() ?? index;
      if (!shuffleBag.current.length)
        shuffleBag.current = tracks.map((_, i) => i).filter((i) => i !== index);
      if (!shuffleBag.current.length) return index;
      shuffleHistory.current.push(index);
      return shuffleBag.current.splice(Math.floor(Math.random() * shuffleBag.current.length), 1)[0];
    }
    return mode === 'repeat_all' ? (target + tracks.length) % tracks.length : target;
  }

  function stopAfterCurrent() {
    if (sleep !== 'track' && !(typeof sleep === 'number' && sleep <= Date.now())) return false;
    setSleep(null);
    desiredPlay.current = false;
    return true;
  }

  function step(direction: number, automatic = false) {
    const { queue: liveQueue, index: liveIndex, queueEntries: liveEntries } = accessQueue.current;
    if (!liveQueue.length) return;
    const liveCurrent = liveQueue[liveIndex];
    if (!automatic) heartRequest.current?.abort();
    if (automatic && stopAfterCurrent()) {
      audio.current?.pause();
      return;
    }
    if (liveCurrent?.podcast_id) {
      const finished = episodeId(liveCurrent.id);
      const dropFinished = () => {
        if (!finished) return;
        if (castOutput.current ? !automatic : liveCurrent.podcast_queue_origin === 'auto') return;
        const items = remoteQueue.current.items.filter((item) => item.episode_id !== finished);
        if (items.length !== remoteQueue.current.items.length) void commitQueue(items);
      };
      if (podcastLine.current === 'queue') {
        if (direction < 0) {
          if (liveIndex > 0) {
            start(liveQueue, liveIndex - 1, undefined, true, automatic, false, null, {
              queueEntries: liveEntries,
              requireLiveQueueEntry: !automatic,
            });
          }
          return;
        }
        if (castOutput.current && !automatic) {
          if (liveIndex + 1 < liveQueue.length) {
            start(liveQueue, liveIndex + 1, undefined, true, false, false, null, {
              queueEntries: liveEntries,
              requireLiveQueueEntry: true,
            });
          }
          return;
        }
        const later = liveQueue.slice(liveIndex + 1);
        dropFinished();
        if (!later.length) return;
        if (automatic) {
          const finishedTrackId = liveCurrent.id;
          const finishedEntryId = liveEntries[liveIndex]?.id;
          void runAutoAdvanceContinuation(
            (skipped) => {
              const { queueEntries: latestEntries, index: latestIndex } = accessQueue.current;
              let finishedPos =
                finishedEntryId !== undefined
                  ? latestEntries.findIndex((item) => item.id === finishedEntryId)
                  : -1;
              if (finishedPos < 0) {
                finishedPos =
                  latestEntries[latestIndex]?.track.id === finishedTrackId
                    ? latestIndex
                    : latestEntries.findIndex((item) => item.track.id === finishedTrackId);
              }
              const beforeRaw = finishedPos >= 0 ? latestEntries.slice(0, finishedPos) : [];
              const afterRaw =
                finishedPos >= 0 ? latestEntries.slice(finishedPos + 1) : latestEntries;
              const before = beforeRaw.filter((entry) => isRemotePodcastEntryAlive(entry.track));
              const after = afterRaw.filter((entry) => isRemotePodcastEntryAlive(entry.track));
              const entries = [...before, ...after];
              const eligibleAfter = after.filter((entry) => !skipped.has(entry.track.id));
              return { entries, eligibleAfter };
            },
            () => {
              if (!castOutput.current) podcastProgress.current?.leave();
            },
          );
          return;
        }
        const withoutEntries = liveEntries.filter((_, position) => position !== liveIndex);
        const without = withoutEntries.map((entry) => entry.track);
        const at = without.findIndex((track) => track.id === later[0].id);
        const targetPos = at < 0 ? 0 : at;
        const targetEntry = withoutEntries[targetPos];
        start(without, targetPos, undefined, true, false, false, null, {
          queueEntries: withoutEntries,
          resolveAutoAdvance: targetEntry
            ? createLiveQueueTargetResolver(targetEntry, {
                entryId: liveEntries[liveIndex]?.id,
                trackId: liveCurrent.id,
              })
            : undefined,
        });
        return;
      }
      const activeTrack = liveCurrent;
      const activeShow = activeTrack.podcast_id!;
      const manualCast = !!castOutput.current && !automatic;
      const stepShow = (detail: PodcastPlaybackOrder, preference: typeof podcastPreference) => {
        const effectivePreference =
          manualCast && !podcastAutoContinues(preference)
            ? { ...preference, order: 'follow' as const, autoContinue: true }
            : preference;
        const skipped = new Set(dismissedEpisodes.current);
        let dropped = false;
        let chainIntent = podcastIntent.current;
        let chainDispatch = deviceDispatchEpoch.current;
        let compensated = false;
        const isChainOwned = () =>
          !compensated &&
          podcastIntent.current === chainIntent &&
          isDeviceDispatchAuthoritative(chainDispatch);
        const recordChainIntent = (intent: number) => {
          chainIntent = intent;
        };
        const recordChainDispatch = (dispatchEpoch: number) => {
          chainDispatch = dispatchEpoch;
        };
        const markChainCompensated = () => {
          compensated = true;
        };
        const advanceFrom = async (fromTrackId: string): Promise<boolean> => {
          const upcoming = adjacentPodcastEpisode(
            fromTrackId,
            detail,
            effectivePreference,
            skipped,
            direction < 0 ? -1 : 1,
            { listOrder: activeTrack.podcast_list_order },
          );
          if (!upcoming) {
            if (automatic && direction > 0 && !dropped) {
              dropped = true;
              dropFinished();
            }
            if (automatic) {
              desiredPlay.current = false;
              if (!castOutput.current) podcastProgress.current?.leave();
            }
            return false;
          }
          if (direction > 0 && !dropped) {
            dropped = true;
            dropFinished();
          }
          const candidate: Track = {
            ...upcoming,
            podcast_queue_origin: 'auto',
            ...(activeTrack.podcast_list_order
              ? { podcast_list_order: activeTrack.podcast_list_order }
              : {}),
          };
          const candidateEntries = createQueueEntries([candidate]);
          return !!(await start([candidate], 0, undefined, true, automatic, false, null, {
            intent: automatic ? 'auto_advance' : 'user_select',
            queueEntries: candidateEntries,
            skipCompleted: effectivePreference.skipCompleted !== false,
            onStartIntent: automatic && direction > 0 ? recordChainIntent : undefined,
            onDispatchClaimed: automatic && direction > 0 ? recordChainDispatch : undefined,
            onAutoAdvanceCompleted:
              automatic && direction > 0
                ? async () => {
                    skipped.add(upcoming.id);
                    return advanceFrom(upcoming.id);
                  }
                : undefined,
            resolveAutoAdvance:
              automatic && direction > 0
                ? (): AutoAdvanceResolution => {
                    if (dismissedEpisodes.current.has(upcoming.id)) {
                      skipped.add(upcoming.id);
                      return {
                        valid: false,
                        hasNext: !!adjacentPodcastEpisode(
                          upcoming.id,
                          detail,
                          effectivePreference,
                          skipped,
                          1,
                          { listOrder: activeTrack.podcast_list_order },
                        ),
                        retry: () => advanceFrom(upcoming.id),
                        isOwned: isChainOwned,
                        markCompensated: markChainCompensated,
                      };
                    }
                    return { valid: true, entries: candidateEntries, index: 0 };
                  }
                : undefined,
          }));
        };
        void advanceFrom(activeTrack.id);
      };
      if (podcastDetail?.podcast.id === activeShow && preferenceShowRef.current === activeShow) {
        stepShow(podcastDetail, podcastPreference);
        return;
      }
      const intentSnapshot = podcastIntent.current;
      void (async () => {
        const pending = pendingPodcastPreferences.current.get(activeShow);
        const revision = preferenceRev.current;
        const prefs = pending ? null : await getQueuePreferences().catch(() => null);
        if (intentSnapshot !== podcastIntent.current) return;
        const resolvedPref =
          prefs && revision === preferenceRev.current
            ? syncPodcastPreferenceCache(userId, activeShow, prefs)
            : (pendingPodcastPreferences.current.get(activeShow) ??
              readPodcastPreference(userId, activeShow));
        preferenceShowRef.current = activeShow;
        setPodcastPreference(resolvedPref);
        if (!manualCast && !podcastAutoContinues(resolvedPref)) return;
        try {
          const detail =
            podcastDetail?.podcast.id === activeShow
              ? podcastDetail
              : await api<PodcastPlaybackOrder>(
                  `/podcasts/${encodeURIComponent(activeShow)}/playback`,
                );
          if (intentSnapshot !== podcastIntent.current) return;
          setPodcastDetail(detail);
          setPodcastQueueStatus('ready');
          stepShow(detail, resolvedPref);
        } catch {
          if (intentSnapshot === podcastIntent.current) setPodcastQueueStatus('error');
        }
      })();
      return;
    }
    const target = musicStep(liveQueue, liveIndex, direction, automatic);
    if (target === undefined) return;
    if (target >= 0 && target < liveQueue.length) {
      if (!automatic && direction > 0) feedback('skip');
      start(
        liveQueue,
        target,
        undefined,
        true,
        automatic,
        false,
        liveQueue === queue ? heart : null,
        {
          queueEntries: liveEntries,
          requireLiveQueueEntry: !automatic && !!liveEntries[target]?.track.podcast_id,
        },
      );
    } else if (
      automatic &&
      target === liveQueue.length &&
      heart &&
      heart.library === selectedLibrary() &&
      desiredPlay.current
    ) {
      void continueDaily(heart);
    }
  }

  async function continueDaily(batch: HeartBatch) {
    heartRequest.current?.abort();
    const request = new AbortController();
    heartRequest.current = request;
    try {
      const daily = await api<DailyRecommendation | undefined>('/recommendations/daily/cached', {
        signal: request.signal,
      });
      if (
        !daily ||
        request.signal.aborted ||
        !desiredPlay.current ||
        libraryUser() !== userId ||
        selectedLibrary() !== batch.library ||
        (typeof sleep === 'number' && sleep <= Date.now())
      )
        return;
      const candidates = [
        ...new Map(daily.items.map(({ track }) => [track.id, track])).values(),
      ].filter((track) => !track.podcast_id && !trackUnavailableReason(track));
      const played = new Set(queue.map((track) => track.id));
      const fresh = batch.recommended
        ? candidates
        : candidates.filter((track) => !played.has(track.id));
      const tracks = fresh.length ? fresh : candidates;
      for (let i = tracks.length - 1; i > 0; i--) {
        const j = Math.floor(Math.random() * (i + 1));
        [tracks[i], tracks[j]] = [tracks[j], tracks[i]];
      }
      if (!tracks.length) return;
      if (tracks[0].id === current?.id) {
        if (tracks.length === 1) return;
        [tracks[0], tracks[1]] = [tracks[1], tracks[0]];
      }
      start(tracks.slice(0, MUSIC_QUEUE_LIMIT), 0, 0, true, true, false, {
        ...batch,
        recommended: true,
      });
    } catch {
      // Cached recommendations are optional. Leave the completed queue available for replay.
    }
  }

  async function playPodcastEpisode(
    track: Track,
    { restart = false, seconds }: { restart?: boolean; seconds?: number } = {},
  ) {
    await start([track], 0, seconds, true, false, restart, null, {
      podcastLine: 'show',
      intent: 'user_select',
    });
  }

  async function queuePodcast(tracks: Track[], next: boolean) {
    try {
      await ensureRemoteQueue();
    } catch {
      setPodcastSync('error');
    }
    const audible = accessQueue.current;
    const currentId = episodeId(audible.queue[audible.index]?.id);
    let items = remoteQueue.current.items;
    const queued: Track[] = [];
    for (const track of tracks) {
      const id = episodeId(track.id);
      if (!id) continue;
      const nextItems = placeQueuedEpisode(items, id, next, currentId);
      if (nextItems === items) continue;
      items = nextItems;
      queued.push({ ...track, podcast_queue_origin: 'manual' });
    }
    if (items === remoteQueue.current.items) return;
    if (items.length > COLLECTION_LIMIT) {
      setError(i18n.t('playerPage.queueLimitMessage', { limit: COLLECTION_LIMIT }));
      return;
    }
    void commitQueue(items);
    if (podcastLine.current !== 'queue') return;
    if (audibleFromItems(items, queued).length === items.length) {
      applyAudible(items, queued);
      return;
    }
    const resolved = await resolveQueuedTracks(items).catch(() => queued);
    if (podcastLine.current === 'queue') applyAudible(remoteQueue.current.items, resolved);
  }

  function addToQueue(tracks: Track[], next = false, playNow = false) {
    heartRequest.current?.abort();
    tracks = tracks.filter((track) => !trackUnavailableReason(track));
    if (!tracks.length) {
      setError(i18n.t('playerPage.noPlayableTracks'));
      return false;
    }
    if (tracks.every((track) => track.podcast_id)) {
      void queuePodcast(tracks, next);
      return true;
    }
    const { queueEntries: live, index } = accessQueue.current;
    const active = live[index];
    const overflow = live.length + tracks.length - MUSIC_QUEUE_LIMIT;
    let kept = live;
    const source = collection.current;
    if (overflow > 0) {
      const candidates = live.flatMap((entry, i) =>
        entry !== active && entry.sourceIndex !== undefined ? [i] : [],
      );
      if (overflow > candidates.length) {
        setError(i18n.t('playerPage.queueLimitMessage', { limit: MUSIC_QUEUE_LIMIT }));
        return false;
      }
      candidates.sort((a, b) => Math.abs(b - index) - Math.abs(a - index) || b - a);
      const removed = new Set(candidates.slice(0, overflow));
      kept = live.filter((entry, i) => {
        if (!removed.has(i)) return true;
        if (source) {
          if (i < index) source.offset = Math.max(source.offset, entry.sourceIndex! + 1);
          else source.end = Math.min(source.end, entry.sourceIndex!);
        }
        return false;
      });
    }
    const currentIndex = kept.indexOf(active);
    const at = next ? currentIndex + 1 : kept.length;
    const inserted = createQueueEntries(tracks);
    if (playNow) inserted[0].search = true;
    const entries = [...kept.slice(0, at), ...inserted, ...kept.slice(at)];
    const batch = source ? heartAfterCollection(source.total, source.end) : heart;
    if (playNow || (index < 0 && next)) {
      startMusicEntries(entries, at, batch);
    } else {
      setQueueEntries(entries);
      setIndex(currentIndex);
      setHeart(batch);
    }
    collection.current = source;
    return true;
  }

  function playSearch(track: Track) {
    if (!current || activeBookId || queue.some((item) => item.podcast_id)) return start([track], 0);
    addToQueue([track], true, true);
  }

  function seek(value: number, released = false) {
    heartRequest.current?.abort();
    if (!audio.current || !current || !duration) return;
    localAudioOwned.current = true;
    pendingSeekFromLoad.current = false;
    suppressSeekCheckpoint.current = false;
    const target = Math.max(0, Math.min(value, duration - 0.05));
    const id = episodeId(current.id);
    const restartingRead = !!podcastRead.current;
    if (id && (audio.current.paused || restartingRead)) resumeSeek.current = target;
    if (restartingRead || podcastStartRead.current) {
      cancelPodcastIntent();
    }
    if (
      planRef.current?.mode === 'transcode' ||
      (loading.current && qualityRef.current !== 'original')
    ) {
      void loadSource(
        current,
        target,
        loading.current ? desiredPlay.current : !audio.current.paused,
        released ? 0 : 150,
      );
    } else if (audio.current.readyState < 1 || pendingSeek.current !== null) {
      pendingSeek.current = target;
      position.set(target);
    } else {
      tracker.current.beforeSeek(audio.current);
      audio.current.currentTime = target;
      position.set(target);
    }
    if (restartingRead) {
      desiredPlay.current = false;
      resume();
    }
  }

  function toggle() {
    heartRequest.current?.abort();
    if (!current || !audio.current) return;
    if (podcastRead.current || playAfterSeek.current) {
      pauseUser();
      return;
    }
    if (loading.current) {
      if (desiredPlay.current) pauseUser();
      else playLocal();
      return;
    }
    if (!audio.current.paused) {
      pauseUser();
    } else {
      setError('');
      const id = episodeId(current.id);
      if (id) {
        resume();
        return;
      }
      if (
        (id && !podcastProgress.current?.isActive(id)) ||
        audio.current.error ||
        audio.current.ended ||
        !audio.current.getAttribute('src')
      )
        start(queue, index);
      else playLocal();
    }
  }

  function changeQuality(value: string) {
    qualityRef.current = value;
    setQuality(value);
    if (current && audio.current) {
      const seconds =
        planRef.current?.mode === 'transcode'
          ? offset.current + audio.current.currentTime
          : audio.current.currentTime;
      void loadSource(
        current,
        loading.current ? position.read() : seconds,
        loading.current ? desiredPlay.current : !audio.current.paused,
      );
    }
  }

  function setPlaybackRate(value: number) {
    if (!current?.podcast_id) return;
    if (audio.current) tracker.current.sample(audio.current);
    const next = normalizePlaybackRate(value);
    playbackRateRef.current = next;
    setPlaybackRateState(next);
    if (audio.current) audio.current.playbackRate = next;
  }

  async function mediaError() {
    const attempt = generation.current;
    const code = audio.current?.error?.code;
    if (playAfterSeek.current) {
      playAfterSeek.current = false;
      desiredPlay.current = false;
    }
    setBuffering(false);
    setPlaying(false);
    if (!current || loading.current || !audio.current?.getAttribute('src')) return;
    try {
      if (current.podcast_id) {
        // The podcast stream route is GET-only; a one-byte range read surfaces the server's error code.
        const response = await fetch(audio.current.currentSrc, { headers: { Range: 'bytes=0-0' } });
        if (attempt !== generation.current) return;
        if (response.status === 401) {
          window.dispatchEvent(new Event('wildstring:unauthorized'));
          return;
        }
        if (!response.ok) {
          const detail = await response
            .json()
            .then((body: { detail?: unknown }) => body?.detail)
            .catch(() => undefined);
          setError(
            typeof detail === 'string'
              ? errorCodeMessage(detail)
              : i18n.t('playerPage.cannotPlayPodcastStatus', {
                  status: response.status,
                }),
          );
          return;
        }
        void response.body?.cancel();
        setError(
          code === 3 || code === 4
            ? i18n.t('playerPage.cannotDecodePodcast')
            : i18n.t('playerPage.podcastAudioDisconnected'),
        );
        return;
      }
      // HEAD diagnoses expired sessions, missing files and changed sources without downloading audio.
      const response = await fetch(audio.current.currentSrc, {
        method: 'HEAD',
      });
      if (attempt !== generation.current) return;
      if (response.status === 401) {
        window.dispatchEvent(new Event('wildstring:unauthorized'));
        return;
      }
      if (response.status === 404 || response.status === 409) {
        setError(i18n.t('playerPage.audioFileChangedOrUnreadable'));
        return;
      }
      if (planRef.current?.mode === 'transcode') {
        setError(i18n.t('playerPage.transcodeFailedOrBusy'));
        return;
      }
      setError(
        code === 3 || code === 4
          ? i18n.t('playerPage.cannotDecodeOriginal')
          : i18n.t('playerPage.audioDisconnected'),
      );
    } catch {
      if (attempt === generation.current) setError(i18n.t('playerPage.cannotConnectMusicService'));
    }
  }

  return {
    activeBookId,
    setActiveBookId,
    audio,
    castOutput,
    cancelPodcastIntent,
    restoringPosition: () => suppressSeekCheckpoint.current && !localAudioOwned.current,
    currentPodcastIntent: () => podcastIntent.current,
    isPodcastIntentCurrent: (intent: number) => intent === podcastIntent.current,
    currentDeviceDispatch: () => deviceDispatchEpoch.current,
    claimDeviceDispatch,
    claimPendingDeviceDispatch,
    settleDeviceDispatch,
    abandonDeviceDispatch,
    isDeviceDispatchAuthoritative,
    hasNewerSettledDispatch,
    hasActivePreparation,
    pendingPlay: () => (loading.current || playAfterSeek.current) && desiredPlay.current,
    isDeviceDispatchCurrent: (epoch: number) => epoch === deviceDispatchEpoch.current,
    isPreparingCastResume: () => !!podcastRead.current,
    async prepareCastResume(track: Track, seconds: number, explicit: number | null) {
      const store = podcastProgress.current;
      const id = episodeId(track.id);
      if (!store || !id || podcastRead.current) return;
      const intent = cancelPodcastIntent();
      const startOutput = castOutput.current;
      if (startOutput) activePreparations.current.add(intent);
      const releasePreparation = () => {
        activePreparations.current.delete(intent);
      };
      const controller = new AbortController();
      podcastRead.current = controller;
      setError('');
      let handedOff = false;
      try {
        const prepared = await prepareResume(
          store,
          track,
          id,
          intent,
          controller.signal,
          explicit,
          () => seconds,
        );
        if (!prepared || !prepared.isCurrent()) return;
        handedOff = true;
        return {
          ...prepared,
          intent,
          releasePreparation,
        };
      } catch (reason) {
        if (
          intent === podcastIntent.current &&
          !(reason instanceof DOMException && reason.name === 'AbortError')
        )
          setError(i18n.t('playerPage.cannotReadPodcastProgress'));
      } finally {
        if (podcastRead.current === controller) podcastRead.current = null;
        if (!handedOff) {
          releasePreparation();
          if (
            startOutput &&
            intent === podcastIntent.current &&
            castOutput.current === startOutput
          ) {
            await startOutput.reconcilePendingPlayback();
          }
        }
      }
    },
    followCastMusic(entryId: number) {
      const live = accessQueue.current;
      const next = live.queueEntries.findIndex((item) => item.id === entryId);
      if (next >= 0 && next !== live.index && !live.queue.some((track) => track.podcast_id)) {
        deferredStep.current = null;
        setIndex(next);
      }
    },
    leaveCastPodcast() {
      castingEpisode.current = false;
      podcastProgress.current?.leave();
    },
    advanceCastMixedEpisode(tracks: Track[], target: number, entries?: typeof queueEntries) {
      if (stopAfterCurrent()) return;
      const initialEntries = entries && entries.length ? entries : createQueueEntries(tracks);
      const anchorIndex = Math.max(0, target - 1);
      const anchorEntry = initialEntries[anchorIndex];
      return runAutoAdvanceContinuation(
        (skipped) => {
          const liveEntries = accessQueue.current.queueEntries.length
            ? accessQueue.current.queueEntries
            : initialEntries;
          let anchorPos = -1;
          if (target > 0 && anchorEntry) {
            anchorPos = liveEntries.findIndex((item) => item.id === anchorEntry.id);
            if (anchorPos < 0) {
              anchorPos =
                liveEntries[anchorIndex]?.track.id === anchorEntry.track.id
                  ? anchorIndex
                  : liveEntries.findIndex((item) => item.track.id === anchorEntry.track.id);
            }
          }
          const filtered = liveEntries.filter(
            (entry, idx) => idx <= anchorPos || isRemotePodcastEntryAlive(entry.track),
          );
          const startPos = anchorPos >= 0 ? Math.min(anchorPos + 1, filtered.length) : 0;
          const eligibleAfter = filtered
            .slice(startPos)
            .filter((entry) => !skipped.has(entry.track.id));
          return { entries: filtered, eligibleAfter };
        },
        () => {},
      );
    },
    async syncCastEpisode(
      track: Track,
      session: string,
      seconds: number,
      duration: number,
      event: PodcastProgressEvent,
      force = false,
    ) {
      const store = podcastProgress.current;
      const id = episodeId(track.id);
      if (
        !store ||
        !id ||
        !castingEpisode.current ||
        !store.isActive(id) ||
        store.read(id)?.session_id !== session
      )
        return;
      store.activate(id);
      store.checkpoint(id, seconds, duration, event, force || event !== 'progress');
      if (event !== 'ended') return;
      const intent = podcastIntent.current;
      if ((await store.finish(id)) && intent === podcastIntent.current && castOutput.current)
        step(1, true);
    },
    podcastProgressPrompt,
    podcastProgressMessage,
    answerPodcastProgress: (choice: 'remote' | 'local' | null) => answerProgress.current(choice),
    podcastProgressConflict:
      !!episodeId(current?.id) && !!podcastProgress.current?.conflicted(episodeId(current?.id)!),
    takeOverPodcastProgress: () => {
      const id = episodeId(current?.id);
      if (id) {
        checkpointPodcast('progress');
        const session = podcastProgress.current?.takeOver(id);
        if (session) castOutput.current?.takeOver(session);
      }
    },
    queue,
    queueEntries,
    index,
    current,
    playing,
    wantsPlayback: playing || ((loading.current || !!current?.podcast_id) && desiredPlay.current),
    position,
    duration,
    ...volumeControl,
    error: error || collectionError,
    buffering,
    quality,
    playbackRate,
    podcastPreference,
    podcastQueueStatus,
    podcastQueueItems,
    restorePodcast(tracks: Track[], target: number, seconds: number, pending?: RemoteQueue) {
      if (pending) {
        remoteQueue.current = { ...pending, loaded: true, hold: false };
        setPodcastQueueItems(pending.items);
        conflictVersion.current = null;
        setPodcastSync('ready');
      }
      start(tracks, target, seconds, false, false, false, null, {
        podcastLine: pending ? 'queue' : 'show',
      });
    },
    podcastLine: podcastLine.current,
    podcastPreview: podcastLine.current === 'queue' ? [] : podcastPreview,
    podcastSync,
    podcastPreferenceFailed,
    retryPodcastSync: () => {
      const show = current?.podcast_id;
      if (show && podcastPreferenceFailed) {
        const preference = pendingPodcastPreferences.current.get(show);
        if (preference) persistPodcastPreference(show, { ...preference });
      }
      if (podcastSync === 'error' && !remoteQueue.current.hold) {
        void commitQueue(remoteQueue.current.items);
      }
    },
    useServerPodcastQueue: async () => {
      try {
        const remote = await getPodcastQueue();
        remoteQueue.current = {
          version: remote.version,
          items: remote.items,
          loaded: true,
          hold: false,
        };
        setPodcastQueueItems(remote.items);
        conflictVersion.current = null;
        const tracks = remote.items.length ? await resolveQueuedTracks(remote.items) : [];
        const { queue: audible, index: at } = accessQueue.current;
        const playing = audible[at];
        if (podcastLine.current === 'queue' && playing?.podcast_id) {
          const found = tracks.findIndex((track) => track.id === playing.id);
          if (found >= 0) {
            replaceQueue(tracks);
            setIndex(found);
          } else {
            replaceQueue([{ ...playing, podcast_queue_origin: 'auto' }, ...tracks]);
            setIndex(0);
          }
        }
        setPodcastSync('ready');
      } catch {
        setPodcastSync('error');
      }
    },
    overwritePodcastQueue: async () => {
      const version = conflictVersion.current ?? (await getPodcastQueue()).version;
      remoteQueue.current.version = version;
      remoteQueue.current.hold = false;
      await commitQueue(remoteQueue.current.items);
    },
    dismissPodcastPreview: (id: string) => {
      dismissedEpisodes.current.add(id);
      setDismissedTick((value) => value + 1);
    },
    setPodcastPreference: (value: PodcastPreference) => {
      if (!current?.podcast_id) return;
      preferenceRev.current += 1;
      preferenceShowRef.current = current.podcast_id;
      const next = { ...value, autoContinue: value.order !== 'off' };
      savePodcastPreference(userId, current.podcast_id, next);
      setPodcastPreference(next);
      persistPodcastPreference(current.podcast_id, next);
    },
    changeQuality,
    setPlaybackRate,
    plan,
    mode: current?.podcast_id ? ('sequential' as const) : mode,
    setMode: (value: PlaybackMode) => {
      heartRequest.current?.abort();
      const entry = queueEntries[index];
      if (entry?.search)
        setQueueEntries((items) =>
          items.map((item) => (item === entry ? { ...item, search: false } : item)),
        );
      setMode(value);
    },
    sleep,
    sleepLabel:
      sleep === 'track'
        ? current?.podcast_id
          ? i18n.t('playerPage.stopAfterEpisode')
          : i18n.t('playerPage.stopAfterTrack')
        : typeof sleep === 'number'
          ? i18n.t('playerPage.stopAfterMinutes', {
              minutes: Math.max(1, Math.ceil((sleep - clock) / 60000)),
            })
          : i18n.t('playerPage.sleepTimer'),
    setSleepTimer: (minutes: number | 'track' | null) => {
      heartRequest.current?.abort();
      setClock(Date.now());
      setSleep(minutes === 'track' || minutes === null ? minutes : Date.now() + minutes * 60000);
    },
    playbackTime: () => offset.current + (audio.current?.currentTime || 0),
    playbackLabel: objectUrl.current
      ? i18n.t('playerPage.playbackOffline')
      : plan?.mode === 'transcode'
        ? `AAC ${plan.output.bitrate_kbps} kbps`
        : i18n.t('playerPage.playbackDirect'),
    start,
    retryPlayback: () => {
      if (permissionBlocked.current) toggle();
      else if (collectionError && !error) fillMusicWindow();
      else start(queue, index);
    },
    heart,
    startCollection,
    fillingQueue,
    canRetryWindow: !!collectionError,
    musicStep,
    stopAfterCurrent,
    playPodcastEpisode,
    playPodcastQueue: async (
      episodeId?: string,
    ): Promise<'empty' | 'failed' | 'started' | 'cancelled'> => {
      if (remoteQueue.current.loaded && !remoteQueue.current.items.length) return 'empty';
      const intent = cancelPodcastIntent();
      const startOutput = castOutput.current;
      if (startOutput) activePreparations.current.add(intent);
      const prepareDispatch = deviceDispatchEpoch.current;
      let handedToStart = false;
      try {
        try {
          await ensureRemoteQueue();
        } catch {
          setPodcastSync('error');
          return 'failed';
        }
        if (
          intent !== podcastIntent.current ||
          prepareDispatch !== deviceDispatchEpoch.current ||
          castOutput.current !== startOutput
        )
          return 'cancelled';
        const items = remoteQueue.current.items;
        if (!items.length) return 'empty';
        const startAt = (tracks: Track[]) => {
          if (!episodeId) return 0;
          return tracks.findIndex((track) => track.id === `podcast_ep_${episodeId}`);
        };
        const startLiveQueue = async (
          tracks: Track[],
        ): Promise<'empty' | 'started' | 'cancelled'> => {
          const target = startAt(tracks);
          if (target < 0 || !tracks.length) return 'empty';
          const initialEntries = createQueueEntries(tracks);
          const targetEntry = initialEntries[target];
          let targetIntent = podcastIntent.current;
          let targetDispatch = deviceDispatchEpoch.current;
          let compensated = false;
          const isOwned = () =>
            !compensated &&
            podcastIntent.current === targetIntent &&
            isDeviceDispatchAuthoritative(targetDispatch);
          const markCompensated = () => {
            compensated = true;
          };
          handedToStart = true;
          activePreparations.current.delete(intent);
          const started = start(tracks, target, undefined, true, false, false, null, {
            podcastLine: 'queue',
            intent: 'user_select',
            queueEntries: initialEntries,
            onStartIntent: (nextIntent) => {
              targetIntent = nextIntent;
            },
            onDispatchClaimed: (dispatchEpoch) => {
              targetDispatch = dispatchEpoch;
            },
            resolveAutoAdvance: targetEntry
              ? (): AutoAdvanceResolution => {
                  if (!isRemotePodcastEntryAlive(targetEntry.track)) {
                    return {
                      valid: false,
                      hasNext: false,
                      retry: async () => false,
                      isOwned,
                      markCompensated,
                    };
                  }
                  const liveEntries = initialEntries.filter((entry) =>
                    isRemotePodcastEntryAlive(entry.track),
                  );
                  const liveIdx = findQueueEntryIndex(liveEntries, targetEntry);
                  if (liveIdx < 0) {
                    return {
                      valid: false,
                      hasNext: false,
                      retry: async () => false,
                      isOwned,
                      markCompensated,
                    };
                  }
                  return {
                    valid: true,
                    entries: liveEntries,
                    index: liveIdx,
                  };
                }
              : undefined,
          });
          if (!started) {
            handedToStart = false;
            return 'empty';
          }
          return (await started) ? 'started' : 'cancelled';
        };
        const known = audibleFromItems(items, []);
        if (known.length === items.length) {
          return await startLiveQueue(known);
        }
        try {
          const tracks = await resolveQueuedTracks(items);
          if (
            intent !== podcastIntent.current ||
            prepareDispatch !== deviceDispatchEpoch.current ||
            castOutput.current !== startOutput
          )
            return 'cancelled';
          return await startLiveQueue(tracks);
        } catch {
          setPodcastSync('error');
          return 'failed';
        }
      } finally {
        activePreparations.current.delete(intent);
        if (
          !handedToStart &&
          startOutput &&
          intent === podcastIntent.current &&
          castOutput.current === startOutput
        ) {
          await startOutput.reconcilePendingPlayback();
        }
      }
    },
    removePodcastQueueEpisode: (id: string) => {
      const cleanId = episodeId(id) ?? id;
      const nextItems = remoteQueue.current.items.filter((item) => item.episode_id !== cleanId);
      void commitQueue(nextItems);
      const trackId = `podcast_ep_${cleanId}`;
      const { queue: liveQueue, index: liveIndex } = accessQueue.current;
      const target = liveQueue.findIndex((item) => item.id === trackId);
      if (target < 0) return;
      if (target !== liveIndex) {
        setQueueEntries((items) => items.filter((_, i) => i !== target));
        if (target < liveIndex) setIndex(liveIndex - 1);
        return;
      }
      if (!playing && !castOutput.current) {
        const remaining = liveQueue.filter((_, i) => i !== target);
        if (remaining.length) {
          start(remaining, 0, undefined, false);
        } else {
          audio.current?.pause();
          audio.current?.removeAttribute('src');
          audio.current?.load();
          replaceQueue([]);
          setIndex(-1);
        }
      }
    },
    step,
    seek,
    toggle,
    resume,
    pause: pauseUser,
    refreshTrack,
    addToQueue,
    playSearch,
    playNext: (track: Track) => addToQueue([track], true),
    move: (from: number, to: number) => {
      heartRequest.current?.abort();
      const { queue: liveQueue, index: liveIndex, queueEntries: liveEntries } = accessQueue.current;
      if (from < 0 || to < 0 || from >= liveQueue.length || to >= liveQueue.length || from === to) {
        return;
      }
      const next = [...liveEntries];
      next.splice(to, 0, next.splice(from, 1)[0]);
      const moved = next[to];
      if (moved.track.podcast_queue_origin === 'rule')
        next[to] = { ...moved, track: { ...moved.track, podcast_queue_origin: 'manual' } };
      setQueueEntries(next);
      if (from === liveIndex) setIndex(to);
      else if (from < liveIndex && to >= liveIndex) setIndex(liveIndex - 1);
      else if (from > liveIndex && to <= liveIndex) setIndex(liveIndex + 1);
      if (next.some(({ track }) => track.podcast_id)) {
        const items: RemoteQueueItem[] = [];
        for (const { track } of next) {
          const id = episodeId(track.id);
          if (!id || track.podcast_queue_origin === 'auto') continue;
          items.push({
            episode_id: id,
            origin: track.podcast_queue_origin === 'rule' ? 'rule' : 'manual',
          });
        }
        void commitQueue(items);
      }
    },
    enqueue: (track: Track) => addToQueue([track]),
    remove: (target: number) => {
      heartRequest.current?.abort();
      const { queue: liveQueue, index: liveIndex } = accessQueue.current;
      if (target === liveIndex) return;
      const track = liveQueue[target];
      if (track?.podcast_queue_origin === 'auto') {
        dismissedEpisodes.current.add(track.id);
        setDismissedTick((value) => value + 1);
      } else if (track?.podcast_id) {
        const id = episodeId(track.id);
        if (id)
          void commitQueue(remoteQueue.current.items.filter((item) => item.episode_id !== id));
      }
      setQueueEntries((items) => items.filter((_, i) => i !== target));
      if (target < liveIndex) setIndex(liveIndex - 1);
    },
    audioEvents: {
      onLoadedMetadata: () => {
        if (audio.current)
          audio.current.playbackRate = current?.podcast_id ? playbackRateRef.current : 1;
        if (audio.current && pendingSeek.current !== null) {
          const target = pendingSeek.current;
          const fromLoad = pendingSeekFromLoad.current;
          pendingSeek.current = null;
          pendingSeekFromLoad.current = false;
          const before = audio.current.currentTime;
          audio.current.currentTime = target;
          if (fromLoad && (audio.current.seeking || audio.current.currentTime !== before)) {
            suppressSeekCheckpoint.current = true;
          }
          if (playAfterSeek.current && !audio.current.seeking && desiredPlay.current) playLocal();
        }
      },
      onPlay: () => {
        localAudioOwned.current = true;
        setPlaying(true);
      },
      onPause: () => {
        if (audio.current) tracker.current.playing(audio.current, false);
        setPlaying(false);
        if ((!loading.current && !playAfterSeek.current) || !desiredPlay.current)
          setBuffering(false);
      },
      onSeeking: () => {
        if (audio.current) tracker.current.beforeSeek(audio.current);
      },
      onSeeked: () => {
        if (suppressSeekCheckpoint.current) {
          suppressSeekCheckpoint.current = false;
        } else {
          checkpointPodcast('seek', true);
          if (audio.current?.paused) saveRef.current();
        }
        if (audio.current) tracker.current.afterSeek(audio.current);
        if (playAfterSeek.current && desiredPlay.current) playLocal();
      },
      onPlaying: () => {
        localAudioOwned.current = true;
        const id = episodeId(current?.id);
        if (id) podcastProgress.current?.activate(id);
        if (audio.current) tracker.current.playing(audio.current, true);
        setBuffering(false);
        setError('');
      },
      onWaiting: () => {
        if (audio.current) tracker.current.playing(audio.current, false);
        if (!audio.current?.paused || (loading.current && desiredPlay.current)) setBuffering(true);
      },
      onTimeUpdate: () => {
        if (loading.current || pendingSeek.current !== null) return;
        if (!castOutput.current && typeof sleep === 'number' && Date.now() >= sleep) {
          desiredPlay.current = false;
          audio.current?.pause();
          setSleep(null);
        }
        if (audio.current) tracker.current.sample(audio.current);
        position.set(offset.current + (audio.current?.currentTime || 0));
      },
      onDurationChange: () => {
        if (loading.current || planRef.current?.mode === 'transcode') return;
        const value = audio.current?.duration;
        if (value && Number.isFinite(value) && value > 0) setDuration(value);
      },
      onEnded: () => {
        if (loading.current || castingEpisode.current) return;
        checkpointPodcast('ended', true);
        if (audio.current) tracker.current.finish(audio.current);
        setPlaying(false);
        setBuffering(false);
        feedback('complete');
        const id = episodeId(current?.id);
        if (!id) step(1, true);
        else {
          desiredPlay.current = false;
          const intent = podcastIntent.current;
          void podcastProgress.current?.finish(id).then((accepted) => {
            if (
              accepted &&
              intent === podcastIntent.current &&
              episodeId(podcastTrack.current?.id) === id
            )
              step(1, true);
          });
        }
      },
      onError: mediaError,
    },
  };
}

export type Player = ReturnType<typeof usePlayer>;

/** Both audio elements share the browser's one system media session. */
export function useSystemMediaSession(player: Player, books: BookAudioSession) {
  const { book, current: chapter } = books;
  const track = book ? null : player.current;
  const playing = book ? books.playing : player.playing;
  const active = !!(book || track);

  useEffect(() => {
    if (!('mediaSession' in navigator)) return;
    // A book takes over from the queue on a separate audio element. Refresh on play and pause.
    if (book) {
      navigator.mediaSession.metadata = new MediaMetadata({
        title: chapter?.title || book.title,
        artist: (book.narrators?.length ? book.narrators : book.authors)?.join(' · ') || '',
        album: book.title,
        artwork: book.has_cover
          ? [{ src: '/api/v1/books/' + encodeURIComponent(book.id) + '/cover' }]
          : [],
      });
    } else if (track) {
      navigator.mediaSession.metadata = new MediaMetadata({
        title: track.title,
        artist: artist(track),
        album: track.album || '',
        artwork:
          track.has_cover || track.cover_url
            ? [{ src: coverUrl(track.id, 512, track.cover_url, track.cover_id) }]
            : [],
      });
    } else navigator.mediaSession.metadata = null;
  }, [book, chapter, track, books.playing]);

  useEffect(() => {
    if ('mediaSession' in navigator)
      navigator.mediaSession.playbackState = !active ? 'none' : playing ? 'playing' : 'paused';
  }, [active, playing]);

  // A chapter can start partway through a file. Expose chapter-relative time to the OS.
  const duration = chapter?.duration_ms ?? 0;
  useEffect(() => {
    if (!navigator.mediaSession?.setPositionState || !book || duration <= 0) return;
    const sync = () =>
      navigator.mediaSession.setPositionState({
        duration: duration / 1000,
        position: Math.min(duration, Math.max(0, books.positionMs.read())) / 1000,
        playbackRate: books.rate,
      });
    sync();
    return books.positionMs.subscribe(sync);
  }, [book, duration, books.positionMs, books.rate]);

  const handle = useEffectEvent(
    (action: MediaSessionAction, details: MediaSessionActionDetails) => {
      if (previewingCut) return;
      if (book) {
        const requested = playing || books.pendingPlay();
        if ((action === 'play' && !requested) || (action === 'pause' && requested))
          books.togglePlay();
        if (action === 'previoustrack') books.choose(books.index - 1, playing);
        if (action === 'nexttrack') books.next();
        if (action === 'seekto' && details.seekTime !== undefined)
          books.seekToChapterMs(details.seekTime * 1000);
        if (action === 'seekbackward') books.seekBy(-(details.seekOffset ?? 15));
        if (action === 'seekforward') books.seekBy(details.seekOffset ?? 30);
      } else if (track) {
        if (action === 'play') player.resume();
        if (action === 'pause') player.pause();
        if (action === 'previoustrack') player.step(-1);
        if (action === 'nexttrack') player.step(1);
        if (action === 'seekto' && details.seekTime !== undefined) player.seek(details.seekTime);
      }
    },
  );
  const listening = !!book;
  useEffect(() => {
    if (!active || !('mediaSession' in navigator)) return;
    const session = navigator.mediaSession;
    const actions: MediaSessionAction[] = ['play', 'pause', 'previoustrack', 'nexttrack', 'seekto'];
    if (listening) actions.push('seekbackward', 'seekforward');
    const registered: MediaSessionAction[] = [];
    for (const action of actions) {
      try {
        session.setActionHandler(action, (details) => handle(action, details));
        registered.push(action);
      } catch {
        // A browser may expose Media Session without supporting every action.
      }
    }
    return () => {
      for (const action of registered) session.setActionHandler(action, null);
      if (listening) session.setPositionState?.();
    };
  }, [active, listening]);

  useEffect(
    () => () => {
      if ('mediaSession' in navigator) {
        navigator.mediaSession.metadata = null;
        navigator.mediaSession.playbackState = 'none';
      }
    },
    [],
  );
}

const BOOK_PLAYBACK_RATES = [0.75, 1, 1.25, 1.5, 1.75, 2, 2.5] as const;

function BookPlaybackRate({ session }: { session: BookAudioSession }) {
  const { t } = useTranslation();
  if (session.cast.activeTargetId)
    return <CastFixedRate label={t('playerPage.playbackRateAria')} />;
  return (
    <Select
      aria-label={t('playerPage.playbackRateAria')}
      value={String(session.rate)}
      onValueChange={(selectedValue) => session.setRate(Number(selectedValue))}
      items={BOOK_PLAYBACK_RATES.map((value) => ({ value: String(value), label: `${value}×` }))}
    />
  );
}

function BookSleepTime({
  session,
  onChange,
}: {
  session: BookAudioSession;
  onChange?: () => void;
}) {
  const { t } = useTranslation();
  return (
    <Select
      aria-label={t('playerPage.sleepTimer')}
      value={String(session.timer)}
      onValueChange={(selectedValue) => {
        session.setTimer(Number(selectedValue));
        onChange?.();
      }}
      items={[
        { value: '0', label: t('playerPage.sleepOff') },
        ...[15, 30, 45, 60].map((minutes) => ({
          value: String(minutes),
          label: t('bookshelf.minutes', { minutes }),
        })),
      ]}
    />
  );
}

function BookSleepControl({ session }: { session: BookAudioSession }) {
  const { t } = useTranslation();
  const id = useId();
  const panel = useRef<HTMLDivElement>(null);
  const label = session.timer
    ? t('playerPage.stopAfterMinutes', { minutes: session.timer })
    : t('playerPage.sleepTimer');
  return (
    <div className="sleep-setting">
      <button
        type="button"
        className={`icon-button sleep-trigger ${session.timer > 0 ? 'active' : ''}`}
        aria-label={t('playerPage.sleepTimerSettingsAria')}
        data-help={label}
        popoverTarget={id}
        onClick={(event) => {
          if (panel.current) {
            const box = event.currentTarget.getBoundingClientRect();
            panel.current.style.left = `${Math.max(12, Math.min(innerWidth - 232, box.right - 220))}px`;
            panel.current.style.top = `${Math.max(12, box.top - 145)}px`;
          }
        }}
      >
        <Icon name="dark" />
      </button>
      <div id={id} ref={panel} popover="auto" className="sleep-popover">
        <p>{label}</p>
        <label>
          {t('playerPage.stopTime')}
          <BookSleepTime session={session} onChange={() => panel.current?.hidePopover()} />
        </label>
      </div>
    </div>
  );
}

function BookMobileControls({ session }: { session: BookAudioSession }) {
  const { t } = useTranslation();
  const id = useId();
  return (
    <ControlRow className="book-mobile-controls">
      <button
        type="button"
        className="icon-button"
        aria-label={t('bookshelf.listeningControls')}
        popoverTarget={id}
      >
        <Icon name="more" />
      </button>
      <div
        id={id}
        popover="auto"
        role="group"
        aria-label={t('bookshelf.listeningControls')}
        className="book-mobile-controls-panel"
        onToggle={(event) => {
          const panel = event.currentTarget;
          if (panel.matches(':popover-open'))
            panel.querySelector<HTMLElement>('[role="combobox"]')?.focus();
        }}
      >
        <label>
          {t('playerPage.playbackRateAria')}
          <BookPlaybackRate session={session} />
        </label>
        <label>
          {t('playerPage.sleepTimer')}
          <BookSleepTime session={session} />
        </label>
        {session.hasSeries && (
          <label className="book-mobile-autoplay-option">
            {t('bookshelf.seriesAutoplay')}
            <input
              type="checkbox"
              checked={session.seriesAutoplay}
              onChange={(event) => session.setSeriesAutoplay(event.target.checked)}
            />
          </label>
        )}
      </div>
    </ControlRow>
  );
}

const BookStage = lazy(() => import('./book-stage'));

function BookPlayerBarContent({
  book,
  session,
  player,
  onOpenBook,
}: {
  book: Book;
  session: BookAudioSession;
  player: Player;
  onOpenBook?: (book: Book) => void;
}) {
  const { t } = useTranslation();
  const [expanded, expand] = useState(false);
  const chapter = session.current;
  const { cast } = session;
  const skip = (control: Element, seconds: number) => {
    if (session.canSeek) session.seekBy(seconds);
    else castHint(control, t('cast.noSeek'));
  };
  const positionMs = usePlaybackPosition(session.positionMs);
  const chaptersCount = session.chapters?.length ?? 0;
  return (
    <>
      <div className="now-playing">
        <button
          type="button"
          className="playing-art"
          onClick={() => expand(true)}
          aria-haspopup="dialog"
          aria-expanded={expanded}
          aria-label={t('bookStage.open')}
          title={t('bookStage.open')}
        >
          <span className="cover">
            <Artwork
              entityId={book.id}
              kind="audiobook"
              src={book.has_cover ? `/api/v1/books/${book.id}/cover` : undefined}
            />
          </span>
        </button>
        <div className="now-playing-text">
          <strong title={chapter?.title || book.title}>
            <button
              type="button"
              className="now-playing-link"
              aria-haspopup="dialog"
              aria-label={t('bookStage.openChapter', { title: chapter?.title || book.title })}
              onClick={() => expand(true)}
            >
              {chapter?.title || book.title}
            </button>
          </strong>
          <div className="now-playing-credits">
            <button type="button" className="now-playing-link" onClick={() => onOpenBook?.(book)}>
              {book.title}
            </button>
          </div>
          {cast.activeTargetId && (
            <span className="cast-active-chip" data-testid="cast-active-chip">
              {cast.activeDevice
                ? t('cast.castingTo', { name: cast.activeDevice.name })
                : t('cast.deviceOfflineShort')}
            </span>
          )}
        </div>
        <span className="format">{t('bookshelf.audiobook')}</span>
      </div>
      <div className="transport">
        <ControlRow className="transport-buttons podcast-transport">
          <button
            type="button"
            className="icon-button podcast-skip podcast-skip-backward"
            aria-label={t('playerPage.podcastSkipAria', {
              device: '',
              dir: t('playerPage.skipBackward'),
              seconds: 15,
            })}
            aria-disabled={!session.canSeek}
            onClick={(event) => skip(event.currentTarget, -15)}
            disabled={!chapter}
          >
            <PodcastSkipGlyph seconds={15} direction="backward" />
          </button>
          <button
            type="button"
            className="icon-button transport-track-button"
            onClick={() => session.choose(session.index - 1, session.playing)}
            disabled={!chaptersCount || session.index <= 0}
            aria-label={t('bookshelf.prevChapter')}
          >
            <svg viewBox="0 0 24 24" aria-hidden="true">
              <path d="M6 5v14M18 5l-8 7 8 7" />
            </svg>
          </button>
          <button
            type="button"
            className="play-button"
            onClick={session.togglePlay}
            disabled={!chapter}
            aria-label={session.playing ? t('playerPage.pause') : t('playerPage.play')}
            aria-pressed={session.playing}
            aria-busy={session.buffering}
          >
            <PlaybackGlyph playing={session.playing} buffering={session.buffering} />
          </button>
          <button
            type="button"
            className="icon-button transport-track-button"
            onClick={session.next}
            disabled={!chaptersCount || session.index >= chaptersCount - 1}
            aria-label={t('bookshelf.nextChapter')}
          >
            <svg viewBox="0 0 24 24" aria-hidden="true">
              <path d="M18 5v14M6 5l8 7-8 7" />
            </svg>
          </button>
          <button
            type="button"
            className="icon-button podcast-skip podcast-skip-forward"
            aria-label={t('playerPage.podcastSkipAria', {
              device: '',
              dir: t('playerPage.skipForward'),
              seconds: 30,
            })}
            aria-disabled={!session.canSeek}
            onClick={(event) => skip(event.currentTarget, 30)}
            disabled={!chapter}
          >
            <PodcastSkipGlyph seconds={30} direction="forward" />
          </button>
        </ControlRow>
        <BookTimeline session={session} positionMs={positionMs} mini />
      </div>
      <div className="player-options">
        <BookSleepControl session={session} />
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
        <label className="playback-rate-control">
          <span>{t('playerPage.playbackRate')}</span>
          <BookPlaybackRate session={session} />
        </label>
        <BookMobileControls session={session} />
        <VolumeControl player={player} cast={cast} />
        <CastOutputControl cast={cast} />
        {session.chapters && (
          <AudioChapterDrawer
            compact
            playing={session.playing}
            bookId={book.id}
            positionMs={positionMs}
            chapters={session.chapters}
            currentIndex={session.index}
            onChoose={(index, position) => session.choose(index, true, position)}
          />
        )}
      </div>
      {expanded && (
        <Suspense fallback={<span role="status">{t('common.loading')}</span>}>
          <BookStage key={book.id} book={book} session={session} close={() => expand(false)} />
        </Suspense>
      )}
      {session.error ? (
        <div className="player-error" role="alert">
          {session.error}
          {session.streamFailed && (
            <button type="button" onClick={session.togglePlay}>
              {t('bookshelf.retry')}
            </button>
          )}
        </div>
      ) : null}
    </>
  );
}

export function PlayerArtists({
  fullscreen = false,
  track,
  onOpenArtist,
}: {
  fullscreen?: boolean;
  track: Track;
  onOpenArtist: (name: string, track: Track) => void;
}) {
  const { t } = useTranslation();
  const { artists } = track;
  const overflow = artists.length > 2;
  return (
    <div className="player-artists">
      {!artists.length && artist(track)}
      {(overflow ? artists.slice(0, 1) : artists).map((name, index) => (
        <span key={index} className="player-artist">
          {index > 0 && <span aria-hidden="true">/</span>}
          <button
            className="player-meta-link"
            title={name}
            aria-label={fullscreen ? undefined : t('library.viewArtistAria', { name })}
            onClick={() => onOpenArtist(name, track)}
          >
            {name}
          </button>
        </span>
      ))}
      {overflow && (
        <ActionPopover
          className="track-popover artist-popover"
          label={t('nowPlaying.moreArtists', { total: artists.length - 1 })}
          align="start"
          trigger={
            <button
              className="player-meta-link more-artists"
              aria-label={t('nowPlaying.moreArtists', { total: artists.length - 1 })}
            >
              +{artists.length - 1}
            </button>
          }
        >
          {(hide) =>
            artists.slice(1).map((name, index) => (
              <button
                type="button"
                key={index}
                onClick={() => {
                  hide();
                  onOpenArtist(name, track);
                }}
              >
                {name}
              </button>
            ))
          }
        </ActionPopover>
      )}
    </div>
  );
}

export function PlayerSurface({
  children,
  book = false,
  hidden = false,
}: {
  children: ReactNode;
  book?: boolean;
  hidden?: boolean;
}) {
  const { t } = useTranslation();
  const bar = useRef<HTMLElement>(null);
  useEffect(() => {
    const element = bar.current;
    if (!element || hidden) return;
    const observer = new ResizeObserver(([entry]) => {
      document.documentElement.style.setProperty(
        '--player-bar-height',
        `${entry.borderBoxSize[0].blockSize}px`,
      );
    });
    observer.observe(element, { box: 'border-box' });
    return () => {
      observer.disconnect();
      document.documentElement.style.removeProperty('--player-bar-height');
    };
  }, [hidden]);
  return (
    <section
      ref={bar}
      hidden={hidden}
      className={hidden ? undefined : book ? 'player book-player-bar' : 'player'}
      aria-label={t('playerPage.playerAria')}
    >
      {children}
    </section>
  );
}

export function PlayerBar({
  hidden,
  player,
  cast,
  onQueue,
  queueOpen,
  onLyrics,
  lyricsOpen,
  favorites,
  onOpenArtist,
  onOpenPodcast,
  onOpenAlbum,
  bookAudio,
  onOpenBook,
}: {
  hidden?: boolean;
  player: Player;
  cast?: CastController;
  onQueue: () => void;
  queueOpen: boolean;
  onLyrics: () => void;
  lyricsOpen: boolean;
  favorites: Favorites;
  onOpenArtist: (name: string, track: Track) => void;
  onOpenPodcast?: (id: string) => void;
  onOpenAlbum: (track: Track) => void;
  bookAudio?: BookAudioSession;
  onOpenBook?: (book: Book) => void;
}) {
  const { t } = useTranslation();
  const { queue } = player;
  const casting = !!cast?.activeTargetId;
  const current = casting ? (cast.activeTrack ?? player.current) : player.current;
  const canOpenPlayer = !!current || !!player.current;
  const album = current?.album || t('nowPlaying.unknownAlbum');
  return (
    <PlayerSurface hidden={hidden} book={!!bookAudio?.book}>
      <audio ref={player.audio} preload="metadata" {...player.audioEvents} />
      {/* Keep the paused media element and its queue intact under desktop cache playback. */}
      {hidden ? null : bookAudio?.book ? (
        <BookPlayerBarContent
          book={bookAudio.book}
          session={bookAudio}
          player={player}
          onOpenBook={onOpenBook}
        />
      ) : (
        <>
          <div className="now-playing">
            <button
              className="playing-art"
              onClick={onLyrics}
              disabled={!canOpenPlayer}
              aria-label={t('playerPage.fullscreenAria')}
              title={t(current ? 'playerPage.fullscreenAria' : 'playerPage.selectMedia')}
              aria-haspopup="dialog"
              aria-expanded={lyricsOpen}
            >
              {current ? (
                <Cover
                  trackId={current.id}
                  coverId={current.cover_id}
                  entityId={current.podcast_id}
                  source={current.cover_url}
                />
              ) : (
                <Artwork entityId="idle" />
              )}
              {current && (
                <span className="expand-art" aria-hidden="true">
                  <Icon name="up" />
                </span>
              )}
            </button>
            <div className="now-playing-text">
              <strong title={current?.title}>
                {current?.title || t('playerPage.emptyTrackTitle')}
              </strong>
              {current && !current.podcast_id ? (
                <div className="now-playing-credits">
                  <PlayerArtists key={current.id} track={current} onOpenArtist={onOpenArtist} />
                  {(current.album_id || current.album) && (
                    <>
                      <span aria-hidden="true">·</span>
                      {current.album_id ? (
                        <button
                          className="now-playing-link"
                          title={album}
                          aria-label={t('nowPlaying.viewAlbumAria', { album })}
                          onClick={() => onOpenAlbum(current)}
                        >
                          {album}
                        </button>
                      ) : (
                        <span className="now-playing-album" title={album}>
                          {album}
                        </span>
                      )}
                    </>
                  )}
                </div>
              ) : current ? (
                <small>
                  {current.podcast_id && onOpenPodcast ? (
                    <button
                      type="button"
                      className="now-playing-link"
                      aria-label={t('organizeIntake.openShow', {
                        name: current.album || artist(current),
                      })}
                      onClick={() => onOpenPodcast(current.podcast_id!)}
                    >
                      {current.album || artist(current)}
                    </button>
                  ) : (
                    artist(current)
                  )}
                </small>
              ) : null}
              {cast?.activeTargetId && (
                <span className="cast-active-chip" data-testid="cast-active-chip">
                  {cast.activeDevice
                    ? t('cast.castingTo', { name: cast.activeDevice.name })
                    : t('cast.deviceOfflineShort')}
                </span>
              )}
            </div>
            {current && <span className="format">{current.format.toUpperCase()}</span>}
          </div>
          <PlaybackControls player={player} cast={cast} />
          <ControlRow className="player-options" size="sm">
            <SleepControl player={player} />
            {current?.podcast_id && <PlaybackRateControl player={player} casting={casting} />}
            {!current?.podcast_id && <QualityControl player={player} />}
            {!current?.podcast_id && <GainControls trackId={current?.id} />}
            {current && <FavoriteButton track={current} favorites={favorites} />}
            {!current?.podcast_id && (
              <button
                className={`lyrics-toggle icon-button ${lyricsOpen ? 'active' : ''}`}
                onClick={onLyrics}
                aria-expanded={lyricsOpen}
                disabled={!current}
                aria-label={t('playerPage.showLyrics')}
                data-help={t(current ? 'playerPage.viewSyncedLyrics' : 'playerPage.selectMedia')}
              >
                {t('playerPage.lyricsShort')}
              </button>
            )}
            <ControlRow size="sm" className="output-controls">
              <VolumeControl player={player} cast={cast} />
              <CastOutputControl cast={cast} />
              <button
                className={`icon-button ${queueOpen ? 'active' : ''}`}
                onClick={onQueue}
                aria-expanded={queueOpen}
                aria-label={t(
                  current?.podcast_id ? 'podcastStage.upNextAria' : 'playerPage.queueAria',
                )}
              >
                <Icon name="queue" /> <small>{queue.length}</small>
              </button>
            </ControlRow>
          </ControlRow>
          <PlaybackError player={player} cast={cast} />
        </>
      )}
    </PlayerSurface>
  );
}

function PodcastSkipGlyph({
  seconds,
  direction,
}: {
  seconds: 15 | 30;
  direction: 'backward' | 'forward';
}) {
  return (
    <span className="podcast-skip-glyph" aria-hidden="true">
      <svg viewBox="0 0 32 32">
        <path
          d={
            direction === 'backward'
              ? 'M8.93 8.93A10 10 0 1 1 6 16M8.93 3.93v5h5'
              : 'M23.07 8.93A10 10 0 1 0 26 16M23.07 3.93v5h-5'
          }
          fill="none"
          stroke="currentColor"
          strokeWidth="2"
          strokeLinecap="round"
          strokeLinejoin="round"
        />
      </svg>
      <b>{seconds}</b>
    </span>
  );
}

function PodcastSkipButton({
  player,
  seconds,
  direction,
  cast,
}: {
  cast?: CastController;
  player: Player;
  seconds: 15 | 30;
  direction: 'backward' | 'forward';
}) {
  const { t } = useTranslation();
  const amount = direction === 'backward' ? -seconds : seconds;
  const restricted = !!cast?.activeTargetId && !cast.activeDevice?.capabilities.can_seek;
  return (
    <button
      className={`icon-button podcast-skip podcast-skip-${direction}`}
      aria-label={t('playerPage.podcastSkipAria', {
        dir: direction === 'backward' ? t('playerPage.skipBackward') : t('playerPage.skipForward'),
        seconds,
      })}
      aria-disabled={restricted || undefined}
      onClick={(event) => {
        if (restricted) castHint(event.currentTarget, t('cast.noSeek'));
        else if (cast?.activeTargetId)
          void cast.seekRemote(Math.min(cast.duration, cast.position.read() + amount));
        else player.seek(player.playbackTime() + amount);
      }}
      disabled={cast?.activeTargetId ? !cast.duration && !restricted : !player.duration}
    >
      <PodcastSkipGlyph seconds={seconds} direction={direction} />
    </button>
  );
}

// Desktop cache entries can also be podcasts or book chapters without catalog metadata.
type TransportPlayer =
  | Player
  | (Pick<
      Player,
      'duration' | 'position' | 'seek' | 'toggle' | 'step' | 'index' | 'buffering' | 'wantsPlayback'
    > & {
      current: { id: string; podcast_id?: never };
      queue: readonly unknown[];
    });

export function PlaybackControls({
  player,
  cast,
  active = true,
}: {
  player: TransportPlayer;
  cast?: CastController;
  active?: boolean;
}) {
  const { t } = useTranslation();
  const { index, queue } = player;
  const casting = !!cast?.activeTargetId;
  const current = casting ? (cast.activeTrack ?? player.current) : player.current;
  const library = 'setMode' in player ? player : null;
  const podcast = library && !!current?.podcast_id;
  const sequential =
    !library || (library.mode === 'sequential' && !library.fillingQueue && !library.canRetryWindow);
  const remoteState = casting ? cast.activeState : null;

  const effectivePlaying = casting
    ? cast.playing || (!!cast.activeDevice && remoteState?.state === 'buffering')
    : player.wantsPlayback;
  const effectiveBuffering = casting
    ? remoteState?.state === 'buffering' || !!cast?.busy
    : player.buffering;
  const atQueueStart = index <= 0 && (podcast || sequential);
  const atQueueEnd =
    index >= queue.length - 1 &&
    (podcast
      ? !podcastAutoContinues(library.podcastPreference) || library.podcastPreview.length === 0
      : sequential);
  return (
    <div className="transport">
      <div className={`transport-buttons ${podcast ? 'podcast-transport' : ''}`}>
        {podcast ? (
          <PodcastSkipButton cast={cast} player={library} seconds={15} direction="backward" />
        ) : (
          library && (
            <button
              type="button"
              className="icon-button playback-mode"
              data-active={library.mode !== 'sequential' ? 'true' : undefined}
              aria-label={t('playerPage.playbackModeAria', { mode: modeNames[library.mode] })}
              data-help={t('playerPage.playbackModeAria', { mode: modeNames[library.mode] })}
              onClick={() => {
                const modes = Object.keys(modeNames) as PlaybackMode[];
                library.setMode(modes[(modes.indexOf(library.mode) + 1) % modes.length]);
              }}
            >
              <Icon
                name={
                  library.mode === 'shuffle'
                    ? 'shuffle'
                    : library.mode === 'repeat_one'
                      ? 'repeatOne'
                      : library.mode === 'repeat_all'
                        ? 'repeat'
                        : 'sequential'
                }
              />
            </button>
          )
        )}
        <button
          className="icon-button transport-track-button"
          onClick={() => (casting ? void cast.stepRemote(-1) : player.step(-1))}
          disabled={casting ? !cast.activeDevice || !current : !current || atQueueStart}
          title={
            !current
              ? t('playerPage.selectMedia')
              : !casting && atQueueStart
                ? t('playerPage.queueStart')
                : undefined
          }
          aria-label={podcast ? t('playerPage.prevEpisode') : t('playerPage.prevTrack')}
        >
          <svg viewBox="0 0 24 24" aria-hidden="true">
            <path d={podcast ? 'M6 5v14M18 5l-8 7 8 7' : 'M5 5h2v14H5zm14 0v14L8 12z'} />
          </svg>
        </button>
        <button
          className="play-button"
          onClick={() => {
            if (casting) {
              void cast.toggleRemote();
              return;
            }
            player.toggle();
          }}
          disabled={!current && !casting}
          title={!current && !casting ? t('playerPage.selectMedia') : undefined}
          aria-label={effectivePlaying ? t('playerPage.pause') : t('playerPage.play')}
          aria-pressed={effectivePlaying}
          aria-busy={effectiveBuffering}
        >
          <PlaybackGlyph playing={effectivePlaying} buffering={effectiveBuffering} />
        </button>
        <button
          className="icon-button transport-track-button"
          onClick={() => (casting ? void cast.stepRemote(1) : player.step(1))}
          disabled={casting ? !cast.activeDevice || !current : !current || atQueueEnd}
          title={
            !current
              ? t('playerPage.selectMedia')
              : !casting && atQueueEnd
                ? t('playerPage.queueEnd')
                : undefined
          }
          aria-label={podcast ? t('playerPage.nextEpisode') : t('playerPage.nextTrack')}
        >
          <svg viewBox="0 0 24 24" aria-hidden="true">
            <path d={podcast ? 'M18 5v14M6 5l8 7-8 7' : 'M17 5h2v14h-2zM5 5l11 7-11 7z'} />
          </svg>
        </button>
        {podcast && (
          <PodcastSkipButton cast={cast} player={library} seconds={30} direction="forward" />
        )}
        {effectiveBuffering && (
          <span className="sr-only" role="status">
            {t('playerPage.buffering')}
          </span>
        )}
      </div>
      <Timeline
        player={player}
        cast={casting ? cast : undefined}
        active={active}
        hasTrack={!!current}
      />
    </div>
  );
}

function Timeline({
  player,
  cast,
  active,
  hasTrack,
}: {
  player: TransportPlayer;
  cast?: CastController;
  active: boolean;
  hasTrack: boolean;
}) {
  const { t } = useTranslation();
  const { position, input, previewing } = useSeekPreview(
    usePlaybackPosition(cast?.position ?? player.position, active),
    `${cast?.activeTargetId}:${(cast?.activeTrack ?? player.current)?.id}`,
    (seconds, released) => (cast ? void cast.seekRemote(seconds) : player.seek(seconds, released)),
  );
  const duration = cast?.duration ?? player.duration;
  const restricted = !!cast && !cast.activeDevice?.capabilities.can_seek;
  return (
    <div className="timeline">
      <time>{time(position)}</time>
      <div
        className="seek-track"
        data-dragging={previewing || undefined}
        style={{ '--played': duration ? (position / duration) * 100 + '%' : '0%' } as CSSProperties}
      >
        <input
          type="range"
          aria-label={t('playerPage.progressAria')}
          aria-valuetext={t('playerPage.progressTimeAria', {
            elapsed: time(position),
            total: time(duration),
          })}
          min="0"
          max={duration || 1}
          step="0.1"
          value={Math.min(position, duration || 0)}
          disabled={!duration && !restricted}
          {...input}
          {...restrictedRange(restricted && t('cast.noSeek'))}
          title={
            !hasTrack
              ? t('playerPage.selectMedia')
              : !duration
                ? t('playerPage.durationUnavailable')
                : undefined
          }
        />
        {previewing && (
          <span className="seek-preview" aria-hidden="true">
            {time(position)}
          </span>
        )}
      </div>
      <time>{time(duration)}</time>
    </div>
  );
}

export function VolumeControl({
  player,
  cast,
}: {
  player: ReturnType<typeof usePlayerVolume>;
  cast?: CastController;
}) {
  const { t } = useTranslation();
  const casting = !!cast?.activeTargetId;
  const muted = casting ? !!cast.activeState?.muted : player.volume === 0;
  const canMute = !casting || !!cast.activeDevice?.capabilities.can_mute;
  const restricted = casting && !cast.activeDevice?.capabilities.can_set_volume;
  const percent = casting ? cast.activeState?.volume : Math.round(player.volume * 100);
  const readout = percent == null ? '—' : percent + '%';
  return (
    <div className="volume" data-remote={casting || undefined}>
      <button
        type="button"
        className="icon-button volume-mute"
        aria-label={t(muted ? 'cast.unmute' : 'cast.mute')}
        aria-pressed={muted}
        aria-disabled={!canMute}
        onClick={(event) => {
          if (!canMute) castHint(event.currentTarget, t('cast.noMute'));
          else if (casting) void cast.setRemoteMute(!muted);
          else player.toggleMute();
        }}
      >
        <svg
          viewBox="0 0 24 24"
          fill="none"
          stroke="currentColor"
          strokeWidth="1.7"
          strokeLinecap="round"
          strokeLinejoin="round"
          aria-hidden="true"
        >
          <path d="M3 9h4l5-4v14l-5-4H3z" />
          {muted ? (
            <path d="m16 9 6 6m0-6-6 6" />
          ) : (
            <path d="M16 8.5a5 5 0 0 1 0 7M19 5.5a9 9 0 0 1 0 13" />
          )}
        </svg>
      </button>
      <VolumeRange
        aria-label={t(casting ? 'cast.remoteVolume' : 'playerPage.volume')}
        aria-valuetext={readout}
        data-help={t(restricted ? 'cast.noVolume' : 'playerPage.volumeHelp', {
          fineKey: fineVolumeKey,
        })}
        value={(percent ?? (restricted ? 0 : 25)) / 100}
        style={{ '--played': `${percent ?? (restricted ? 0 : 25)}%` } as CSSProperties}
        {...restrictedRange(restricted && t('cast.noVolume'))}
        onAdjust={(value) =>
          casting ? void cast.setRemoteVolume(value * 100) : player.setVolume(value)
        }
      />
      <span aria-hidden="true">{readout}</span>
    </div>
  );
}

export function PlaybackError({ player, cast }: { player: Player; cast?: CastController }) {
  const { t } = useTranslation();
  if (cast?.error && !player.error) {
    return (
      <div className="player-error" role="alert">
        <span>{cast.error}</span>
        {cast.activeTargetId && (
          <button type="button" onClick={() => void cast.selectLocal()}>
            {t('cast.backToLocal')}
          </button>
        )}
      </div>
    );
  }
  return player.error ? (
    <div className="player-error" role="alert">
      {player.error}
      <button onClick={player.retryPlayback}>{t('playerPage.retry')}</button>
    </div>
  ) : null;
}

export function QualityControl({ player }: { player: Player }) {
  const { t } = useTranslation();
  const isPassthrough = player.plan?.reason === 'lossy_passthrough';
  const format = (player.current?.format || '').toUpperCase();
  return (
    <label className="quality-control">
      <span>{t('playerPage.quality')}</span>
      <Select
        aria-label={t('playerPage.qualityAria')}
        data-help={hints.playbackQuality}
        value={player.quality}
        onValueChange={(selectedValue) => player.changeQuality(selectedValue)}
        items={[
          { value: 'original', label: t('playerPage.qualityOriginal') },
          ...[128, 192, 256, 320].map((rate) => ({ value: String(rate), label: `AAC ${rate}k` })),
        ]}
      />
      {isPassthrough && format && (
        <span
          className="quality-passthrough-hint"
          title={t('playerPage.sourceFormatTitle', { format })}
        >
          {format}
        </span>
      )}
    </label>
  );
}

export function PlaybackRateControl({ player, casting }: { player: Player; casting?: boolean }) {
  const { t } = useTranslation();
  return (
    <label className="playback-rate-control">
      <span>{t('playerPage.playbackRate')}</span>
      {casting ? (
        <CastFixedRate label={t('playerPage.playbackRateAria')} />
      ) : (
        <Select
          aria-label={t('playerPage.playbackRateAria')}
          value={String(player.playbackRate)}
          onValueChange={(selectedValue) => player.setPlaybackRate(Number(selectedValue))}
          items={PLAYBACK_RATES.map((rate) => ({ value: String(rate), label: `${rate}×` }))}
        />
      )}
    </label>
  );
}

export function SleepControl({ player }: { player: Player }) {
  const { t } = useTranslation();
  const id = useId();
  const panel = useRef<HTMLDivElement>(null);
  return (
    <div className="sleep-setting">
      <button
        className={`icon-button sleep-trigger ${player.sleep !== null ? 'active' : ''}`}
        aria-label={t('playerPage.sleepTimerSettingsAria')}
        data-help={player.sleepLabel}
        popoverTarget={id}
        onClick={(event) => {
          if (panel.current) {
            const box = event.currentTarget.getBoundingClientRect();
            panel.current.style.left = `${Math.max(12, Math.min(innerWidth - 232, box.right - 220))}px`;
            panel.current.style.top = `${Math.max(12, box.top - 145)}px`;
          }
        }}
      >
        <Icon name="dark" />
      </button>
      <div id={id} ref={panel} popover="auto" className="sleep-popover">
        <p>{player.sleepLabel}</p>
        <label>
          {t('playerPage.stopTime')}
          <Select
            aria-label={t('playerPage.sleepTimer')}
            value={player.sleep === 'track' ? 'track' : player.sleep === null ? '' : 'active'}
            onValueChange={(selectedValue) => {
              const value = selectedValue;
              player.setSleepTimer(
                value === '' ? null : value === 'track' ? 'track' : Number(value),
              );
              panel.current?.hidePopover();
            }}
            items={[
              { value: '', label: t('playerPage.sleepOff') },
              ...(typeof player.sleep === 'number'
                ? [{ value: 'active', label: t('playerPage.sleepTiming'), disabled: true }]
                : []),
              { value: '15', label: t('playerPage.minutes15') },
              { value: '30', label: t('playerPage.minutes30') },
              { value: '60', label: t('playerPage.minutes60') },
              {
                value: 'track',
                label: player.current?.podcast_id
                  ? t('playerPage.stopAfterPodcast')
                  : t('playerPage.stopAfterSong'),
              },
            ]}
          />
        </label>
      </div>
    </div>
  );
}
