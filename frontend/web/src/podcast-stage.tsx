import { PodcastTranscript, type Segment } from './podcast-transcript';
import type { CastController } from './cast';
import { restrictedRange, VolumeRange } from './cast-output';
import { useEffect, useRef, useState, type CSSProperties } from 'react';
import { useTranslation } from 'react-i18next';
import { time } from './api';
import { Cover } from './cover';
import { FavoriteButton, type Favorites } from './favorites';
import { usePlaybackPosition } from './playback-state';
import { PlaybackGlyph } from './playback-glyph';
import i18n from './i18n';
import { readAudioPeak } from './playback-gain';
import { PodcastSkipButton, type Player } from './player';
import { maybePlayRadioClick } from './radio-click';
import type { PodcastOrder } from './podcast-continuation';
import { renderPodcastDescription } from './podcast-description';
import { episodeId as rawEpisodeId } from './podcast-progress';
import {
  cancelEpisodeTranscription,
  fetchEpisodeTranscript,
  PODCAST_TRANSCRIPTION_EVENT,
  startEpisodeTranscription,
  type EpisodeTranscriptResponse,
  type TranscriptionEventPayload,
} from './podcast-transcription';

function date(value?: string | null) {
  const parsed = Date.parse(value || '');
  return Number.isFinite(parsed)
    ? new Intl.DateTimeFormat(i18n.language, {
        year: 'numeric',
        month: '2-digit',
        day: '2-digit',
      }).format(parsed)
    : i18n.t('podcastStage.dateNotProvided');
}

