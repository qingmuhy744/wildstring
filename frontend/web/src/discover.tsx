import { ActionLabel } from './action-label';
import { toast } from 'sonner';
import './recommendations.css';
import { useEffect, useLayoutEffect, useRef, useState, type FormEvent } from 'react';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import {
  api,
  ApiError,
  eventId,
  artist,
  time,
  type Playlist,
  type TrackPage,
  type Track,
  type User,
} from './api';
import { Cover } from './cover';
import { Icon } from './icons';
import { FavoriteButton, type Favorites } from './favorites';
import { RowMenu } from './row-menu';
import { RecommendationLyricsDialog, RecommendationPlaylistDialog } from './recommendation-dialogs';
import type { Player } from './player';
import { episodeId } from './podcast-progress';
import {
  SpaceArtwork,
  useSpaces,
  type Space,
  type Sharing,
  type useSharingResource,
} from './sharing';
import { modeNames, musicWindow, type PlaybackMode } from './playback-state';
import { ModelConnectionChoice, useModelConnections } from './model-connection';
import { RecommendationPreferencesForm, RecommendationSources } from './recommendation-preferences';
import { ListeningRankings } from './listening-rankings';
import { ExternalRecommendations } from './external-recommendations';
import { PlaybackIndicator } from './playback-indicator';
import {
  recommendationSourceName,
  type DailyRecommendation,
  type RecommendationChoice,
  type RecommendationPreferences,
  type RecommendationWarning,
  type SourceStatus,
} from './recommendation-types';

