import { toast } from 'sonner';
import { AnimatePresence, motion, useIsPresent, useReducedMotion } from 'motion/react';
import { useOverlayMotion } from './overlay-motion';
import { useLyricPreferences } from './lyric-preferences';
import {
  memo,
  useCallback,
  useEffect,
  useEffectEvent,
  useId,
  useRef,
  useState,
  type CSSProperties,
  type PointerEvent,
} from 'react';
import { useTranslation } from 'react-i18next';
import { api, time, type Lyrics, type Track } from './api';
import type { CastController } from './cast';
import { CastOutputControl } from './cast-output';
import { Icon } from './icons';
import { Cover, coverUrl } from './cover';
import { openModalDialog } from './modal-dialog';
import { playbackPosition, usePlaybackPosition, type PlaybackPosition } from './playback-state';
import { PlaybackVisual, usePlaybackStyle } from './playback-style';
import { FavoriteButton, type Favorites } from './favorites';
import {
  PlaybackControls,
  PlaybackError,
  PlaybackRateControl,
  QualityControl,
  SleepControl,
  VolumeControl,
  type Player,
} from './player';
import { QueuePanel } from './queue-panel';
import { PodcastStage } from './podcast-stage';
import { ThemeToggleCompact } from './theme';

function coverPalette(image: HTMLImageElement): string[] | null {
  try {
    const canvas = document.createElement('canvas');
    canvas.width = canvas.height = 32;
    const context = canvas.getContext('2d', { willReadFrequently: true });
    if (!context) return null;
    context.drawImage(image, 0, 0, 32, 32);
    const pixels = context.getImageData(0, 0, 32, 32).data;
    const buckets = new Map<string, { color: number[]; weight: number }>();
    for (let index = 0; index < pixels.length; index += 4) {
      const color = [pixels[index], pixels[index + 1], pixels[index + 2]];
      const high = Math.max(...color),
        low = Math.min(...color);
      if (pixels[index + 3] < 128 || high < 25 || low > 235) continue;
      const key = color.map((value) => Math.floor(value / 32)).join(',');
      const bucket = buckets.get(key) || { color: [0, 0, 0], weight: 0 };
      const weight = 1 + (high - low) / 128;
      bucket.weight += weight;
      color.forEach((value, channel) => {
        bucket.color[channel] += value * weight;
      });
      buckets.set(key, bucket);
    }
    const ranked = [...buckets.values()]
      .sort((a, b) => b.weight - a.weight)
      .map((bucket) => bucket.color.map((value) => Math.round(value / bucket.weight)));
    if (!ranked.length) return null;
    const main = ranked[0];
    const accent =
      ranked.find(
        (color) =>
          color.reduce((distance, value, channel) => distance + (value - main[channel]) ** 2, 0) >
          12000,
      ) || main;
    return [main, accent].map((color) => `rgb(${color.join(' ')})`);
  } catch {
    return null;
  }
}

