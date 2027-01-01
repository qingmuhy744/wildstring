import {
  use,
  useLayoutEffect,
  useEffect,
  useEffectEvent,
  useMemo,
  useRef,
  useState,
  type ReactNode,
} from 'react';
import { useTranslation } from 'react-i18next';
import { artist, streamUrl } from './api';
import { Brand } from './brand';
import { previewingCut } from './cut-preview';
import { Icon } from './icons';
import { PlaybackControls, PlayerSurface, VolumeControl, usePlayerVolume } from './player';
import { playbackPosition } from './playback-state';
import { useShortcuts } from './shortcuts';
import {
  DesktopButton,
  DesktopContext,
  desktopPrefix,
  desktopRequest,
  type DesktopSession,
} from './desktop';
import { formatBytes } from './music-uploader';
import { offlineDatabase } from './offline';
import {
  Artwork,
  Button,
  confirmAction,
  ControlRow,
  Drawer,
  HoldButton,
  Input,
  ModalShell,
  Tabs,
} from './ui';
import './desktop-bridge.css';

type State = {
  servers: { id: string; url: string }[];
  active: string | null;
  close_behavior?: 'tray' | 'quit';
  tray_available?: boolean;
  tray_hint_shown?: boolean;
  cache: {
    directory: string;
    used_bytes: number;
    limit_mb: number;
    items: { path: string; title: string; size_bytes: number }[];
  };
};

// Clear the previous origin's data before mounting App. Its pagehide handlers may save
// playback after the server switch, and two servers can both have an admin account.
async function prepare() {
  const state: State = await (await desktopRequest('state')).json();
  const key = 'wildstring:desktop-server';
  if (localStorage.getItem(key) !== state.active) {
    sessionStorage.clear();
    if ('caches' in window)
      await Promise.all((await caches.keys()).map((name) => caches.delete(name)));
    await new Promise<void>((resolve, reject) => {
      const removal = indexedDB.deleteDatabase(offlineDatabase);
      removal.onsuccess = () => resolve();
      removal.onerror = removal.onblocked = reject;
    });
    localStorage.clear();
    if (state.active) localStorage.setItem(key, state.active);
  }
  return { active: state.active };
}

const startup = prepare().catch(() => null);

export default function DesktopBridge({ children }: { children: ReactNode }) {
  const { t } = useTranslation();
  const initial = use(startup);
  if (!initial)
    return (
      <main className="connection-page">
        <Brand />
        <p role="alert">{t('desktop.unavailable')}</p>
        <Button onClick={() => location.reload()}>{t('connection.retry')}</Button>
      </main>
    );
  return <DesktopPanel active={initial.active}>{children}</DesktopPanel>;
}