type Choice = RecommendationChoice;
type Daily = DailyRecommendation;
type Preferences = RecommendationPreferences;
interface Discovery {
  title: string;
  items: Choice[];
  mode: 'ai' | 'local';
  warning?: string;
  connection_id?: string;
  source_status?: SourceStatus[];
  warnings?: RecommendationWarning[];
  degraded?: boolean;
}
const reasonKeys: Record<string, string> = {
  来自你的收藏: 'discover.reasons.liked',
  根据你之前的收听反馈: 'discover.reasons.feedback',
  来自你听过或收藏的艺人: 'discover.reasons.artist',
  重听曲库里的熟悉旋律: 'discover.reasons.revisit',
  探索曲库中尚未听过的歌曲: 'discover.reasons.explore',
  来自曲库用户近30天的实际收听热度: 'discover.reasons.community',
  探索本曲库中你尚未听过的歌曲: 'discover.reasons.discovery',
  你已超过30天没有重听这首歌: 'discover.reasons.revisit30',
  '这首歌登上了 Apple Music 地区榜单': 'discover.reasons.appleMusic',
  'ListenBrainz 找到了与你常听或收藏的艺人相似的艺人': 'discover.reasons.listenbrainz',
  'Last.fm 公共来源中找到与本库标题、艺人一致的歌曲': 'discover.reasons.lastfm',
  '根据你听过或收藏歌曲的 Last.fm 相似关系，在本地曲库找到': 'discover.reasons.lastfmSimilar',
  从本地曲库中选取: 'discover.reasons.localPick',
  本地关键词匹配: 'discoverPage.reasons.localMatch',
  本地曲库候选: 'discoverPage.reasons.localCandidate',
};
function explanation(t: TFunction, reason: unknown): string {
  if (typeof reason !== 'string') return t('discover.row.reasonFallback');
  const key = reasonKeys[reason];
  return key ? t(key) : reason;
}
/** Server dates are ISO days; anything else (local batches) is shown as given. */
function dailyDate(date: string | undefined, language: string): string {
  if (!date || !/^\d{4}-\d{2}-\d{2}$/.test(date)) return date || '';
  return new Intl.DateTimeFormat(language.startsWith('zh') ? 'zh-CN' : 'en', {
    month: 'long',
    day: 'numeric',
  }).format(new Date(`${date}T00:00:00`));
}
/** Names the sources that actually contributed, so the summary says why these songs are here. */
function dailySummary(daily: Daily, t: TFunction): string {
  const sources = (daily.source_status || [])
    .filter((source) => source.status === 'ok' && source.matched > 0)
    .slice(0, 2)
    .map((source) => recommendationSourceName(t, source.id));
  const engine = daily.engine.split('+').includes('ai')
    ? t('discover.daily.engineAi')
    : sources.length
      ? ''
      : t('discover.daily.engineLocal');
  return [t('discover.daily.count', { count: daily.items.length }), ...sources, engine]
    .filter(Boolean)
    .join(' · ');
}
/** The first covers give each day's batch its own face; short batches show a single cover. */
function DailyMosaic({ tracks }: { tracks: Track[] }) {
  const shown = tracks.length >= 4 ? tracks.slice(0, 4) : tracks.slice(0, 1);
  return (
    <div className={`daily-mosaic ${shown.length === 4 ? 'is-grid' : ''}`} aria-hidden="true">
      {shown.map((track) => (
        <Cover key={track.id} trackId={track.id} title={track.title} />
      ))}
    </div>
  );
}
const discoveryTitleKeys: Record<string, string> = {
  曲库里的发现: 'discover.ai.localTitle',
  为你选的歌: 'discover.ai.defaultTitle',
  曲库中没有可推荐的歌曲: 'discover.ai.noTitle',
};
function discoveryTitle(title: string, t: TFunction): string {
  const key = discoveryTitleKeys[title];
  return key ? t(key) : title;
}
function dailySource(ids: string[] | undefined, t: TFunction): string | undefined {
  return ids?.map((id) => recommendationSourceName(t, id)).find(Boolean);
}
function Choices({
  items,
  player,
  favorites,
  feedback,
  onChange,
  onPlaylist,
  onLyrics,
  onNotice,
  onOpenAlbum,
  selected,
  onSelect,
}: {
  items: Choice[];
  player: Player;
  favorites: Favorites;
  feedback?: (id: string, action: string) => void;
  onChange?: (items: Choice[]) => void;
  onPlaylist: (tracks: Track[]) => void;
  onLyrics: (track: Track) => void;
  onNotice: (message: string) => void;
  onOpenAlbum: (track: Track) => void;
  selected?: Set<string>;
  onSelect?: (id: string) => void;
}) {
  const { t } = useTranslation();
  return (
    <div className="discovery-list">
      {items.map(({ track, reason, source_ids }, index) => (
        <RowMenu
          key={track.id}
          label={track.title}
          className={`discovery-track ${feedback ? 'daily-track' : 'candidate-track'} ${player.current?.id === track.id ? 'is-current' : ''} ${selected?.has(track.id) ? 'is-selected' : ''}`}
          actions={[
            {
              label: t('discover.row.next'),
              icon: 'next',
              run: () =>
                onNotice(
                  player.playNext(track)
                    ? t('discover.row.nextNotice', { title: track.title })
                    : t('discover.row.queueFull'),
                ),
            },
            {
              label: t('discover.row.queue'),
              icon: 'queue',
              run: () =>
                onNotice(
                  player.enqueue(track)
                    ? t('discover.row.queueNotice', { title: track.title })
                    : t('discover.row.queueFull'),
                ),
            },
            {
              label: t('discover.row.playlist'),
              icon: 'playlist',
              run: () => onPlaylist([track]),
            },
            { label: t('discover.row.lyrics'), icon: 'draft', run: () => onLyrics(track) },
            ...(track.album_id
              ? [
                  {
                    label: t('discover.row.album'),
                    icon: 'album' as const,
                    run: () => onOpenAlbum(track),
                  },
                ]
              : []),
            {
              label: favorites.ids.has(track.id)
                ? t('discover.row.unfavorite')
                : t('discover.row.favorite'),
              icon: 'heart',
              disabled: !favorites.ready || favorites.busy.has(track.id),
              run: () => void favorites.toggle(track),
            },
            ...(feedback
              ? [
                  {
                    label: t('discover.row.dismiss'),
                    icon: 'remove' as const,
                    run: () => feedback(track.id, 'dismiss_track'),
                  },
                  {
                    label: t('discover.row.lessArtist'),
                    icon: 'artist' as const,
                    run: () => feedback(track.id, 'less_artist'),
                  },
                ]
              : []),
            ...(onChange
              ? [
                  {
                    label: t('discover.row.remove'),
                    icon: 'remove' as const,
                    danger: true,
                    run: () => onChange(items.filter((item) => item.track.id !== track.id)),
                  },
                ]
              : []),
          ]}
        >
          <span className="daily-track-number">
            {onSelect ? (
              <input
                type="checkbox"
                aria-label={t('discover.row.select', { title: track.title })}
                checked={selected?.has(track.id) ?? false}
                onChange={() => onSelect(track.id)}
              />
            ) : player.current?.id === track.id ? (
              <PlaybackIndicator playing={player.playing} buffering={player.buffering} />
            ) : (
              String(index + 1).padStart(2, '0')
            )}
          </span>
          <Cover trackId={track.id} title={track.title} />
          <button
            className="track-title"
            title={
              feedback
                ? undefined
                : [
                    track.title,
                    artist(track),
                    explanation(t, reason),
                    ...(source_ids?.map((id) => recommendationSourceName(t, id)) ?? []),
                  ].join(' · ')
            }
            aria-current={player.current?.id === track.id ? 'true' : undefined}
            onClick={() => {
              if (onSelect) {
                onSelect(track.id);
                return;
              }
              player.start(
                items.map((i) => i.track),
                index,
              );
              feedback?.(track.id, 'accept');
            }}
            aria-label={t(onSelect ? 'discover.row.select' : 'discover.row.play', {
              title: track.title,
            })}
            aria-pressed={onSelect ? (selected?.has(track.id) ?? false) : undefined}
          >
            <strong>{track.title}</strong>
            <small title={feedback ? explanation(t, reason) : undefined}>
              {artist(track)}
              {feedback && (dailySource(source_ids, t) || track.album)
                ? ` · ${dailySource(source_ids, t) || track.album}`
                : ''}
              {!feedback && <span className="candidate-reason"> · {explanation(t, reason)}</span>}
            </small>
          </button>
          {onChange && (
            <div className="candidate-actions">
              {([-1, 1] as const).map((step) => {
                const target = index + step;
                const label = t(step < 0 ? 'discover.row.moveUp' : 'discover.row.moveDown', {
                  title: track.title,
                });
                return (
                  <button
                    key={step}
                    className="icon-button"
                    aria-label={label}
                    title={label}
                    disabled={target < 0 || target >= items.length}
                    onClick={() => {
                      const next = [...items];
                      [next[index], next[target]] = [next[target], next[index]];
                      onChange(next);
                    }}
                  >
                    <Icon name={step < 0 ? 'up' : 'down'} />
                  </button>
                );
              })}
            </div>
          )}
          <span className="daily-track-time">{time(track.duration_ms / 1000)}</span>
          {!feedback && <FavoriteButton track={track} favorites={favorites} />}
        </RowMenu>
      ))}
    </div>
  );
}
type DiscoverProps = {
  onEnterSpace: (space: Space) => void;
  onDisplay: () => void;
  stripScroll: React.RefObject<number>;
  restoreScroll: React.RefObject<number | null>;
  sharing: ReturnType<typeof useSharingResource<Sharing>>;
  owner: boolean;
  onOpenMusicLibraries: () => void;
  player: Player;
  favorites: Favorites;
  onSaved: (list: Playlist) => void;
  onConnections: () => void;
  playlists: Playlist[];
  onOpenAlbum: (track: Track) => void;
};