export function NowPlaying({
  active = true,
  player,
  cast,
  onClose,
  favorites,
  onOpenAlbum,
  onOpenArtist,
  onOpenPodcast,
  onTrackInfo,
}: {
  active?: boolean;
  player: Player;
  cast: CastController;
  onClose: () => void;
  favorites: Favorites;
  onOpenAlbum: (track: NonNullable<Player['current']>) => void;
  onOpenArtist: (name: string, track: Track) => void;
  onOpenPodcast?: (id: string) => void;
  onTrackInfo: (track: Track) => void;
}) {
  const { t } = useTranslation();
  const reducedMotion = useReducedMotion();
  const dialog = useRef<HTMLElement>(null);
  const close = useRef<HTMLButtonElement>(null);
  const queueToggle = useRef<HTMLButtonElement>(null);
  const gesture = useRef<{
    x: number;
    y: number;
    moved: boolean;
    held: boolean;
    pointer: number;
    blank: boolean;
  }>({ x: 0, y: 0, moved: false, held: false, pointer: -1, blank: false });
  const holdTimer = useRef<ReturnType<typeof setTimeout> | undefined>(undefined);
  const trackMenuId = useId();
  const trackMenu = useRef<HTMLDivElement>(null);
  const artworkDialog = useRef<HTMLDialogElement>(null);
  const [artwork, setArtwork] = useState(false);
  const cancelHold = () => {
    clearTimeout(holdTimer.current);
    gesture.current.held = false;
  };
  const canPreview = (target: EventTarget | null) =>
    target instanceof Element && !!target.closest('.playback-visual, .lyric-scroll');
  const isBlank = (target: EventTarget | null) =>
    target instanceof Element &&
    !!target.closest('.fullscreen-content') &&
    !target.closest(
      'button, a, input, select, textarea, .playback-visual, .lyric-scroll, .fullscreen-controls',
    );
  const [landscape, setLandscape] = useState(
    () => matchMedia('(orientation: landscape) and (max-height: 540px)').matches,
  );
  const [panel, setPanel] = useState<'lyrics' | 'queue' | null>(() =>
    landscape ? null : 'lyrics',
  );
  const present = useIsPresent();
  const overlay = useOverlayMotion({ y: 24 });
  // Music queue is a floating popover over the stage (like Apple Music); podcasts keep the docked list.
  const [queueOpen, setQueueOpen] = useState(false);
  const queueOpenRef = useRef(false);
  queueOpenRef.current = queueOpen;
  const casting = !!cast.activeTargetId;
  const current = (casting ? cast.activeTrack : null) ?? player.current;
  const queueIndex = casting ? (cast.remoteQueue?.index ?? -1) : player.index;
  const queueLength = casting ? (cast.remoteQueue?.tracks.length ?? 0) : player.queue.length;
  const positionSource = casting ? cast.position : player.position;
  const playing = casting ? cast.playing : player.playing && !player.buffering && !player.error;
  const duration = casting ? cast.duration : player.duration;
  const canSeek = duration > 0 && (!casting || !!cast.activeDevice?.capabilities.can_seek);
  const isPodcast = current?.id.startsWith('podcast_ep_') || false;
  const onReadingChapters = useCallback((show: boolean) => setPanel(show ? null : 'queue'), []);
  const style = usePlaybackStyle();
  const [palette, setPalette] = useState<{ track: string; colors: string[] } | null>(null);
  const colors = palette?.track === current?.id ? palette?.colors : null;
  useEffect(() => () => clearTimeout(holdTimer.current), []);
  useEffect(() => {
    if (!artwork) return;
    return openModalDialog(artworkDialog.current);
  }, [artwork]);
  useEffect(() => {
    const query = matchMedia('(orientation: landscape) and (max-height: 540px)');
    const changed = () => setLandscape(query.matches);
    query.addEventListener('change', changed);
    return () => query.removeEventListener('change', changed);
  }, []);
  useEffect(() => {
    if (!active || !present) {
      setArtwork(false);
      setQueueOpen(false);
      return;
    }
    const previous = document.activeElement instanceof HTMLElement ? document.activeElement : null;
    const overflow = document.body.style.overflow;
    document.body.style.overflow = 'hidden';
    close.current?.focus({ preventScroll: true });
    const handleKey = (event: KeyboardEvent) => {
      if (document.querySelector('dialog[open]') || trackMenu.current?.matches(':popover-open'))
        return;
      if (event.key === 'Escape') {
        if (dialog.current?.querySelector('.cast-output-popover')) return;
        event.preventDefault();
        if (queueOpenRef.current) {
          setQueueOpen(false);
          queueToggle.current?.focus({ preventScroll: true });
          return;
        }
        onClose();
      } else if (event.key === 'Tab') {
        const controls = Array.from(
          dialog.current?.querySelectorAll<HTMLElement>(
            'button:not(:disabled), input:not(:disabled), select:not(:disabled), [tabindex="0"]',
          ) || [],
        ).filter((node) => node.getClientRects().length > 0);
        const first = controls[0],
          last = controls.at(-1);
        if (!dialog.current?.contains(document.activeElement)) {
          event.preventDefault();
          (event.shiftKey ? last : first)?.focus();
        } else if (event.shiftKey && document.activeElement === first) {
          event.preventDefault();
          last?.focus();
        } else if (!event.shiftKey && document.activeElement === last) {
          event.preventDefault();
          first?.focus();
        }
      }
    };
    document.addEventListener('keydown', handleKey);
    return () => {
      document.removeEventListener('keydown', handleKey);
      document.body.style.overflow = overflow;
      previous?.focus({ preventScroll: true });
    };
  }, [onClose, active, present]);

  useEffect(() => {
    if (!active) return;
    // A track change can disable the focused next/previous button or replace a lyric.
    if (
      !artworkDialog.current?.open &&
      (!dialog.current?.contains(document.activeElement) ||
        document.activeElement?.matches(':disabled'))
    ) {
      close.current?.focus({ preventScroll: true });
    }
  }, [current?.id, active]);
  useEffect(() => {
    if (isPodcast) {
      setPanel('queue');
      setQueueOpen(false);
    }
  }, [current?.id, isPodcast]);
  useEffect(() => {
    if (!isPodcast && panel === 'queue') setPanel('lyrics');
  }, [isPodcast, panel]);
  useEffect(() => {
    if (queueOpen)
      dialog.current
        ?.querySelector<HTMLElement>('.fullscreen-queue-popover button')
        ?.focus({ preventScroll: true });
  }, [queueOpen]);

  return (
    <>
      <motion.section
        {...overlay}
        inert={!present}
        aria-hidden={!present || undefined}
        className="fullscreen-player"
        hidden={!active}
        ref={dialog}
        role="dialog"
        aria-modal="true"
        aria-label={
          isPodcast ? t('nowPlaying.podcastFullscreenAria') : t('nowPlaying.fullscreenAria')
        }
        data-player-kind={isPodcast ? 'podcast' : 'music'}
        data-music-style={isPodcast ? undefined : style}
        data-panel={panel || 'cover'}
        onPointerDown={(event) => {
          cancelHold();
          if (!event.isPrimary || event.button !== 0) return;
          gesture.current = {
            x: event.clientX,
            y: event.clientY,
            moved: false,
            held: false,
            pointer: event.pointerId,
            blank: isBlank(event.target),
          };
          if (current && canPreview(event.target)) {
            holdTimer.current = setTimeout(() => {
              gesture.current.held = true;
              setArtwork(true);
            }, 500);
          }
        }}
        onPointerMove={(event) => {
          if (
            event.pointerId === gesture.current.pointer &&
            Math.hypot(event.clientX - gesture.current.x, event.clientY - gesture.current.y) > 8
          ) {
            gesture.current.moved = true;
            cancelHold();
          }
        }}
        onPointerUp={(event) => {
          const currentGesture = gesture.current;
          cancelHold();
          if (
            event.pointerId === currentGesture.pointer &&
            currentGesture.blank &&
            currentGesture.moved &&
            event.clientY - currentGesture.y > 72 &&
            event.clientY - currentGesture.y > Math.abs(event.clientX - currentGesture.x) * 1.15
          ) {
            onClose();
          }
        }}
        onPointerCancel={cancelHold}
        onPointerLeave={cancelHold}
        onTouchEnd={cancelHold}
        onTouchCancel={cancelHold}
        onContextMenu={(event) => {
          if (!canPreview(event.target)) return;
          event.preventDefault();
        }}
        onClickCapture={(event) => {
          if (
            event.detail > 0 &&
            ((gesture.current.blank && gesture.current.moved) || gesture.current.held)
          ) {
            event.preventDefault();
            event.stopPropagation();
          }
        }}
        style={
          {
            '--cover-primary': colors?.[0] || '#2a2622',
            '--cover-accent': colors?.[1] || '#211e1b',
            display: active ? undefined : 'none',
          } as CSSProperties
        }
      >
        {current && colors && !isPodcast && style !== 'vinyl' && (
          <div
            className="player-atmosphere"
            style={{ backgroundImage: `url("${coverUrl(current.id, 768, current.cover_url)}")` }}
            aria-hidden="true"
          />
        )}
        <header className="fullscreen-header">
          <button
            ref={close}
            className="collapse-player"
            aria-label={t('nowPlaying.collapsePlayer')}
            onClick={onClose}
          >
            <svg viewBox="0 0 24 24" aria-hidden="true">
              <path d="m5 9 7 7 7-7" />
            </svg>
            <span>{t('nowPlaying.collapse')}</span>
          </button>
          <span className="eyebrow">
            撒野 <span aria-hidden="true">/</span> WILDSTRING
          </span>
          {isPodcast ? (
            <ThemeToggleCompact />
          ) : (
            current && (
              <div className="fullscreen-track-menu">
                <button
                  className="icon-button"
                  popoverTarget={trackMenuId}
                  aria-label={t('trackActions.trackOperations', { title: current.title })}
                >
                  <Icon name="more" />
                </button>
                <div id={trackMenuId} ref={trackMenu} popover="auto" className="track-popover">
                  <button
                    onClick={() => {
                      trackMenu.current?.hidePopover();
                      onTrackInfo(current);
                    }}
                  >
                    <Icon name="info" />
                    {t('trackInfo.title')}
                  </button>
                </div>
              </div>
            )
          )}
        </header>
        {current ? (
          isPodcast ? (
            <PodcastStage
              cast={casting ? cast : undefined}
              onOpenPodcast={onOpenPodcast}
              player={player}
              active={active}
              showQueue={panel === 'queue'}
              onReadingChapters={onReadingChapters}
              onPreview={() => setArtwork(true)}
            />
          ) : (
            <div className={`fullscreen-content ${panel ? '' : 'is-cover-only'}`}>
              <div className="fullscreen-record">
                <PlaybackVisual
                  track={current}
                  style={style}
                  playing={
                    active && present && playing && !(landscape && (panel || queueOpen)) && !artwork
                  }
                  progressSource={positionSource}
                  active={active}
                  duration={duration}
                  phase={player.visualPhase}
                  onPreview={() => setArtwork(true)}
                  onImage={(image) => {
                    if (
                      image.currentSrc !==
                      new URL(coverUrl(current.id, 768, current.cover_url), location.href).href
                    )
                      return;
                    const colors = coverPalette(image);
                    if (colors) setPalette({ track: current.id, colors });
                  }}
                />
                <div className="fullscreen-metadata">
                  <FavoriteButton track={current} favorites={favorites} />
                  <>
                    <h1>{current.title}</h1>
                    <div className="fullscreen-subtitles">
                      <span className="fullscreen-artists">
                        {current.artists.map((name, index) => (
                          <span key={`${name}-${index}`}>
                            {index > 0 && <span aria-hidden="true"> / </span>}
                            <button
                              type="button"
                              className="player-meta-link player-artist-link"
                              onClick={() => onOpenArtist(name, current)}
                            >
                              {name}
                            </button>
                          </span>
                        ))}
                      </span>
                      {current.album && (
                        <span aria-hidden="true" className="meta-dot">
                          {' '}
                          ·{' '}
                        </span>
                      )}
                      <span className="fullscreen-album">
                        {current.album_id ? (
                          <button
                            type="button"
                            className="player-meta-link player-album-link"
                            aria-label={t('nowPlaying.viewAlbumAria', {
                              album: current.album || t('nowPlaying.unknownAlbum'),
                            })}
                            onClick={() => onOpenAlbum(current)}
                          >
                            {current.album}
                          </button>
                        ) : (
                          <span>{current.album || t('nowPlaying.unknownAlbum')}</span>
                        )}
                      </span>
                    </div>
                  </>
                </div>
              </div>
              {panel === 'lyrics' && (
                <LyricsPanel
                  key={current.id}
                  trackId={current.id}
                  libraryId={current.library_id}
                  positionSource={positionSource}
                  playing={playing}
                  playbackTime={!casting && player.playing ? player.playbackTime : undefined}
                  playbackRate={casting ? 1 : player.playbackRate}
                  canSeek={canSeek}
                  visible={active && present && !artwork}
                  onSeek={(seconds) =>
                    casting ? void cast.seekRemote(seconds) : player.seek(seconds)
                  }
                  onTogglePanel={() => setPanel(null)}
                />
              )}
              {panel === 'queue' && (
                <QueuePanel
                  player={player}
                  cast={cast}
                  embedded
                  onNotice={toast}
                  onClose={() => {
                    setPanel(null);
                    queueToggle.current?.focus({ preventScroll: true });
                  }}
                />
              )}
            </div>
          )
        ) : (
          <p className="lyric-empty">{t('nowPlaying.playFirst')}</p>
        )}
        <AnimatePresence>
          {current && !isPodcast && queueOpen && (
            <>
              <button
                type="button"
                className="fullscreen-queue-scrim"
                aria-label={t('nowPlaying.closeQueue')}
                tabIndex={-1}
                onClick={() => setQueueOpen(false)}
              />
              <motion.div
                className="fullscreen-queue-popover"
                initial={reducedMotion ? false : { opacity: 0, scale: 0.96 }}
                animate={{ opacity: 1, scale: 1 }}
                exit={
                  reducedMotion
                    ? { opacity: 0, transition: { duration: 0 } }
                    : {
                        opacity: 0,
                        scale: 0.96,
                        transition: { duration: 0.14, ease: [0.23, 1, 0.32, 1] },
                      }
                }
                transition={
                  reducedMotion ? { duration: 0 } : { duration: 0.18, ease: [0.23, 1, 0.32, 1] }
                }
              >
                <QueuePanel
                  player={player}
                  cast={cast}
                  embedded
                  onNotice={toast}
                  onClose={() => {
                    setQueueOpen(false);
                    queueToggle.current?.focus({ preventScroll: true });
                  }}
                />
              </motion.div>
            </>
          )}
        </AnimatePresence>
        <footer className="fullscreen-controls">
          <div className="fullscreen-quality">
            {current && <span className="format">{current.format.toUpperCase()}</span>}
            {active && <CastOutputControl cast={cast} fullscreen />}
            <span>
              {!casting && player.playbackLabel}
              {queueIndex >= 0 && (
                <small>
                  {t('nowPlaying.trackProgress', {
                    current: queueIndex + 1,
                    total: queueLength,
                    unit: isPodcast ? t('nowPlaying.unitEpisode') : t('nowPlaying.unitTrack'),
                  })}
                </small>
              )}
            </span>
          </div>
          <PlaybackControls player={player} cast={cast} active={active} />
          <div className="fullscreen-options">
            {isPodcast && <PlaybackRateControl player={player} casting={casting} />}
            {!casting && <SleepControl player={player} />}
            {isPodcast && current && <FavoriteButton track={current} favorites={favorites} />}
            {!isPodcast && !casting && <QualityControl player={player} />}
            <div
              className="fullscreen-panel-switches"
              role="group"
              aria-label={t('nowPlaying.panelSwitchesAria')}
            >
              {!isPodcast && (
                <button
                  aria-label={t('nowPlaying.showLyrics')}
                  aria-pressed={panel === 'lyrics'}
                  data-help={t('nowPlaying.viewSyncedLyrics')}
                  onClick={() => setPanel((current) => (current === 'lyrics' ? null : 'lyrics'))}
                >
                  {t('nowPlaying.lyricsShort')}
                </button>
              )}
              <button
                ref={queueToggle}
                aria-label={isPodcast ? t('nowPlaying.showUpNext') : t('nowPlaying.showQueue')}
                aria-pressed={isPodcast ? panel === 'queue' : queueOpen}
                data-help={isPodcast ? t('nowPlaying.viewUpNext') : t('nowPlaying.viewQueue')}
                onClick={() =>
                  isPodcast
                    ? setPanel((current) => (current === 'queue' ? null : 'queue'))
                    : setQueueOpen((open) => !open)
                }
              >
                <svg
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  strokeWidth="1.6"
                  aria-hidden="true"
                >
                  <path d="M8 6h12M8 12h12M8 18h12M3 6h1M3 12h1M3 18h1" strokeLinecap="round" />
                </svg>
                {!isPodcast && <span>{player.queue.length}</span>}
              </button>
            </div>
            <VolumeControl player={player} cast={cast} />
          </div>
          <PlaybackError player={player} cast={cast} />
        </footer>
      </motion.section>
      {artwork && current && (
        <dialog
          ref={artworkDialog}
          className="artwork-preview"
          aria-label={t('nowPlaying.artworkPreviewAria')}
          onPointerDown={() => {
            gesture.current.held = false;
          }}
          onClickCapture={(event) => {
            if (event.detail > 0 && gesture.current.held) {
              event.preventDefault();
              event.stopPropagation();
            }
          }}
          onCancel={(event) => {
            event.preventDefault();
            setArtwork(false);
          }}
          onClick={(event) => {
            if (event.target === event.currentTarget) setArtwork(false);
          }}
        >
          {(current.has_cover ||
            Boolean(current.album) ||
            Boolean(current.album_id) ||
            current.id.startsWith('podcast_ep_')) && (
            <a
              className="artwork-preview-download"
              href={coverUrl(current.id, 768)}
              download={`${current.title.replace(/[\\/:*?"<>|\u0000-\u001f]/g, '_').slice(0, 100) || 'WildString'}-${t('nowPlaying.coverFilename')}.jpg`}
            >
              {t('nowPlaying.downloadCover')}
            </a>
          )}
          <button
            className="artwork-preview-close"
            aria-label={t('nowPlaying.closeArtwork')}
            onClick={() => setArtwork(false)}
          >
            ×
          </button>
          <Cover trackId={current.id} title={current.title} size={768} source={current.cover_url} />
        </dialog>
      )}
    </>
  );
}