function DesktopPanel({ active, children }: { active: string | null; children: ReactNode }) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(!active);
  const [session, setSession] = useState<DesktopSession | null>(null);
  const [state, setState] = useState<State | null>(null);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');
  const [tested, setTested] = useState(false);
  const [url, setUrl] = useState('');
  const [limit, setLimit] = useState('');
  const [path, setPath] = useState('');
  const [playingCache, setPlayingCache] = useState(false);
  const [cacheDuration, setCacheDuration] = useState(0);
  const [cacheError, setCacheError] = useState(false);
  const [position] = useState(() => playbackPosition(0));
  const [queueOpen, setQueueOpen] = useState(false);
  const audio = useRef<HTMLAudioElement>(null);
  const cache = state?.cache;
  const index = cache?.items.findIndex((item) => item.path === path) ?? -1;
  const cached = cache?.items[index];
  const offline = cached ? audio : null;
  const context = useMemo(() => ({ open: () => setOpen(true), setSession, offline }), [offline]);
  const books = session?.books;
  const player = session?.player;
  const localVolume = usePlayerVolume();
  const volume = player ?? localVolume;
  const book = books?.book;
  const cast = books?.cast.activeTargetId ? books.cast : null;
  const track = book ? null : (cast?.activeTrack ?? player?.current);
  const source =
    cached?.path ??
    (book && books.current
      ? `/api/v1/books/${book.id}/audiobook/files/${books.current.file_index}/stream`
      : track
        ? streamUrl(track)
        : '');
  const title = cached?.title ?? (book ? books.current?.title || book.title : track?.title || '');
  const performer = cached
    ? ''
    : book
      ? (book.narrators?.length ? book.narrators : book.authors)?.join(' · ') || ''
      : track
        ? artist(track)
        : '';
  const album = cached ? '' : (book?.title ?? track?.album ?? '');
  const playingWeb = book ? books.playing : (cast?.playing ?? player?.playing ?? false);
  const playing = cached ? playingCache : playingWeb;
  useEffect(() => {
    if (playingWeb) setPath('');
  }, [playingWeb]);
  const duration = cached
    ? cacheDuration
    : book
      ? (books.current?.duration_ms ?? 0) / 1000
      : (cast?.duration ?? player?.duration);

  const report = useEffectEvent(() => {
    const elapsed = cached
      ? audio.current?.currentTime
      : book
        ? books.positionMs.read() / 1000
        : cast
          ? cast.position.read()
          : player?.playbackTime();
    void desktopRequest('playback', {
      title,
      artist: performer,
      album,
      playing,
      duration,
      position: elapsed,
    }).catch(() => {
      // Native media controls are optional. Keep local playback working.
    });
  });
  useEffect(() => report(), [title, performer, album, playing, duration, source]);
  useEffect(() => {
    if (!playing) return;
    const timer = window.setInterval(() => report(), 5000);
    return () => clearInterval(timer);
  }, [playing, source]);
  // The native clock advances on its own. Resync when a seek changes its origin.
  const media = cached ? audio : book ? books.audio : player?.audio;
  useEffect(() => {
    const element = media?.current;
    if (!element) return;
    const seeked = () => report();
    element.addEventListener('seeked', seeked);
    return () => element.removeEventListener('seeked', seeked);
  }, [media, source]);

  function resumeCache() {
    const element = audio.current;
    if (!element || previewingCut) return;
    setCacheError(false);
    if (element.error) element.load();
    void element.play().catch((error) => {
      if (error.name !== 'AbortError') setCacheError(true);
    });
  }
  useLayoutEffect(() => {
    if (audio.current) audio.current.volume = volume.volume;
  }, [path, volume.volume]);
  useLayoutEffect(() => {
    const element = audio.current;
    setCacheDuration(0);
    setPlayingCache(false);
    position.set(0);
    if (!element) {
      setQueueOpen(false);
      return;
    }
    resumeCache();
    return () => element.pause();
  }, [path]);

  function control(action: string) {
    if (previewingCut) return;
    const delta = action === 'next' ? 1 : action === 'previous' ? -1 : 0;
    if (cached && audio.current) {
      if (delta && cache) {
        const item = cache.items[index + delta];
        if (item) setPath(item.path);
      } else if (action === 'pause' || (action === 'play_pause' && !audio.current.paused)) {
        audio.current.pause();
      } else if (action === 'play' || action === 'play_pause') {
        resumeCache();
      }
      return;
    }
    if (!player || !books) return;
    const requested = book
      ? books.playing || books.pendingPlay()
      : cast
        ? cast.playing
        : player.wantsPlayback || player.pendingPlay();
    const toggle =
      action === 'play_pause' ||
      (action === 'play' && !requested) ||
      (action === 'pause' && requested);
    if (book) {
      if (delta < 0) books.choose(books.index - 1, books.playing);
      if (delta > 0) books.next();
      if (toggle) books.togglePlay();
    } else if (cast) {
      if (delta) void cast.stepRemote(delta);
      if (toggle) void cast.toggleRemote();
    } else if (track) {
      if (delta) player.step(delta);
      if (action === 'play_pause') player.toggle();
      if (action === 'play' && !requested) player.resume();
      if (action === 'pause' && requested) player.pause();
    }
  }
  const command = useEffectEvent((action: string) => {
    if (action === 'servers') setOpen(true);
    else control(action);
  });
  useEffect(() => {
    const commands = new EventSource(desktopPrefix + 'commands');
    commands.onmessage = (event) => command(event.data);
    return () => commands.close();
  }, []);

  async function run(action: string, data?: object) {
    setBusy(action);
    setError('');
    setTested(false);
    try {
      const response = await desktopRequest(action, data);
      if (action === 'test') {
        setTested(true);
        return;
      }
      const next: State = await response.json();
      if (next.active !== active) {
        location.replace('/');
        return;
      }
      if (path && !next.cache.items.some((item) => item.path === path)) setPath('');
      setState(next);
      setLimit(String(next.cache.limit_mb));
    } catch {
      setError(t(action === 'test' ? 'connection.unreachable' : 'common.actionError'));
    } finally {
      setBusy('');
    }
  }

  const signedIn = !!session;
  useEffect(() => {
    // Native logout clears the cache. Drop the previous account's in-memory queue too.
    setPath('');
    setState(null);
  }, [signedIn]);
  useEffect(() => {
    if (open) void run('state');
  }, [open, signedIn]);

  return (
    <DesktopContext value={context}>
      {active ? (
        children
      ) : (
        <main className="connection-page">
          <Brand />
          <DesktopButton />
        </main>
      )}
      {cached && cache && (
        <PlayerSurface>
          <audio
            ref={audio}
            key={path}
            src={path}
            onPlay={() => setPlayingCache(true)}
            onPause={() => setPlayingCache(false)}
            onError={() => setCacheError(true)}
            onEnded={() => control('next')}
            onTimeUpdate={(event) => position.set(event.currentTarget.currentTime)}
            onDurationChange={(event) => {
              const seconds = event.currentTarget.duration;
              if (Number.isFinite(seconds)) setCacheDuration(seconds);
            }}
          />
          {!session && <OfflineShortcuts volume={volume} />}
          <div className="now-playing desktop-cache-player">
            <span className="playing-art">
              <Artwork entityId={path} />
            </span>
            <div className="now-playing-text">
              <strong title={title}>{title}</strong>
              <small>{t('playerPage.playbackOffline')}</small>
            </div>
          </div>
          <PlaybackControls
            player={{
              current: { id: path },
              queue: cache.items,
              index,
              position,
              duration: cacheDuration,
              wantsPlayback: playingCache,
              buffering: playingCache && !cacheDuration,
              toggle: () => control('play_pause'),
              step: (direction) => control(direction > 0 ? 'next' : 'previous'),
              seek: (seconds) => {
                if (!audio.current) return;
                audio.current.currentTime = seconds;
                position.set(seconds);
              },
            }}
          />
          <ControlRow className="player-options" size="sm">
            <ControlRow size="sm" className="output-controls">
              <VolumeControl player={volume} />
              <button
                className="icon-button"
                onClick={() => setQueueOpen(true)}
                aria-expanded={queueOpen}
                aria-label={t('playerPage.queueAria')}
              >
                <Icon name="queue" /> <small>{cache.items.length}</small>
              </button>
              <button
                className="icon-button"
                onClick={() => setPath('')}
                aria-label={t('desktop.endOffline')}
                data-help={t('desktop.endOffline')}
              >
                <Icon name="close" />
              </button>
            </ControlRow>
          </ControlRow>
          {cacheError && (
            <div className="player-error" role="alert">
              {t('desktop.playFailed')}
              <Button onClick={resumeCache}>{t('playerPage.retry')}</Button>
            </div>
          )}
          <Drawer
            className="desktop-cache-queue"
            open={queueOpen}
            title={t('playerPage.queueAria')}
            onClose={() => setQueueOpen(false)}
          >
            {cache.items.map((item) => (
              <Button
                key={item.path}
                variant="ghost"
                aria-current={item.path === path || undefined}
                onClick={() => {
                  if (item.path === path) resumeCache();
                  else setPath(item.path);
                  setQueueOpen(false);
                }}
              >
                <Icon name={item.path === path ? 'check' : 'play'} />
                <span title={item.title}>{item.title}</span>
              </Button>
            ))}
          </Drawer>
        </PlayerSurface>
      )}
      <ModalShell
        open={open}
        title={t('desktop.title')}
        className="desktop-bridge"
        onClose={() => setOpen(false)}
        footer={
          (error || tested || busy) && (
            <>
              {error ? (
                <span role="alert" className="error">
                  {error}
                </span>
              ) : (
                <span role="status">
                  {t(
                    tested
                      ? 'desktop.connected'
                      : busy === 'cache'
                        ? 'desktop.saving'
                        : 'common.loading',
                  )}
                </span>
              )}
              {error && !state && (
                <Button onClick={() => run('state')}>{t('common.refresh')}</Button>
              )}
            </>
          )
        }
      >
        <section>
          <h3>{t('desktop.serversTitle')}</h3>
          <ControlRow
            as="form"
            onSubmit={(event) => {
              event.preventDefault();
              void run('add', { url: url.trim() });
            }}
          >
            <Input
              data-initial-focus
              type="url"
              required
              aria-label={t('desktop.url')}
              placeholder={t('desktop.url')}
              value={url}
              disabled={!!busy}
              onChange={(event) => {
                setUrl(event.target.value);
                setTested(false);
                setError('');
              }}
            />
            <Button
              disabled={!!busy || !url.trim()}
              onClick={() => run('test', { url: url.trim() })}
            >
              {t('desktop.test')}
            </Button>
            <Button type="submit" variant="primary" disabled={!!busy || !url.trim()}>
              {t('desktop.add')}
            </Button>
          </ControlRow>
          {state?.servers.map((server) => (
            <ControlRow key={server.id} size="sm">
              <span>{server.url}</span>
              {server.id === active ? (
                <strong>{t('desktop.current')}</strong>
              ) : (
                <Button disabled={!!busy} onClick={() => run('select', { id: server.id })}>
                  {t('desktop.select')}
                </Button>
              )}
              <Button
                disabled={!!busy}
                variant="ghost"
                aria-label={t('desktop.remove', { name: server.url })}
                onClick={async () => {
                  if (await confirmAction(t('desktop.confirmRemove', { url: server.url })))
                    void run('remove', { id: server.id });
                }}
              >
                {t('desktop.delete')}
              </Button>
            </ControlRow>
          ))}
        </section>
        {state?.close_behavior && (
          <section>
            <h3>{t('desktop.onClose')}</h3>
            <Tabs
              label={t('desktop.onClose')}
              value={state.tray_available ? state.close_behavior : 'quit'}
              onValueChange={(close_behavior) => {
                if (!busy) void run('preferences', { close_behavior });
              }}
              items={[
                {
                  value: 'tray',
                  label: t('desktop.tray'),
                  disabled: !state.tray_available,
                },
                { value: 'quit', label: t('desktop.quit') },
              ]}
            />
            {!state.tray_available ? (
              <p className="muted">{t('desktop.noTray')}</p>
            ) : (
              state.close_behavior === 'tray' &&
              !state.tray_hint_shown && <p className="muted">{t('desktop.trayHint')}</p>
            )}
          </section>
        )}
        {active && cache && (
          <>
            <section>
              <h3>{t('desktop.policyTitle')}</h3>
              <ControlRow className="desktop-storage">
                <strong>{t('desktop.storage', { size: formatBytes(cache.used_bytes) })}</strong>
                {source && !cached && (
                  <Button
                    disabled={
                      !!busy ||
                      !cache.limit_mb ||
                      cache.items.some(
                        (item) => item.path === source || source.startsWith(item.path + '&'),
                      )
                    }
                    onClick={() => run('cache', { path: source, title })}
                  >
                    {t('desktop.save')}
                  </Button>
                )}
              </ControlRow>
              <p className="muted">{cache.directory}</p>
              <ControlRow
                as="form"
                size="sm"
                onSubmit={(event) => {
                  event.preventDefault();
                  void run('limit', { limit_mb: Number(limit) });
                }}
              >
                <label>
                  {t('desktop.limit')}
                  <Input
                    type="number"
                    min={0}
                    required
                    value={limit}
                    disabled={!!busy}
                    onChange={(event) => setLimit(event.target.value)}
                  />
                </label>
                <Button type="submit" disabled={!!busy || Number(limit) === cache.limit_mb}>
                  {t('desktop.apply')}
                </Button>
                <Button
                  variant="ghost"
                  disabled={!!busy || !cache.items.length}
                  onClick={async () => {
                    if (await confirmAction(t('desktop.confirmClear'))) void run('clear', {});
                  }}
                >
                  {t('desktop.clear')}
                </Button>
              </ControlRow>
            </section>
            <section>
              <h3>{t('desktop.itemsTitle')}</h3>
              {cache.items.map((item) => (
                <ControlRow key={item.path} size="sm">
                  <span>
                    {item.title} <small className="muted">{formatBytes(item.size_bytes)}</small>
                  </span>
                  <Button
                    disabled={!!busy}
                    onClick={() => {
                      if (previewingCut) return;
                      if (cached === item) control('play_pause');
                      else {
                        if (!cached) control('pause');
                        setPath(item.path);
                      }
                      setOpen(false);
                    }}
                  >
                    {t(cached === item && playingCache ? 'playerPage.pause' : 'playerPage.play')}
                  </Button>
                  <HoldButton
                    disabled={!!busy}
                    aria-label={t('desktop.remove', { name: item.title })}
                    onConfirm={() => run('evict', { path: item.path })}
                  >
                    {t('desktop.delete')}
                  </HoldButton>
                </ControlRow>
              ))}
            </section>
          </>
        )}
      </ModalShell>
    </DesktopContext>
  );
}

// The library owns shortcuts while signed in. Only the local desktop bridge is
// available if the server is unreachable at launch.
function OfflineShortcuts({ volume }: { volume: ReturnType<typeof usePlayerVolume> }) {
  useShortcuts(
    useRef(null),
    () => {},
    () => {},
    { adjust: volume.stepVolume, toggleMute: volume.toggleMute },
  );
  return null;
}
