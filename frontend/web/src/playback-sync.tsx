import { ControlRow, Select } from './ui/controls';
import {
  episodeId,
  episodeResumeMode,
  refreshEpisodeResumeMode,
  saveEpisodeResumeMode,
} from './podcast-progress';
import { HelpLabel } from './desktop-help';
import { Icon } from './icons';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, eventId, streamUrl, time, type Track } from './api';
import { musicWindow, sameQueueOrder, type PlaybackMode } from './playback-state';
import type { Player } from './player';
import i18n from './i18n';

import { PLAYBACK_CHANGED } from './event-stream';
import { modeKey, playbackSyncMode, type SyncMode } from './sync-mode';
import { bookDeviceId, type BookAudioSession, type BookHandoff } from './book-session';
import { getPodcastQueue, resolveQueuedTracks } from './podcast-remote';

interface LongFormPause {
  kind: 'podcast' | 'audiobook';
  content_id: string;
  device_id: string;
  paused_at: string;
  version: number;
  title: string;
  subtitle: string;
  position_ms: number;
  source: 'show' | 'queue' | null;
  chapter_index: number | null;
  playback_rate: number;
}

// Check the selected resource before replacing either local player.
async function prepareHandoff(state: SharedPlayback, signal: AbortSignal) {
  const pause = state.long_form;
  if (!pause) {
    const window = musicWindow(state.track_ids.length, state.index);
    const ids = state.track_ids.slice(window.offset, window.offset + window.count);
    const tracks: Track[] = [];
    for (let offset = 0; offset < ids.length; offset += 10)
      tracks.push(
        ...(await Promise.all(
          ids
            .slice(offset, offset + 10)
            .map((id) => api<Track>(`/tracks/${encodeURIComponent(id)}`, { signal })),
        )),
      );
    if (!tracks.length) throw new Error(i18n.t('playbackSync.queueUnavailable'));
    return (player: Player, book: BookAudioSession) => {
      if (book.book) book.discard();
      player.setMode(state.mode);
      player.start(tracks, window.index, state.position_ms / 1000, false);
    };
  }
  const unavailable = new Error(i18n.t('playbackSync.loadFailed'));
  const probe = async (url: string) => {
    const response = await fetch(url, { signal, method: 'HEAD' });
    if (!response.ok) throw unavailable;
  };
  if (pause.kind === 'audiobook') {
    const path = `/books/${encodeURIComponent(pause.content_id)}`;
    const [book, manifest, progress] = await Promise.all([
      api<BookHandoff['book']>(path, { signal }),
      api<BookHandoff['manifest']>(path + '/audiobook', { signal }),
      api<BookHandoff['progress']>(path + '/listening-progress', { signal }),
    ]);
    const chapter = manifest.chapters[progress.chapter_index];
    if (
      !chapter ||
      chapter.hidden ||
      progress.completed ||
      progress.version !== pause.version ||
      pause.chapter_index !== chapter.chapter_index
    )
      throw unavailable;
    await probe(`/api/v1${path}/audiobook/files/${chapter.file_index}/stream`);
    return (_: Player, session: BookAudioSession) =>
      session.restorePaused({ book, manifest, progress });
  }
  const pending = pause.source === 'queue' ? await getPodcastQueue() : undefined;
  const items = pending?.items ?? [{ episode_id: pause.content_id, origin: 'manual' as const }];
  const target = items.findIndex((item) => item.episode_id === pause.content_id);
  if (target < 0) throw unavailable;
  const tracks = await resolveQueuedTracks(items, signal);
  if (!pending) delete tracks[0].podcast_queue_origin;
  await probe(streamUrl(tracks[target]));
  return (player: Player, book: BookAudioSession) => {
    if (book.book) book.discard();
    player.restorePodcast(tracks, target, pause.position_ms / 1000, pending);
  };
}