type LyricSize = 'small' | 'medium' | 'large';

type Lyric = Lyrics['lines'][number];
function LyricWords({
  words,
  clock,
}: {
  words: NonNullable<Lyric['words']>;
  clock: PlaybackPosition;
}) {
  const displayPosition = usePlaybackPosition(clock);
  return words.map((word, wordIndex) => {
    const progress =
      Math.max(
        0,
        Math.min(
          1,
          (displayPosition * 1000 - word.start_ms) / Math.max(1, word.end_ms - word.start_ms),
        ),
      ) * 100;
    return (
      <span
        key={wordIndex}
        className="lyric-word"
        style={{
          backgroundImage: `linear-gradient(90deg, var(--lyric-active-color, var(--accent)) ${progress}%, var(--lyric-muted, var(--muted)) ${progress}%)`,
        }}
      >
        {word.text}
      </span>
    );
  });
}

const LyricRow = memo(function LyricRow({
  line,
  index,
  lines,
  active,
  clock,
  coarse,
  canSeek,
  showTranslation,
  showRomanization,
  selectLine,
}: {
  line: Lyric;
  index: number;
  lines: React.RefObject<(HTMLButtonElement | null)[]>;
  active: boolean;
  clock: PlaybackPosition;
  coarse: boolean;
  canSeek: boolean;
  showTranslation: boolean;
  showRomanization: boolean;
  selectLine: (line: Lyric) => void;
}) {
  const { t } = useTranslation();
  return (
    <li>
      {line.time_ms === null ? (
        <p className="lyric-line">
          {line.text}
          {showTranslation && line.translation && (
            <span className="lyric-translation">{line.translation}</span>
          )}
          {showRomanization && line.romanization && (
            <span className="lyric-romanization">{line.romanization}</span>
          )}
        </p>
      ) : (
        <button
          ref={(node) => {
            lines.current[index] = node;
          }}
          className={`lyric-line ${active ? 'active-line' : ''}`}
          aria-current={active ? 'true' : undefined}
          aria-label={
            coarse
              ? t('nowPlaying.switchToCoverAt', {
                  time: time(line.time_ms / 1000),
                  text: line.text || t('nowPlaying.interlude'),
                })
              : t('nowPlaying.jumpToAt', {
                  time: time(line.time_ms / 1000),
                  text: line.text || t('nowPlaying.interlude'),
                })
          }
          disabled={!canSeek && !coarse}
          onClick={() => selectLine(line)}
        >
          {active && line.words?.length ? (
            <LyricWords words={line.words} clock={clock} />
          ) : (
            line.text || '♪'
          )}
          {showTranslation && line.translation && (
            <span className="lyric-translation">{line.translation}</span>
          )}
          {showRomanization && line.romanization && (
            <span className="lyric-romanization">{line.romanization}</span>
          )}
        </button>
      )}
    </li>
  );
});