function Radio({
  player,
  cast,
  active,
  duration,
  onPreview,
}: {
  player: Player;
  cast?: CastController;
  active: boolean;
  duration: number;
  onPreview: () => void;
}) {
  const { t } = useTranslation();
  const track = cast?.activeTrack ?? player.current!;
  const buffering = cast ? cast.activeState?.state === 'buffering' : player.buffering;
  const live = cast ? cast.playing : player.playing && !buffering && !player.error;
  const wantsPlayback = cast ? live || buffering : player.wantsPlayback;
  const unknownVolume = !!cast && cast.activeState?.volume == null;
  const volume = cast
    ? (cast.activeState?.volume ?? (cast.activeDevice?.capabilities.can_set_volume ? 25 : 0)) / 100
    : player.volume;
  const position = usePlaybackPosition(cast?.position ?? player.position, active);
  const progress = duration > 0 ? position / duration : 0;
  const restrictedSeek = !!cast && !cast.activeDevice?.capabilities.can_seek;
  const restrictedVolume = !!cast && !cast.activeDevice?.capabilities.can_set_volume;
  const vu = useRef<HTMLDivElement>(null);
  useEffect(() => {
    const element = vu.current;
    if (!element) return;
    const set = (level: number, peak: number, clipped = false) => {
      const current = level.toFixed(3);
      const held = peak.toFixed(3);
      if (element.style.getPropertyValue('--level-current') !== current)
        element.style.setProperty('--level-current', current);
      if (element.style.getPropertyValue('--level-peak') !== held)
        element.style.setProperty('--level-peak', held);
      if (element.dataset.clipped !== String(clipped)) element.dataset.clipped = String(clipped);
    };
    const motion = window.matchMedia('(prefers-reduced-motion: reduce)');
    let frame = 0,
      level = 0,
      peak = 0,
      lastTime = 0,
      holdUntil = 0,
      clippedUntil = 0;
    const tick = (time: number) => {
      const elapsed = lastTime ? (time - lastTime) / 1000 : 0;
      lastTime = time;
      const [instantaneous, clipped] = readAudioPeak();
      // The bar attacks instantly and releases smoothly toward the current sample peak.
      level =
        instantaneous > level
          ? instantaneous
          : instantaneous + (level - instantaneous) * Math.pow(0.9, elapsed * 60);
      // Hold the bar's high point, then decay without crossing into the bar.
      if (level >= peak) {
        peak = level;
        holdUntil = time + 500;
      } else if (time > holdUntil) {
        peak = Math.max(
          level,
          peak * Math.pow(0.995, Math.min(elapsed, (time - holdUntil) / 1000) * 60),
        );
      }
      if (clipped) clippedUntil = time + 1000;
      set(level, peak, time < clippedUntil);
      frame = requestAnimationFrame(tick);
    };
    const update = () => {
      cancelAnimationFrame(frame);
      level = 0;
      peak = 0;
      lastTime = 0;
      holdUntil = 0;
      clippedUntil = 0;
      set(0, 0);
      if (active && live && !cast && !document.hidden && !motion.matches)
        frame = requestAnimationFrame(tick);
    };
    document.addEventListener('visibilitychange', update);
    motion.addEventListener('change', update);
    update();
    return () => {
      document.removeEventListener('visibilitychange', update);
      motion.removeEventListener('change', update);
      cancelAnimationFrame(frame);
      set(0, 0);
    };
  }, [live, active, !!cast]);
  return (
    <section
      className="retro-radio"
      aria-label={t('podcastStage.radioAria')}
      data-live={live}
      style={
        {
          '--tuning': `${Math.min(100, Math.max(0, progress * 100))}%`,
          '--volume-angle': `${-130 + volume * 260}deg`,
        } as CSSProperties
      }
    >
      <header className="retro-brand">
        <strong>WILDSTRING</strong>
        <span className="retro-lamp" aria-hidden="true" />
      </header>
      <div className="retro-main">
        <button
          className="retro-screen"
          onClick={onPreview}
          aria-label={t('podcastStage.viewCoverLarge')}
        >
          <Cover
            trackId={track.id}
            title={track.album || track.title}
            source={track.cover_url}
            size={320}
          />
          <span className="retro-screen-copy">
            <span className="retro-on-air">
              <i aria-hidden="true" />
              {buffering
                ? t('podcastStage.tuning')
                : live
                  ? t('podcastStage.onAir')
                  : t('podcastStage.paused')}
            </span>
            <strong>{track.album || t('podcastStage.podcastShowDefault')}</strong>
            <span className="retro-time">
              {time(position)}
              <small> / {time(duration)}</small>
            </span>
          </span>
        </button>
        <div className="retro-speaker" aria-hidden="true" />
      </div>
      <div className="retro-tuner">
        <div className="retro-tuner-label" aria-hidden="true">
          <span>
            FM{' '}
            {!restrictedSeek && (
              <small className="retro-tuner-hint">{t('podcastStage.dragToSeek')}</small>
            )}
          </span>
          <span>88</span>
          <span>92</span>
          <span>96</span>
          <span>100</span>
          <span>104</span>
          <span>
            108 <small>MHz</small>
          </span>
        </div>
        <div
          className="retro-tuner-track"
          title={restrictedSeek ? undefined : t('podcastStage.dragTrackToSeek')}
        >
          <i />
          <input
            type="range"
            aria-label={t('podcastStage.radioTunerAria')}
            min="0"
            max={duration || 1}
            step="1"
            disabled={!duration && !restrictedSeek}
            {...restrictedRange(restrictedSeek && t('cast.noSeek'))}
            value={Math.min(position, duration || 0)}
            aria-valuetext={`${time(position)} / ${time(duration)}`}
            onChange={(event) =>
              cast
                ? void cast.seekRemote(Number(event.target.value))
                : player.seek(Number(event.target.value))
            }
          />
        </div>
      </div>
      <div className="retro-deck">
        <div className="retro-keys">
          <PodcastSkipButton
            cast={cast}
            player={player}
            seconds={15}
            direction="backward"
            variant="retro"
          />
          <button
            className="retro-power"
            onClick={() => {
              maybePlayRadioClick();
              if (cast) void cast.toggleRemote();
              else player.toggle();
            }}
            aria-label={wantsPlayback ? t('podcastStage.radioPause') : t('podcastStage.radioPlay')}
            aria-pressed={wantsPlayback}
            aria-busy={buffering}
          >
            <PlaybackGlyph playing={wantsPlayback} buffering={buffering} />
          </button>
          <PodcastSkipButton
            cast={cast}
            player={player}
            seconds={30}
            direction="forward"
            variant="retro"
          />
        </div>
        <div className="retro-vu" aria-hidden="true">
          <div className="retro-vu-window" ref={vu}>
            <div className="retro-vu-heading">
              <span>LEVEL</span>
              <span>dBFS</span>
            </div>
            <div className="retro-vu-meter">
              <div className="retro-vu-scale">
                <span className="retro-vu-tick">
                  <span>−40</span>
                </span>
                <span className="retro-vu-tick">
                  <span>−20</span>
                </span>
                <span className="retro-vu-tick">
                  <span>−10</span>
                </span>
                <span className="retro-vu-tick" />
                <span className="retro-vu-tick">
                  <span>0</span>
                </span>
              </div>
              <div className="retro-vu-track">
                <i />
                <b />
              </div>
            </div>
          </div>
        </div>
        <label className="retro-volume">
          <span className="retro-caption">VOLUME</span>
          <span className="retro-knob">
            <i />
            <VolumeRange
              value={volume}
              aria-valuetext={unknownVolume ? '—' : Math.round(volume * 100) + '%'}
              {...restrictedRange(restrictedVolume && t('cast.noVolume'))}
              aria-label={t('podcastStage.radioVolume')}
              onAdjust={(value) =>
                cast ? void cast.setRemoteVolume(value * 100) : player.setVolume(value)
              }
            />
          </span>
          <span className="retro-caption">
            {unknownVolume ? '—' : `${Math.round(volume * 100)}%`}
          </span>
        </label>
      </div>
      <div className="retro-footnote" aria-hidden="true">
        <span className="retro-screw screw-left" />
        <span>WS-56 · PORTABLE</span>
        <span className="retro-screw screw-right" />
      </div>
    </section>
  );
}