// Retain edits while navigating within this library, never persist prompts or track data to disk.
export function Discover({ active, ...props }: DiscoverProps & { active: boolean }) {
  const draft = useDiscoveryDraft();
  return active ? <DiscoveryPage {...props} draft={draft} /> : null;
}

function useDiscoveryDraft() {
  const prompt = useState('');
  const discovery = useState<(Discovery & { query: string }) | null>(null);
  const editing = useState(false);
  const name = useState('');
  const saving = useState('');
  const pendingLists = useRef(new Map<string, Playlist>());
  const busy = useState('');
  const pending = useRef(false);
  return { prompt, discovery, editing, name, saving, pendingLists, busy, pending };
}

// Restore a draft once per editor mount. During composition the browser owns text and selection.
function DiscoveryPrompt({
  draft,
  editingPrompt,
  disabled,
  onChange,
}: {
  draft: string;
  editingPrompt: boolean;
  disabled: boolean;
  onChange: (text: string) => void;
}) {
  const { t } = useTranslation();
  const [initialText] = useState(draft);
  return (
    <label>
      {t('discover.ai.formLabel')}
      <textarea
        aria-label={t('discover.ai.formLabel')}
        autoFocus={editingPrompt}
        placeholder={t('discover.ai.placeholder')}
        defaultValue={initialText}
        disabled={disabled}
        maxLength={2000}
        required
        onChange={(e) => onChange(e.target.value)}
      />
    </label>
  );
}

