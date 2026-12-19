import {
  preferencesChanged,
  preferenceKey,
  readPreference,
  writePreference,
} from './user-preferences';
import {
  useEffect,
  useLayoutEffect,
  useRef,
  useState,
  type CSSProperties,
  type MutableRefObject,
} from 'react';
import { artist, type Track } from './api';
import { Cover } from './cover';
import { useTranslation } from 'react-i18next';
import { usePlaybackPosition, type PlaybackPosition } from './playback-state';
import './playback-style.css';

export type PlaybackStyle = 'cover' | 'vinyl' | 'cassette';
const KEY = 'wildstring-playback-style';
export const playbackStyles: [PlaybackStyle, string][] = [
  ['cover', 'cover'],
  ['vinyl', 'vinyl'],
  ['cassette', 'cassette'],
];
function valid(value: unknown): value is PlaybackStyle {
  return playbackStyles.some(([style]) => style === value);
}
function savedStyle(): PlaybackStyle {
  try {
    const value = readPreference(KEY);
    if (valid(value)) return value;
  } catch {
    /* Storage is optional for playback. */
  }
  return 'vinyl';
}
let selected = savedStyle();
window.addEventListener(preferencesChanged, () => {
  selected = savedStyle();
  window.dispatchEvent(new Event('wildstring:playback-style'));
});

export function usePlaybackStyle() {
  const [style, setStyle] = useState<PlaybackStyle>(() => selected);
  useEffect(() => {
    const changed = () => setStyle(selected);
    const storage = (event: StorageEvent) => {
      if (event.key === preferenceKey(KEY) || event.key === null) {
        selected = savedStyle();
        changed();
      }
    };
    window.addEventListener('wildstring:playback-style', changed);
    window.addEventListener('storage', storage);
    return () => {
      window.removeEventListener('wildstring:playback-style', changed);
      window.removeEventListener('storage', storage);
    };
  }, []);
  return style;
}

export function PlaybackStyleControl() {
  const { t } = useTranslation();
  const style = usePlaybackStyle();
  return (
    <label className="theme-control playback-style-control">
      <span>{t('playbackStyle.label')}</span>
      <select
        aria-label={t('playbackStyle.label')}
        value={style}
        onChange={(event) => {
          const value = event.target.value;
          if (!valid(value)) return;
          selected = value;
          try {
            writePreference(KEY, value);
          } catch {
            /* Keep the in-memory preference. */
          }
          window.dispatchEvent(new Event('wildstring:playback-style'));
        }}
      >
        {playbackStyles.map(([value]) => (
          <option key={value} value={value}>
            {t(`playbackStyle.${value}`)}
          </option>
        ))}
      </select>
    </label>
  );
}

const TURN_MS = 20_000;

function TapePacks({ source, duration }: { source: PlaybackPosition; duration: number }) {
  const position = usePlaybackPosition(source);
  const progress = duration > 0 ? Math.max(0, Math.min(position / duration, 1)) : 0;
  return (
    <>
      <span className="tape-pack tape-left" style={{ width: `${38 - progress * 13}%` }} />
      <span className="tape-pack tape-right" style={{ width: `${25 + progress * 13}%` }} />
    </>
  );
}

export function PlaybackVisual({
  track,
  style,
  playing,
  progressSource,
  active,
  duration,
  phase,
  onImage,
  onPreview,
}: {
  track: Track;
  style: PlaybackStyle;
  playing: boolean;
  progressSource: PlaybackPosition;
  active: boolean;
  duration: number;
  phase: MutableRefObject<number>;
  onImage: (image: HTMLImageElement) => void;
  onPreview: () => void;
}) {
  const { t } = useTranslation();
  const root = useRef<HTMLDivElement>(null);
  const [motionAllowed, setMotionAllowed] = useState(false);
  const moving = playing && style !== 'cover' && motionAllowed;
  const [settled, setSettled] = useState(false);
  useEffect(() => {
    setSettled(false);
    const timer = setTimeout(() => setSettled(true), 180);
    return () => clearTimeout(timer);
  }, [track.id]);
  useEffect(() => {
    const reduced = matchMedia('(prefers-reduced-motion: reduce)');
    const update = () => setMotionAllowed(!document.hidden && !reduced.matches);
    update();
    document.addEventListener('visibilitychange', update);
    reduced.addEventListener('change', update);
    return () => {
      document.removeEventListener('visibilitychange', update);
      reduced.removeEventListener('change', update);
    };
  }, []);
  useLayoutEffect(() => {
    // CSS owns every frame. Carry the angle across pauses, style changes and remounts.
    root.current!.style.setProperty('--spin', `${phase.current}turn`);
    if (!moving) return;
    const started = Number(document.timeline.currentTime);
    return () => {
      // Two disc turns are a whole number of turns for both cassette hubs.
      phase.current =
        (phase.current + (Number(document.timeline.currentTime) - started) / TURN_MS) % 2;
    };
  }, [moving, style, phase]);
  return (
    <div
      ref={root}
      className={`playback-visual visual-${style}`}
      data-style={style}
      data-moving={moving}
      data-engaged={playing && settled}
      role="img"
      tabIndex={0}
      aria-label={t('playbackStyle.trackCoverAria')}
      data-help={t('playbackStyle.trackCoverHelp')}
      style={{ '--turn-duration': `${TURN_MS}ms` } as CSSProperties}
      onKeyDown={(event) => {
        if (event.key === 'Enter' || event.key === ' ') {
          event.preventDefault();
          event.stopPropagation();
          onPreview();
        }
      }}
    >
      <span className="cassette-case" aria-hidden="true">
        <span className="cassette-paper">
          <span className="cassette-brand">撒野 / WILDSTRING</span>
          <strong>{track.title}</strong>
          <span className="cassette-artist">{artist(track)}</span>
        </span>
        <span className="tape-window">
          {active && style === 'cassette' && (
            <TapePacks source={progressSource} duration={duration} />
          )}
          <span className="tape-guide" />
          <span className="tape-hub tape-left" />
          <span className="tape-hub tape-right" />
        </span>
        <span className="cassette-apron" />
        {[0, 1, 2, 3].map((index) => (
          <span key={index} className={`cassette-screw screw-${index}`} />
        ))}
      </span>
      <span className="visual-platter">
        <Cover
          trackId={track.id}
          title={track.album || track.title}
          size={768}
          className="fullscreen-cover"
          source={track.cover_url}
          onImage={onImage}
        />
      </span>
      <span className="record-sheen" aria-hidden="true" />
      <span className="tonearm" aria-hidden="true">
        <span className="tonearm-pivot" />
        <span className="tonearm-head" />
      </span>
    </div>
  );
}