function PlaybackSource({ player }: { player: Player }) {
  const { t } = useTranslation();
  const show = player.current?.album;
  const source =
    player.podcastLine === 'queue'
      ? t('podcastStage.followingQueue')
      : show && t('podcastStage.followingShow', { show });
  return source ? (
    <span className="programme-source" title={source}>
      {source}
    </span>
  ) : null;
}

function Upcoming({ player }: { player: Player }) {
  const { t } = useTranslation();
  const queued = player.queue
    .map((track, index) => ({ track, index }))
    .filter((entry) => entry.index > player.index && entry.track.podcast_queue_origin !== 'auto');
  const followsQueue = player.podcastLine === 'queue';
  const preview = player.podcastPreview;
  const preference = player.podcastPreference;
  const auto = preference.order !== 'off' && preference.autoContinue !== false;
  const direction =
    preference.order === 'follow' ? player.current?.podcast_list_order || 'desc' : preference.order;
  return (
    <aside className="radio-programme" aria-label={t('podcastStage.upNextAria')}>
      <header className="programme-heading">
        <div className="programme-heading-main">
          <h2>
            {t('podcastStage.upNextTitle')} <small>{queued.length + preview.length}</small>
          </h2>
          {!followsQueue && (
            <span className="programme-status">
              {direction === 'off' || !auto
                ? t('podcastStage.statusAutoOff')
                : direction === 'asc'
                  ? t('podcastStage.statusOldestFirst')
                  : t('podcastStage.statusNewestFirst')}
            </span>
          )}
          <PlaybackSource player={player} />
        </div>
        {!followsQueue && (
          <div className="programme-settings">
            <label>
              <span className="sr-only">{t('podcastStage.playbackOrderAria')}</span>
              <select
                aria-label={t('podcastStage.playbackOrderAria')}
                value={!auto ? 'off' : preference.order}
                onChange={(event) =>
                  player.setPodcastPreference({
                    ...preference,
                    order: event.target.value as PodcastOrder,
                  })
                }
              >
                <option value="follow">{t('podcastStage.orderFollow')}</option>
                <option value="asc">{t('podcastStage.orderAsc')}</option>
                <option value="desc">{t('podcastStage.orderDesc')}</option>
                <option value="off">{t('podcastStage.orderOff')}</option>
              </select>
            </label>
            <label className="programme-unplayed">
              <input
                type="checkbox"
                checked={preference.skipCompleted}
                onChange={(event) =>
                  player.setPodcastPreference({
                    ...preference,
                    skipCompleted: event.target.checked,
                  })
                }
              />
              {t('podcastStage.skipCompleted')}
            </label>
          </div>
        )}
      </header>
      {(player.podcastSync === 'error' || player.podcastPreferenceFailed) && (
        <div className="programme-sync" role="status">
          <p>{t('podcastStage.syncFailedNotice')}</p>
          <button type="button" onClick={player.retryPodcastSync}>
            {t('podcastStage.retry')}
          </button>
        </div>
      )}
      {player.podcastSync === 'conflict' && (
        <div className="programme-sync" role="status">
          <p>{t('podcastStage.queueConflictNotice')}</p>
          <div className="programme-sync-actions">
            <button type="button" onClick={() => void player.useServerPodcastQueue()}>
              {t('podcastStage.useServerQueue')}
            </button>
            <button type="button" onClick={() => void player.overwritePodcastQueue()}>
              {t('podcastStage.overwriteWithLocalQueue')}
            </button>
          </div>
        </div>
      )}
      <div className="programme-list">
        {queued.length > 0 && (
          <section aria-label={t('podcastInbox.inboxTitle')}>
            {preview.length > 0 && <h3>{t('podcastInbox.inboxTitle')}</h3>}
            <ol>
              {queued.map(({ track, index }, i) => (
                <li
                  key={`${track.id}-${index}`}
                  draggable
                  onDragStart={(event) => {
                    event.dataTransfer.setData('text/plain', String(index));
                    event.dataTransfer.effectAllowed = 'move';
                  }}
                  onDragOver={(event) => event.preventDefault()}
                  onDrop={(event) => {
                    event.preventDefault();
                    const from = Number(event.dataTransfer.getData('text/plain'));
                    if (Number.isInteger(from)) player.move(from, index);
                  }}
                >
                  <span className="programme-number">{String(i + 1).padStart(2, '0')}</span>
                  <button
                    className="programme-track"
                    onClick={() => player.start(player.queue, index)}
                  >
                    <strong>{track.title}</strong>
                    <span>
                      {track.podcast_queue_origin === 'rule'
                        ? t('podcastStage.originRule')
                        : t('podcastStage.originManual')}{' '}
                      · {time(track.duration_ms / 1000)}
                      {track.podcast_position_seconds
                        ? t('podcastStage.listenedProgress', {
                            time: time(track.podcast_position_seconds),
                          })
                        : ` · ${date(track.release_date)}`}
                    </span>
                  </button>
                  <span
                    className="programme-reorder"
                    role="group"
                    aria-label={t('podcastStage.adjustQueuedAria', { title: track.title })}
                  >
                    <button
                      type="button"
                      aria-label={t('podcastStage.moveUpQueuedAria', { title: track.title })}
                      disabled={i === 0}
                      onClick={() => player.move(index, queued[i - 1].index)}
                    >
                      ↑
                    </button>
                    <button
                      type="button"
                      aria-label={t('podcastStage.moveDownQueuedAria', { title: track.title })}
                      disabled={i === queued.length - 1}
                      onClick={() => player.move(index, queued[i + 1].index)}
                    >
                      ↓
                    </button>
                  </span>
                  <button
                    className="programme-remove"
                    aria-label={t('podcastStage.removeQueuedAria', { title: track.title })}
                    onClick={() => player.remove(index)}
                  >
                    ×
                  </button>
                </li>
              ))}
            </ol>
          </section>
        )}
        {preview.length > 0 && (
          <section aria-label={t('podcastStage.autoContinuationSectionAria')}>
            <h3>{t('podcastStage.autoContinuationHeading')}</h3>
            <ol>
              {preview.map((track, i) => (
                <li key={`${track.id}-${i}`}>
                  <span className="programme-number">
                    {String(queued.length + i + 1).padStart(2, '0')}
                  </span>
                  <button
                    className="programme-track"
                    onClick={() =>
                      queued.length
                        ? player.playNext(track)
                        : player.start(
                            [{ ...track, podcast_queue_origin: 'auto' }],
                            0,
                            undefined,
                            true,
                            true,
                          )
                    }
                  >
                    <strong>{track.title}</strong>
                    <span>
                      {time(track.duration_ms / 1000)}
                      {track.podcast_position_seconds
                        ? t('podcastStage.listenedProgress', {
                            time: time(track.podcast_position_seconds),
                          })
                        : ` · ${date(track.release_date)}`}
                    </span>
                  </button>
                  <button
                    className="programme-remove"
                    aria-label={t('podcastStage.dismissPreviewAria', { title: track.title })}
                    onClick={() => player.dismissPodcastPreview(track.id)}
                  >
                    ×
                  </button>
                </li>
              ))}
            </ol>
          </section>
        )}
        {!queued.length && !preview.length && (
          <p className="programme-empty">
            {followsQueue
              ? t('podcastStage.queueEnd')
              : !auto
                ? t('podcastStage.emptyQueueOff')
                : player.podcastQueueStatus === 'loading'
                  ? t('podcastStage.emptyQueueLoading')
                  : player.podcastQueueStatus === 'error'
                    ? t('podcastStage.emptyQueueError')
                    : t('podcastStage.emptyQueueNoMore')}
          </p>
        )}
      </div>
    </aside>
  );
}

