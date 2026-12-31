import { HoldButton } from './ui/confirmation';
import {
  use,
  useCallback,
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
import { DesktopButton, DesktopContext, type DesktopSession } from './desktop';
import { formatBytes } from './music-uploader';
import { offlineDatabase } from './offline';
import { Button, ControlRow, Input, ModalShell } from './ui';
import './desktop-bridge.css';

type State = {
  servers: { id: string; url: string }[];
  active: string | null;
  cache: {
    directory: string;
    used_bytes: number;
    limit_mb: number;
    items: { path: string; title: string; size_bytes: number }[];
  };
};

const prefix = '/__wildstring_desktop/';
async function request(action: string, body?: object): Promise<Response> {
  const response = await fetch(prefix + action, {
    method: body ? 'POST' : 'GET',
    headers: {
      'X-WildString-Desktop': window.__WILDSTRING_DESKTOP__!,
      'Content-Type': 'application/json',
    },
    body: JSON.stringify(body),
  });
  if (!response.ok) throw new Error(action);
  return response;
}

// Clear the previous origin's data before mounting App. Its pagehide handlers may save
// playback after the server switch, and two servers can both have an admin account.
async function prepare() {
  const state: State = await (await request('state')).json();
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
  const [open, setOpen] = useState(!initial?.active);
  const [session, setSession] = useState<DesktopSession | null>(null);
  const context = useMemo(() => ({ open: () => setOpen(true), setSession }), []);
  if (!initial)
    return (
      <main className="connection-page">
        <Brand />
        <p role="alert">{t('desktop.unavailable')}</p>
        <Button onClick={() => location.reload()}>{t('connection.retry')}</Button>
      </main>
    );
  return (
    <DesktopContext value={context}>
      {initial.active ? (
        children
      ) : (
        <main className="connection-page">
          <Brand />
          <DesktopButton />
        </main>
      )}
      <DesktopPanel
        key={session ? 'signed-in' : 'signed-out'}
        active={initial.active}
        open={open}
        setOpen={setOpen}
        session={session}
      />
    </DesktopContext>
  );
}

function DesktopPanel({
  active,
  open,
  setOpen,
  session,
}: {
  active: string | null;
  open: boolean;
  setOpen: (open: boolean) => void;
  session: DesktopSession | null;
}) {
  const { t } = useTranslation();
  const [state, setState] = useState<State | null>(null);
  const [busy, setBusy] = useState('');
  const [error, setError] = useState('');
  const [tested, setTested] = useState(false);
  const [url, setUrl] = useState('');
  const [confirm, setConfirm] = useState<{
    action: 'clear' | 'remove';
    server?: State['servers'][number];
  }>();
  const [limit, setLimit] = useState('');
  const [path, setPath] = useState('');
  const [playingCache, setPlayingCache] = useState(false);
  const audio = useRef<HTMLAudioElement>(null);
  const bindAudio = useCallback((node: HTMLAudioElement | null) => {
    audio.current = node;
    return () => {
      node?.pause();
      audio.current = null;
    };
  }, []);
  const cache = state?.cache;
  const cached = cache?.items.find((item) => item.path === path);
  const books = session?.books;
  const player = session?.player;
  const book = books?.book;
  const cast = books?.cast.activeTargetId ? books.cast : null;
  const track = book ? null : (cast?.activeTrack ?? player?.current);
  const source =
    book && books.current
      ? `/api/v1/books/${book.id}/audiobook/files/${books.current.file_index}/stream`
      : track
        ? streamUrl(track)
        : '';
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
    ? undefined
    : book
      ? (books.current?.duration_ms ?? 0) / 1000
      : (cast?.duration ?? player?.duration);

  const report = useEffectEvent(() => {
    const position = cached
      ? audio.current?.currentTime
      : book
        ? books.positionMs.read() / 1000
        : (cast ?? player)?.position.read();
    void request('playback', {
      title,
      artist: performer,
      album,
      playing,
      duration,
      position,
    }).catch(() => {
      // Native media controls are optional. Keep local playback working.
    });
  });
  useEffect(() => report(), [title, performer, album, playing, duration, source, path]);
  // The native clock advances on its own. Resync when a seek changes its origin.
  const media = cached ? audio : book ? books.audio : player?.audio;
  useEffect(() => {
    const element = media?.current;
    if (!element) return;
    const seeked = () => report();
    element.addEventListener('seeked', seeked);
    return () => element.removeEventListener('seeked', seeked);
  }, [media, source, path]);

  function control(action: string) {
    const delta = action === 'next' ? 1 : action === 'previous' ? -1 : 0;
    if (cached && audio.current) {
      if (delta && cache) {
        const item = cache.items[cache.items.indexOf(cached) + delta];
        if (item) setPath(item.path);
      } else if (action === 'pause' || (action === 'play_pause' && !audio.current.paused)) {
        audio.current.pause();
      } else if (action === 'play' || action === 'play_pause') {
        void audio.current.play().catch(() => setError(t('desktop.playFailed')));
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
    const commands = new EventSource(prefix + 'commands');
    commands.onmessage = (event) => command(event.data);
    return () => commands.close();
  }, []);

  async function run(action: string, data?: object) {
    setBusy(action);
    setError('');
    setTested(false);
    try {
      const response = await request(action, data);
      if (action === 'test') {
        setTested(true);
        return;
      }
      const next: State = await response.json();
      if (next.active !== active) {
        location.replace('/');
        return;
      }
      setState(next);
      setLimit(String(next.cache.limit_mb));
    } catch {
      setError(t(action === 'test' ? 'connection.unreachable' : 'common.actionError'));
    } finally {
      setBusy('');
    }
  }

  useEffect(() => {
    if (open) {
      setState(null);
      void run('state');
    } else {
      setPath('');
      setConfirm(undefined);
    }
  }, [open]);

  return (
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
            {error && !state && <Button onClick={() => run('state')}>{t('common.refresh')}</Button>}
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
          <Button disabled={!!busy || !url.trim()} onClick={() => run('test', { url: url.trim() })}>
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
              onClick={() => setConfirm({ action: 'remove', server })}
            >
              {t('desktop.delete')}
            </Button>
          </ControlRow>
        ))}
      </section>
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
                onClick={() => setConfirm({ action: 'clear' })}
              >
                {t('desktop.clear')}
              </Button>
            </ControlRow>
          </section>
          <section>
            <h3>{t('desktop.itemsTitle')}</h3>
            {cached && (
              <audio
                ref={bindAudio}
                key={cached.path}
                aria-label={cached.title}
                controls
                autoPlay
                src={cached.path}
                onPlay={() => setPlayingCache(true)}
                onPause={() => setPlayingCache(false)}
                onError={() => setError(t('desktop.playFailed'))}
              />
            )}
            {cache.items.map((item) => (
              <ControlRow key={item.path} size="sm">
                <span>
                  {item.title} <small className="muted">{formatBytes(item.size_bytes)}</small>
                </span>
                <Button
                  onClick={() => {
                    if (cached === item) control('play_pause');
                    else {
                      if (!cached) control('pause');
                      setPlayingCache(false);
                      setPath(item.path);
                    }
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
      {confirm && (
        <ModalShell
          title={confirm.server ? t('desktop.delete') : t('desktop.clear')}
          onClose={() => setConfirm(undefined)}
          footer={
            <ControlRow>
              <Button onClick={() => setConfirm(undefined)}>{t('common.cancel')}</Button>
              <Button
                variant="danger"
                onClick={() => {
                  void run(confirm.action, confirm.server ? { id: confirm.server.id } : {});
                  setConfirm(undefined);
                }}
              >
                {t('desktop.delete')}
              </Button>
            </ControlRow>
          }
        >
          <p>
            {confirm.server
              ? t('desktop.confirmRemove', { url: confirm.server.url })
              : t('desktop.confirmClear')}
          </p>
        </ModalShell>
      )}
    </ModalShell>
  );
}