interface SharedPlayback {
  long_form?: LongFormPause;
  version: number;
  device_id: string;
  track_ids: string[];
  index: number;
  position_ms: number;
  mode: PlaybackMode;
  updated_at: string | null;
  playback_state?: 'unknown' | 'playing' | 'paused' | 'ended';
  paused_at?: string | null;
  handoff_supported?: boolean;
  handoff_eligible?: boolean;
}
function pauseEvent(state: SharedPlayback): string | null {
  if (state.long_form) {
    const { kind, content_id, device_id, paused_at } = state.long_form;
    return [kind, content_id, device_id, paused_at].join(':');
  }
  return state.device_id && state.paused_at ? `${state.device_id}:${state.paused_at}` : null;
}
function isRecentPause(state: SharedPlayback): boolean {
  if (state.long_form) return true;
  return (
    state.handoff_eligible === true &&
    state.playback_state === 'paused' &&
    state.track_ids.length > 0 &&
    pauseEvent(state) !== null
  );
}
const optionsEvent = 'wildstring:playback-sync-options';
export function SyncModeControl({ userId }: { userId: string }) {
  const { t } = useTranslation();
  const [mode, setMode] = useState(() => playbackSyncMode(userId));
  const [podcastMode, setPodcastMode] = useState(() => episodeResumeMode(userId));
  const [podcastError, setPodcastError] = useState(false);
  const [podcastSaving, setPodcastSaving] = useState(false);
  useEffect(() => {
    const update = () => setPodcastMode(episodeResumeMode(userId));
    window.addEventListener('wildstring:podcast-resume-mode', update);
    void refreshEpisodeResumeMode(userId).catch(() => {});
    return () => window.removeEventListener('wildstring:podcast-resume-mode', update);
  }, [userId]);
  return (
    <>
      <ControlRow className="sync-mode-controls">
        <label>
          <HelpLabel hint="handoff">{t('playbackSync.musicHandoff')}</HelpLabel>
          <Select
            aria-label={t('playbackSync.handoffModeAria')}
            value={mode}
            onValueChange={(selectedValue) => {
              const value = selectedValue as SyncMode;
              setMode(value);
              localStorage.setItem(modeKey(userId), value);
              window.dispatchEvent(new Event(optionsEvent));
            }}
            items={[
              { value: 'off', label: t('playbackSync.off') },
              { value: 'ask', label: t('playbackSync.ask') },
              { value: 'auto', label: t('playbackSync.auto') },
            ]}
          />
        </label>
        <label>
          {t('playbackSync.podcastResume')}
          <Select
            aria-label={t('playbackSync.podcastResumeAria')}
            value={podcastMode}
            disabled={podcastSaving}
            onValueChange={(selectedValue) => {
              const value = selectedValue as typeof podcastMode;
              setPodcastSaving(true);
              setPodcastError(false);
              void saveEpisodeResumeMode(userId, value)
                .catch(() => setPodcastError(true))
                .finally(() => setPodcastSaving(false));
            }}
            items={[
              { value: 'auto', label: t('playbackSync.podcastAuto') },
              { value: 'ask', label: t('playbackSync.podcastAsk') },
              { value: 'restart', label: t('playbackSync.podcastRestart') },
            ]}
          />
        </label>
      </ControlRow>
      {podcastError && <p role="alert">{t('playbackSync.podcastSaveFailed')}</p>}
      <p className="muted">{t('playbackSync.podcastNote')}</p>
    </>
  );
}

const COUNTDOWN_MS = 8000;