function DiscoveryPage({
  draft,
  player,
  favorites,
  onSaved,
  onConnections,
  playlists,
  onOpenAlbum,
  owner,
  onOpenMusicLibraries,
  onEnterSpace,
  onDisplay,
  stripScroll,
  restoreScroll,
  sharing,
}: DiscoverProps & { draft: ReturnType<typeof useDiscoveryDraft> }) {
  const { t, i18n } = useTranslation();
  const connections = useModelConnections();
  const [section, setSection] = useState('daily');
  const spaces = useSpaces();
  const musicScope = spaces
    .filter((space) => space.displayed && space.kind === 'music')
    .map((item) => item.id)
    .join(',');
  const libraryState = sharing.error
    ? 'error'
    : !sharing.data
      ? 'loading'
      : musicScope
        ? 'available'
        : 'empty';
  const visible = spaces.filter((item) => item.displayed);
  const showStrip = new Set(visible.map((item) => item.kind)).size < visible.length;
  const heading = (
    <>
      <header className="discovery-hero sharing-line sharing-row">
        <h1>{t('discover.title')}</h1>
        <button
          className="icon-button"
          onClick={onDisplay}
          aria-label={t('settings.display')}
          title={t('settings.display')}
        >
          <Icon name="settings" />
        </button>
      </header>
      {showStrip && (
        <nav
          className="space-strip"
          aria-label={t('sharing.myLibraries')}
          onScroll={(event) => {
            stripScroll.current = event.currentTarget.scrollLeft;
          }}
          ref={(node) => {
            if (node) node.scrollLeft = stripScroll.current;
          }}
        >
          {visible.map((space) => (
            <button
              key={space.kind + space.id}
              title={space.name}
              onClick={() => onEnterSpace(space)}
            >
              <SpaceArtwork space={space} />
              <strong>{space.name}</strong>
              <Icon name={space.kind} />
            </button>
          ))}
        </nav>
      )}
    </>
  );
  const [selecting, setSelecting] = useState(false);
  const [selected, setSelected] = useState(new Set<string>());
  const [playlistTracks, setPlaylistTracks] = useState<Track[] | null>(null);
  const [lyricTrack, setLyricTrack] = useState<Track | null>(null);
  const [daily, setDaily] = useState<Daily | null>(null),
    [preferences, setPreferences] = useState<Preferences | null>(null);
  const [preferencesOpen, setPreferencesOpen] = useState(false);
  const preferencesButton = useRef<HTMLButtonElement>(null);
  const [draftPreferences, setDraftPreferences] = useState<Preferences | null>(null);
  const {
    prompt: [prompt, setPrompt],
    discovery: [discovery, setDiscovery],
    editing: [editingPrompt, setEditingPrompt],
    name: [name, setName],
    saving: [saveError, setSaveError],
    pendingLists,
    busy: [busy, setBusy],
    pending,
  } = draft;
  // Only restore expansion on entry. Typing or clearing the prompt must never toggle its ancestor.
  const [initiallyOpen] = useState(Boolean(prompt || discovery));
  const hasPicks = !!discovery?.items.length;
  const showPrompt = !hasPicks || editingPrompt;
  const [message, setMessage] = useState(''),
    [error, setError] = useState(''),
    [refresh, setRefresh] = useState(0);
  const feedbackPending = useRef(new Set<string>());
  const chosen =
    daily?.items.filter(({ track }) => selected.has(track.id)).map(({ track }) => track) || [];
  function selectTrack(id: string) {
    setSelected((current) => {
      const next = new Set(current);
      if (next.has(id)) next.delete(id);
      else next.add(id);
      return next;
    });
  }
  function queueSelection(next = false) {
    if (player.addToQueue(chosen, next)) {
      setMessage(
        next
          ? t('discover.daily.queuedNext', { count: chosen.length })
          : t('discover.daily.queued', { count: chosen.length }),
      );
      setSelected(new Set());
      setSelecting(false);
    } else setError(t('discover.daily.queueFull'));
  }
  const choiceActions = {
    onPlaylist: setPlaylistTracks,
    onLyrics: setLyricTrack,
    onNotice: setMessage,
    onOpenAlbum,
  };
  async function saveList(name: string, ids: string[]) {
    const key = JSON.stringify([name, ids]);
    let list = pendingLists.current.get(key);
    if (!list) {
      list = await api<Playlist>('/playlists', {
        method: 'POST',
        body: JSON.stringify({ name, kind: 'manual' }),
      });
      pendingLists.current.set(key, list);
    }
    try {
      const updated = await api<Playlist>(`/playlists/${list.id}/tracks`, {
        method: 'POST',
        body: JSON.stringify({ version: list.version, track_ids: ids }),
      });
      pendingLists.current.delete(key);
      return updated;
    } catch (reason) {
      // A lost POST response can leave a committed playlist behind. Verify its order before accepting it.
      if (reason instanceof ApiError && reason.status === 409) {
        const current = await api<Playlist>('/playlists/' + list.id);
        if (current.track_count === ids.length) {
          const page = await api<TrackPage>('/playlists/' + list.id + '/tracks?limit=200&offset=0');
          if (
            page.items.length === ids.length &&
            page.items.every((item, i) => item.id === ids[i])
          ) {
            pendingLists.current.delete(key);
            return current;
          }
        }
      }
      throw new Error(t('discover.messages.savePlaylistError'));
    }
  }

  useEffect(() => {
    if (libraryState !== 'available') return;
    const controller = new AbortController();
    setError('');
    void api<Preferences>('/recommendations/preferences', { signal: controller.signal })
      .then(async (settings) => {
        if (controller.signal.aborted) return;
        setPreferences(settings);
        setDraftPreferences(settings);
        const daily = await api<Daily>('/recommendations/daily', { signal: controller.signal });
        if (!controller.signal.aborted) {
          toast.dismiss('daily-generating');
          setDaily(daily);
        }
      })
      .catch((reason) => {
        if (!controller.signal.aborted) showFailure(reason, t('discover.messages.loadError'));
      });
    return () => controller.abort();
  }, [refresh, libraryState, musicScope]);
  useLayoutEffect(() => {
    if (
      restoreScroll.current === null ||
      libraryState === 'loading' ||
      (libraryState === 'available' && !daily && !error)
    )
      return;
    window.scrollTo({ top: restoreScroll.current, behavior: 'instant' });
    restoreScroll.current = null;
  }, [daily, error, libraryState, restoreScroll]);
  function showFailure(reason: unknown, fallback: string) {
    if (
      reason instanceof ApiError &&
      reason.status === 409 &&
      reason.code === 'recommendation_generation_in_progress'
    ) {
      toast(t('discover.daily.generating'), { id: 'daily-generating' });
    } else setError(reason instanceof Error ? reason.message : fallback);
  }
  async function action(labelKey: string, fn: () => Promise<void>) {
    if (pending.current) return;
    pending.current = true;
    setBusy(labelKey);
    setSaveError('');
    setError('');
    setMessage('');
    try {
      await fn();
    } catch (reason) {
      if (labelKey === 'discover.ai.saving')
        setSaveError(reason instanceof Error ? reason.message : t('discover.messages.actionError'));
      else showFailure(reason, t('discover.messages.actionError'));
    } finally {
      pending.current = false;
      setBusy('');
      connections.reload();
    }
  }
  function feedback(id: string, action: string) {
    if (feedbackPending.current.has(id)) return;
    feedbackPending.current.add(id);
    const previous = daily;
    if (action !== 'accept')
      setDaily(
        (current) =>
          current && { ...current, items: current.items.filter((i) => i.track.id !== id) },
      );
    void api('/recommendations/feedback', {
      method: 'POST',
      body: JSON.stringify({ event_id: eventId(), track_id: id, action }),
    })
      .then(() => {
        if (action !== 'accept') setMessage(t('discover.messages.feedbackSaved'));
      })
      .catch(() => {
        setDaily((current) => {
          if (
            !previous ||
            !current ||
            current.id !== previous.id ||
            current.items.some((i) => i.track.id === id)
          )
            return current;
          const item = previous.items.find((i) => i.track.id === id);
          if (!item) return current;
          const items = [...current.items];
          items.splice(Math.min(previous.items.indexOf(item), items.length), 0, item);
          return { ...current, items };
        });
        setError(t('discover.messages.feedbackFailed'));
      })
      .finally(() => feedbackPending.current.delete(id));
  }
  function discover(event: FormEvent) {
    event.preventDefault();
    void action('discover.ai.busy', async () => {
      let result: Discovery;
      if (!draftPreferences) {
        const page = await api<{ items: Track[] }>(
          `/tracks?q=${encodeURIComponent(prompt.trim())}&limit=30`,
        );
        result = {
          title: prompt.trim().slice(0, 100),
          items: page.items.map((track) => ({
            track,
            reason: t('discoverPage.reasons.localMatch'),
          })),
          mode: 'local',
        };
      } else
        result = await api<Discovery>('/ai/discover', {
          method: 'POST',
          timeoutMs: 0,
          body: JSON.stringify({
            prompt,
            limit: 30,
            connection_id: draftPreferences.connection_id,
            sources: draftPreferences.sources,
          }),
        });
      setDiscovery({ ...result, query: prompt.trim() });
      setEditingPrompt(false);
      setName(discoveryTitle(result.title, t));
    });
  }
  function openPreferences() {
    setPreferencesOpen(true);
    preferencesButton.current?.focus({ preventScroll: true });
    preferencesButton.current?.scrollIntoView({ block: 'start', behavior: 'instant' });
  }
  const tabs = (
    <div
      className="discovery-sections workspace-tabs"
      role="group"
      aria-label={t('discover.tabs.aria')}
    >
      <button aria-pressed={section === 'daily'} onClick={() => setSection('daily')}>
        {t('discover.tabs.daily')}
      </button>
      <button aria-pressed={section === 'rankings'} onClick={() => setSection('rankings')}>
        {t('discover.tabs.rankings')}
      </button>
      <button aria-pressed={section === 'external'} onClick={() => setSection('external')}>
        {t('discover.tabs.external')}
      </button>
      {draftPreferences && libraryState === 'available' && (
        <button
          className="preferences-toggle"
          ref={preferencesButton}
          aria-expanded={preferencesOpen}
          aria-controls="recommendation-preferences"
          title={t('recommendations.preferences.summary')}
          onClick={() => setPreferencesOpen(!preferencesOpen)}
        >
          <Icon name="sliders" />
          <span>{t('recommendations.preferences.summary')}</span>
        </button>
      )}
    </div>
  );
  if (libraryState !== 'available') {
    return (
      <section className="completion-page music-discovery" aria-label={t('discover.aria')}>
        {heading}
        {tabs}
        {section === 'rankings' ? (
          <ListeningRankings player={player} favorites={favorites} />
        ) : libraryState === 'loading' ? (
          <p className="workspace-empty" role="status">
            {t('discover.daily.preparing')}
          </p>
        ) : libraryState === 'error' ? (
          <p className="error" role="alert">
            {t('organizeIntake.loadMusicFailed')}{' '}
            <button onClick={sharing.refresh}>{t('discover.reload')}</button>
          </p>
        ) : (
          <div className="workspace-empty">
            <p>
              {t(
                spaces.some((item) => item.kind === 'music')
                  ? 'sharing.noneDisplayed'
                  : owner
                    ? 'organizeIntake.noMusicOwner'
                    : 'organizeIntake.noMusicMember',
              )}
            </p>
            {owner && !spaces.some((item) => item.kind === 'music') && (
              <button className="primary" onClick={onOpenMusicLibraries}>
                {t('organizeIntake.manageMusic')}
              </button>
            )}
          </div>
        )}
      </section>
    );
  }
  return (
    <section className="completion-page music-discovery" aria-label={t('discover.aria')}>
      {heading}
      {connections.error && (
        <p className="error" role="alert">
          {connections.error}
        </p>
      )}
      {error && (
        <p className="error" role="alert">
          {error} <button onClick={() => setRefresh((v) => v + 1)}>{t('discover.reload')}</button>
        </p>
      )}
      {((busy && busy !== 'discover.ai.busy' && busy !== 'discover.ai.saving') || message) && (
        <p role="status">{busy ? t(busy) : message}</p>
      )}
      <details className="ai-discover" open={initiallyOpen}>
        <summary>
          <Icon name="assistant" />
          <span className="discovery-prompt-title" title={discovery?.query}>
            {hasPicks ? discovery?.query : t('discover.ai.title')}
          </span>
          <Icon name="down" />
        </summary>
        {showPrompt && (
          <form onSubmit={discover}>
            <DiscoveryPrompt
              key={editingPrompt ? 'edit' : 'new'}
              draft={prompt}
              editingPrompt={editingPrompt}
              disabled={busy === 'discover.ai.busy'}
              onChange={setPrompt}
            />
            {draftPreferences && (
              <ModelConnectionChoice
                items={connections.items}
                value={draftPreferences.connection_id}
                onChange={(id) =>
                  setDraftPreferences({
                    ...draftPreferences,
                    connection_id: id,
                    ...(id === 'local' ? { external_use_ai: false } : {}),
                  })
                }
                label={t('discover.ai.connection')}
                disabled={!!busy || connections.loading}
                onManage={onConnections}
              />
            )}
            <button className="primary" aria-live="polite" disabled={!!busy || !prompt.trim()}>
              <ActionLabel
                active={busy === 'discover.ai.busy'}
                label={t('discover.ai.generate')}
                alternate={t('discover.ai.busy')}
              />
            </button>
          </form>
        )}
        {discovery && (
          <section className="candidate-preview" aria-label={t('discover.ai.previewAria')}>
            {hasPicks ? (
              <div className="candidate-toolbar">
                <label className="candidate-name">
                  <Icon name="edit" />
                  <input
                    aria-label={t('discover.ai.nameAria')}
                    placeholder={t('discover.ai.name')}
                    title={name}
                    value={name}
                    maxLength={100}
                    disabled={!!busy}
                    onChange={(e) => setName(e.target.value)}
                  />
                </label>
                <div className="candidate-controls">
                  <button
                    className="text-button"
                    aria-expanded={editingPrompt}
                    disabled={!!busy}
                    onClick={() => setEditingPrompt(!editingPrompt)}
                  >
                    {t(editingPrompt ? 'discover.ai.hidePrompt' : 'discover.ai.editPrompt')}
                  </button>
                  <button
                    onClick={() =>
                      player.start(
                        discovery.items.map((i) => i.track),
                        0,
                      )
                    }
                  >
                    <Icon name="play" />
                    {t('discover.ai.preview')}
                  </button>
                  <button
                    className="primary"
                    aria-live="polite"
                    disabled={!!busy || !name.trim()}
                    onClick={() =>
                      void action('discover.ai.saving', async () => {
                        const list = await saveList(
                          name,
                          discovery.items.map((i) => i.track.id),
                        );
                        setDiscovery(null);
                        setPrompt('');
                        setEditingPrompt(false);
                        onSaved(list);
                        setMessage(t('discover.ai.saved'));
                      })
                    }
                  >
                    <Icon name="playlist" />
                    {busy === 'discover.ai.saving'
                      ? t(busy)
                      : t(saveError ? 'discover.ai.retrySave' : 'discover.ai.save')}
                  </button>
                </div>
              </div>
            ) : (
              <h3>{discoveryTitle(discovery.title, t)}</h3>
            )}
            {saveError && (
              <p className="error" role="alert">
                {saveError}
              </p>
            )}
            <div className="candidate-summary">
              <span role="status">
                {hasPicks && (
                  <b>
                    {t('discover.daily.count', { count: discovery.items.length })} ·{' '}
                    {time(
                      discovery.items.reduce((sum, { track }) => sum + track.duration_ms, 0) / 1000,
                    )}
                  </b>
                )}
                {discovery.mode === 'local'
                  ? t('discover.ai.localFallback')
                  : hasPicks && t('discover.ai.aiPicked')}
                {discovery.warning === 'ai_unavailable_local_fallback' &&
                  t('discover.ai.aiUnavailable')}
              </span>
              <RecommendationSources
                items={discovery.source_status}
                warnings={discovery.warnings}
                degraded={discovery.degraded}
              />
            </div>
            {hasPicks ? (
              <Choices
                key={discovery.query}
                items={discovery.items}
                player={player}
                favorites={favorites}
                {...choiceActions}
                onChange={(items) => {
                  if (items.length) setDiscovery({ ...discovery, items });
                  else setDiscovery(null);
                }}
              />
            ) : (
              <p>
                {t(
                  discovery.warning === 'no_local_matches'
                    ? 'discover.ai.noMatches'
                    : 'discover.ai.empty',
                )}
              </p>
            )}
          </section>
        )}
      </details>
      {tabs}
      {draftPreferences && (
        <div id="recommendation-preferences" hidden={!preferencesOpen}>
          <RecommendationPreferencesForm
            value={draftPreferences}
            saved={preferences}
            onChange={setDraftPreferences}
            busy={!!busy}
            connections={connections.items}
            connectionsBusy={connections.loading || !!connections.error}
            onConnections={onConnections}
            onSave={() =>
              void action('discover.messages.savingPreferences', async () => {
                const {
                  source_capabilities: _capabilities,
                  use_ai: _ai,
                  use_lastfm: _lastfm,
                  ...body
                } = draftPreferences;
                const settings = await api<Preferences>('/recommendations/preferences', {
                  method: 'PUT',
                  body: JSON.stringify(body),
                });
                setPreferences(settings);
                setDraftPreferences(settings);
                setMessage(t('discover.messages.preferenceSaved'));
              })
            }
          />
        </div>
      )}
      <div hidden={section !== 'daily'}>
        <div className="daily-hero">
          <DailyMosaic tracks={daily?.items.slice(0, 4).map((item) => item.track) ?? []} />
          <div className="daily-hero-copy">
            <h2>{dailyDate(daily?.date, i18n.language) || t('discover.daily.fallbackTitle')}</h2>
            <p className="muted">
              {daily ? dailySummary(daily, t) : t('discover.daily.preparing')}
            </p>
          </div>
          <div className="toolbar-actions daily-hero-actions">
            <button
              className="primary"
              disabled={!daily?.items.length}
              onClick={() =>
                daily &&
                player.start(
                  daily.items.map((i) => i.track),
                  0,
                )
              }
            >
              <Icon name="play" />
              {t('discover.daily.play')}
            </button>
            <button
              className="daily-icon-action"
              aria-label={t('discover.daily.refresh')}
              title={t('discover.daily.refresh')}
              disabled={!!busy}
              onClick={() =>
                void action('discover.daily.refreshBusy', async () => {
                  if (!draftPreferences) {
                    const page = await api<{ items: Track[] }>('/tracks?limit=20');
                    setDaily({
                      id: 'local',
                      date: new Date().toLocaleDateString(),
                      engine: 'local',
                      items: page.items.map((track) => ({
                        track,
                        reason: t('discoverPage.reasons.localCandidate'),
                      })),
                    });
                  } else {
                    setDaily(
                      await api<Daily>('/recommendations/daily/refresh', {
                        method: 'POST',
                        timeoutMs: 0,
                        body: JSON.stringify({
                          connection_id: draftPreferences.connection_id,
                          sources: draftPreferences.sources,
                        }),
                      }),
                    );
                  }
                  toast.dismiss('daily-generating');
                  setSelected(new Set());
                  setSelecting(false);
                })
              }
            >
              <Icon name="refresh" />
            </button>
            <button
              className="daily-icon-action"
              aria-label={t('discover.daily.save')}
              title={t('discover.daily.save')}
              disabled={!!busy || !daily?.items.length}
              onClick={() =>
                void action('discover.daily.saveBusy', async () => {
                  const list = await saveList(
                    t('discover.daily.playlistName', { date: daily!.date }),
                    daily!.items.map((i) => i.track.id),
                  );
                  onSaved(list);
                  setMessage(t('discover.daily.saved'));
                })
              }
            >
              <Icon name="playlist" />
            </button>
            <button
              className="daily-icon-action"
              aria-label={t('discover.daily.select')}
              title={t('discover.daily.select')}
              aria-pressed={selecting}
              disabled={!daily?.items.length && !selecting}
              onClick={() => {
                setSelecting(!selecting);
                setSelected(new Set());
              }}
            >
              <Icon name="select" />
            </button>
          </div>
          <RecommendationSources
            items={daily?.source_status}
            warnings={daily?.warnings}
            degraded={daily?.degraded}
          />
        </div>
        {daily && (
          <Choices
            items={daily.items}
            player={player}
            favorites={favorites}
            feedback={feedback}
            {...choiceActions}
            selected={selected}
            onSelect={selecting ? selectTrack : undefined}
          />
        )}
        {selecting && (
          <div className="daily-selection" role="group" aria-label={t('discover.daily.selectAria')}>
            <strong>{t('discover.daily.selected', { count: chosen.length })}</strong>
            <div className="toolbar-actions">
              <button
                onClick={() =>
                  setSelected(
                    new Set(
                      chosen.length === daily?.items.length
                        ? []
                        : daily?.items.map(({ track }) => track.id),
                    ),
                  )
                }
              >
                {chosen.length === daily?.items.length
                  ? t('discover.daily.clearAll')
                  : t('discover.daily.selectAll')}
              </button>
              <button disabled={!chosen.length} onClick={() => queueSelection(true)}>
                {t('discover.daily.playNextSelected')}
              </button>
              <button disabled={!chosen.length} onClick={() => queueSelection()}>
                {t('discover.daily.addQueue')}
              </button>
              <button disabled={!chosen.length} onClick={() => setPlaylistTracks(chosen)}>
                {t('discover.daily.addPlaylist')}
              </button>
              <button
                className="text-button"
                onClick={() => {
                  setSelecting(false);
                  setSelected(new Set());
                }}
              >
                {t('discover.daily.done')}
              </button>
            </div>
          </div>
        )}
      </div>
      {playlistTracks && (
        <RecommendationPlaylistDialog
          tracks={playlistTracks}
          playlists={playlists}
          onClose={() => setPlaylistTracks(null)}
          onSaved={(list) => {
            onSaved(list);
            setMessage(t('discover.daily.playlistSaved', { name: list.name }));
            setSelected(new Set());
            setSelecting(false);
          }}
        />
      )}
      {lyricTrack && (
        <RecommendationLyricsDialog
          key={lyricTrack.id}
          track={lyricTrack}
          onClose={() => setLyricTrack(null)}
        />
      )}
      {section === 'rankings' && <ListeningRankings player={player} favorites={favorites} />}
      {section === 'external' && preferences && (
        <ExternalRecommendations
          preferences={preferences}
          player={player}
          onPreferences={openPreferences}
          onUsage={connections.reload}
        />
      )}
    </section>
  );
}
interface SharedPlayback {
  version: number;
  device_id: string;
  track_ids: string[];
  index: number;
  position_ms: number;
  mode: PlaybackMode;
  updated_at: string | null;
  handoff_supported?: boolean;
}
export function Devices({ player, user }: { player: Player; user: User }) {
  const { t } = useTranslation();
  const [snapshot, setSnapshot] = useState<SharedPlayback | null>(null),
    [busy, setBusy] = useState(''),
    [message, setMessage] = useState('');
  const request = useRef(false);
  const containsPodcast = Boolean(
    episodeId(player.current?.id) ||
    player.current?.podcast_id ||
    player.queue.some((track) => episodeId(track.id) || track.podcast_id),
  );
  const deviceId = useRef('');
  if (!deviceId.current) {
    const key = `wildstring:device:${user.id}`;
    deviceId.current = localStorage.getItem(key) || eventId();
    localStorage.setItem(key, deviceId.current);
  }
  async function run(label: string, fn: () => Promise<void>) {
    if (request.current) return;
    request.current = true;
    setBusy(label);
    setMessage('');
    try {
      await fn();
    } catch (e) {
      setMessage(e instanceof Error ? e.message : t('discoverPage.devices.incomplete'));
    } finally {
      request.current = false;
      setBusy('');
    }
  }
  useEffect(() => {
    const controller = new AbortController();
    api<SharedPlayback>('/playback/state', { signal: controller.signal })
      .then((v) => {
        if (!controller.signal.aborted) setSnapshot(v);
      })
      .catch(() => {
        if (!controller.signal.aborted) setMessage(t('discoverPage.devices.readFailed'));
      });
    return () => controller.abort();
  }, [t]);
  return (
    <section className="completion-page" aria-label={t('discoverPage.devices.ariaLabel')}>
      <h1>{t('discoverPage.devices.title')}</h1>
      <div className="management-card">
        <h2>{t('discoverPage.devices.sharedTitle')}</h2>
        <p>
          {snapshot?.track_ids.length
            ? t('discoverPage.devices.progressSummary', {
                count: snapshot.track_ids.length,
                index: snapshot.index + 1,
                time: time(snapshot.position_ms / 1000),
                mode: t(`discoverPage.devices.modes.${snapshot.mode}`, {
                  defaultValue: modeNames[snapshot.mode],
                }),
              })
            : t('discoverPage.devices.noSharedProgress')}
        </p>
        <p className="muted">
          {snapshot?.updated_at
            ? t('discoverPage.devices.updatedAt', {
                time: new Date(snapshot.updated_at).toLocaleString(),
              })
            : ''}
        </p>
        <div className="toolbar-actions">
          <button
            disabled={!!busy}
            onClick={() =>
              void run(t('discoverPage.devices.reading'), async () =>
                setSnapshot(await api<SharedPlayback>('/playback/state')),
              )
            }
          >
            {t('discoverPage.devices.readLatest')}
          </button>
          <button
            disabled={!!busy || !snapshot || !player.current || !player.queue.length}
            className={containsPodcast ? 'share-restricted' : undefined}
            onClick={() => {
              if (containsPodcast) {
                toast(t('organizeIntake.podcastShareHint'), { id: 'podcast-share-hint' });
                return;
              }
              void run(t('discoverPage.devices.sharing'), async () => {
                const result = await api<SharedPlayback>('/playback/state', {
                  method: 'PUT',
                  body: JSON.stringify({
                    version: snapshot!.version,
                    device_id: deviceId.current,
                    track_ids: player.queue.map((t) => t.id),
                    index: player.index,
                    position_ms: Math.round(player.position.read() * 1000),
                    mode: player.mode,
                    ...(snapshot?.handoff_supported
                      ? {
                          playback_state: player.audio.current?.ended
                            ? 'ended'
                            : player.audio.current?.paused === false
                              ? 'playing'
                              : 'paused',
                        }
                      : {}),
                  }),
                });
                setSnapshot(result);
                setMessage(t('discoverPage.devices.shareSuccess'));
              });
            }}
          >
            {t('discoverPage.devices.shareCurrent')}
          </button>
          <button
            className="primary"
            disabled={!!busy || !snapshot?.track_ids.length}
            onClick={() =>
              void run(t('discoverPage.devices.preparing'), async () => {
                const state = snapshot!;
                const window = musicWindow(state.track_ids.length, state.index);
                const ids = state.track_ids.slice(window.offset, window.offset + window.count);
                const tracks: Track[] = [];
                for (let i = 0; i < ids.length; i += 10)
                  tracks.push(
                    ...(await Promise.all(
                      ids
                        .slice(i, i + 10)
                        .map((id) => api<Track>(`/tracks/${encodeURIComponent(id)}`)),
                    )),
                  );
                player.setMode(state.mode);
                player.start(tracks, window.index, state.position_ms / 1000, false);
                setMessage(t('discoverPage.devices.loaded'));
              })
            }
          >
            {t('discoverPage.devices.continueHere')}
          </button>
        </div>
      </div>
      <p role="status">{busy || message}</p>
    </section>
  );
}
