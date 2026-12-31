import {
  BrowseShell,
  ControlStrip,
  DetailHeroShell,
  MediaCard,
  PageHeader,
  SegmentedControl,
  TwoPaneSplitShell,
} from './ui/presentation';
import { LoadingPlaceholder } from './ui/feedback';
import { ControlRow, Select, Input } from './ui/controls';
import { hasRole, useSpaces } from './sharing';
import { PodcastInfoEditor } from './podcast-info-editor';
import {
  editableLibrary,
  libraryQuery,
  syncPodcastLibrary,
  PodcastLibraryPicker,
  type PodcastLibrary,
} from './podcast-libraries';
import { ActionLabel } from './action-label';
import { PodcastCover } from './podcast-cover';
import { useVisiblePoll } from './visible-interval';
import { TrackWindow, type TrackBlockMeasurements } from './track-window';
import type { Player } from './player';
import { Menu, MenuSurface, ModalShell } from './ui/overlays';

import {
  pushWorkspaceDetail,
  resetWorkspaceDetail,
  workspaceLocationChanged,
  useRestoreScroll,
} from './workspace-history';
import { copyTextToClipboard } from './clipboard';
import { PodcastDownloadDialog } from './podcast-download-settings';
import { localizeTaskError } from './podcast-downloads';
import { PodcastCleanupCandidatesDialog, type Cleanup } from './podcast-resources';
import { ShowPeople } from './podcast-show-people';
import { PodcastFollowMenu, PodcastInboxDialog } from './podcast-inbox';
import { OPML_EXPORT_URL, PodcastOpmlImportDialog } from './podcast-opml';
import {
  invalidatePodcastDiscoverCache,
  PodcastSearchPage,
  prefetchPodcastDiscover,
} from './podcast-search';
import { BatchMonitor } from './podcast-batches';
import { EpisodeBatchBar, type EpisodeSelection } from './podcast-episode-batch';
import { PodcastEpisodeDialog } from './podcast-episode-dialog';
import React, {
  useCallback,
  useEffect,
  useEffectEvent,
  useLayoutEffect,
  useState,
  useRef,
  useMemo,
} from 'react';
import { setEpisodeCompleted, type EpisodeProgress } from './podcast-progress';
import { api, ApiError, localizedErrorCodeMessage, podcastNetwork, type Track } from './api';
import { Icon } from './icons';
import { rememberPodcastCover } from './cover';
import { cleanPodcastDescription, renderPodcastDescription } from './podcast-description';
import { podcastEpisodeToTrack } from './podcast-track';
import { RowMenu } from './row-menu';
import {
  PodcastByline,
  PublisherEditor,
  type PodcastPublisher,
  type PublisherDetail,
} from './podcast-publishers';
import type { EpisodeFavorites } from './podcast-favorites';
import { useTranslation } from 'react-i18next';

export interface PodcastSummary {
  libraries: PodcastLibrary[];
  can_manage?: boolean;
  can_edit?: boolean;
  id: string;
  title: string;
  author: string;
  description: string;
  feed_url: string;
  cover_url: string;
  auto_update: boolean;
  update_interval_minutes: number;
  download_policy: string;
  retention_policy: string;
  slow_download?: boolean;
  max_retries?: number;
  retry_backoff_base?: number;
  last_updated_at: string | null;
  created_at: string;
  total_episodes: number;
  unplayed_episodes: number;
  downloaded_episodes: number;
  storage_path: string;
  publisher?: PodcastPublisher | null;
  publisher_version?: number;
  followed?: boolean;
  follower_count?: number;
}

export interface PodcastPlaybackSettings {
  user_id: string;
  auto_cache_current: boolean;
  prefetch_next: boolean;
  network_policy: 'off' | 'wifi' | 'any';
  version: number;
}

export interface PodcastEpisode {
  id: string;
  podcast_id: string;
  guid: string;
  title: string;
  description: string;
  description_truncated?: boolean;
  audio_url: string;
  duration_seconds: number;
  pub_date: string;
  episode_number: number | null;
  season_number: number | null;
  created_at: string;
  position_seconds: number;
  last_listened_at?: string | null;
  completed: boolean;
  favorite?: boolean;
  favorited?: boolean;
  loved?: boolean;
  local_path?: string | null;
  download_status?: 'none' | 'queued' | 'downloading' | 'downloaded' | 'failed';
  resource_saved?: boolean;
  resource_automatic?: boolean;
  resource_playback_cached?: boolean;
}

export interface PodcastStorageInfo {
  podcast_id: string;
  podcast_title: string;
  storage_path: string;
  relative_path: string;
  total_episodes: number;
  downloaded_episodes: number;
  disk_usage_bytes: number;
  disk_usage_human: string;
}

export interface PodcastDetail {
  podcast: PodcastSummary;
  episodes: PodcastEpisode[];
}

interface EpisodePage extends PodcastDetail {
  total: number;
  saved_episodes: number;
  resume_episode: PodcastEpisode | null;
  next_cursor: string | null;
}

export interface DownloadTaskItem {
  episode_id: string;
  podcast_id: string;
  episode_title: string;
  podcast_title: string;
  cover_url?: string;
  pub_date?: string;
  episode_number?: number | null;
  duration_seconds?: number;
  status: 'queued' | 'downloading' | 'downloaded' | 'failed' | 'retrying';
  started_at?: string;
  completed_at?: string;
  failed_at?: string;
  error?: string;
  downloaded_bytes?: number;
  total_bytes?: number;
  progress_pct?: number | null;
  speed_bps?: number;
  speed_human?: string;
  downloaded_human?: string;
  total_human?: string;
  slow_mode?: boolean;
  attempt?: number;
  max_retries?: number;
  backoff_seconds?: number;
}

export interface DownloadQueueInfo {
  active_count: number;
  queued_count: number;
  failed_count: number;
  total_pending: number;
  downloading: DownloadTaskItem[];
  queued: DownloadTaskItem[];
  recent_completed: DownloadTaskItem[];
  failed: DownloadTaskItem[];
}

function formatDuration(seconds: number): string {
  if (!seconds || seconds <= 0) return '';
  const h = Math.floor(seconds / 3600);
  const m = Math.floor((seconds % 3600) / 60);
  const s = seconds % 60;
  if (h > 0) {
    return `${h}:${m.toString().padStart(2, '0')}:${s.toString().padStart(2, '0')}`;
  }
  return `${m}:${s.toString().padStart(2, '0')}`;
}

function safeParseDate(str?: string | null): number {
  if (!str) return 0;
  const t = Date.parse(str);
  if (!isNaN(t)) return t;
  const m = str.match(/(\d{4})[-/.](\d{1,2})[-/.](\d{1,2})/);
  if (m) {
    const d = new Date(parseInt(m[1], 10), parseInt(m[2], 10) - 1, parseInt(m[3], 10));
    return d.getTime() || 0;
  }
  return 0;
}

interface PodcastsProps {
  restoreScroll: React.RefObject<number | null>;
  sharingFeedback: React.ReactNode;
  favorites: EpisodeFavorites;
  userId: string;
  owner: boolean;
  currentPodcastId?: string;
  currentEpisodeId?: string | null;
  isPlayingPodcast?: boolean;
  queuedEpisodeIds?: string[];
  focusPodcastId?: string | null;
  onFocusHandled?: () => void;
  onNotice: (message: string) => void;
  onPlayTrack: (track: Track, restart?: boolean) => void;
  onPlaySegment?: (track: Track, start: number) => void;
  onQueueTrack: (track: Track, next: boolean) => void;
  onPlayQueue: Player['playPodcastQueue'];
  onRemoveQueuedEpisode?: (episodeId: string) => void;
}

type EpisodeScope = 'saved' | 'downloaded' | 'all';
type DownloadQueueView = 'active' | 'failed' | 'completed';

function readEpisodeScope(userId: string): EpisodeScope {
  try {
    const value = localStorage.getItem(`wildstring:podcast-scope:${userId}`);
    return value === 'all' || value === 'saved' ? value : 'downloaded';
  } catch {
    return 'downloaded';
  }
}

type PodcastLoadError = { message: string; forbidden: boolean };

function loadError(
  cause: unknown,
  retryMessage: string,
  forbiddenMessage: string,
): PodcastLoadError {
  const forbidden = cause instanceof ApiError && cause.status === 403;
  return {
    message: forbidden
      ? forbiddenMessage
      : (cause instanceof ApiError && localizedErrorCodeMessage(cause.code)) || retryMessage,
    forbidden,
  };
}

function ShowDescription({ text }: { text: string }) {
  const { t } = useTranslation();
  const description = useRef<HTMLDivElement>(null);
  const [expanded, setExpanded] = useState(false);
  const [clipped, setClipped] = useState(false);
  useLayoutEffect(() => {
    const node = description.current!;
    if (expanded) return;
    const measure = () => setClipped(node.scrollHeight > node.clientHeight + 1);
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(node);
    return () => observer.disconnect();
  }, [text, expanded]);

  return (
    <div className="podcast-meta-summary">
      <div
        id="podcast-description"
        ref={description}
        className={expanded ? 'podcast-meta-desc' : 'podcast-meta-desc clamped'}
        inert={clipped && !expanded}
      >
        {renderPodcastDescription(text)}
      </div>
      {clipped && (
        <button
          type="button"
          aria-controls="podcast-description"
          aria-expanded={expanded}
          onClick={() => setExpanded(!expanded)}
        >
          {expanded ? t('podcasts.collapseDescription') : t('podcasts.expandDescription')}
        </button>
      )}
    </div>
  );
}