export function PlaybackSync({
  player,
  bookAudio,
  userId,
}: {
  player: Player;
  bookAudio: BookAudioSession;
  userId: string;
}) {
  const { t } = useTranslation();
  const book = useRef(bookAudio);
  book.current = bookAudio;
  const latest = useRef(player);
  latest.current = player;
  const [offer, setOffer] = useState<SharedPlayback | null>(null);
  const [busy, setBusy] = useState(false),
    [error, setError] = useState('');
  const [isClosing, setIsClosing] = useState(false);
  const [isHovered, setIsHovered] = useState(false);
  const remainingRef = useRef(COUNTDOWN_MS);
  const closingTimer = useRef<number | null>(null);
  const offerKey = offer && pauseEvent(offer);
  const prevVersionRef = useRef<string | null>(null);
  const accept = useRef<(saved: SharedPlayback) => Promise<void>>(async () => {});
  const dismiss = useRef<(version: number) => void>(() => {});
  const syncQueue = useRef(() => {});
  useEffect(() => {
    syncQueue.current();
  }, [player.queueEntries]);

  const triggerAutoDismiss = (version: number) => {
    if (isClosing) return;
    setIsClosing(true);
    closingTimer.current = window.setTimeout(() => {
      dismiss.current(version);
      setIsClosing(false);
    }, 220);
  };

  useEffect(() => {
    if (offer && offerKey !== prevVersionRef.current) {
      prevVersionRef.current = offerKey;
      remainingRef.current = COUNTDOWN_MS;
      setIsClosing(false);
    } else if (!offer) {
      prevVersionRef.current = null;
      setIsClosing(false);
    }
  }, [offer]);

  useEffect(() => {
    if (!offer || isClosing || isHovered || busy) return;
    const start = Date.now();
    const currentRemaining = remainingRef.current;
    const timer = window.setTimeout(() => {
      triggerAutoDismiss(offer.long_form ? 0 : offer.version);
    }, currentRemaining);
    return () => {
      window.clearTimeout(timer);
      remainingRef.current = Math.max(0, currentRemaining - (Date.now() - start));
    };
  }, [offerKey, isHovered, isClosing, busy]);

  useEffect(() => {
    return () => {
      if (closingTimer.current !== null) {
        window.clearTimeout(closingTimer.current);
      }
    };
  }, []);
  useEffect(() => {
    const controller = new AbortController();
    const deviceKey = `wildstring:device:${userId}`;
    const device = localStorage.getItem(deviceKey) || eventId();
    localStorage.setItem(deviceKey, device);
    const seenKey = `wildstring:playback-seen:${userId}`;
    let seen = Number(localStorage.getItem(seenKey)) || 0;
    const pauseKey = `wildstring:playback-pause-seen:${userId}`;
    const seenPauseKey = (state: SharedPlayback) =>
      state.long_form ? pauseKey + ':' + state.long_form.kind : pauseKey;
    const busyHere = () =>
      latest.current.wantsPlayback ||
      latest.current.pendingPlay() ||
      latest.current.audio.current?.paused === false ||
      book.current.playing ||
      book.current.pendingPlay() ||
      !!book.current.cast.activeTargetId;
    const bookPlay = (event: Event) => {
      if (event.target !== book.current.audio.current) return;
      epoch++;
      armed = false;
      offeredPause = null;
      setOffer(null);
    };
    document.addEventListener('play', bookPlay, true);
    let offeredPause: string | null = null;
    let supportsPausedHandoff = false;
    const rememberPause = (state: SharedPlayback) => {
      const key = pauseEvent(state);
      if (key) {
        localStorage.setItem(seenPauseKey(state), key);
      }
    };
    let version: number | null = null;
    let armed = false,
      reading = false,
      writing = false,
      applying = false,
      epoch = 0;
    let serial = Promise.resolve();
    const seenVersion = (value: number) => {
      seen = Math.max(seen, value);
      localStorage.setItem(seenKey, String(seen));
    };
    dismiss.current = (value) => {
      if (closingTimer.current !== null) {
        window.clearTimeout(closingTimer.current);
        closingTimer.current = null;
      }
      if (value) seenVersion(value);
      offeredPause = null;
      setOffer(null);
      setError('');
      setIsClosing(false);
    };
    accept.current = async (saved) => {
      if (applying) return;
      applying = true;
      setBusy(true);
      setError('');
      const originalEpoch = epoch;
      const original = latest.current;
      const originalBook = book.current;
      const originalBookMs = originalBook.positionMs.read();
      const intent = original.currentPodcastIntent();
      const abandoned = () =>
        controller.signal.aborted ||
        epoch !== originalEpoch ||
        busyHere() ||
        originalBook.book !== book.current.book ||
        originalBook.index !== book.current.index ||
        originalBookMs !== book.current.positionMs.read() ||
        !latest.current.isPodcastIntentCurrent(intent) ||
        original.queue !== latest.current.queue ||
        original.index !== latest.current.index ||
        original.mode !== latest.current.mode ||
        playbackSyncMode(userId) === 'off';
      try {
        const state = await api<SharedPlayback>('/playback/state', { signal: controller.signal });
        if (!isRecentPause(state) || pauseEvent(state) !== pauseEvent(saved)) {
          offeredPause = null;
          setOffer(null);
          return;
        }
        if (abandoned()) return;
        if (state.long_form?.version !== saved.long_form?.version) {
          setOffer(state);
          setError(i18n.t('playbackSync.progressUpdated'));
          return;
        }
        const apply = await prepareHandoff(state, controller.signal);
        if (abandoned()) return;
        const verified = await api<SharedPlayback>('/playback/state', {
          signal: controller.signal,
        });
        if (
          !isRecentPause(verified) ||
          pauseEvent(verified) !== pauseEvent(saved) ||
          playbackSyncMode(userId) === 'off'
        ) {
          offeredPause = null;
          setOffer(null);
          return;
        }
        if (abandoned()) return;
        if (
          (verified.long_form?.version ?? verified.version) !==
          (state.long_form?.version ?? state.version)
        ) {
          offeredPause = pauseEvent(verified);
          setOffer(verified);
          setError(i18n.t('playbackSync.progressUpdated'));
          return;
        }
        armed = false;
        if (!state.long_form) {
          version = state.version;
          seenVersion(state.version);
        }
        rememberPause(state);
        offeredPause = null;
        apply(latest.current, book.current);
        setOffer(null);
      } catch (reason) {
        if (!abandoned()) {
          setError(reason instanceof Error ? reason.message : i18n.t('playbackSync.loadFailed'));
          setOffer(saved);
        }
      } finally {
        applying = false;
        if (!controller.signal.aborted) setBusy(false);
      }
    };
    let sentEntries: Player['queueEntries'] = [];
    const publish = (claim = false) => {
      serial = serial.then(async () => {
        if (!armed || controller.signal.aborted || playbackSyncMode(userId) === 'off' || applying)
          return;
        writing = true;
        try {
          if (claim || version === null) {
            const remote = await api<SharedPlayback>('/playback/state', {
              signal: controller.signal,
            });
            version = remote.version;
            supportsPausedHandoff = remote.handoff_supported === true;
          }
          if (controller.signal.aborted || !armed || latest.current.castOutput.current) return;
          const current = latest.current;
          // Reloading an AAC stream pauses the old element while the new position loads.
          if (
            current.pendingPlay() ||
            !current.current ||
            !current.queue.length ||
            current.queue.some((track) => episodeId(track.id))
          )
            return;
          sentEntries = current.queueEntries;
          const result = await api<SharedPlayback>('/playback/state', {
            method: 'PUT',
            signal: controller.signal,
            body: JSON.stringify({
              version,
              device_id: device,
              track_ids: current.queue.map((track) => track.id),
              index: current.index,
              position_ms: Math.min(
                current.current.duration_ms,
                Math.round(current.playbackTime() * 1000),
              ),
              mode: current.mode,
              ...(supportsPausedHandoff
                ? {
                    playback_state: current.audio.current?.ended
                      ? 'ended'
                      : current.audio.current?.paused === false
                        ? 'playing'
                        : 'paused',
                  }
                : {}),
            }),
          });
          version = result.version;
          seenVersion(result.version);
        } catch (reason) {
          // A conflict stops publishing until the user explicitly starts local playback again.
          if (reason instanceof ApiError && reason.status === 409) {
            armed = false;
            version = null;
          }
        } finally {
          writing = false;
        }
      });
    };
    // Completing or editing a paused queue emits no media event. Reuse the
    // armed session and its version only while the same entry is still live.
    syncQueue.current = () => {
      const { queueEntries, index } = latest.current;
      if (
        armed &&
        sentEntries.some((entry) => entry.id === queueEntries[index]?.id) &&
        !sameQueueOrder(sentEntries, queueEntries)
      )
        publish();
    };
    let refreshPending = false;
    const onPlaybackChanged = (event: Event) => {
      if ((event as CustomEvent<string>).detail !== userId) return;
      if (reading) refreshPending = true;
      else void read();
    };
    const read = async () => {
      if (
        reading ||
        writing ||
        applying ||
        playbackSyncMode(userId) === 'off' ||
        document.visibilityState !== 'visible' ||
        busyHere()
      )
        return;
      reading = true;
      const originalEpoch = epoch;
      try {
        const state = await api<SharedPlayback>('/playback/state', { signal: controller.signal });
        if (
          controller.signal.aborted ||
          originalEpoch !== epoch ||
          busyHere() ||
          playbackSyncMode(userId) === 'off' ||
          !isRecentPause(state) ||
          (state.long_form
            ? state.long_form.device_id ===
              (state.long_form.kind === 'audiobook' ? bookDeviceId() : device)
            : state.device_id === device || state.version <= seen)
        ) {
          if (offeredPause) {
            offeredPause = null;
            setOffer(null);
          }
          return;
        }
        const event = pauseEvent(state);
        if (event === localStorage.getItem(seenPauseKey(state)) && event !== offeredPause) {
          offeredPause = null;
          setOffer(null);
          return;
        }
        if (event !== offeredPause) setError('');
        offeredPause = event;
        if (playbackSyncMode(userId) === 'auto') await accept.current(state);
        else {
          if (closingTimer.current !== null) {
            window.clearTimeout(closingTimer.current);
            closingTimer.current = null;
          }
          setIsClosing(false);
          rememberPause(state);
          setOffer(state);
        }
      } catch {
        /* Retry on the next foreground check without interrupting local playback. */
      } finally {
        reading = false;
        if (refreshPending && !controller.signal.aborted) {
          refreshPending = false;
          void read();
        }
      }
    };
    const element = latest.current.audio.current;
    const play = () => {
      epoch++;
      offeredPause = null;
      setOffer(null);
      armed = !latest.current.queue.some((track) => episodeId(track.id));
      if (armed) publish(true);
    };
    const pause = () => {
      epoch++;
      // Switching outputs pauses the browser internally. Only a new local play
      // may arm the music snapshot again.
      if (latest.current.castOutput.current) armed = false;
      else publish();
    };
    const seek = () => {
      // Restoring the paused queue is not a user action that cancels an incoming handoff.
      if (!latest.current.restoringPosition()) epoch++;
    };
    element?.addEventListener('play', play);
    element?.addEventListener('pause', pause);
    element?.addEventListener('seeking', seek);
    const foreground = () => {
      void read();
    };
    const online = () => void read();
    const visibility = () => {
      if (document.visibilityState === 'visible') foreground();
    };
    const options = () => {
      if (playbackSyncMode(userId) === 'off') {
        offeredPause = null;
        setOffer(null);
      } else void read();
    };
    window.addEventListener(PLAYBACK_CHANGED, onPlaybackChanged);
    window.addEventListener('focus', foreground);
    window.addEventListener('online', online);
    window.addEventListener(optionsEvent, options);
    document.addEventListener('visibilitychange', visibility);
    const timer = setInterval(() => {
      if (latest.current.playing) publish();
      else void read();
    }, 15000);
    void read();
    return () => {
      controller.abort();
      document.removeEventListener('play', bookPlay, true);
      clearInterval(timer);
      element?.removeEventListener('play', play);
      element?.removeEventListener('pause', pause);
      element?.removeEventListener('seeking', seek);
      window.removeEventListener(PLAYBACK_CHANGED, onPlaybackChanged);
      window.removeEventListener('focus', foreground);
      window.removeEventListener('online', online);
      window.removeEventListener(optionsEvent, options);
      document.removeEventListener('visibilitychange', visibility);
    };
  }, [userId]);
  return offer ? (
    <aside
      className={`device-resume-notice ${isClosing ? 'is-closing' : ''}`}
      role="region"
      aria-label={t('playbackSync.handoffRegionAria')}
      onMouseEnter={() => setIsHovered(true)}
      onMouseLeave={() => setIsHovered(false)}
    >
      <div className="device-resume-header">
        <strong>{offer.long_form?.title ?? t('playbackSync.hasProgress')}</strong>
        <button
          type="button"
          className="device-resume-close"
          aria-label={t('playbackSync.closeNotice')}
          disabled={busy}
          onClick={() => dismiss.current(offer.long_form ? 0 : offer.version)}
        >
          <Icon name="close" />
        </button>
      </div>
      <p>
        {offer.long_form ? (
          <>
            {offer.long_form.subtitle} · <time>{time(offer.long_form.position_ms / 1000)}</time>
            {offer.long_form.kind === 'audiobook' && ' · ' + offer.long_form.playback_rate + '×'}
          </>
        ) : (
          t('playbackSync.queueProgress', {
            count: offer.track_ids.length,
            index: offer.index + 1,
            time: time(offer.position_ms / 1000),
          })
        )}
      </p>
      <small className="muted">{t('playbackSync.pausedHint')}</small>
      {error && (
        <p className="error" role="alert">
          {error}
        </p>
      )}
      <footer>
        <button
          disabled={busy}
          onClick={() => dismiss.current(offer.long_form ? 0 : offer.version)}
        >
          {t('playbackSync.notNow')}
        </button>
        <button className="primary" disabled={busy} onClick={() => void accept.current(offer)}>
          {busy ? t('playbackSync.loading') : t('playbackSync.loadProgress')}
        </button>
      </footer>
      <div className="device-resume-progress" aria-hidden="true">
        <div
          key={offerKey}
          className="device-resume-progress-bar"
          style={{ animationDuration: `${COUNTDOWN_MS}ms` }}
        />
      </div>
    </aside>
  ) : null;
}