export function PodcastStage({
  player,
  favorites,
  cast,
  active,
  showQueue,
  onOpenPodcast,
  onPreview,
}: {
  player: Player;
  favorites: Favorites;
  cast?: CastController;
  active: boolean;
  showQueue: boolean;
  onOpenPodcast?: (id: string) => void;
  onPreview: () => void;
}) {
  const { t } = useTranslation();
  const track = cast?.activeTrack ?? player.current!;
  const duration = (cast?.duration ?? player.duration) || track.duration_ms / 1000;
  const canSeek = !cast || !!cast.activeDevice?.capabilities.can_seek;
  const reader = useRef<HTMLDivElement>(null);
  const position = cast?.position ?? player.position;
  const [transcriptFor, setTranscriptFor] = useState<string | null>(null);
  const transcript = transcriptFor === track.id;
  const [pinned, setPinned] = useState(false);
  const [loaded, setLoaded] = useState<{ episode: string; segments: Segment[] } | null>(null);
  const [remoteTranscript, setRemoteTranscript] = useState<EpisodeTranscriptResponse | null>(null);
  const [remoteLoading, setRemoteLoading] = useState(false);
  const [remoteError, setRemoteError] = useState('');
  const [transcriptBusy, setTranscriptBusy] = useState(false);
  const [reloadTick, setReloadTick] = useState(0);
  const fetchSeq = useRef(0);
  const epId = rawEpisodeId(track.id);
  const currentRemote = epId && remoteTranscript?.episode_id === epId ? remoteTranscript : null;
  const hasLocalOverride = loaded?.episode === track.id;
  const segments = hasLocalOverride
    ? loaded.segments
    : (currentRemote?.transcript?.segments ?? null);
  useEffect(() => {
    if (!transcript || !epId) return;
    let cancelled = false;
    const loadRemote = (showLoading: boolean) => {
      const seq = ++fetchSeq.current;
      if (showLoading) {
        setRemoteLoading(true);
        setRemoteError('');
      }
      void fetchEpisodeTranscript(epId)
        .then((data) => {
          if (!cancelled && seq === fetchSeq.current) {
            setRemoteTranscript(data);
            setRemoteError('');
          }
        })
        .catch(() => {
          if (!cancelled && seq === fetchSeq.current && showLoading) {
            setRemoteError(t('podcastStage.loadTranscriptFailed'));
          }
        })
        .finally(() => {
          if (!cancelled && seq === fetchSeq.current && showLoading) setRemoteLoading(false);
        });
    };
    loadRemote(true);
    const onEvent = (event: Event) => {
      const detail = (event as CustomEvent<TranscriptionEventPayload>).detail;
      if (!detail || detail.episode_id !== epId) return;
      loadRemote(false);
    };
    window.addEventListener(PODCAST_TRANSCRIPTION_EVENT, onEvent);
    return () => {
      cancelled = true;
      window.removeEventListener(PODCAST_TRANSCRIPTION_EVENT, onEvent);
    };
  }, [transcript, epId, reloadTick, t]);
  useEffect(() => {
    if (
      !transcript ||
      !epId ||
      (currentRemote?.status !== 'queued' && currentRemote?.status !== 'running')
    )
      return;
    let cancelled = false;
    const timer = window.setInterval(() => {
      void fetchEpisodeTranscript(epId)
        .then((data) => {
          if (!cancelled) setRemoteTranscript(data);
        })
        .catch(() => {});
    }, 5000);
    return () => {
      cancelled = true;
      window.clearInterval(timer);
    };
  }, [transcript, epId, currentRemote?.status]);
  const handleStartTranscription = async (force = false) => {
    if (!epId) return;
    setTranscriptBusy(true);
    setRemoteError('');
    try {
      setRemoteTranscript(await startEpisodeTranscription(epId, { force }));
    } catch (reason) {
      setRemoteError(reason instanceof Error ? reason.message : t('common.actionError'));
    } finally {
      setTranscriptBusy(false);
    }
  };
  const handleCancelTranscription = async () => {
    if (!epId) return;
    setTranscriptBusy(true);
    setRemoteError('');
    try {
      setRemoteTranscript(await cancelEpisodeTranscription(epId));
    } catch (reason) {
      setRemoteError(reason instanceof Error ? reason.message : t('common.actionError'));
    } finally {
      setTranscriptBusy(false);
    }
  };
  const timeline = new Map<number, string>();
  const seek = canSeek
    ? (seconds: number) => (cast ? void cast.seekRemote(seconds) : player.seek(seconds))
    : undefined;
  const notes =
    transcript && segments
      ? null
      : renderPodcastDescription(track.description ?? '', {
          duration,
          timeline: transcript ? timeline : undefined,
          onTimecode: seek,
        });
  useEffect(() => {
    const root = reader.current!;
    const observer = new IntersectionObserver(
      ([entry]) =>
        setPinned(
          !entry.isIntersecting &&
            entry.boundingClientRect.bottom <= root.getBoundingClientRect().top,
        ),
      { root },
    );
    observer.observe(root.querySelector('.newspaper-episode-title')!);
    return () => observer.disconnect();
  }, [track.id, transcript]);
  const [away, setAway] = useState(false);
  useEffect(() => {
    const root = reader.current!;
    const codes = Array.from(root.querySelectorAll<HTMLElement>('[data-timecode]'))
      .map((node) => ({ node, seconds: Number(node.dataset.timecode) }))
      .sort((a, b) => b.seconds - a.seconds);
    setAway(false);
    if (!active || !codes.length) return;
    let current: HTMLElement | undefined;
    const observer = new IntersectionObserver(
      (entries) => {
        for (const entry of entries) if (entry.target === current) setAway(!entry.isIntersecting);
      },
      { root },
    );
    const update = () => {
      const time = position.read();
      const next = codes.find((code) => code.seconds <= time)?.node;
      if (current === next) return;
      current?.removeAttribute('aria-current');
      observer.disconnect();
      current = next;
      if (current) {
        current.setAttribute('aria-current', 'time');
        observer.observe(current);
      } else setAway(false);
    };
    update();
    const unsubscribe = position.subscribe(update);
    return () => {
      unsubscribe();
      observer.disconnect();
      current?.removeAttribute('aria-current');
    };
  }, [active, position, track.id, track.description, duration, canSeek, transcript, segments]);
  const listeningStatus = (cast ? cast.activeState?.state === 'buffering' : player.buffering)
    ? t('podcastStage.tuning')
    : (cast ? cast.playing : player.playing)
      ? t('podcastStage.onAir')
      : t('podcastStage.paused');
  return (
    <div className="podcast-stage">
      <div className="podcast-device-column">
        <Radio
          duration={duration}
          cast={cast}
          player={player}
          active={active}
          onPreview={onPreview}
        />
        {showQueue &&
          (cast ? (
            <aside className="radio-programme" aria-label={t('podcastStage.upNextAria')}>
              <header className="programme-heading">
                <div className="programme-heading-main">
                  <h2>{t('podcastStage.upNextTitle')}</h2>
                  {track.id === player.current?.id && <PlaybackSource player={player} />}
                </div>
              </header>
              <div className="programme-list">
                <ol>
                  {cast.remoteQueue?.tracks.map((item, index) => (
                    <li key={index}>
                      <span className="programme-number">{String(index + 1).padStart(2, '0')}</span>
                      <button
                        className="programme-track"
                        aria-current={cast.remoteQueue?.index === index ? 'true' : undefined}
                        onClick={() => cast.selectRemoteQueueItem(index)}
                      >
                        <strong>{item.title}</strong>
                        <span>{time(item.duration_ms / 1000)}</span>
                      </button>
                    </li>
                  ))}
                </ol>
              </div>
            </aside>
          ) : (
            <Upcoming player={player} />
          ))}
      </div>
      <article className="radio-newspaper" aria-label={t('podcastStage.newspaperAria')}>
        <div className="newspaper-masthead">
          <span>THE WILDSTRING JOURNAL</span>
          <strong>{t('podcastStage.newspaperTitle')}</strong>
          <span>
            {t('podcastStage.newspaperSloganLine1')}
            <br />
            {t('podcastStage.newspaperSloganLine2')}
          </span>
        </div>
        <div className="newspaper-edition">
          <div className="newspaper-modes">
            <button type="button" aria-pressed={!transcript} onClick={() => setTranscriptFor(null)}>
              {t('podcastStage.notes')}
            </button>
            <button
              type="button"
              aria-pressed={transcript}
              onClick={() => setTranscriptFor(track.id)}
            >
              {t('podcastStage.transcript')}
            </button>
          </div>
          {pinned ? (
            <>
              <span className="pinned-episode">{track.title}</span>
              <FavoriteButton track={track} favorites={favorites} />
            </>
          ) : (
            <span>{date(track.release_date)}</span>
          )}
        </div>
        <div
          ref={reader}
          className={transcript ? 'newspaper-reader is-transcript' : 'newspaper-reader'}
          key={track.id + transcript}
          tabIndex={0}
          aria-label={t(
            transcript ? 'podcastStage.transcript' : 'podcastStage.episodeDescriptionAria',
          )}
        >
          <header className="newspaper-article-header">
            <span className="print-kicker">
              {t('podcastStage.currentEpisodeKicker', { status: listeningStatus })}
            </span>
            <div className="newspaper-episode-title">
              <h1>{track.title}</h1>
              <FavoriteButton track={track} favorites={favorites} />
            </div>
            <div className="newspaper-byline">
              {track.podcast_id && onOpenPodcast ? (
                <button
                  type="button"
                  className="stage-show-link"
                  aria-label={t('organizeIntake.openShow', {
                    name: track.album || t('podcastStage.podcastShowDefault'),
                  })}
                  onClick={() => onOpenPodcast(track.podcast_id!)}
                >
                  {track.album || t('podcastStage.podcastShowDefault')}
                </button>
              ) : (
                <span>{track.album || t('podcastStage.podcastShowDefault')}</span>
              )}
              <span>
                {time(duration)} · {track.format.toUpperCase()}
              </span>
            </div>
          </header>
          <div className="newspaper-body">
            {transcript ? (
              <PodcastTranscript
                segments={segments}
                hasLocalOverride={hasLocalOverride}
                remote={currentRemote}
                remoteLoading={remoteLoading}
                remoteError={remoteError}
                actionBusy={transcriptBusy}
                onStartTranscription={(force) => void handleStartTranscription(force)}
                onCancelTranscription={() => void handleCancelTranscription()}
                onReloadRemote={() => setReloadTick((v) => v + 1)}
                onLoad={(rows) => setLoaded(rows ? { episode: track.id, segments: rows } : null)}
                timeline={timeline}
                position={position}
                seek={seek}
              />
            ) : track.description ? (
              notes
            ) : (
              <p>{t('podcastStage.noDescriptionText')}</p>
            )}
          </div>
          {!transcript && (
            <div className="newspaper-end" aria-hidden="true">
              ◆
            </div>
          )}
        </div>
        <footer className="newspaper-footer">
          {away ? (
            <button
              className="article-return"
              onClick={() => {
                reader.current?.querySelector('[aria-current="time"]')?.scrollIntoView({
                  behavior: matchMedia('(prefers-reduced-motion: reduce)').matches
                    ? 'instant'
                    : 'smooth',
                  block: 'center',
                });
              }}
            >
              {t('podcastStage.jumpSection')}
            </button>
          ) : (
            <span>{t('podcastStage.privateListeningTime')}</span>
          )}
          <span>
            {t('podcastStage.scrollRead', {
              timecodeJump:
                canSeek &&
                (transcript
                  ? !!segments || timeline.size > 0
                  : track.description?.match(/\d+:\d{2}/))
                  ? t('podcastStage.timecodeJump')
                  : '',
            })}
          </span>
        </footer>
      </article>
    </div>
  );
}