const noDiscs: number[] = [];
export const PodcastsPage: React.FC<PodcastsProps> = ({
  sharingFeedback,
  favorites,
  userId,
  owner,
  currentPodcastId,
  currentEpisodeId = null,
  isPlayingPodcast = false,
  queuedEpisodeIds = [],
  focusPodcastId = null,
  onFocusHandled,
  restoreScroll,
  onNotice: showNotice,
  onPlayTrack,
  onPlaySegment,
  onQueueTrack,
  onPlayQueue,
  onRemoveQueuedEpisode,
}) => {
  const queuedSet = useMemo(() => new Set(queuedEpisodeIds), [queuedEpisodeIds]);
  const { t, i18n } = useTranslation();
  const formatEpisodeDate = useMemo(() => {
    const formatter = new Intl.DateTimeFormat(i18n.language, { dateStyle: 'long' });
    return (value: string) => {
      const time = safeParseDate(value);
      return time ? formatter.format(time) : '';
    };
  }, [i18n.language]);
  const [podcasts, setPodcasts] = useState<PodcastSummary[]>([]);
  const [loading, setLoading] = useState(true);
  const [selectedPodcast, setSelectedPodcast] = useState<PodcastSummary | null>(null);
  const [selectedDetail, setSelectedDetail] = useState<EpisodePage | null>(null);
  const loadMoreButton = useRef<HTMLButtonElement>(null);
  const [pageError, setPageError] = useState<PodcastLoadError | null>(null);
  const [appending, setAppending] = useState(false);
  const moreActions = useRef<HTMLButtonElement>(null);
  const showHeader = useRef<HTMLElement>(null);
  const [editingPublisher, setEditingPublisher] = useState<string>();
  const [publisherView, setPublisherView] = useState<PublisherDetail | null>(null);
  const libraries = useSpaces().filter((item) => item.kind === 'podcast');
  const displayed = libraries.filter((item) => item.displayed);
  const targets = libraries.filter((item) => hasRole(item.role, 'contributor'));
  const [targetId, setTargetId] = useState('');
  const target = targets.find((item) => item.id === targetId) ?? targets[0];
  const [browse, setBrowse] = useState(false);
  const [libraryId, setLibraryId] = useState('');
  const filter = displayed.find((item) => item.id === libraryId);
  const currentLibrary = displayed.length === 1 ? displayed[0] : browse ? filter : undefined;
  const [syncing, setSyncing] = useState(false);
  const [coverStatus, setCoverStatus] = useState<Record<string, 'failed' | 'retrying'>>({});
  const clearCoverStatus = (url: string) => {
    setCoverStatus((previous) => {
      if (!previous[url]) return previous;
      const next = { ...previous };
      delete next[url];
      return next;
    });
  };
  const [editingInfo, setEditingInfo] = useState(false);
  const canEditShow = !!selectedPodcast?.can_edit;
  const canManageShow = !!selectedPodcast?.can_manage;
  const [followBusy, setFollowBusy] = useState<string | null>(null);
  const [showFilter, setShowFilter] = useState('');
  const filterText = publisherView ? '' : showFilter.trim().toLocaleLowerCase();
  const showList =
    publisherView?.podcasts ?? (browse ? podcasts : podcasts.filter((item) => item.followed));
  const visiblePodcasts = filterText
    ? showList.filter((item) =>
        [item.title, item.author, item.publisher?.name].some((text) =>
          text?.toLocaleLowerCase().includes(filterText),
        ),
      )
    : showList;
  const [showTranscript, setShowTranscript] = useState(false);
  const [selectedEpisode, setSelectedEpisode] = useState<PodcastEpisode | null>(null);
  const [peopleShow, setPeopleShow] = useState<string>();
  const [monitor, setMonitor] = useState<string>();
  const [selection, setSelection] = useState<EpisodeSelection | null>(null);
  const selectButton = useRef<HTMLButtonElement>(null);
  const exitSelection = () => {
    setSelection(null);
    requestAnimationFrame(() => selectButton.current?.focus({ preventScroll: true }));
  };
  const [detailLoading, setDetailLoading] = useState(false);
  const [detailTarget, setDetailTarget] = useState<string | null>(null);
  const detailRequestSeqRef = useRef(0);
  const detailAbortRef = useRef<AbortController | null>(null);
  const [showSearch, setShowSearch] = useState(false);
  const [exploring, setExploring] = useState(false);
  const [showOpmlImport, setShowOpmlImport] = useState(false);
  const [startingQueue, setStartingQueue] = useState(false);
  const [showInbox, setShowInbox] = useState(false);
  const [listError, setListError] = useState<PodcastLoadError | null>(null);
  const [detailError, setDetailError] = useState<PodcastLoadError | null>(null);
  const [playbackSettings, setPlaybackSettings] = useState<PodcastPlaybackSettings | null>(null);
  const [showPlaybackSettings, setShowPlaybackSettings] = useState(false);
  const [savingPlaybackSettings, setSavingPlaybackSettings] = useState(false);
  const [playbackSettingsError, setPlaybackSettingsError] = useState<string | null>(null);

  // Download queue state
  const [queueInfo, setQueueInfo] = useState<DownloadQueueInfo | null>(null);
  const measurements = useMemo<TrackBlockMeasurements>(() => new Map(), [selectedPodcast?.id]);
  const downloads = useMemo(
    () => ({
      active: new Map(queueInfo?.downloading.map((task) => [task.episode_id, task])),
      queued: new Set(queueInfo?.queued.map((task) => task.episode_id)),
      failed: new Map(queueInfo?.failed.map((task) => [task.episode_id, task])),
    }),
    [queueInfo],
  );

  // Settings modal state
  const [settingsPodcast, setSettingsPodcast] = useState<PodcastSummary | null>(null);
  const [storageInfo, setStorageInfo] = useState<PodcastStorageInfo | null>(null);
  const [personalDownload, setPersonalDownload] = useState<PodcastSummary | null>(null);
  const [slowDownload, setSlowDownload] = useState(false);
  const [maxRetries, setMaxRetries] = useState(3);
  const [retryBackoffBase, setRetryBackoffBase] = useState(5);
  const [savingSettings, setSavingSettings] = useState(false);
  const [cleaningDownloads, setCleaningDownloads] = useState(false);
  const [cleanupState, setCleanupState] = useState<{
    podcast: PodcastSummary;
    preview: Cleanup;
    returnToSettings: boolean;
  } | null>(null);
  const [settingsError, setSettingsError] = useState<string | null>(null);
  const [storageError, setStorageError] = useState<string | null>(null);
  const [storageNotice, setStorageNotice] = useState<string | null>(null);

  // Episodes sort & filter state
  const [sortField, setSortField] = useState<'pub_date' | 'episode_number' | 'duration' | 'title'>(
    'pub_date',
  );
  const [sortOrder, setSortOrder] = useState<'desc' | 'asc'>('desc');
  const [filterMode, setFilterMode] = useState<'all' | 'unplayed' | 'favorited'>('all');
  const [episodeScope, setEpisodeScope] = useState<EpisodeScope>(() => readEpisodeScope(userId));
  const [searchQuery, setSearchQuery] = useState('');

  const previousCompleted = useRef<string | null>(null);
  const completedRevision =
    queueInfo?.recent_completed
      .map((task) => `${task.episode_id}:${task.completed_at}`)
      .join('|') || '';

  useEffect(() => setEpisodeScope(readEpisodeScope(userId)), [userId]);
  useEffect(() => {
    if (!settingsPodcast) return;
    let active = true;
    void api<PodcastStorageInfo>(`/podcasts/${encodeURIComponent(settingsPodcast.id)}/storage`)
      .then((info) => {
        if (active) setStorageInfo(info);
      })
      .catch(() => {
        if (active) setStorageError(t('podcasts.storageInfoLoadFailed'));
      });
    return () => {
      active = false;
    };
  }, [settingsPodcast?.id]);

  useEffect(() => {
    const previous = previousCompleted.current;
    previousCompleted.current = completedRevision;
    if (previous === null || previous === completedRevision || !completedRevision) return;
    let active = true;
    // Refresh saved episodes in place when a background download finishes.
    // Keep the current list visible, and discard replies after changing podcasts.
    void api<PodcastSummary[]>('/podcasts')
      .then((items) => {
        if (active) setPodcasts(items);
      })
      .catch(() => {});
    refreshEpisodes();
    return () => {
      active = false;
    };
  }, [completedRevision, selectedPodcast?.id]);

  const changeEpisodeScope = (scope: EpisodeScope) => {
    setEpisodeScope(scope);
    try {
      localStorage.setItem(`wildstring:podcast-scope:${userId}`, scope);
    } catch {
      // Keep browsing usable when the browser does not allow local storage.
    }
  };
  const downloadedCount = selectedPodcast?.downloaded_episodes ?? 0;
  const personalDownloadCount = selectedDetail?.saved_episodes;
  const sortOrderLabels: Record<typeof sortField, { asc: string; desc: string }> = {
    pub_date: { asc: t('podcasts.sortPubDateAsc'), desc: t('podcasts.sortPubDateDesc') },
    episode_number: { asc: t('podcasts.sortEpisodeAsc'), desc: t('podcasts.sortEpisodeDesc') },
    duration: { asc: t('podcasts.sortDurationAsc'), desc: t('podcasts.sortDurationDesc') },
    title: { asc: t('podcasts.sortTitleAsc'), desc: t('podcasts.sortTitleDesc') },
  };
  const currentSortOrderLabel = sortOrderLabels[sortField][sortOrder];
  const nextSortOrderLabel = sortOrderLabels[sortField][sortOrder === 'desc' ? 'asc' : 'desc'];

  const nextEpisode = selectedDetail?.resume_episode;
  const displayedEpisodes = selectedDetail?.episodes ?? [];
  const nextCursor = selectedDetail?.next_cursor;
  const [searchTerm, setSearchTerm] = useState('');
  useEffect(() => {
    const timer = window.setTimeout(() => setSearchTerm(searchQuery.trim()), 180);
    return () => window.clearTimeout(timer);
  }, [searchQuery]);
  const episodeQuery = new URLSearchParams({
    scope: episodeScope,
    sort: sortField,
    order: sortOrder,
    filter: filterMode,
    q: searchTerm,
  }).toString();

  const displayScope = displayed.map((item) => item.id).join(',');
  const listPath = !browse
    ? '/podcasts?followed=true'
    : '/podcasts' + (filter ? libraryQuery(filter.id) : '');
  const listRequest = useRef<AbortController | null>(null);
  const loadPodcasts = async (background = false) => {
    listRequest.current?.abort();
    const request = new AbortController();
    listRequest.current = request;
    try {
      if (!background) setLoading(true);
      setListError(null);
      const res = await api<PodcastSummary[]>(listPath, { signal: request.signal });
      setPodcasts(res);
    } catch (e) {
      if (request.signal.aborted) return;
      setListError(loadError(e, t('podcasts.loadSubscriptionsFailed'), t('podcasts.accessDenied')));
    } finally {
      if (!request.signal.aborted) setLoading(false);
    }
  };

  const lastDetailFetch = useRef(0);
  const publisherRequest = useRef<AbortController | null>(null);
  const cancelDetail = useCallback(() => {
    detailRequestSeqRef.current += 1;
    detailAbortRef.current?.abort();
  }, []);

  const loadDetail = useCallback(
    async (id: string, after?: string, refreshCount?: number) => {
      cancelDetail();
      const seq = detailRequestSeqRef.current;
      const request = new AbortController();
      detailAbortRef.current = request;
      lastDetailFetch.current = Date.now();
      setPageError(null);
      setAppending(!!after);
      if (!after && refreshCount === undefined) {
        setDetailError(null);
        setDetailLoading(true);
      }
      try {
        const params = new URLSearchParams(episodeQuery);
        if (after) params.set('after', after);
        const episodes: PodcastEpisode[] = [];
        let page: EpisodePage;
        // An in-place refresh keeps the already loaded range and scroll position.
        do {
          if (refreshCount)
            params.set('limit', String(Math.min(100, refreshCount - episodes.length)));
          page = await api<EpisodePage>(`/podcasts/${encodeURIComponent(id)}/episodes?${params}`, {
            signal: request.signal,
          });
          if (request.signal.aborted) return;
          episodes.push(...page.episodes);
          if (page.next_cursor) params.set('after', page.next_cursor);
        } while (page.next_cursor && refreshCount && episodes.length < refreshCount);
        setSelectedDetail((old) => ({
          ...page,
          episodes: after && old ? [...old.episodes, ...episodes] : episodes,
        }));
        setSelectedPodcast(page.podcast);
        setPodcasts((items) => items.map((item) => (item.id === id ? page.podcast : item)));
        setDetailError(null);
      } catch (error) {
        if (request.signal.aborted) return;
        const failure = loadError(
          error,
          t('podcasts.loadEpisodeFailed'),
          t('podcasts.accessDenied'),
        );
        if (error instanceof ApiError && (error.status === 404 || error.status === 403)) {
          setSelectedDetail(null);
          setSelectedPodcast(null);
          setSelectedEpisode(null);
          setDetailError(failure);
        } else if (after) setPageError(failure);
        else if (refreshCount === undefined) setDetailError(failure);
      } finally {
        if (seq === detailRequestSeqRef.current) {
          setAppending(false);
          setDetailLoading(false);
        }
      }
    },
    [cancelDetail, episodeQuery, t],
  );

  const route = new URLSearchParams(location.search);
  useRestoreScroll(
    restoreScroll,
    !loading &&
      (!route.has('show') || !!selectedDetail) &&
      (!route.has('publisher') || !!publisherView),
  );

  const loadedEpisodes = useRef('');
  const openEpisodes = useEffectEvent((id: string) => {
    const query = id + '?' + episodeQuery;
    const retained = loadedEpisodes.current === query && selectedDetail?.podcast.id === id;
    loadedEpisodes.current = query;
    if (!retained) setSelection(null);
    void loadDetail(
      id,
      undefined,
      retained ? selectedDetail.episodes.length || undefined : undefined,
    );
  });
  useEffect(() => {
    if (detailTarget) openEpisodes(detailTarget);
    return cancelDetail;
  }, [detailTarget, loadDetail, cancelDetail]);

  const refreshEpisodes = useEffectEvent(() => {
    if (detailTarget && selectedDetail && !detailLoading && !detailError) {
      void loadDetail(detailTarget, undefined, selectedDetail.episodes.length);
    }
  });

  useEffect(() => {
    const button = loadMoreButton.current;
    if (!button || !detailTarget || !nextCursor || pageError || appending || detailLoading) return;
    const observer = new IntersectionObserver(
      ([entry]) => {
        if (entry.isIntersecting) void loadDetail(detailTarget, nextCursor);
      },
      { rootMargin: '640px 0px' },
    );
    observer.observe(button);
    return () => observer.disconnect();
  }, [detailTarget, nextCursor, pageError, appending, detailLoading, loadDetail]);

  const favoritesPending = useRef(false);
  useEffect(() => {
    if (filterMode === 'favorited' && favoritesPending.current && favorites.pending.size === 0)
      refreshEpisodes();
    favoritesPending.current = favorites.pending.size > 0;
  }, [filterMode, favorites.pending]);

  const updateProgress = useEffectEvent((progress: EpisodeProgress) => {
    if (!selectedDetail) return;
    const previous =
      displayedEpisodes.find((ep) => ep.id === progress.episode_id) ??
      (nextEpisode?.id === progress.episode_id ? nextEpisode : null);
    if (!previous && currentPodcastId !== detailTarget) return;
    if (
      !previous ||
      previous.completed !== progress.completed ||
      (previous.position_seconds && !progress.position_seconds)
    ) {
      refreshEpisodes();
      return;
    }
    const updated = {
      ...previous,
      position_seconds: progress.position_seconds,
      last_listened_at: progress.updated_at,
    };
    setSelectedDetail(
      (detail) =>
        detail && {
          ...detail,
          episodes: detail.episodes.map((episode) =>
            episode.id === updated.id ? updated : episode,
          ),
          resume_episode:
            !progress.completed && progress.position_seconds ? updated : detail.resume_episode,
        },
    );
  });
  useEffect(() => {
    const updated = (event: Event) =>
      updateProgress((event as CustomEvent<EpisodeProgress>).detail);
    window.addEventListener('wildstring:podcast-progress-updated', updated);
    return () => window.removeEventListener('wildstring:podcast-progress-updated', updated);
  }, []);

  function clearShow() {
    cancelDetail();
    setSelection(null);
    setDetailLoading(false);
    setDetailError(null);
    setDetailTarget(null);
    setSelectedPodcast(null);
    setEditingPublisher(undefined);
    setEditingInfo(false);
    setSelectedDetail(null);
  }

  function clearPublisher() {
    publisherRequest.current?.abort();
    setPublisherView(null);
  }

  function returnToStationList() {
    setShowSearch(false);
    resetWorkspaceDetail('podcasts');
  }

  const openDetail = (podcast: PodcastSummary) => {
    pushWorkspaceDetail({ view: 'podcasts', show: podcast.id });
    if (selectedPodcast?.id !== podcast.id) setSelectedDetail(null);
    setSelectedPodcast(podcast);
    if (detailTarget === podcast.id) return loadDetail(podcast.id);
    setDetailTarget(podcast.id);
  };

  useEffect(() => {
    const restore = () => {
      const params = new URLSearchParams(location.search);
      if (params.has('view') && params.get('view') !== 'podcasts') return;
      const show = params.get('show');
      const publisher = params.get('publisher');
      clearShow();
      if (publisher) void loadPublisher(publisher);
      else clearPublisher();
      setDetailTarget(show);
    };
    // React reconnects effects when a tab becomes visible. Its existing target
    // already has a fresh request above. Clearing it here would cancel that request.
    if (!detailTarget || new URLSearchParams(location.search).get('show') !== detailTarget)
      restore();
    window.addEventListener('popstate', restore);
    window.addEventListener(workspaceLocationChanged, restore);
    return () => {
      cancelDetail();
      publisherRequest.current?.abort();
      window.removeEventListener('popstate', restore);
      window.removeEventListener(workspaceLocationChanged, restore);
    };
    // Restore only when the workspace location changes.
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, []);

  useEffect(() => {
    const id = selectedPodcast?.id;
    if (!id || detailLoading || detailError) return;
    const refresh = () => {
      if (document.visibilityState === 'visible' && Date.now() - lastDetailFetch.current >= 30000)
        refreshEpisodes();
    };
    document.addEventListener('visibilitychange', refresh);
    return () => document.removeEventListener('visibilitychange', refresh);
  }, [selectedPodcast?.id, detailLoading, detailError, loadDetail]);

  async function toggleFollow(podcast: PodcastSummary) {
    if (followBusy) return;
    setFollowBusy(podcast.id);
    try {
      const result = await api<{ followed: boolean }>(
        `/podcasts/${encodeURIComponent(podcast.id)}/follow`,
        {
          method: 'PUT',
          body: JSON.stringify({ followed: !podcast.followed }),
        },
      );
      const update = (item: PodcastSummary) =>
        item.id === podcast.id ? { ...item, followed: result.followed } : item;
      setPodcasts((items) => items.map(update));
      setSelectedPodcast((item) => item && update(item));
      setSelectedDetail((item) => item && { ...item, podcast: update(item.podcast) });
      setPublisherView((value) => value && { ...value, podcasts: value.podcasts.map(update) });
      invalidatePodcastDiscoverCache();
      if (result.followed && !browse) void loadPodcasts(true);
      showNotice(result.followed ? t('podcasts.followed') : t('podcasts.unfollowed'));
    } catch (reason) {
      showNotice(reason instanceof Error ? reason.message : t('podcasts.followSaveFailed'));
    } finally {
      setFollowBusy(null);
    }
  }

  async function loadPublisher(id: string) {
    publisherRequest.current?.abort();
    const request = new AbortController();
    publisherRequest.current = request;
    setPublisherView((current) => (current?.publisher.id === id ? current : null));
    try {
      const detail = await api<PublisherDetail>(`/podcasts/publishers/${encodeURIComponent(id)}`, {
        signal: request.signal,
      });
      if (!request.signal.aborted) setPublisherView(detail);
    } catch (reason) {
      if (!request.signal.aborted)
        showNotice(
          reason instanceof Error ? reason.message : t('podcasts.publisherShowsLoadFailed'),
        );
    }
  }

  const openPublisher = (publisher: PodcastPublisher) => {
    pushWorkspaceDetail({ view: 'podcasts', show: '', publisher: publisher.id });
    clearShow();
    void loadPublisher(publisher.id);
  };

  const showSaved = (detail: PodcastDetail) => {
    setEditingInfo(false);
    setEditingPublisher(undefined);
    setSelectedPodcast(detail.podcast);
    setSelectedDetail((old) => old && { ...old, podcast: detail.podcast });
    setPodcasts((items) =>
      items.map((item) => (item.id === detail.podcast.id ? detail.podcast : item)),
    );
    setPublisherView((view) => {
      if (!view) return null;
      const shows = view.podcasts
        .map((item) => (item.id === detail.podcast.id ? detail.podcast : item))
        .filter((item) => item.publisher?.id === view.publisher.id);
      return {
        ...view,
        podcasts: shows,
        publisher: { ...view.publisher, podcast_count: shows.length },
      };
    });
    void loadPodcasts(true);
    showNotice(t(editingInfo ? 'podcasts.infoSaved' : 'podcasts.publisherSaved'));
  };

  const handleRefreshPodcast = async ({ id, libraries }: PodcastSummary) => {
    const library = editableLibrary(libraries, true);
    if (!library) return;
    const inDetail = selectedPodcast?.id === id;
    if (inDetail) cancelDetail();
    const seq = detailRequestSeqRef.current;
    try {
      if (inDetail) setDetailLoading(true);
      const { podcast } = await api<PodcastDetail>(
        `/podcasts/${encodeURIComponent(id)}/refresh` + libraryQuery(library.id),
        { method: 'POST' },
      );
      const update = (show: PodcastSummary) => (show.id === id ? podcast : show);
      setPodcasts((items) => items.map(update));
      setPublisherView((view) => view && { ...view, podcasts: view.podcasts.map(update) });
      clearCoverStatus(podcast.cover_url);
      if (inDetail && seq === detailRequestSeqRef.current) {
        await loadDetail(id);
      }
      showNotice(t('podcasts.refreshDone'));
    } catch (e) {
      showNotice(e instanceof Error ? e.message : t('podcasts.refreshFailed'));
    } finally {
      if (inDetail && seq === detailRequestSeqRef.current) setDetailLoading(false);
    }
  };

  const openById = useCallback(
    (id: string) => {
      setShowSearch(false);
      if (detailTarget === id) return loadDetail(id);
      setSelection(null);
      setSelectedPodcast(null);
      setSelectedDetail(null);
      setDetailTarget(id);
    },
    [detailTarget, loadDetail],
  );

  useEffect(() => {
    if (!focusPodcastId) return;
    clearPublisher();
    setShowSearch(false);
    pushWorkspaceDetail({ view: 'podcasts', show: focusPodcastId, publisher: '' });
    void openById(focusPodcastId);
    onFocusHandled?.();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [focusPodcastId, openById]);

  const handleOpenSettings = (p: PodcastSummary, e?: React.MouseEvent) => {
    if (e) e.stopPropagation();
    if (!p.can_manage) return;
    setStorageInfo(null);
    setStorageError(null);
    setStorageNotice(null);
    setSettingsError(null);
    setSettingsPodcast(p);
    setSlowDownload(Boolean(p.slow_download));
    setMaxRetries(p.max_retries ?? 3);
    setRetryBackoffBase(p.retry_backoff_base ?? 5);
  };

  const handleCopyPath = async (path: string) => {
    const copied = await copyTextToClipboard(path);
    setStorageNotice(t(copied ? 'podcasts.pathCopied' : 'podcasts.copyFailed'));
  };

  const loadPlaybackSettings = async () => {
    try {
      setPlaybackSettingsError(null);
      setPlaybackSettings(await api<PodcastPlaybackSettings>('/podcasts/playback-settings'));
    } catch {
      // Older servers simply omit this optional client setting.
    }
  };

  const savePlaybackSettings = async () => {
    if (!playbackSettings) return;
    try {
      setSavingPlaybackSettings(true);
      setPlaybackSettingsError(null);
      const updated = await api<PodcastPlaybackSettings>('/podcasts/playback-settings', {
        method: 'PUT',
        body: JSON.stringify({
          version: playbackSettings.version,
          auto_cache_current: playbackSettings.auto_cache_current,
          prefetch_next: playbackSettings.prefetch_next,
          network_policy: playbackSettings.network_policy,
        }),
      });
      setPlaybackSettings(updated);
      setShowPlaybackSettings(false);
      showNotice(t('podcasts.playbackSettingsSaved'));
    } catch (err) {
      setPlaybackSettingsError(
        err instanceof Error ? err.message : t('podcasts.playbackSettingsSaveFailed'),
      );
    } finally {
      setSavingPlaybackSettings(false);
    }
  };

  const handleSaveSettings = async () => {
    if (!settingsPodcast) return;
    const library = editableLibrary(settingsPodcast.libraries, true);
    if (!library) return;
    try {
      setSavingSettings(true);
      setSettingsError(null);
      const updated = await api<PodcastDetail>(
        `/podcasts/${encodeURIComponent(settingsPodcast.id)}/settings` + libraryQuery(library.id),
        {
          method: 'PUT',
          body: JSON.stringify({
            slow_download: slowDownload,
            max_retries: maxRetries,
            retry_backoff_base: retryBackoffBase,
          }),
        },
      );
      showNotice(t('podcasts.serverSettingsSaved', { title: updated.podcast.title }));
      if (selectedPodcast?.id === updated.podcast.id) {
        setSelectedPodcast(updated.podcast);
        setSelectedDetail((old) => old && { ...old, podcast: updated.podcast });
      }
      setPodcasts((items) =>
        items.map((item) => (item.id === updated.podcast.id ? updated.podcast : item)),
      );
      setSettingsPodcast(null);
      await loadPodcasts(true);
    } catch (err) {
      setSettingsError(err instanceof Error ? err.message : t('podcasts.settingsSaveFailed'));
    } finally {
      setSavingSettings(false);
    }
  };

  const handleCleanDownloads = async (targetPodcast?: PodcastSummary) => {
    const podcast = targetPodcast || settingsPodcast;
    if (!owner || !podcast) return;
    const returnToSettings = !targetPodcast && settingsPodcast?.id === podcast.id;
    try {
      setCleaningDownloads(true);
      setSettingsError(null);
      setStorageNotice(null);
      const preview = await api<Cleanup>('/podcasts/resources/cleanup', {
        method: 'POST',
        body: JSON.stringify({ dry_run: true, podcast_id: podcast.id }),
      });
      if (returnToSettings) {
        setSettingsPodcast(null);
      }
      setCleanupState({ podcast, preview, returnToSettings });
    } catch (err) {
      const message = err instanceof Error ? err.message : t('podcasts.cleanFailed');
      if (returnToSettings) setSettingsError(message);
      else showNotice(message);
    } finally {
      setCleaningDownloads(false);
    }
  };

  const confirmCleanDownloads = async () => {
    if (!owner || !cleanupState) return;
    const { podcast, returnToSettings } = cleanupState;
    try {
      setCleaningDownloads(true);
      const res = await api<{ deleted_count: number; freed_bytes: number }>(
        `/podcasts/${encodeURIComponent(podcast.id)}/clean-downloads`,
        { method: 'POST' },
      );
      const message = t('podcasts.cleanedFreed', {
        count: res.deleted_count,
        size: (res.freed_bytes / 1024 / 1024).toFixed(1),
      });
      setCleanupState(null);
      if (returnToSettings) {
        setSettingsPodcast(podcast);
        setStorageNotice(message);
      } else {
        showNotice(message);
      }
      const info = await api<PodcastStorageInfo>(
        `/podcasts/${encodeURIComponent(podcast.id)}/storage`,
      );
      setStorageInfo(info);
      await loadPodcasts();
      if (selectedPodcast?.id === podcast.id) {
        await openDetail(podcast);
      }
    } catch (err) {
      const message = err instanceof Error ? err.message : t('podcasts.cleanFailed');
      setCleanupState(null);
      if (returnToSettings) {
        setSettingsPodcast(podcast);
        setSettingsError(message);
      } else {
        showNotice(message);
      }
    } finally {
      setCleaningDownloads(false);
    }
  };

  const queuePath = owner
    ? '/podcasts/downloads/queue'
    : selectedPodcast?.can_manage
      ? '/podcasts/downloads/queue?podcast_id=' + encodeURIComponent(selectedPodcast.id)
      : '/podcasts/downloads/mine';
  const fetchQueue = useVisiblePoll(
    queuePath,
    queueInfo?.total_pending ? 3000 : 10000,
    async (signal) => {
      try {
        const q = await api<DownloadQueueInfo>(queuePath, { signal });
        if (!signal.aborted) setQueueInfo(q);
      } catch (cause) {
        // Keep the last snapshot on transport errors, but never after losing access.
        if (!signal.aborted && cause instanceof ApiError && [403, 404].includes(cause.status))
          setQueueInfo(null);
      }
    },
    // Personal saves and playback caches can change outside the managed queue.
    owner || canManageShow ? 'podcast_download.updated' : undefined,
  );

  const handleDownloadAll = async (p: PodcastSummary) => {
    try {
      showNotice(t('podcasts.queueingAll', { title: p.title }));
      const res = await api<{ queued_episodes: number; message: string }>(
        `/podcasts/${encodeURIComponent(p.id)}/download-all`,
        { method: 'POST' },
      );
      showNotice(res.message);
      fetchQueue();
      if (selectedPodcast?.id === p.id) {
        await openDetail(p);
      }
    } catch (err) {
      showNotice(err instanceof Error ? err.message : t('podcasts.downloadAllFailed'));
    }
  };

  const handleDownloadSingleEpisode = async (
    ep: PodcastEpisode,
    e?: React.MouseEvent,
    forceSave = false,
  ) => {
    e?.stopPropagation();
    const seq = detailRequestSeqRef.current;
    try {
      const saved = forceSave ? true : !ep.resource_saved;
      const result = await api<{ saved: boolean; reused?: boolean }>(
        `/podcasts/episodes/${encodeURIComponent(ep.id)}/download`,
        { method: saved ? 'POST' : 'DELETE' },
      );
      const patch = (item: PodcastEpisode): PodcastEpisode =>
        item.id === ep.id
          ? {
              ...item,
              resource_saved: result.saved,
              ...(saved ? { download_status: result.reused ? 'downloaded' : 'downloading' } : {}),
            }
          : item;
      setSelectedDetail((detail) => detail && { ...detail, episodes: detail.episodes.map(patch) });
      setSelectedEpisode((item) => item && patch(item));
      if (
        selectedDetail &&
        selectedPodcast?.id === ep.podcast_id &&
        seq === detailRequestSeqRef.current
      ) {
        void loadDetail(ep.podcast_id, undefined, selectedDetail.episodes.length);
      }
      fetchQueue();
      showNotice(
        !saved
          ? t('podcasts.unsavedNotice')
          : result.reused
            ? t('podcasts.reusedNotice')
            : t('podcasts.savedPreparing'),
      );
    } catch (err) {
      showNotice(err instanceof Error ? err.message : t('podcasts.saveEpisodeFailed'));
    }
  };

  const closeSubscribe = () => {
    setExploring(false);
    setShowSearch(false);
  };

  const openFromSearch = async (podcastId: string) => {
    closeSubscribe();
    pushWorkspaceDetail({ view: 'podcasts', show: podcastId });
    await openById(podcastId);
  };

  const handleSubscribed = async (podcastId: string, title: string) => {
    showNotice(t('podcasts.followedByTitle', { title: title }));
    await loadPodcasts();
    await openFromSearch(podcastId);
  };

  const playEpisode = (ep: PodcastEpisode, podcast: PodcastSummary, restart = false) => {
    const trackId = `podcast_ep_${ep.id}`;
    if (podcast.cover_url) {
      rememberPodcastCover(trackId, podcast.cover_url);
    }
    const track = podcastEpisodeToTrack(ep, podcast);
    track.podcast_list_order =
      sortField === 'pub_date' || sortField === 'episode_number' ? sortOrder : 'desc';
    onPlayTrack(track, restart);
  };

  const queueEpisode = (ep: PodcastEpisode, podcast: PodcastSummary, next: boolean) => {
    const track = podcastEpisodeToTrack(ep, podcast);
    track.podcast_list_order =
      sortField === 'pub_date' || sortField === 'episode_number' ? sortOrder : 'desc';
    onQueueTrack(track, next);
    showNotice(next ? t('podcasts.playNextQueued') : t('podcasts.addedToQueue'));
  };

  const toggleEpisodeCompleted = async (ep: PodcastEpisode) => {
    const nextCompleted = !ep.completed;
    try {
      await setEpisodeCompleted(userId, ep.id, ep.duration_seconds, nextCompleted);
      showNotice(nextCompleted ? t('podcasts.markedCompleted') : t('podcasts.markedUnplayed'));
    } catch {
      showNotice(t('podcasts.progressUpdateFailed'));
    }
  };

  useEffect(() => {
    setPodcasts([]);
    void loadPodcasts();
    return () => listRequest.current?.abort();
  }, [listPath, displayScope]);

  useEffect(() => {
    void loadPlaybackSettings();
  }, []);

  useEffect(() => {
    if (!target || showSearch || selectedPodcast) return;
    const timer = window.setTimeout(() => {
      prefetchPodcastDiscover(target.id);
    }, 800);
    return () => window.clearTimeout(timer);
  }, [showSearch, selectedPodcast, target]);

  const showingDetail = Boolean(selectedPodcast || detailTarget);
  const detailFailure = detailError && detailTarget && (
    <div className="podcasts-empty" role="alert">
      <p>{detailError.message}</p>
      {!detailError.forbidden && (
        <button type="button" onClick={() => void loadDetail(detailTarget)}>
          {t('podcasts.retry')}
        </button>
      )}
    </div>
  );

  const actions = (
    <ControlRow size="md" className="podcasts-actions">
      {!showingDetail && !publisherView && !showSearch && currentLibrary?.role === 'manager' && (
        <button
          type="button"
          className="podcasts-action-btn"
          disabled={syncing || loading}
          aria-label={t(
            syncing
              ? 'podcastProgrammesAdmin.refreshing'
              : 'podcastProgrammesAdmin.refreshActiveShows',
          )}
          title={t('podcasts.syncLibrary', { name: currentLibrary.name })}
          onClick={async () => {
            const list = listRequest.current;
            setSyncing(true);
            try {
              const result = await syncPodcastLibrary(currentLibrary.id);
              showNotice(result.message);
              if (!list?.signal.aborted) {
                setCoverStatus({});
                void loadPodcasts(true);
              }
            } catch (reason) {
              showNotice(
                reason instanceof Error
                  ? reason.message
                  : t('podcastProgrammesAdmin.refreshAllFailed'),
              );
            } finally {
              setSyncing(false);
            }
          }}
        >
          <Icon name="refresh" />
          <span className="podcasts-refresh-label">
            <ActionLabel
              active={syncing}
              label={t('podcastProgrammesAdmin.refreshActiveShows')}
              alternate={t('podcastProgrammesAdmin.refreshing')}
            />
          </span>
        </button>
      )}
      {!showingDetail && queuedSet.size > 0 && (
        <button
          type="button"
          className="podcasts-action-btn podcasts-queue-play"
          aria-label={
            startingQueue
              ? t('podcastInbox.preparing')
              : t('podcasts.playQueueBtn', { count: queuedSet.size })
          }
          disabled={startingQueue}
          aria-busy={startingQueue}
          onClick={async () => {
            setStartingQueue(true);
            try {
              const result = await onPlayQueue();
              if (result === 'empty') showNotice(t('podcastInbox.noPlayableEpisodes'));
              if (result === 'failed') showNotice(t('podcastInbox.queueReadFailed'));
            } finally {
              setStartingQueue(false);
            }
          }}
          title={t('podcasts.playQueueTitle')}
        >
          <span className="podcasts-queue-count tnum" aria-hidden="true">
            <Icon name="play" />
            {queuedSet.size}
          </span>
          <ActionLabel
            active={startingQueue}
            label={t('podcasts.playQueueBtn', { count: queuedSet.size })}
            alternate={t('podcastInbox.preparing')}
          />
        </button>
      )}
      <button
        type="button"
        className="podcasts-action-btn"
        onClick={() => setShowInbox(true)}
        title={t('podcasts.inboxTitle')}
      >
        {t('podcasts.inbox')}
      </button>
      <Menu.Root modal={false}>
        <Menu.Trigger
          ref={moreActions}
          className="podcasts-action-btn podcasts-more-trigger"
          aria-label={t('podcasts.moreActions')}
          title={t('podcasts.moreMenuTitle')}
        >
          <Icon name="more" />
        </Menu.Trigger>
        <Menu.Portal>
          <MenuSurface sideOffset={6} aria-label={t('podcasts.moreActions')}>
            <Menu.Item
              nativeButton
              render={<button type="button" />}
              title={t('podcasts.autoCacheTitle')}
              onClick={() => {
                setPlaybackSettingsError(null);
                setShowPlaybackSettings(true);
              }}
            >
              {t('podcasts.playbackCache')}
            </Menu.Item>
            {selectedPodcast && canEditShow && (
              <Menu.Item
                nativeButton
                render={<button type="button" />}
                onClick={() => {
                  moreActions.current?.focus({ preventScroll: true });
                  setEditingPublisher(selectedPodcast.id);
                }}
              >
                {t('podcastPublishers.setPublisher')}
              </Menu.Item>
            )}
            {!showingDetail && (
              <Menu.Item
                render={<a href={OPML_EXPORT_URL} download="wildstring-podcasts.opml" />}
                title={t('podcasts.opmlExportTitle')}
              >
                {t('podcasts.exportOpml')}
              </Menu.Item>
            )}
          </MenuSurface>
        </Menu.Portal>
      </Menu.Root>
    </ControlRow>
  );
  const overview = !showingDetail && !publisherView;
  return (
    <BrowseShell
      className={`podcasts-page${publisherView && !showingDetail ? ' podcast-publisher-page' : ''}`}
    >
      <PageHeader
        className="podcasts-header"
        search={
          overview &&
          !showSearch && (
            <Input
              className="podcast-filter"
              type="search"
              aria-label={t('podcasts.findShows')}
              placeholder={t('podcasts.findShows')}
              value={showFilter}
              onChange={(e) => setShowFilter(e.target.value)}
            />
          )
        }
        action={
          overview ? (
            <ControlRow>
              {' '}
              {!showingDetail && showSearch && target && (
                <button
                  type="button"
                  className="podcasts-action-btn"
                  onClick={() => setShowOpmlImport(true)}
                  title={t('podcasts.opmlImportTitle')}
                >
                  {t('podcasts.importOpml')}
                </button>
              )}
              {!showingDetail && !publisherView && !showSearch && target && (
                <button
                  type="button"
                  className="podcasts-action-btn primary"
                  onClick={() => {
                    setExploring(false);
                    setShowSearch(true);
                  }}
                >
                  {t('podcasts.addShow')}
                </button>
              )}
            </ControlRow>
          ) : (
            actions
          )
        }
      >
        <div className="podcasts-header-title">
          {showingDetail || publisherView ? (
            <button
              type="button"
              className="podcast-back-btn"
              onClick={() => {
                if (showingDetail && publisherView) openPublisher(publisherView.publisher);
                else returnToStationList();
                void loadPodcasts();
              }}
            >
              {showingDetail && publisherView
                ? t('podcasts.backToPublisher', { name: publisherView.publisher.name })
                : t('podcasts.backToStationList')}
            </button>
          ) : (
            <h1>{t('podcasts.title')}</h1>
          )}
          {!showingDetail && publisherView && (
            <>
              <h2>{publisherView.publisher.name}</h2>
              <p className="publisher-help">
                {t('podcasts.publisherCount', { count: visiblePodcasts.length })}
              </p>
            </>
          )}
        </div>
      </PageHeader>
      {!showingDetail && !publisherView && sharingFeedback}
      {!showingDetail && !publisherView && (
        <ControlStrip
          className="podcast-browse"
          filters={
            <>
              {showSearch && target ? (
                <PodcastLibraryPicker
                  libraries={targets}
                  label={t('podcasts.destination')}
                  selected={target.id}
                  change={setTargetId}
                />
              ) : (
                browse &&
                displayed.length > 1 && (
                  <PodcastLibraryPicker
                    libraries={displayed}
                    label={t('podcasts.filterLibrary')}
                    all={t('podcasts.allLibraries')}
                    selected={filter?.id ?? ''}
                    change={(id) => {
                      setLibraryId(id);
                      setTargetId(id);
                    }}
                  />
                )
              )}
              {actions}
            </>
          }
        >
          <SegmentedControl
            className="podcast-catalog-tabs"
            label={t('podcasts.catalogTabsLabel')}
            value={showSearch && target ? 'discoverPodcasts' : browse ? 'library' : 'myFollows'}
            items={(['myFollows', 'library', 'discoverPodcasts'] as const)
              .filter((tab) => tab !== 'discoverPodcasts' || target)
              .map((value) => ({ value, label: t('podcasts.' + value) }))}
            onValueChange={(tab) => {
              setShowFilter('');
              if (tab === 'discoverPodcasts') {
                setExploring(true);
                setShowSearch(true);
              } else {
                closeSubscribe();
                setBrowse(tab === 'library');
              }
            }}
          />
        </ControlStrip>
      )}

      {detailTarget && !selectedPodcast ? (
        detailFailure || (
          <LoadingPlaceholder className="podcasts-loading" role="status">
            {t('podcasts.loadingEpisodes')}
          </LoadingPlaceholder>
        )
      ) : showSearch && target && !selectedPodcast && !publisherView ? (
        <PodcastSearchPage
          target={target}
          onPending={() => {
            showNotice(t('sharing.submitted', { name: target.name }));
            closeSubscribe();
          }}
          initialExplore={exploring}
          onSubscribed={handleSubscribed}
          onOpen={openFromSearch}
        />
      ) : selectedPodcast ? (
        <TwoPaneSplitShell
          className="podcast-detail-view"
          sidebar={
            <DetailHeroShell
              artworkId={selectedPodcast.id}
              ref={showHeader}
              className="podcast-meta-card"
            >
              <div className="podcast-meta-cover" aria-hidden="true">
                <PodcastCover entityId={selectedPodcast.id} src={selectedPodcast.cover_url} />
              </div>
              <div className="podcast-meta-info">
                <h1>{selectedPodcast.title}</h1>
                <PodcastByline podcast={selectedPodcast} onOpen={openPublisher} />
                <div className="podcast-meta-stats">
                  {t('podcasts.totalEpisodes', { count: selectedPodcast.total_episodes })}
                  {selectedPodcast.unplayed_episodes > 0 && (
                    <>
                      <span aria-hidden="true">·</span>
                      <span className="podcast-available">
                        {t('podcasts.availableEpisodes', {
                          count: selectedPodcast.unplayed_episodes,
                        })}
                      </span>
                    </>
                  )}
                </div>
              </div>
              <RowMenu
                className="podcast-meta-actions"
                label={selectedPodcast.title}
                actions={[
                  {
                    label: t('podcasts.shareShow'),
                    icon: 'podcast',
                    run: async () => {
                      const url = new URL('/', location.origin);
                      url.searchParams.set('view', 'podcasts');
                      url.searchParams.set('show', selectedPodcast.id);
                      const copied = await copyTextToClipboard(url.href);
                      showNotice(t(copied ? 'podcasts.showLinkCopied' : 'podcasts.copyLinkFailed'));
                    },
                  },
                  ...(canEditShow
                    ? [
                        {
                          label: t('podcasts.editInfo'),
                          icon: 'edit' as const,
                          run: () => {
                            showHeader.current
                              ?.querySelector<HTMLButtonElement>('.row-menu-trigger')
                              ?.focus({ preventScroll: true });
                            setEditingInfo(true);
                          },
                        },
                      ]
                    : []),
                  ...(canManageShow
                    ? [
                        {
                          label: detailLoading ? t('podcasts.syncing') : t('podcasts.syncNow'),
                          icon: 'refresh' as const,
                          disabled: detailLoading,
                          run: () => void handleRefreshPodcast(selectedPodcast),
                        },
                        {
                          label: t('podcasts.storageSettings'),
                          icon: 'settings' as const,
                          run: () => handleOpenSettings(selectedPodcast),
                        },
                      ]
                    : []),
                  ...(selectedPodcast.followed
                    ? [
                        {
                          label: t('podcasts.unfollow'),
                          icon: 'remove' as const,
                          danger: true,
                          disabled: followBusy === selectedPodcast.id,
                          run: () => void toggleFollow(selectedPodcast),
                        },
                      ]
                    : []),
                ]}
              >
                {nextEpisode && (
                  <button
                    type="button"
                    className="podcast-show-play"
                    title={nextEpisode.title}
                    onClick={() => playEpisode(nextEpisode, selectedPodcast)}
                  >
                    <Icon name="play" />
                    {!nextEpisode.completed && nextEpisode.position_seconds > 0
                      ? t('podcasts.continueListening')
                      : t('podcasts.playLatest')}
                  </button>
                )}
                {selectedPodcast.followed ? (
                  <PodcastFollowMenu
                    key={selectedPodcast.id}
                    showId={selectedPodcast.id}
                    onAutoDownload={() => setPersonalDownload(selectedPodcast)}
                  />
                ) : (
                  <button
                    type="button"
                    className="podcast-follow-btn"
                    disabled={followBusy === selectedPodcast.id}
                    onClick={() => void toggleFollow(selectedPodcast)}
                  >
                    {t('podcasts.follow')}
                  </button>
                )}
                <button type="button" onClick={() => setPeopleShow(selectedPodcast.id)}>
                  <Icon name="artist" />
                  {t(canEditShow ? 'podcastPeople.directory' : 'podcastGlossary.search')}
                </button>
              </RowMenu>
              {canEditShow && editingInfo && (
                <PodcastInfoEditor
                  podcast={selectedPodcast}
                  onClose={() => setEditingInfo(false)}
                  onSaved={showSaved}
                />
              )}
              {canEditShow && editingPublisher === selectedPodcast.id && (
                <PublisherEditor
                  podcast={selectedPodcast}
                  onClose={() => setEditingPublisher(undefined)}
                  onSaved={showSaved}
                />
              )}
              {peopleShow === selectedPodcast.id && (
                <ShowPeople
                  podcastId={peopleShow}
                  title={selectedPodcast.title}
                  canEdit={canEditShow}
                  onPlaySegment={onPlaySegment}
                  onClose={() => setPeopleShow(undefined)}
                />
              )}
              {selectedPodcast.description && (
                <ShowDescription key={selectedPodcast.id} text={selectedPodcast.description} />
              )}
            </DetailHeroShell>
          }
        >
          <div className="podcast-episodes-section">
            {detailFailure}
            <div className="podcast-episodes-header">
              <h4>
                {t('podcasts.episodesTitle')}
                {selectedDetail && !detailLoading && !detailError && (
                  <span
                    style={{
                      fontSize: '0.85rem',
                      color: 'var(--muted)',
                      fontWeight: 'normal',
                    }}
                  >
                    ({selectedDetail.total}
                    {selectedDetail.total !== selectedPodcast.total_episodes &&
                      ` / ${selectedPodcast.total_episodes}`}
                    )
                  </span>
                )}
              </h4>

              <ControlRow className="podcast-toolbar">
                <input
                  type="text"
                  className="podcast-search-input"
                  aria-label={t('podcasts.searchEpisodesPlaceholder')}
                  placeholder={t('podcasts.searchEpisodesPlaceholder')}
                  value={searchQuery}
                  onChange={(e) => {
                    setSelection(null);
                    setSearchQuery(e.target.value);
                  }}
                />

                <ControlRow
                  className="podcast-sort-control"
                  role="group"
                  aria-label={t('podcasts.sortGroupLabel')}
                >
                  <Select
                    className="podcast-select"
                    value={sortField}
                    onValueChange={(selectedValue) =>
                      setSortField(selectedValue as typeof sortField)
                    }
                    aria-label={t('podcasts.sortBy')}
                    title={t('podcasts.sortByTitle')}
                    items={[
                      { value: 'pub_date', label: t('podcasts.sortPubDate') },
                      { value: 'episode_number', label: t('podcasts.sortEpisodeNumber') },
                      { value: 'duration', label: t('podcasts.sortDuration') },
                      { value: 'title', label: t('podcasts.sortTitle') },
                    ]}
                  />
                  <button
                    type="button"
                    className="podcast-sort-direction"
                    onClick={() => setSortOrder(sortOrder === 'desc' ? 'asc' : 'desc')}
                    aria-label={t('podcasts.sortDirectionAria', {
                      current: currentSortOrderLabel,
                      next: nextSortOrderLabel,
                    })}
                    title={t('podcasts.sortDirectionTitle', {
                      current: currentSortOrderLabel,
                      next: nextSortOrderLabel,
                    })}
                  >
                    <span aria-hidden="true">
                      <Icon name={sortOrder === 'desc' ? 'down' : 'up'} />
                    </span>
                  </button>
                </ControlRow>

                <div
                  className="episode-filters"
                  role="group"
                  aria-label={t('podcasts.filterEpisodes')}
                >
                  <button
                    type="button"
                    aria-pressed={filterMode === 'all'}
                    className={`podcast-toolbar-btn ${filterMode === 'all' ? 'active' : ''}`}
                    onClick={() => setFilterMode('all')}
                    title={t('podcasts.filterAllTitle')}
                  >
                    {t('podcasts.filterAll')}
                  </button>
                  <button
                    type="button"
                    aria-pressed={filterMode === 'unplayed'}
                    className={`podcast-toolbar-btn ${filterMode === 'unplayed' ? 'active' : ''}`}
                    onClick={() => setFilterMode(filterMode === 'unplayed' ? 'all' : 'unplayed')}
                    title={t('podcasts.filterUnplayedTitle')}
                  >
                    <Icon name="history" /> {t('podcasts.filterUnplayed')}
                  </button>
                  <button
                    type="button"
                    aria-pressed={filterMode === 'favorited'}
                    className={`podcast-toolbar-btn ${filterMode === 'favorited' ? 'active' : ''}`}
                    onClick={() => setFilterMode(filterMode === 'favorited' ? 'all' : 'favorited')}
                    title={t('podcasts.filterFavoritedTitle')}
                  >
                    <Icon name="heart" /> {t('podcasts.filterFavorited')}
                  </button>
                </div>
              </ControlRow>
            </div>

            <div className="episode-scope-row">
              <div
                className="podcast-episode-scope"
                role="group"
                aria-label={t('podcasts.scopeGroupLabel')}
              >
                <button
                  type="button"
                  aria-pressed={episodeScope === 'saved'}
                  onClick={() => changeEpisodeScope('saved')}
                >
                  {t('podcasts.myDownloads')} <span>{personalDownloadCount ?? '—'}</span>
                </button>
                <button
                  type="button"
                  aria-pressed={episodeScope === 'downloaded'}
                  onClick={() => changeEpisodeScope('downloaded')}
                  title={t('podcasts.serverDownloadsTitle')}
                >
                  {t('podcasts.serverDownloads')} <span>{downloadedCount}</span>
                </button>
                <button
                  type="button"
                  aria-pressed={episodeScope === 'all'}
                  onClick={() => changeEpisodeScope('all')}
                >
                  {t('podcasts.allEpisodes')} <span>{selectedPodcast.total_episodes}</span>
                </button>
              </div>

              {!selection && (
                <ControlRow className="episode-scope-actions">
                  {canManageShow && (
                    <button
                      type="button"
                      className="podcast-toolbar-btn"
                      aria-expanded={monitor === selectedPodcast.id}
                      onClick={() =>
                        setMonitor(monitor === selectedPodcast.id ? undefined : selectedPodcast.id)
                      }
                    >
                      {t('compute.batches')}
                    </button>
                  )}
                  <button
                    type="button"
                    ref={selectButton}
                    className="podcast-toolbar-btn"
                    disabled={
                      detailLoading ||
                      !!detailError ||
                      !selectedDetail?.total ||
                      searchQuery.trim() !== searchTerm
                    }
                    onClick={() => setSelection({ ids: new Set(), locked: true })}
                  >
                    <Icon name="select" />
                    {t('episodeBatch.select')}
                  </button>
                </ControlRow>
              )}
            </div>
            {canManageShow && !selection && monitor === selectedPodcast.id && (
              <BatchMonitor key={monitor} podcastId={monitor} />
            )}
            {selection && (
              <EpisodeBatchBar
                key={selectedPodcast.id + episodeQuery}
                podcastId={selectedPodcast.id}
                userId={userId}
                canTranscribe={canManageShow}
                query={episodeQuery}
                selection={selection}
                setSelection={setSelection}
                onExit={exitSelection}
                favorites={favorites}
                onNotice={showNotice}
                onRefresh={(downloads) => {
                  void loadDetail(selectedPodcast.id, undefined, displayedEpisodes.length);
                  if (downloads) fetchQueue();
                }}
              />
            )}
            {episodeScope === 'saved' && (
              <p className="download-records-note">{t('podcasts.savedScopeNote')}</p>
            )}

            {detailError ? null : detailLoading ? (
              <LoadingPlaceholder className="podcasts-loading" role="status">
                {t('podcasts.loadingEpisodes')}
              </LoadingPlaceholder>
            ) : displayedEpisodes.length === 0 ? (
              <div className="podcasts-empty">
                {episodeScope === 'saved' && personalDownloadCount === 0 ? (
                  <>
                    <p>{t('podcasts.emptyMyDownloads')}</p>
                    <p>{t('podcasts.emptyMyDownloadsHint')}</p>
                    <button
                      type="button"
                      className="podcasts-action-btn"
                      onClick={() => changeEpisodeScope('all')}
                    >
                      {t('podcasts.browseAllEpisodes')}
                    </button>
                  </>
                ) : episodeScope === 'downloaded' && downloadedCount === 0 ? (
                  <>
                    <p>{t('podcasts.emptyDownloaded')}</p>
                    <p>{t('podcasts.emptyDownloadedHint')}</p>
                    <button
                      type="button"
                      className="podcasts-action-btn"
                      onClick={() => changeEpisodeScope('all')}
                    >
                      {t('podcasts.browseAllEpisodes')}
                    </button>
                  </>
                ) : selectedPodcast.total_episodes === 0 ? (
                  t('podcasts.noEpisodes')
                ) : (
                  t('podcasts.noMatchingEpisodes')
                )}
              </div>
            ) : (
              <div className="podcast-episodes-list">
                <TrackWindow
                  episodes
                  page={{ items: displayedEpisodes, offset: 0 }}
                  measurements={measurements}
                  listSize={selection ? 'select-episodes' : 'episodes'}
                  discOffsets={noDiscs}
                  renderTrack={(index) => {
                    const ep = displayedEpisodes[index];
                    if (selection) {
                      return (
                        <label className="podcast-episode-row episode-select-row" key={ep.id}>
                          <input
                            type="checkbox"
                            checked={selection.ids.has(ep.id)}
                            disabled={selection.locked}
                            aria-label={ep.title}
                            onChange={(event) => {
                              const ids = new Set(selection.ids);
                              if (event.target.checked) ids.add(ep.id);
                              else ids.delete(ep.id);
                              setSelection({ ids, locked: false });
                            }}
                          />
                          <span className="episode-main-info">
                            <span className="episode-title">{ep.title}</span>
                            <span className="episode-sub-meta">
                              {ep.pub_date && <span>{formatEpisodeDate(ep.pub_date)}</span>}
                              {ep.duration_seconds > 0 && (
                                <span>{formatDuration(ep.duration_seconds)}</span>
                              )}
                              {ep.completed && <span>{t('episodeBatch.completed')}</span>}
                              {ep.resource_saved && <span>{t('episodeBatch.saved')}</span>}
                              {favorites.isFavorite(ep) && (
                                <span>{t('podcasts.filterFavorited')}</span>
                              )}
                            </span>
                            {ep.description && (
                              <span className="episode-desc-snippet">
                                {cleanPodcastDescription(ep.description)}
                              </span>
                            )}
                          </span>
                        </label>
                      );
                    }
                    const isCurrentEpisode = currentEpisodeId === ep.id;
                    const episodePlaying = isCurrentEpisode && isPlayingPodcast;
                    const queued = queuedSet.has(ep.id);
                    const saveLabel = ep.resource_saved
                      ? t('podcasts.savedCancel')
                      : ep.resource_automatic
                        ? t('podcasts.autoSavedManual')
                        : t('podcasts.saveToServer');
                    return (
                      <RowMenu
                        className={`podcast-episode-row${ep.completed ? ' completed' : ''}${isCurrentEpisode ? ' current-episode' : ''}`}
                        key={ep.id}
                        label={ep.title}
                        actions={[
                          {
                            label: t('podcasts.playEpisode'),
                            icon: 'play',
                            run: () => playEpisode(ep, selectedPodcast),
                          },
                          {
                            label: t('podcastProgressDialog.playFromStart'),
                            icon: 'play',
                            run: () => playEpisode(ep, selectedPodcast, true),
                          },
                          {
                            label: t('podcasts.playNext'),
                            icon: 'next',
                            run: () => queueEpisode(ep, selectedPodcast, true),
                          },
                          {
                            label: t('podcasts.addToQueue'),
                            icon: 'queue',
                            run: () => queueEpisode(ep, selectedPodcast, false),
                          },
                          {
                            label: ep.completed
                              ? t('podcasts.markUnplayed')
                              : t('podcasts.markCompleted'),
                            icon: 'select',
                            run: () => {
                              void toggleEpisodeCompleted(ep);
                            },
                          },
                          {
                            label: favorites.isFavorite(ep)
                              ? t('podcasts.unfavorite')
                              : t('podcasts.favorite'),
                            icon: 'heart',
                            disabled: favorites.pending.has(ep.id),
                            run: () => void favorites.toggle(ep.id, favorites.isFavorite(ep)),
                          },
                          {
                            label: ep.resource_saved
                              ? t('podcasts.unsave')
                              : t('podcasts.saveToServer'),
                            icon: 'download',
                            run: () => {
                              void handleDownloadSingleEpisode(ep);
                            },
                          },
                        ]}
                      >
                        <button
                          type="button"
                          className="episode-play-btn"
                          aria-current={isCurrentEpisode ? 'true' : undefined}
                          onClick={() => playEpisode(ep, selectedPodcast)}
                          title={t('podcasts.playEpisodeTitle')}
                          aria-label={t('podcasts.playEpisodeTitle')}
                        >
                          <Icon name="play" />
                        </button>
                        <div className="episode-main-info">
                          <button
                            type="button"
                            className="episode-title episode-title-button"
                            onClick={() => {
                              setShowTranscript(false);
                              setSelectedEpisode(ep);
                            }}
                            title={t('podcasts.episodeDetailsTitle')}
                          >
                            {ep.title}
                          </button>
                          <div className="episode-sub-meta">
                            {ep.pub_date && (
                              <span className="ep-date">{formatEpisodeDate(ep.pub_date)}</span>
                            )}
                            {ep.duration_seconds > 0 && (
                              <span className="ep-duration">
                                {formatDuration(ep.duration_seconds)}
                              </span>
                            )}
                            {episodeScope === 'all' && ep.download_status === 'downloaded' && (
                              <span
                                className="ep-download-badge"
                                title={t('podcasts.serverBadgeTitle')}
                              >
                                {t('podcasts.serverBadge')}
                              </span>
                            )}
                            {(() => {
                              const activeTask = downloads.active.get(ep.id);
                              const queuedTask = downloads.queued.has(ep.id);
                              const failedTask = downloads.failed.get(ep.id);
                              if (activeTask) {
                                const label =
                                  activeTask.status === 'retrying'
                                    ? localizeTaskError(t, activeTask.error)
                                    : `${t('podcasts.preparing')}${
                                        activeTask.progress_pct != null
                                          ? ` ${Math.round(activeTask.progress_pct)}%`
                                          : ''
                                      }${activeTask.speed_human ? ` · ${activeTask.speed_human}` : ''}`;
                                return <span className="ep-download-badge">{label}</span>;
                              }
                              if (
                                queuedTask ||
                                ['downloading', 'queued'].includes(ep.download_status || '')
                              ) {
                                return (
                                  <span className="ep-download-badge">
                                    {t('podcasts.preparing')}
                                  </span>
                                );
                              }
                              if (failedTask || ep.download_status === 'failed') {
                                return (
                                  <>
                                    <span
                                      className="ep-status-tag"
                                      title={localizeTaskError(t, failedTask?.error)}
                                    >
                                      {localizeTaskError(t, failedTask?.error)}
                                    </span>
                                    <button
                                      type="button"
                                      className="ep-download-btn"
                                      onClick={(e) => void handleDownloadSingleEpisode(ep, e, true)}
                                    >
                                      {t('podcastDownloads.retrySingle')}
                                    </button>
                                  </>
                                );
                              }
                              return null;
                            })()}
                            {ep.resource_playback_cached &&
                              !ep.resource_saved &&
                              !ep.resource_automatic && (
                                <span className="ep-status-tag">{t('podcasts.playbackCache')}</span>
                              )}
                            {ep.completed && (
                              <span className="ep-status-tag">{t('podcasts.playedBadge')}</span>
                            )}
                            {!ep.completed && ep.position_seconds > 0 && (
                              <span className="ep-status-tag">
                                {t('podcasts.playedUpTo', {
                                  time: formatDuration(ep.position_seconds),
                                })}
                              </span>
                            )}
                          </div>
                          {ep.description && (
                            <div className="episode-desc-snippet">
                              {cleanPodcastDescription(ep.description)}
                            </div>
                          )}
                        </div>
                        <ControlRow className="episode-row-actions">
                          <button
                            type="button"
                            className="episode-transcript-btn"
                            aria-label={t('podcastStage.transcript')}
                            title={t('podcastStage.transcript')}
                            aria-haspopup="dialog"
                            onClick={() => {
                              setShowTranscript(true);
                              setSelectedEpisode(ep);
                            }}
                          >
                            <Icon name="transcript" />
                          </button>
                          <button
                            type="button"
                            className="episode-save-btn"
                            aria-label={saveLabel}
                            aria-pressed={!!ep.resource_saved}
                            title={
                              ep.resource_saved
                                ? t('podcasts.releaseSaveRef')
                                : ep.resource_automatic
                                  ? saveLabel
                                  : t('podcasts.saveKeepAudio')
                            }
                            onClick={(e) => void handleDownloadSingleEpisode(ep, e)}
                          >
                            <Icon name={ep.resource_saved ? 'saved' : 'download'} />
                          </button>
                          <button
                            type="button"
                            className={`episode-queue-btn${
                              episodePlaying ? ' active' : queued ? ' queued' : ''
                            }`}
                            aria-label={
                              episodePlaying
                                ? t('podcasts.nowPlaying')
                                : queued
                                  ? t('podcasts.queuedBadge')
                                  : t('podcasts.addToQueueBtn')
                            }
                            aria-pressed={!episodePlaying && queued}
                            disabled={episodePlaying}
                            onClick={() => {
                              if (queued && onRemoveQueuedEpisode) {
                                onRemoveQueuedEpisode(ep.id);
                                showNotice(t('podcasts.removedFromQueue'));
                              } else {
                                queueEpisode(ep, selectedPodcast, false);
                              }
                            }}
                            title={
                              episodePlaying
                                ? t('podcasts.queueStatePlaying')
                                : queued
                                  ? t('podcasts.queueStateRemove')
                                  : t('podcasts.queueStateAdd')
                            }
                          >
                            <Icon name={episodePlaying ? 'play' : queued ? 'queued' : 'queue'} />
                          </button>
                        </ControlRow>
                      </RowMenu>
                    );
                  }}
                />
                {nextCursor && (
                  <div className="podcasts-empty">
                    {pageError && <p role="alert">{pageError.message}</p>}
                    <button
                      type="button"
                      ref={loadMoreButton}
                      disabled={appending}
                      onClick={() => void loadDetail(selectedPodcast.id, nextCursor)}
                    >
                      {t(
                        pageError
                          ? 'podcasts.retry'
                          : appending
                            ? 'library.loadingMore'
                            : 'library.loadMore',
                      )}
                    </button>
                  </div>
                )}
              </div>
            )}
          </div>
        </TwoPaneSplitShell>
      ) : (
        <div className="podcasts-overview">
          {!publisherView && listError && (
            <div className="podcasts-empty" role="alert">
              <p>{listError.message}</p>
              {!listError.forbidden && (
                <button type="button" onClick={() => void loadPodcasts()}>
                  {t('podcasts.retry')}
                </button>
              )}
            </div>
          )}
          {filterText && showList.length > 0 && visiblePodcasts.length === 0 ? (
            <div className="podcasts-empty-state">
              <h3>{t('podcasts.noShowMatches')}</h3>
              <button type="button" onClick={() => setShowFilter('')}>
                {t('podcasts.resetShowSearch')}
              </button>
            </div>
          ) : publisherView && visiblePodcasts.length === 0 ? (
            <div className="podcasts-empty-state">
              <h3>{t('podcasts.publisherEmpty')}</h3>
            </div>
          ) : !loading &&
            !sharingFeedback &&
            !listError &&
            !detailError &&
            visiblePodcasts.length === 0 ? (
            <div className="podcasts-empty-state">
              <h3>
                {t(
                  !libraries.length
                    ? 'podcasts.noAccess'
                    : !displayed.length
                      ? 'podcasts.noneDisplayed'
                      : browse
                        ? 'podcasts.libraryEmpty'
                        : 'podcasts.emptyFollows',
                )}
              </h3>
              {displayed.length > 0 && !browse && (
                <ControlRow className="podcasts-empty-actions">
                  <button type="button" onClick={() => setBrowse(true)}>
                    {t('podcasts.browseLibrary')}
                  </button>
                </ControlRow>
              )}
            </div>
          ) : loading && visiblePodcasts.length === 0 ? (
            <LoadingPlaceholder className="podcasts-loading" role="status">
              {t('podcasts.loadingShows')}
            </LoadingPlaceholder>
          ) : (
            <div className="podcasts-grid">
              {visiblePodcasts.map((p) => (
                <MediaCard
                  className="podcast-card"
                  key={p.id}
                  onClick={() => openDetail(p)}
                  onContextMenu={(event) => {
                    const trigger =
                      event.currentTarget.querySelector<HTMLButtonElement>(
                        '.podcast-card-menu-btn',
                      );
                    if (!trigger) return;
                    event.preventDefault();
                    trigger.click();
                  }}
                  onKeyDown={(event) => {
                    if (
                      event.target === event.currentTarget &&
                      (event.key === 'Enter' || event.key === ' ')
                    ) {
                      event.preventDefault();
                      void openDetail(p);
                    }
                  }}
                  role="button"
                  tabIndex={0}
                >
                  <div className="podcast-card-cover">
                    <PodcastCover
                      entityId={p.id}
                      src={coverStatus[p.cover_url] === 'failed' ? undefined : p.cover_url}
                      onLoad={
                        coverStatus[p.cover_url] === 'retrying'
                          ? () => clearCoverStatus(p.cover_url)
                          : undefined
                      }
                      onError={() => {
                        if (coverStatus[p.cover_url] === 'retrying') {
                          showNotice(t('podcasts.retryCoverFailed', { title: p.title }));
                        }
                        setCoverStatus((old) => ({ ...old, [p.cover_url]: 'failed' }));
                      }}
                    />
                    {p.downloaded_episodes > 0 && (
                      <span
                        className="podcast-badge-count"
                        title={t('podcasts.cardDownloadedTitle', { count: p.downloaded_episodes })}
                      >
                        <Icon name="download" /> {p.downloaded_episodes}
                      </span>
                    )}
                  </div>
                  <div className="podcast-card-body">
                    <div className="podcast-card-heading">
                      <h4 className="podcast-card-title" title={p.title}>
                        {p.title}
                      </h4>
                      {(p.can_manage || p.followed || coverStatus[p.cover_url] === 'failed') && (
                        <Menu.Root modal={false}>
                          <Menu.Trigger
                            className="podcast-card-menu-btn"
                            onClick={(e) => e.stopPropagation()}
                            title={t('podcasts.cardMenuTitle')}
                            aria-label={t('podcasts.cardMenuAria', { title: p.title })}
                          >
                            <Icon name="more" />
                          </Menu.Trigger>
                          <Menu.Portal>
                            <MenuSurface
                              avoidPlayer
                              className="podcast-context-menu"
                              onClick={(e) => e.stopPropagation()}
                              aria-label={t('podcasts.cardMenuAria', { title: p.title })}
                            >
                              {coverStatus[p.cover_url] === 'failed' && (
                                <Menu.Item
                                  className="podcast-context-item"
                                  onClick={(event) => {
                                    // The retry item disappears immediately. Keep focus in
                                    // the popup until it returns to the trigger without scrolling.
                                    event.currentTarget
                                      .closest<HTMLElement>('[role="menu"]')
                                      ?.focus({ preventScroll: true });
                                    setCoverStatus((old) => ({
                                      ...old,
                                      [p.cover_url]: 'retrying',
                                    }));
                                  }}
                                >
                                  {t('podcasts.retryCover')}
                                </Menu.Item>
                              )}
                              {p.followed && (
                                <Menu.Item
                                  className="podcast-context-item"
                                  onClick={() => setPersonalDownload(p)}
                                >
                                  {t('podcasts.autoDownload')}
                                </Menu.Item>
                              )}
                              {p.can_manage && (
                                <>
                                  <Menu.Item
                                    className="podcast-context-item"
                                    onClick={() => handleOpenSettings(p)}
                                  >
                                    {t('podcasts.contextServerSettings')}
                                  </Menu.Item>
                                  <Menu.Item
                                    className="podcast-context-item"
                                    onClick={() => handleDownloadAll(p)}
                                  >
                                    {t('podcasts.contextDownloadAll')}
                                  </Menu.Item>
                                  <Menu.Item
                                    className="podcast-context-item"
                                    onClick={() => void handleRefreshPodcast(p)}
                                  >
                                    {t('podcasts.contextRefresh')}
                                  </Menu.Item>
                                </>
                              )}
                              {p.followed && (
                                <Menu.Item
                                  className="podcast-context-item danger"
                                  disabled={followBusy === p.id}
                                  onClick={() => void toggleFollow(p)}
                                >
                                  {t('podcasts.unfollow')}
                                </Menu.Item>
                              )}
                            </MenuSurface>
                          </Menu.Portal>
                        </Menu.Root>
                      )}
                    </div>
                    <p className="podcast-card-author">
                      {p.author || t('podcasts.unknownCreator')}
                    </p>
                    {!publisherView && p.publisher && (
                      <button
                        type="button"
                        className="podcast-publisher-link"
                        onClick={(event) => {
                          event.stopPropagation();
                          void openPublisher(p.publisher!);
                        }}
                      >
                        {t('podcasts.publisherLabel', { name: p.publisher.name })}
                      </button>
                    )}
                    <div className="podcast-card-footer">
                      <div className="podcast-card-meta">
                        <span className="podcast-card-ep-count">
                          {t('podcasts.episodeCount', { count: p.total_episodes })}
                          {p.unplayed_episodes > 0 && (
                            <span className="podcast-card-unplayed">
                              {t('podcasts.unplayedCount', { count: p.unplayed_episodes })}
                            </span>
                          )}
                        </span>
                      </div>
                      {!p.followed && (
                        <button
                          type="button"
                          className="podcast-card-action primary"
                          disabled={followBusy === p.id}
                          onClick={(event) => {
                            event.stopPropagation();
                            void toggleFollow(p);
                          }}
                        >
                          {t('podcasts.follow')}
                        </button>
                      )}
                    </div>
                  </div>
                </MediaCard>
              ))}
            </div>
          )}
        </div>
      )}

      {showPlaybackSettings && playbackSettings && (
        <ModalShell
          layout="custom"
          className="podcasts-modal scroll-dialog"
          aria-labelledby="podcast-playback-title"
          closedby="any"
          title={t('podcasts.playbackSettingsTitle')}
          titleId="podcast-playback-title"
          closeLabel={t('podcasts.closePlaybackSettings')}
          onClose={() => setShowPlaybackSettings(false)}
          closeDisabled={savingPlaybackSettings}
        >
          <div className="scroll-dialog-body">
            {' '}
            <div className="podcast-settings-section">
              <label className="podcast-checkbox-label">
                <input
                  type="checkbox"
                  checked={playbackSettings.auto_cache_current}
                  onChange={(event) =>
                    setPlaybackSettings({
                      ...playbackSettings,
                      auto_cache_current: event.target.checked,
                    })
                  }
                />
                <span>{t('podcasts.autoCacheCurrent')}</span>
              </label>
              <label className="podcast-checkbox-label">
                <input
                  type="checkbox"
                  checked={playbackSettings.prefetch_next}
                  onChange={(event) =>
                    setPlaybackSettings({
                      ...playbackSettings,
                      prefetch_next: event.target.checked,
                    })
                  }
                />
                <span>{t('podcasts.prefetchNext')}</span>
              </label>
              <details className="storage-advanced">
                <summary>{t('podcasts.cacheInfo')}</summary>
                <p className="podcast-settings-desc">{t('podcasts.cacheDesc')}</p>
              </details>
            </div>
            <div className="podcast-settings-section">
              <label className="podcast-settings-title">{t('podcasts.networkPolicy')}</label>
              <div className="podcast-settings-radio-group">
                {[
                  { value: 'off', label: t('podcasts.networkOff') },
                  { value: 'wifi', label: t('podcasts.networkWifi') },
                  { value: 'any', label: t('podcasts.networkAny') },
                ].map((option) => (
                  <label key={option.value} className="podcast-radio-label">
                    <input
                      type="radio"
                      name="podcast_network_policy"
                      value={option.value}
                      checked={playbackSettings.network_policy === option.value}
                      onChange={() =>
                        setPlaybackSettings({
                          ...playbackSettings,
                          network_policy: option.value as PodcastPlaybackSettings['network_policy'],
                        })
                      }
                    />
                    <span>{option.label}</span>
                  </label>
                ))}
              </div>
              {playbackSettings.network_policy === 'wifi' && podcastNetwork() === 'unknown' && (
                <p className="podcast-settings-desc" role="status">
                  {t('podcasts.networkNote')}
                </p>
              )}
            </div>
            {playbackSettingsError && (
              <p className="podcast-settings-error" role="alert">
                {playbackSettingsError}
              </p>
            )}
          </div>
          <ControlRow as="footer" className="modal-actions scroll-dialog-footer">
            <button
              type="button"
              className="modal-cancel-btn"
              disabled={savingPlaybackSettings}
              onClick={() => setShowPlaybackSettings(false)}
            >
              {t('podcasts.cancel')}
            </button>
            <button
              type="button"
              className="modal-submit-btn"
              disabled={savingPlaybackSettings}
              onClick={() => void savePlaybackSettings()}
            >
              {savingPlaybackSettings ? t('podcasts.saving') : t('podcasts.saveSettings')}
            </button>
          </ControlRow>
        </ModalShell>
      )}

      {personalDownload && (
        <PodcastDownloadDialog
          podcast={personalDownload}
          onClose={() => setPersonalDownload(null)}
          onSaved={(value) => {
            const update = (item: PodcastSummary) =>
              item.id === personalDownload.id
                ? {
                    ...item,
                    download_policy: value.download_policy,
                    retention_policy: value.retention_policy,
                  }
                : item;
            setPodcasts((items) => items.map(update));
            setSelectedPodcast((item) => item && update(item));
            if (selectedPodcast?.id === personalDownload.id)
              void openDetail(update(personalDownload));
            showNotice(t('podcasts.autoDownloadSaved'));
          }}
        />
      )}

      {settingsPodcast && (
        <ModalShell
          layout="custom"
          className="podcasts-modal podcast-storage-modal"
          aria-labelledby="podcast-storage-title"
          closedby="any"
          title={t('podcasts.storageDialogTitle')}
          titleId="podcast-storage-title"
          closeLabel={t('podcasts.closeStorageDialog')}
          onClose={() => setSettingsPodcast(null)}
        >
          <form
            className="podcast-storage-form"
            onSubmit={(event) => {
              event.preventDefault();
              void handleSaveSettings();
            }}
          >
            <div className="podcast-storage-body">
              <p className="storage-podcast-name">{settingsPodcast.title}</p>
              <section className="storage-overview" aria-label={t('podcasts.storageOverview')}>
                {storageInfo ? (
                  <>
                    <dl className="storage-metrics">
                      <div>
                        <dt>{t('podcasts.downloadedEpisodesLabel')}</dt>
                        <dd>
                          {storageInfo.downloaded_episodes}
                          <small>
                            {t('podcasts.ofTotalEpisodes', { count: storageInfo.total_episodes })}
                          </small>
                        </dd>
                      </div>
                      <div>
                        <dt>{t('podcasts.serverUsage')}</dt>
                        <dd>{storageInfo.disk_usage_human}</dd>
                      </div>
                    </dl>
                    <details className="storage-location">
                      <summary>
                        <Icon name="folder" />
                        {t('podcasts.serverLocation')}
                      </summary>
                      <code>{storageInfo.storage_path}</code>
                      <div className="storage-copy-row">
                        <button
                          type="button"
                          className="storage-copy-btn"
                          onClick={() => handleCopyPath(storageInfo.storage_path)}
                        >
                          {t('podcasts.copyPath')}
                        </button>
                      </div>
                    </details>
                  </>
                ) : (
                  <p className="podcast-settings-desc" role="status">
                    {storageError || t('podcasts.readingStorage')}
                  </p>
                )}
              </section>

              <details className="storage-advanced">
                <summary>{t('podcasts.serverStorageInfo')}</summary>
                <p className="podcast-settings-desc">{t('podcasts.serverStorageNote')}</p>
              </details>

              <details className="storage-advanced">
                <summary>{t('podcasts.speedAndRetry')}</summary>
                <label className="storage-slow-option">
                  <input
                    type="checkbox"
                    checked={slowDownload}
                    onChange={(event) => setSlowDownload(event.target.checked)}
                  />
                  <span>
                    <strong>{t('podcasts.gentleDownload')}</strong>
                    <small>{t('podcasts.gentleDownloadHint')}</small>
                  </span>
                </label>
                {slowDownload && (
                  <div className="storage-retry-options">
                    <label>
                      {t('podcasts.retryAfterFail')}
                      <Select
                        aria-label={t('podcasts.retryAfterFail')}
                        value={String(maxRetries)}
                        onValueChange={(selectedValue) => setMaxRetries(Number(selectedValue))}
                        items={Array.from({ length: 11 }, (_, value) => ({
                          value: String(value),
                          label:
                            value === 0
                              ? t('podcasts.noRetry')
                              : t('podcasts.retryCount', { count: value }),
                        }))}
                      />
                    </label>
                    <label>
                      {t('podcasts.firstRetryWait')}
                      <Select
                        aria-label={t('podcasts.firstRetryWait')}
                        value={String(retryBackoffBase)}
                        onValueChange={(selectedValue) =>
                          setRetryBackoffBase(Number(selectedValue))
                        }
                        items={[...new Set([3, 5, 10, 15, retryBackoffBase])]
                          .sort((a, b) => a - b)
                          .map((value) => ({
                            value: String(value),
                            label: t('podcasts.seconds', { count: value }),
                          }))}
                      />
                    </label>
                    <p className="podcast-settings-desc">{t('podcasts.backoffNote')}</p>
                  </div>
                )}
              </details>

              {owner && (
                <details className="storage-cleanup">
                  <summary>{t('podcasts.cleanupTitle')}</summary>
                  <p className="podcast-settings-desc">{t('podcasts.cleanupDesc')}</p>
                  <button
                    type="button"
                    className="podcast-clean-btn"
                    disabled={cleaningDownloads}
                    onClick={() => void handleCleanDownloads()}
                  >
                    {cleaningDownloads ? t('podcasts.cleaning') : t('podcasts.cleanupTitle')}
                  </button>
                </details>
              )}
            </div>
            <footer className="storage-settings-footer">
              {storageNotice && (
                <p className="storage-settings-notice" role="status">
                  {storageNotice}
                </p>
              )}
              {settingsError && (
                <p className="podcast-settings-error" role="alert">
                  {settingsError}
                </p>
              )}
              <button
                type="button"
                className="modal-cancel-btn"
                onClick={() => setSettingsPodcast(null)}
              >
                {t('podcasts.cancel')}
              </button>
              <button
                type="submit"
                className="modal-submit-btn primary"
                disabled={savingSettings || cleaningDownloads}
              >
                {savingSettings ? t('podcasts.saving') : t('podcasts.saveSettings')}
              </button>
            </footer>
          </form>
        </ModalShell>
      )}
      {selectedEpisode && selectedPodcast && (
        <PodcastEpisodeDialog
          key={selectedEpisode.id}
          initialTranscript={showTranscript}
          episode={selectedEpisode}
          podcast={selectedPodcast}
          date={formatEpisodeDate(selectedEpisode.pub_date)}
          duration={formatDuration(selectedEpisode.duration_seconds)}
          onClose={() => setSelectedEpisode(null)}
          onPlay={() => {
            setSelectedEpisode(null);
            playEpisode(selectedEpisode, selectedPodcast);
          }}
          onQueue={(next) => {
            queueEpisode(selectedEpisode, selectedPodcast, next);
            setSelectedEpisode(null);
          }}
          onSave={() => {
            void handleDownloadSingleEpisode(selectedEpisode);
          }}
          favorites={favorites}
        />
      )}

      {showInbox && (
        <PodcastInboxDialog
          onClose={() => setShowInbox(false)}
          onBrowse={() => {
            setShowInbox(false);
            returnToStationList();
          }}
          onPlayQueue={onPlayQueue}
        />
      )}
      {cleanupState && (
        <PodcastCleanupCandidatesDialog
          preview={cleanupState.preview}
          busy={cleaningDownloads}
          onClose={() => {
            if (cleaningDownloads) return;
            const { podcast, returnToSettings } = cleanupState;
            setCleanupState(null);
            if (returnToSettings) {
              setSettingsPodcast(podcast);
            }
          }}
          onConfirmCleanup={() => void confirmCleanDownloads()}
        />
      )}
      {showOpmlImport && target && (
        <PodcastOpmlImportDialog
          target={target}
          onClose={() => setShowOpmlImport(false)}
          onImported={() => {
            invalidatePodcastDiscoverCache();
            void loadPodcasts();
          }}
        />
      )}
    </BrowseShell>
  );
};