function LyricsPanel({
  trackId,
  libraryId,
  positionSource,
  playing,
  playbackTime,
  playbackRate,
  canSeek,
  visible,
  onSeek,
  onTogglePanel,
}: {
  trackId: string;
  libraryId?: string;
  positionSource: PlaybackPosition;
  playing: boolean;
  playbackTime?: () => number;
  playbackRate: number;
  canSeek: boolean;
  visible: boolean;
  onSeek: (seconds: number) => void;
  onTogglePanel: () => void;
}) {
  const { t } = useTranslation();
  const [lyrics, setLyrics] = useState<Lyrics | null>(null);
  const [error, setError] = useState(false);
  const [revision, setRevision] = useState(0);
  const [follow, setFollow] = useState(true);
  // Bumping the interaction counter restarts the follow-recovery timer on every scroll.
  const [interaction, setInteraction] = useState(0);
  const [coarse, setCoarse] = useState(() => matchMedia('(pointer: coarse)').matches);
  const [preview, setPreview] = useState<number | null>(null);
  const [
    { translation: showTranslation, romanization: showRomanization, size: lyricSize },
    setLyricPreferences,
  ] = useLyricPreferences();
  const scroll = useRef<HTMLDivElement>(null);
  const lines = useRef<(HTMLButtonElement | null)[]>([]);
  const drag = useRef<{ pointer: number; y: number; scrollTop: number; moved: boolean } | null>(
    null,
  );
  const [clock] = useState(() => playbackPosition(0));
  const [active, setActive] = useState(-1);
  const selectLine = useCallback(
    (line: Lyric) => {
      if (coarse) onTogglePanel();
      else if (line.time_ms !== null) {
        onSeek(line.time_ms / 1000);
        setFollow(true);
        setPreview(null);
      }
    },
    [coarse, onTogglePanel, onSeek],
  );
  const localTime = useEffectEvent(() => playbackTime?.());
  useEffect(() => {
    if (!visible || lyrics?.kind !== 'synced') {
      setActive(-1);
      return;
    }
    let frame = 0;
    let timer = 0;
    let previous: number | undefined;
    const stop = () => {
      cancelAnimationFrame(frame);
      clearTimeout(timer);
    };
    const sync = () => {
      stop();
      if (document.hidden) return;
      // Local audio includes the transcoding offset. Between speaker reports
      // interpolate from the most recent position, including after a seek.
      const anchor = positionSource.read();
      const started = performance.now();
      const readTime = () =>
        localTime() ?? (playing ? anchor + (performance.now() - started) / 1000 : anchor);
      const update = () => {
        const seconds = readTime();
        const now = seconds * 1000;
        let low = 0;
        let high = lyrics.lines.length;
        while (low < high) {
          const middle = Math.floor((low + high) / 2);
          if ((lyrics.lines[middle].time_ms ?? Infinity) <= now) low = middle + 1;
          else high = middle;
        }
        const index = low - 1;
        if (index !== previous) {
          previous = index;
          setActive(index);
        }
        const words = lyrics.lines[index]?.words;
        if (words?.length) clock.set(seconds);
        if (!playing) return;

        const nextLine = lyrics.lines[low]?.time_ms;
        const word = words?.find((part) => part.end_ms > now);
        if (word && word.start_ms <= now) {
          frame = requestAnimationFrame(update);
        } else {
          const next = Math.min(nextLine ?? Infinity, word?.start_ms ?? Infinity);
          if (next < Infinity)
            timer = window.setTimeout(update, Math.ceil((next - now) / playbackRate));
        }
      };
      update();
    };
    sync();
    const unsubscribe = positionSource.subscribe(sync);
    document.addEventListener('visibilitychange', sync);
    return () => {
      unsubscribe();
      stop();
      document.removeEventListener('visibilitychange', sync);
    };
  }, [lyrics, visible, playing, playbackRate, positionSource, clock]);
  useEffect(() => {
    const query = matchMedia('(pointer: coarse)');
    const changed = () => setCoarse(query.matches);
    query.addEventListener('change', changed);
    return () => query.removeEventListener('change', changed);
  }, []);
  function pauseFollow() {
    setFollow(false);
    setInteraction((value) => value + 1);
  }
  function selectCentered() {
    const container = scroll.current;
    if (!container) return;
    let closest: number | null = null;
    let distance = Infinity;
    lines.current.forEach((line, index) => {
      if (!line) return;
      const delta = Math.abs(
        line.offsetTop + line.clientHeight / 2 - container.scrollTop - container.clientHeight / 2,
      );
      if (delta < distance) {
        closest = index;
        distance = delta;
      }
    });
    setPreview(closest);
  }
  function startPointerDrag(event: PointerEvent<HTMLDivElement>) {
    if (event.pointerType !== 'mouse' || event.button !== 0) return;
    drag.current = {
      pointer: event.pointerId,
      y: event.clientY,
      scrollTop: event.currentTarget.scrollTop,
      moved: false,
    };
    pauseFollow();
  }
  function movePointerDrag(event: PointerEvent<HTMLDivElement>) {
    const currentDrag = drag.current;
    if (!currentDrag || currentDrag.pointer !== event.pointerId) return;
    const delta = event.clientY - currentDrag.y;
    if (Math.abs(delta) < 4) return;
    if (!currentDrag.moved) {
      currentDrag.moved = true;
      try {
        event.currentTarget.setPointerCapture(event.pointerId);
      } catch {
        /* Ignore if pointer cannot be captured */
      }
    }
    event.currentTarget.scrollTop = Math.max(0, currentDrag.scrollTop - delta);
    selectCentered();
    event.preventDefault();
  }
  function endPointerDrag(event: PointerEvent<HTMLDivElement>) {
    const currentDrag = drag.current;
    if (!currentDrag || currentDrag.pointer !== event.pointerId) return;
    if (currentDrag.moved) {
      try {
        if (event.currentTarget.hasPointerCapture(event.pointerId))
          event.currentTarget.releasePointerCapture(event.pointerId);
      } catch {
        /* Ignore */
      }
    }
    drag.current = null;
  }
  useEffect(() => {
    const changed = (event: Event) => {
      if (event instanceof CustomEvent && event.detail === trackId)
        setRevision((value) => value + 1);
    };
    window.addEventListener('wildstring:lyrics-updated', changed);
    return () => window.removeEventListener('wildstring:lyrics-updated', changed);
  }, [trackId]);
  useEffect(() => {
    const controller = new AbortController();
    setLyrics(null);
    setError(false);
    api<Lyrics>(`/tracks/${encodeURIComponent(trackId)}/lyrics`, {
      signal: controller.signal,
      headers: libraryId ? { 'X-Wildstring-Library': libraryId } : undefined,
    })
      .then((result) => {
        if (!controller.signal.aborted) setLyrics(result);
      })
      .catch(() => {
        if (!controller.signal.aborted) setError(true);
      });
    return () => controller.abort();
  }, [trackId, libraryId, revision]);

  // Browsing pauses follow; once scrolling stops and playback is running, return to
  // the playing line after two seconds. Paused playback suspends the timer.
  useEffect(() => {
    if (follow || !playing || lyrics?.kind !== 'synced') return;
    const timer = setTimeout(() => setFollow(true), 2000);
    return () => clearTimeout(timer);
  }, [follow, playing, lyrics?.kind, interaction]);

  useEffect(() => {
    const container = scroll.current,
      line = lines.current[active];
    if (!container) return;
    const center = () => {
      const viewport = container.clientHeight;
      const items = container.querySelector('ol')?.children;
      const first = (items && items.length ? items[0] : null) as HTMLElement | null;
      const last = (items && items.length ? items[items.length - 1] : null) as HTMLElement | null;
      const minTop = 24;
      const contentHeight =
        first && last ? last.offsetTop + last.offsetHeight - first.offsetTop : Infinity;
      // Short lyrics are centered as a whole and never scroll. Clamping the target
      // keeps the first lines of a long song at the top instead of mid-viewport.
      const short = contentHeight <= viewport - 2 * minTop;
      const pad = short ? Math.max(minTop, (viewport - contentHeight) / 2) : minTop;
      container.style.setProperty('--lyric-pad-top', `${pad}px`);
      container.style.setProperty('--lyric-pad-bottom', `${short ? pad : viewport / 2}px`);
      const maxScroll = Math.max(0, container.scrollHeight - viewport);
      const top = line
        ? Math.min(Math.max(line.offsetTop + line.clientHeight / 2 - viewport / 2, 0), maxScroll)
        : 0;
      if (follow)
        container.scrollTo({
          top: short ? 0 : top,
          behavior: matchMedia('(prefers-reduced-motion: reduce)').matches ? 'auto' : 'smooth',
        });
    };
    center();
    const observer = new ResizeObserver(center);
    observer.observe(container);
    return () => observer.disconnect();
  }, [active, follow, lyrics, showTranslation, showRomanization, lyricSize]);

  const source =
    lyrics?.source === 'sidecar_lrc'
      ? t('nowPlaying.sourceLrc')
      : lyrics?.source === 'sidecar_text'
        ? t('nowPlaying.sourceText')
        : lyrics?.source === 'user'
          ? t('nowPlaying.sourceUser')
          : lyrics?.source_url
            ? t('nowPlaying.sourceNamed', { source: lyrics.source })
            : t('nowPlaying.sourceEmbedded');
  return (
    <div className={`fullscreen-lyrics lyric-size-${lyricSize}`}>
      <div className="lyrics-toolbar">
        {lyrics?.source_url ? (
          <a className="lyrics-source" href={lyrics.source_url} target="_blank" rel="noreferrer">
            {source}
          </a>
        ) : (
          <span className="lyrics-source">
            {lyrics && lyrics.kind !== 'none' ? source : t('nowPlaying.lyrics')}
          </span>
        )}
        {lyrics?.lines.some((line) => line.translation) && (
          <button
            className="text-button"
            aria-pressed={showTranslation}
            onClick={() => setLyricPreferences({ translation: !showTranslation })}
          >
            {t('nowPlaying.translation')}
          </button>
        )}
        {lyrics?.lines.some((line) => line.romanization) && (
          <button
            className="text-button"
            aria-pressed={showRomanization}
            onClick={() => setLyricPreferences({ romanization: !showRomanization })}
          >
            {t('nowPlaying.romanization')}
          </button>
        )}
        <span
          className="lyrics-size-control"
          role="group"
          aria-label={t('nowPlaying.lyricsSizeAria')}
        >
          {(['small', 'medium', 'large'] as LyricSize[]).map((size) => (
            <button
              key={size}
              className="text-button"
              aria-label={t('nowPlaying.lyricsSizeOption', {
                size:
                  size === 'small'
                    ? t('nowPlaying.sizeSmall')
                    : size === 'medium'
                      ? t('nowPlaying.sizeMedium')
                      : t('nowPlaying.sizeLarge'),
              })}
              aria-pressed={lyricSize === size}
              onClick={() => {
                setLyricPreferences({ size });
              }}
            >
              {size === 'small'
                ? t('nowPlaying.sizeSmall')
                : size === 'medium'
                  ? t('nowPlaying.sizeMedium')
                  : t('nowPlaying.sizeLarge')}
            </button>
          ))}
        </span>
        <button
          className="text-button"
          onClick={() => setFollow(true)}
          disabled={lyrics?.kind !== 'synced' || follow}
        >
          {t('nowPlaying.follow')}
        </button>
        <button
          className="text-button"
          aria-label={t('nowPlaying.reloadLyrics')}
          onClick={() => setRevision((value) => value + 1)}
        >
          ↻
        </button>
      </div>
      <div className="lyric-viewport">
        <div
          className="lyric-scroll"
          ref={scroll}
          onPointerDown={startPointerDrag}
          onPointerMove={movePointerDrag}
          onPointerUp={endPointerDrag}
          onPointerCancel={endPointerDrag}
          onWheel={() => {
            pauseFollow();
            requestAnimationFrame(selectCentered);
          }}
          onTouchMove={() => {
            pauseFollow();
            selectCentered();
          }}
          onScroll={() => {
            if (!follow) {
              // Inertial scrolling keeps restarting the timer until it settles.
              setInteraction((value) => value + 1);
              selectCentered();
            }
          }}
        >
          {error ? (
            <p className="lyric-empty" role="status">
              {t('nowPlaying.lyricsError')}
            </p>
          ) : !lyrics ? (
            <p className="lyric-empty" role="status">
              {t('nowPlaying.lyricsLoading')}
            </p>
          ) : lyrics.kind === 'none' ? (
            <div className="lyric-empty">
              <span>{t('nowPlaying.noLyricsTitle')}</span>
              <p>{t('nowPlaying.noLyricsHint')}</p>
            </div>
          ) : (
            <ol
              aria-label={t('nowPlaying.lyrics')}
              className={lyrics.kind === 'plain' ? 'plain-lyrics' : ''}
            >
              {lyrics.lines.map((line, index) => (
                <LyricRow
                  key={index}
                  line={line}
                  index={index}
                  lines={lines}
                  active={active === index}
                  clock={clock}
                  coarse={coarse}
                  canSeek={canSeek}
                  showTranslation={showTranslation}
                  showRomanization={showRomanization}
                  selectLine={selectLine}
                />
              ))}
            </ol>
          )}
        </div>
        {/* Coarse pointers switch to the cover on tap, so only they need an explicit seek confirm. */}
        {canSeek &&
          coarse &&
          !follow &&
          preview !== null &&
          lyrics?.lines[preview]?.time_ms != null && (
            <div
              className="lyric-seek-preview"
              role="group"
              aria-label={t('nowPlaying.seekPreviewAria')}
            >
              <span>{time(lyrics.lines[preview].time_ms! / 1000)}</span>
              <button
                aria-label={t('nowPlaying.confirmJumpTo', {
                  time: time(lyrics.lines[preview].time_ms! / 1000),
                })}
                onClick={() => {
                  onSeek(lyrics.lines[preview!].time_ms! / 1000);
                  setPreview(null);
                  setFollow(true);
                }}
              >
                <svg viewBox="0 0 24 24" aria-hidden="true">
                  <path d="m8 5 11 7-11 7z" />
                </svg>
              </button>
            </div>
          )}
      </div>
    </div>
  );
}
