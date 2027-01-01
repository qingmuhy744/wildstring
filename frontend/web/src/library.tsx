import { confirmAction } from './ui/confirmation';
import {
  AmbientGlow,
  Artwork,
  BrowseShell,
  Button,
  ControlRow,
  ControlStrip,
  DetailHeroShell,
  FilterPill,
  MediaCard,
  PageHeader,
  SegmentedControl,
  Select,
} from './ui';
import { ActionLabel } from './action-label';
import { PlaylistReorder } from './playlist-reorder';
import { CommandSearch } from './command-search';
import { ShortcutHelp, searchKey, useShortcuts } from './shortcuts';
import { castHint } from './cast-output';
import { AnimatePresence } from 'motion/react';
import { Feedback, LoadingPlaceholder, toast } from './ui/feedback';
import { hasSplitTracks, trackUnavailableReason } from './api';
import { SplitDialog, splitError } from './track-split';
import { useTranslation } from 'react-i18next';
import { readPreference, writePreference } from './user-preferences';
import { CatalogSortControl, useCatalogSorting } from './catalog-sort';
import {
  bindLibraryUser,
  selectLibrary,
  selectedLibrary,
  managementLibrary,
} from './library-context';
import { OrganizeIntake, type IntakeLocation } from './organize-intake';
import { AddMusic } from './music-libraries';
import { hasRole, Spaces, useSharingResource, type Sharing, type Space } from './sharing';
import { formatBytes } from './music-uploader';
import { resetMusicUploadManager, useMusicUploads } from './upload-manager';
import { MissingTracks } from './missing-tracks';
import {
  Activity,
  Fragment,
  Suspense,
  type ReactNode,
  lazy,
  useCallback,
  useContext,
  useEffect,
  useEffectEvent,
  useLayoutEffect,
  useMemo,
  useRef,
  useState,
  type ComponentProps,
  type FormEvent,
  type SetStateAction,
} from 'react';
import {
  api,
  ApiError,
  time,
  type Album,
  type AlbumPage,
  type Artist,
  type ArtistPage,
  type Playlist,
  type PlaylistPage,
  type Track,
  type TrackPage,
  type User,
} from './api';
import { Brand } from './brand';
import { AccountAvatar } from './avatar';
import { Cover } from './cover';
import { useFavorites } from './favorites';
import { NowPlaying } from './now-playing';
import { TrackInfoDialog, type TrackFilter } from './track-info-dialog';
import { PlayerBar, usePlayer, useSystemMediaSession } from './player';
import { useCast } from './cast';
import { PlaylistEditor } from './playlist-editor';
import { PlaylistMenu } from './playlist-menu';
import { AlbumEditor } from './album-editor';
import { AlbumMenu } from './album-menu';
import { keepNativeContextMenu, menuPoint } from './ui/overlays';
import { PlaybackSync } from './playback-sync';
import { PodcastProgressDialog } from './podcast-progress-dialog';
import { readPodcastTrack } from './podcast-remote';
import { QueuePanel } from './queue-panel';
import type { ManagementTab } from './management';
import { hasDriveCallback } from './remote-storage';
import { useModelConnections } from './model-connection';
import { PersonalFootprint } from './personal-footprint';
import { lastPersonalSection, PersonalSettings, type PersonalSection } from './personal-settings';
import type { DraftActions } from './assistant-playlist';
import type { AssistantSettingsTab } from './assistant-settings';
import { MetadataEditor } from './metadata-editor';
import { MetadataRefreshDialog, type RefreshTarget } from './metadata-refresh';
import { MetadataReviewDialog } from './metadata-review';
import { LyricScanDialog } from './lyric-scans';
import { TrackFileInfoDialog } from './track-file-info-dialog';

import { clearCatalogScroll, resetWorkspaceDetail, scrollPrefix } from './workspace-history';
import { readingBookId, BookAudioElement, useBookAudioSession, type Book } from './book-session';
import { ThemeToggleCompact } from './theme';
import { DesktopContext, desktopEnabled, useDesktopSession } from './desktop';
import { DesktopInstall } from './desktop-install';
import { TrackList, useTrackSelection } from './track-list';
import { PlaylistTransferDialog, type PlaylistTransfer } from './playlist-transfer';
import type { TrackBlockMeasurements } from './track-window';
import {
  AlphabetRail,
  useContinuousBrowse,
  type BrowseIndex,
  type BrowsePage,
} from './continuous-browse';
import { Icon } from './icons';
import type { TrackOperations } from './track-actions';
import { Discover } from './discover';
import { OfflinePanel } from './offline-panel';
import { Notifications, useNotifications } from './notifications';
import type {
  AgentPage,
  AssistantContext,
  Conversation,
  ReaderChat,
  ReaderPosition,
  DraftReviewScope,
  NotificationAction,
} from './agent-api';
import { AssistantLoading, useWorkspaceResource } from './workspace-ui';
import './workspace.css';
import { followPlaylist, followedPlaylists, useOfflinePlaylistSync } from './offline-playlists';
import { collectTracks, catalogMusicWindow, MUSIC_QUEUE_LIMIT } from './playback-state';
import { saveDownloads, usingOfflineAccess } from './offline';

const Bookshelf = lazy(() =>
  import('./bookshelf').then((module) => ({ default: module.Bookshelf })),
);
const PodcastsPage = lazy(() =>
  import('./podcasts').then((module) => ({ default: module.PodcastsPage })),
);
const Management = lazy(() =>
  import('./management').then((module) => ({ default: module.Management })),
);
const QuickAssistant = lazy(() =>
  import('./assistant-quick').then((module) => ({ default: module.QuickAssistant })),
);
const Assistant = lazy(() =>
  import('./assistant').then((module) => ({ default: module.Assistant })),
);

// Start fetching the conversation list while the lazy chat bundle loads.
function AssistantEntry(props: Omit<ComponentProps<typeof Assistant>, 'sessions'>) {
  const { reader } = props;
  const sessions = useWorkspaceResource<AgentPage<Conversation>>(
    reader
      ? `/agent/conversations?scope=book&book_id=${encodeURIComponent(reader.book_id)}&limit=100`
      : '/agent/conversations?limit=100',
  );
  const chat = <Assistant {...props} sessions={sessions} />;
  return reader ? chat : <Suspense fallback={<AssistantLoading />}>{chat}</Suspense>;
}

const MetadataQueue = lazy(() =>
  import('./agent-workbench').then((module) => ({ default: module.MetadataQueue })),
);
const FolderMetadataEditor = lazy(() =>
  import('./folder-metadata').then((module) => ({ default: module.FolderMetadataEditor })),
);
const AgentTasks = lazy(() =>
  import('./agent-workbench').then((module) => ({ default: module.AgentTasks })),
);
const Drafts = lazy(() =>
  import('./agent-workbench').then((module) => ({ default: module.Drafts })),
);

function albumEditions(items: Track[], selected: ReadonlyMap<string, string>) {
  if (!selected.size) return items;
  return items.map(
    (track) => track.alternates?.find((item) => item.id === selected.get(track.id)) ?? track,
  );
}

const musicTabs = ['albums', 'artists', 'tracks', 'playlists'] as const;
type MusicTab = (typeof musicTabs)[number];
type OrganizeView = 'review' | 'drafts' | 'folders' | 'intake' | 'tasks';

type View =
  | MusicTab
  | 'profile'
  | 'stats'
  | 'favorites'
  | 'listening'
  | 'discover'
  | 'podcasts'
  | 'books'
  | 'offline'
  | 'devices'
  | 'assistant'
  | OrganizeView
  | 'notifications'
  | 'assistant-settings';
type Result =
  | { kind: 'tracks'; page: TrackPage }
  | { kind: 'albums'; page: AlbumPage }
  | { kind: 'artists'; page: ArtistPage }
  | { kind: 'playlists'; page: PlaylistPage };

function AlbumSkeleton() {
  const { t } = useTranslation();
  return (
    <LoadingPlaceholder
      className="album-view-skeleton"
      role="status"
      aria-label={t('library.loadingAlbums')}
    >
      <span className="skeleton-block skeleton-cover" />
      <div className="skeleton-track-list">
        {Array.from({ length: 6 }, (_, index) => (
          <span className="skeleton-block skeleton-track" key={index} />
        ))}
      </div>
    </LoadingPlaceholder>
  );
}
// Display names come from locales (`views.*`); this map only lists valid views.
const labels: Record<View, string> = {
  tracks: 'views.tracks',
  albums: 'views.albums',
  artists: 'views.artists',
  playlists: 'views.playlists',
  favorites: 'views.favorites',
  profile: 'views.profile',
  stats: 'views.stats',
  listening: 'views.listening',
  review: 'views.review',
  folders: 'views.folders',
  discover: 'views.discover',
  podcasts: 'views.podcasts',
  books: 'views.books',
  offline: 'views.offline',
  devices: 'views.devices',
  assistant: 'views.assistant',
  drafts: 'views.drafts',
  intake: 'views.intake',
  tasks: 'views.tasks',
  notifications: 'views.notifications',
  'assistant-settings': 'views.assistant-settings',
};
const primaryEntries = ['discover', 'music', 'podcasts', 'books'] as const;
const navigationEntries = {
  discover: { icon: 'home', label: 'views.discover' },
  music: { icon: 'music', label: 'views.music' },
  podcasts: { icon: 'podcast', label: 'views.podcasts' },
  books: { icon: 'book', label: 'views.books' },
  assistant: { icon: 'assistant', label: 'nav.assistant' },
  organize: { icon: 'task', label: 'nav.organize' },
  manage: { icon: 'compute', label: 'nav.manage' },
  profile: { icon: null, label: 'views.profile' },
  account: { icon: 'settings', label: 'nav.account' },
} as const;
type Entry = keyof typeof navigationEntries;
type Primary = (typeof primaryEntries)[number];

// A hidden Activity retains form and list state, but disconnects effects (including
// polling and history listeners). Don't load a workspace before the first visit.
function Workspace({ active, children }: { active: boolean; children: ReactNode }) {
  const [visited, setVisited] = useState(active);
  if (!visited && !active) return null;
  if (!visited) setVisited(true);
  return <Activity mode={active ? 'visible' : 'hidden'}>{children}</Activity>;
}

type CatalogLocation = {
  entryId?: number;
  view: View;
  manageOpen: boolean;
  accountOpen: boolean;
  album: Album | null;
  selectedArtist: Artist | null;
  artistLibraryId: string | undefined;
  artistRole: string;
  trackFilters?: Partial<Record<TrackFilter, string>>;
  artistView: 'tracks' | 'albums';
  playlist: Playlist | null;
  query: string;
  draft: string;
  scroll: number;
  playerOpen: boolean;
  queueOpen: boolean;
  managementTab: string;
  settingsLocation: {
    section: PersonalSection;
    assistantTab?: AssistantSettingsTab;
    submission?: string;
  };
  space?: Pick<Space, 'id' | 'kind'>;
  libraryId: string;
  intakeLocation?: IntakeLocation;
};

function lastManagementTab() {
  return readPreference('wildstring:management-tab') ?? 'overview';
}

function closeCollectionMenu(button: HTMLElement) {
  const menu = button.closest('details');
  menu?.removeAttribute('open');
  menu?.querySelector('summary')?.focus();
}

function fitCollectionMenu(menu: HTMLDetailsElement | null) {
  if (!menu?.open || !menu.offsetWidth) return;
  const panel = menu.querySelector(':scope > div');
  const toolbar = menu.closest('.library-toolbar, .album-actions');
  if (!(panel instanceof HTMLElement) || !toolbar) return;
  const bounds = panel.getBoundingClientRect();
  const available = toolbar.getBoundingClientRect();
  const left = bounds.left - (parseFloat(panel.style.translate) || 0);
  const fitted = Math.min(Math.max(left, available.left), available.right - bounds.width);
  panel.style.translate = `${fitted - left}px`;
  const trigger = menu.getBoundingClientRect();
  const bottom = document.querySelector('.player')?.getBoundingClientRect().top ?? innerHeight;
  const above = trigger.top - 12;
  const below = bottom - trigger.bottom - 12;
  const upwards =
    above > below &&
    (toolbar.classList.contains('album-actions') || below < panel.scrollHeight + 2);
  menu.classList.toggle('opens-up', upwards);
  panel.style.maxHeight = `${upwards ? above : below}px`;
}

function normalizeArtistName(name: string) {
  return (
    name
      .normalize('NFKC')
      // Fold one code point at a time so lowercasing cannot introduce a contextual final sigma.
      .replace(/[^ı]/gu, (character) =>
        character === 'ẞ' ? 'ss' : character.toUpperCase().toLowerCase(),
      )
      .trim()
      .replace(/\s+/g, ' ')
  );
}

function AlbumDescription({ text }: { text: string }) {
  const { t } = useTranslation();
  const paragraph = useRef<HTMLParagraphElement>(null);
  const [expanded, setExpanded] = useState(false);
  const [overflow, setOverflow] = useState(false);
  useLayoutEffect(() => {
    const node = paragraph.current!;
    function measure() {
      node.classList.add('clamped');
      const clipped = node.scrollHeight > node.clientHeight + 1;
      node.classList.toggle('clamped', !expanded);
      setOverflow(clipped);
      if (!clipped) setExpanded(false);
    }
    measure();
    const observer = new ResizeObserver(measure);
    observer.observe(node);
    return () => observer.disconnect();
  }, [text, expanded]);
  return (
    <div className="album-description">
      <p id="album-description" ref={paragraph} className={expanded ? '' : 'clamped'}>
        {text}
      </p>
      {overflow && (
        <button
          type="button"
          className="text-button"
          aria-controls="album-description"
          aria-expanded={expanded}
          onClick={() => setExpanded(!expanded)}
        >
          {t(expanded ? 'albumEditor.collapse' : 'albumEditor.expand')}
        </button>
      )}
    </div>
  );
}

const useMediaSession = desktopEnabled ? useDesktopSession : useSystemMediaSession;

export function Library({
  onLogout,
  user,
  richMetadataFilters,
}: {
  onLogout: () => Promise<void>;
  user: User;
  richMetadataFilters: boolean;
}) {
  const { t } = useTranslation();
  const collectionMenu = useRef<HTMLDetailsElement>(null);
  useLayoutEffect(() => fitCollectionMenu(collectionMenu.current));
  useEffect(() => {
    const fit = () => fitCollectionMenu(collectionMenu.current);
    const dismiss = (event: PointerEvent) => {
      const menu = collectionMenu.current;
      if (menu?.open && !menu.contains(event.target as Node)) menu.open = false;
    };
    window.addEventListener('resize', fit);
    window.addEventListener('pointerdown', dismiss);
    return () => {
      window.removeEventListener('resize', fit);
      window.removeEventListener('pointerdown', dismiss);
    };
  }, []);
  bindLibraryUser(user.id);
  const [currentUser, setCurrentUser] = useState(user);
  const profile = currentUser.profile;
  const sharing = useSharingResource<Sharing>('/sharing');
  const spaces = sharing.data?.spaces ?? [];
  const previousMemberships = useRef<string | null>(null);
  useEffect(() => {
    if (!sharing.data) return;
    const memberships = JSON.stringify(
      sharing.data.spaces
        .map(({ kind, id, role, displayed }) => [kind, id, role, displayed])
        .sort(),
    );
    const previous = previousMemberships.current;
    previousMemberships.current = memberships;
    if (previous !== null && previous !== memberships)
      window.dispatchEvent(new Event('wildstring:library-access-changed'));
  }, [sharing.data]);
  const [temporary, setTemporary] = useState<Pick<Space, 'id' | 'kind'>>();
  const space = spaces.find(
    (item) => item.kind === temporary?.kind && item.id === temporary?.id && item.displayed,
  );
  const owner = profile === 'owner';
  const musicSpace = (item: { library_id?: string }) =>
    spaces.find((space) => space.kind === 'music' && space.id === item.library_id);
  const musicRole = (item: { library_id?: string }) => musicSpace(item)?.role;
  const canEditTrack = (track: Track) => hasRole(musicRole(track), 'editor');
  const canManageTrack = (track: Track) => musicRole(track) === 'manager';
  const canSplit = (track: Track) => {
    const library = musicSpace(track);
    return (
      !track.podcast_id &&
      track.status === 'available' &&
      library?.role === 'manager' &&
      library.storage_backend !== 'gdrive'
    );
  };
  const canImport = spaces.some((item) => item.kind !== 'podcast' && item.role === 'manager');
  const canManage = owner || spaces.some((item) => item.role === 'manager');
  const canOrganize = spaces.some((item) => hasRole(item.role, 'editor'));
  const editableMusic = spaces.filter(
    (item) => item.kind === 'music' && hasRole(item.role, 'editor'),
  );
  const canReview = !!editableMusic.length;
  const offlineStart = usingOfflineAccess() || !navigator.onLine;
  const [manageOpen, setManageOpen] = useState(
    () =>
      !offlineStart &&
      (new URLSearchParams(window.location.search).get('manage') === '1' ||
        (user.profile === 'owner' && hasDriveCallback())),
  );
  const requestedSettings =
    new URLSearchParams(location.search).get('view') === 'assistant-settings';
  const [accountOpen, setAccountOpen] = useState(
    () =>
      !offlineStart &&
      !manageOpen &&
      (new URLSearchParams(location.search).get('settings') === '1' ||
        requestedSettings ||
        ['devices', 'assistant-settings'].includes(readPreference('wildstring:active_view') || '')),
  );
  const [settingsLocation, setSettingsLocation] = useState<{
    section: PersonalSection;
    submission?: string;
    assistantTab?: AssistantSettingsTab;
  }>(() => ({
    section: requestedSettings
      ? 'assistant'
      : readPreference('wildstring:active_view') === 'devices'
        ? 'downloads'
        : readPreference('wildstring:active_view') === 'assistant-settings'
          ? 'assistant'
          : lastPersonalSection(),
  }));
  const [connectionSettingsRevision, setConnectionSettingsRevision] = useState(0);
  function openPersonalSettings(
    section: PersonalSection = lastPersonalSection(),
    assistantTab: AssistantSettingsTab = 'usage',
    submission?: string,
  ) {
    navigationRequest.current?.abort();
    captureCatalogScroll();
    setSettingsLocation({ section, assistantTab, submission });
    setConnectionSettingsRevision((value) => value + 1);
    setAccountOpen(true);
    setManageOpen(false);
    setQueueOpen(false);
    setNotificationsOpen(false);
    window.scrollTo(0, 0);
  }
  function openModelConnections() {
    if (owner) openManagement('models');
  }
  const managementOpener = useRef<HTMLElement | null>(null);
  function openManagement(tab?: ManagementTab) {
    if (!manageOpen && document.activeElement instanceof HTMLElement) {
      managementOpener.current = document.activeElement;
    }
    navigationRequest.current?.abort();
    captureCatalogScroll();
    setAccountOpen(false);
    setManageOpen(true);
    setManagementTab(tab ?? lastManagementTab());
    setQueueOpen(false);
    setNotificationsOpen(false);
    window.scrollTo(0, 0);
  }
  const connections = useModelConnections();
  const hasAI = connections.models.length > 0;
  const [view, setView] = useState<View>(() => {
    if (offlineStart) return 'offline';
    if (readingBookId()) return 'books';
    const workspace = new URLSearchParams(location.search).get('view');
    if (requestedSettings) return 'tracks';
    if (workspace && Object.hasOwn(labels, workspace)) return workspace as View;
    const saved = readPreference('wildstring:active_view');
    if (saved && Object.hasOwn(labels, saved)) {
      return ['devices', 'assistant-settings', 'notifications'].includes(saved)
        ? 'tracks'
        : (saved as View);
    }
    return 'tracks';
  });
  useEffect(() => {
    if (view === 'assistant' && !connections.loading && !hasAI) setView('tracks');
  }, [view, connections.loading, hasAI]);
  const music =
    view === 'albums' ||
    view === 'artists' ||
    view === 'tracks' ||
    view === 'playlists' ||
    view === 'favorites';
  const specialView = !music && view !== 'listening';
  const organizing =
    view === 'review' ||
    view === 'folders' ||
    view === 'drafts' ||
    view === 'intake' ||
    view === 'tasks';
  const footprint =
    view === 'profile' || view === 'stats' || view === 'listening' || view === 'offline';
  const organizeViews: OrganizeView[] = [];
  if (canReview) organizeViews.push('review');
  organizeViews.push('drafts');
  if (canReview) organizeViews.push('folders');
  if (canImport) organizeViews.push('intake');
  if (canOrganize) organizeViews.push('tasks');
  const folderSpace =
    editableMusic.find((item) => item.id === selectedLibrary()) ?? editableMusic[0];
  useLayoutEffect(() => {
    if (view === 'folders' && !manageOpen && !accountOpen) selectLibrary(folderSpace?.id ?? '');
  }, [view, manageOpen, accountOpen, folderSpace?.id]);
  const [intakeLocation, setIntakeLocation] = useState<IntakeLocation>({});
  const inbox = useNotifications(currentUser.id);
  const [notificationsOpen, setNotificationsOpen] = useState(false);
  const notificationWrapRef = useRef<HTMLDivElement>(null);
  const notificationTriggerRef = useRef<HTMLButtonElement>(null);
  useEffect(() => {
    if (!notificationsOpen) return;
    const onPointerDown = (event: PointerEvent) => {
      if (notificationWrapRef.current?.contains(event.target as Node)) return;
      setNotificationsOpen(false);
    };
    const onKeyDown = (event: KeyboardEvent) => {
      if (event.key !== 'Escape' || document.querySelector('dialog[open]')) return;
      event.preventDefault();
      setNotificationsOpen(false);
      notificationTriggerRef.current?.focus();
    };
    document.addEventListener('pointerdown', onPointerDown);
    document.addEventListener('keydown', onKeyDown);
    return () => {
      document.removeEventListener('pointerdown', onPointerDown);
      document.removeEventListener('keydown', onKeyDown);
    };
  }, [notificationsOpen]);
  const [selectedAgentItem, setSelectedAgentItem] = useState<{
    kind: 'drafts' | 'tasks';
    id: string;
  } | null>(null);
  const [organizeDraftsFilter, setOrganizeDraftsFilter] = useState<'pending' | undefined>(
    undefined,
  );
  const [managementAction, setManagementAction] = useState<
    | {
        type: 'metadata-center';
        batchId?: string;
      }
    | { type: 'submission'; id: string }
    | { type: 'job'; id: string }
    | null
  >(null);
  const [reviewScope, setReviewScope] = useState<DraftReviewScope>();
  function openDrafts(scope?: DraftReviewScope) {
    openOrganize('drafts', {}, 'pending');
    setReviewScope(scope);
  }
  function openAgentItem(kind: 'drafts' | 'tasks', id: string) {
    setOrganizeDraftsFilter(undefined);
    setSelectedAgentItem({ kind, id });
    switchView(kind);
  }
  function openNotificationAction(action: NotificationAction) {
    setNotificationsOpen(false);
    if (action.target === 'sharing') {
      const id = action.params?.submission_id ?? action.id;
      if (action.params?.intent === 'review' && canManage) {
        setManagementAction({ type: 'submission', id });
        return openManagement('reviews');
      }
      return openPersonalSettings('display', undefined, id);
    }
    const id = action.params?.id;
    if (action.target === 'draft' && id) return openAgentItem('drafts', id);
    if (action.target === 'task' && id) return openAgentItem('tasks', id);
    if (action.target === 'metadata-center' || action.target === 'metadata-review') {
      const batchId = action.params?.batch_id;
      if (batchId && action.count !== 0) {
        openOrganize('review');
        setMetadataReviewBatch(batchId);
        return;
      }
      if (action.params?.library_id) {
        writePreference('wildstring:management-library:music', action.params.library_id);
      }
      setManagementAction({ type: 'metadata-center', batchId });
      openManagement('jobs');
      return;
    }
    if (action.target === 'lyric-scan') {
      if (action.params?.batch_id)
        setLyricScanBatch({ id: action.params.batch_id, libraryId: action.params.library_id });
    }
  }
  const [collectionBusy, setCollectionBusy] = useState(false);
  const savingCollection = useRef(false);
  const collectionRequest = useRef<AbortController | null>(null);
  const navigationRequest = useRef<AbortController | null>(null);
  useEffect(
    () => () => {
      collectionRequest.current?.abort();
      navigationRequest.current?.abort();
    },
    [],
  );
  const [managementTab, setManagementTab] = useState(() =>
    hasDriveCallback() ? 'libraries' : lastManagementTab(),
  );
  const [focusPodcastId, setFocusPodcastId] = useState<string | null>(null);
  const [focusedAudioBook, setFocusedAudioBook] = useState<Book | null>(null);
  const [splittingTrack, setSplittingTrack] = useState<Track | null>(null);
  const [editingTrack, setEditingTrack] = useState<Track | null>(null);
  const [metadataRefresh, setMetadataRefresh] = useState<RefreshTarget | null>(null);
  const [metadataReviewBatch, setMetadataReviewBatch] = useState<string | null>(null);
  useLayoutEffect(() => {
    if (manageOpen) return;
    if (scrollToRestore.current !== null) managementOpener.current?.focus({ preventScroll: true });
    managementOpener.current = null;
  }, [manageOpen]);
  const refreshLibrary = useCallback(() => setRevision((value) => value + 1), []);
  const tabs = useRef(
    new Map<
      Primary,
      {
        location: CatalogLocation;
        navigation: CatalogLocation[];
        detail?: string;
        selection: Set<string> | null;
      }
    >(),
  );
  const [resets, setResets] = useState({ discover: 0, books: 0, podcasts: 0 });
  const forgetTabs = useEffectEvent(() => {
    tabs.current.clear();
    clearCatalogScroll();
    setResets(({ discover, books, podcasts }) => ({
      discover: discover + 1,
      books: books + 1,
      podcasts: podcasts + 1,
    }));
    setNavigation([]);
    setTemporary(undefined);
    selectLibrary('');
    setFocusPodcastId(null);
    setFocusedAudioBook(null);
    selection.setIds(null);
    scrollToRestore.current = null;
    catalogSession.current = performance.timeOrigin + performance.now();
    catalogEntry.current = null;
    window.history.replaceState(null, '', '/');
    if (music) {
      setAlbum(null);
      setPlaylist(null);
      setSelectedArtist(null);
      setArtistLibraryId(undefined);
      setArtistRole('');
      clearSearch();
    }
  });
  useLayoutEffect(() => {
    const update = () => {
      sharing.refresh();
      refreshLibrary();
    };
    window.addEventListener('wildstring:libraries-updated', update);
    window.addEventListener('focus', sharing.refresh);
    window.addEventListener('online', sharing.refresh);
    const accessChanged = () => {
      navigationRequest.current?.abort();
      collectionRequest.current?.abort();
      setSplittingTrack(null);
      setEditingTrack(null);
      setEditingAlbum(null);
      setViewingFileTrack(null);
      setMetadataRefresh(null);
      setMetadataReviewBatch(null);
      setEditor(null);
      setTransfer(null);
      setReordering(null);
      setAlbumMenu(null);
      setPlaylistMenu(null);
      setLyricScanAlbum(null);
      setLyricScanBatch(null);
      setSelectedAgentItem(null);
      forgetTabs();
      refreshLibrary();
    };
    window.addEventListener('wildstring:library-access-changed', accessChanged);
    window.addEventListener('wildstring:library-changed', refreshLibrary);
    return () => {
      window.removeEventListener('wildstring:library-access-changed', accessChanged);
      window.removeEventListener('wildstring:library-changed', refreshLibrary);
      window.removeEventListener('wildstring:libraries-updated', update);
      window.removeEventListener('focus', sharing.refresh);
      window.removeEventListener('online', sharing.refresh);
    };
  }, [refreshLibrary, sharing.refresh]);
  useEffect(() => {
    if (!sharing.data) return;
    if (temporary && !space) {
      setTemporary(undefined);
      selectLibrary('');
    }
    if (manageOpen && !canManage) setManageOpen(false);
  }, [sharing.data, space, temporary, manageOpen, canManage]);
  const [album, setAlbum] = useState<Album | null>(null);
  const [albumLoading, setAlbumLoading] = useState(false);
  useEffect(() => {
    if (!album || albumLoading || album.description !== undefined) return;
    const controller = new AbortController();
    void api<Album>(`/albums/${encodeURIComponent(album.id)}?include_unavailable=true`, {
      signal: controller.signal,
    })
      .then((detail) => {
        if (!controller.signal.aborted)
          setAlbum({ ...detail, description: detail.description ?? '' });
      })
      .catch(() => {
        if (!controller.signal.aborted) setNotice(t('library.albumGone'));
      });
    return () => controller.abort();
  }, [album, albumLoading, t]);
  const [lyricScanAlbum, setLyricScanAlbum] = useState<string | null>(null);
  const [lyricScanBatch, setLyricScanBatch] = useState<{ id: string; libraryId: string } | null>(
    null,
  );
  const [selectedArtist, setSelectedArtist] = useState<Artist | null>(null);
  const [artistLibraryId, setArtistLibraryId] = useState<string>();
  const [artistRole, setArtistRole] = useState('');
  const [artistView, setArtistView] = useState<'tracks' | 'albums'>('tracks');
  const [playlist, setPlaylist] = useState<Playlist | null>(null);
  const playlistPending = useRef(new Set<string>());
  const mutationEpoch = useRef(0);
  const [draggedTrack, setDraggedTrack] = useState<Track | null>(null);
  const [dropTarget, setDropTarget] = useState('');
  const [catalog, setCatalog] = useState<Playlist[]>([]);
  const [collectionsLoading, setCollectionsLoading] = useState(true);
  const [collectionRevision, setCollectionRevision] = useState(0);
  const [draft, setDraft] = useState(''),
    [query, setQuery] = useState('');
  const [revision, setRevision] = useState(0);
  const [localError, setError] = useState('');
  const [queueOpen, setQueueOpen] = useState(false),
    [lyricsOpen, setLyricsOpen] = useState(false);
  useEffect(() => {
    if (lyricsOpen) setNotificationsOpen(false);
  }, [lyricsOpen]);
  const setNotice = useCallback((message: string) => {
    if (message) toast(<span role="status">{message}</span>);
  }, []);
  const [navigation, setNavigation] = useState<CatalogLocation[]>([]);
  const [editor, setEditor] = useState<{ initial: Playlist | null } | null>(null);
  const [transfer, setTransfer] = useState<PlaylistTransfer | null>(null);
  const [reordering, setReordering] = useState<Playlist | null>(null);
  const [playlistMenu, setPlaylistMenu] = useState<{
    item: Playlist;
    anchor: HTMLElement | DOMRect;
  } | null>(null);
  const closePlaylistMenu = useCallback(() => setPlaylistMenu(null), []);
  const [albumMenu, setAlbumMenu] = useState<{ item: Album; anchor: HTMLElement | DOMRect } | null>(
    null,
  );
  const [editingAlbum, setEditingAlbum] = useState<Album | null>(null);
  const [viewingTrackInfo, setViewingTrackInfo] = useState<Track | null>(null);
  const [trackFilters, setTrackFilters] = useState<Partial<Record<TrackFilter, string>>>({});
  const hasTrackFilter = Object.keys(trackFilters).length > 0;
  const [viewingFileTrack, setViewingFileTrack] = useState<Track | null>(null);
  const closeAlbumMenu = useCallback(() => setAlbumMenu(null), []);
  useOfflinePlaylistSync(currentUser.id);
  const [collectionsFailed, setCollectionsFailed] = useState(false);
  const closePlayer = useCallback(() => setLyricsOpen(false), []);
  const player = usePlayer(currentUser.id),
    cast = useCast(currentUser.id, player);
  const favorites = useFavorites(revision, setNotice, player.current?.id);
  const bookAudio = useBookAudioSession({
    activeBookId: player.activeBookId,
    setActiveBookId: player.setActiveBookId,
    onNotice: setNotice,
    cast,
    activeElsewhere: player.wantsPlayback || player.playing,
    onPlay: () => {
      if (player.wantsPlayback || player.playing || player.pendingPlay()) player.pause();
    },
    userId: currentUser.id,
    volume: player.volume,
  });
  useMediaSession(player, bookAudio);
  const offline = useContext(DesktopContext)?.offline;
  const playing = player.playing || player.wantsPlayback || bookAudio.playing || cast.playing;
  useEffect(() => {
    if (bookAudio.book || offline) {
      setQueueOpen(false);
      setLyricsOpen(false);
    }
  }, [bookAudio.book, offline]);
  const favoritesPlaylist = catalog.find((item) => item.kind === 'favorites');
  const activePlaylist = view === 'favorites' ? favoritesPlaylist : playlist;
  const artistGrid = view === 'artists' && !selectedArtist;
  const albumGrid =
    !artistGrid && !activePlaylist && (selectedArtist ? artistView : view) === 'albums' && !album;
  const playlistGrid = view === 'playlists' && !playlist;
  const kind = artistGrid
    ? 'artists'
    : albumGrid
      ? 'albums'
      : playlistGrid
        ? 'playlists'
        : 'tracks';

  const sortContext = albumGrid
    ? selectedArtist
      ? 'artist-albums'
      : 'albums'
    : album
      ? 'album-tracks'
      : selectedArtist
        ? 'artist-tracks'
        : view === 'listening'
          ? 'recent'
          : 'tracks';
  const { selection: catalogSort, change: changeCatalogSort } = useCatalogSorting(
    currentUser.id,
    sortContext,
  );
  const statsSort = catalogSort.sort;
  const sortable = !specialView && !activePlaylist && !artistGrid && !playlistGrid;
  const unit =
    kind === 'artists'
      ? t('library.unitArtists')
      : kind === 'albums'
        ? t('library.unitAlbums')
        : kind === 'playlists'
          ? t('library.unitPlaylists')
          : t('library.unitTracks');
  const liveRules = activePlaylist?.kind === 'smart' || activePlaylist?.kind === 'favorites';
  useEffect(
    () => () => {
      collectionRequest.current?.abort();
      collectionRequest.current = null;
      setCollectionBusy(false);
    },
    [
      query,
      album?.id,
      selectedArtist?.id,
      artistLibraryId,
      artistRole,
      trackFilters,
      activePlaylist?.id,
      statsSort,
      catalogSort.order,
    ],
  );

  useEffect(() => {
    const controller = new AbortController();
    if (!navigator.onLine) {
      setCollectionsLoading(false);
      return;
    }
    setCollectionsLoading(true);
    setCollectionsFailed(false);
    const epoch = mutationEpoch.current;
    async function load() {
      const lists: Playlist[] = [];
      let cursor = 0;
      while (!controller.signal.aborted) {
        const response = await api<PlaylistPage>(
          `/playlists?include_unavailable=true&limit=100&offset=${cursor}`,
          {
            signal: controller.signal,
          },
        );
        lists.push(...response.items);
        cursor += response.items.length;
        if (cursor >= response.total || !response.items.length) break;
      }
      if (!controller.signal.aborted && epoch === mutationEpoch.current) {
        setCatalog(lists);
        setPlaylist((current) =>
          current ? lists.find((item) => item.id === current.id) || current : null,
        );
      }
    }
    void load()
      .catch(() => {
        if (!controller.signal.aborted) {
          setCollectionsFailed(true);
          setNotice(t('library.playlistsLoadFailed'));
        }
      })
      .finally(() => {
        if (!controller.signal.aborted) setCollectionsLoading(false);
      });
    return () => controller.abort();
  }, [revision, collectionRevision, favorites.change]);

  const parameters = new URLSearchParams({ q: album ? '' : query, include_unavailable: 'true' });
  let browsePath = '/tracks';
  if (activePlaylist) browsePath = `/playlists/${activePlaylist.id}/tracks`;
  else if (playlistGrid) browsePath = '/playlists';
  else if (artistGrid) browsePath = '/artists';
  else if (selectedArtist) {
    browsePath = `/artists/${selectedArtist.id}/${albumGrid ? 'albums' : 'tracks'}`;
    if (album) parameters.set('album_id', album.id);
  } else if (album) browsePath = `/albums/${album.id}/tracks`;
  else if (albumGrid) browsePath = '/albums';
  if (album) parameters.set('fold_editions', '1');
  if (view === 'artists' && artistRole) parameters.set('role', artistRole);
  if (view === 'listening') parameters.set('played_only', 'true');
  if (sortable) {
    parameters.set('sort', catalogSort.sort);
    parameters.set('order', catalogSort.order);
  }
  if (kind === 'tracks') {
    for (const [key, value] of Object.entries(trackFilters)) parameters.set(key, value);
  }
  const browseSource = `${browsePath}?${parameters}`;
  const browseLibraryId = selectedArtist ? artistLibraryId : undefined;
  const browseIdentity = `${browseLibraryId ?? ''}|${revision}|${view}|${browseSource}|${activePlaylist?.version || 0}|${playlistGrid ? collectionRevision : 0}|${liveRules ? favorites.change : 0}`;
  const browse = useContinuousBrowse<Track | Album | Artist | Playlist>({
    identity: browseIdentity,
    path: browseSource,
    libraryId: browseLibraryId,
    enabled: !specialView && !(view === 'favorites' && !activePlaylist),
  });
  const visible = browse.page;
  const result = visible ? ({ kind, page: visible } as Result) : null;
  const originalPage = kind === 'tracks' ? (visible as TrackPage | null) : null;
  const [editions, setEditions] = useState(() => new Map<string, string>());
  const page = useMemo(
    () =>
      album && originalPage && editions.size
        ? { ...originalPage, items: albumEditions(originalPage.items, editions) }
        : originalPage,
    [album, originalPage, editions],
  );
  const selection = useTrackSelection(browseIdentity, page);
  const loading =
    browse.loading ||
    albumLoading ||
    (view === 'favorites' && !activePlaylist && collectionsLoading);
  const error =
    localError ||
    browse.error ||
    (view === 'favorites' && !activePlaylist && !collectionsLoading
      ? t('library.favoritesLoadFailed')
      : '');
  function setResult(update: SetStateAction<Result | null>) {
    browse.setPage((before) => {
      const wrapped = before ? ({ kind, page: before } as Result) : null;
      const updated = typeof update === 'function' ? update(wrapped) : update;
      return updated?.page as BrowsePage<Track | Album | Artist | Playlist> | null;
    });
  }
  const compactHistory =
    (view === 'listening' || view === 'favorites') &&
    !album &&
    !selectedArtist &&
    !query &&
    !hasTrackFilter &&
    !visible?.total;
  const indexEnabled =
    (visible?.total ?? 0) > 5 &&
    !specialView &&
    !activePlaylist &&
    !album &&
    view !== 'listening' &&
    kind !== 'playlists' &&
    (artistGrid || (catalogSort.order === 'asc' && ['title', 'name'].includes(catalogSort.sort)));
  const [browseIndex, setBrowseIndex] = useState<{ identity: string; index: BrowseIndex } | null>(
    null,
  );
  const [indexError, setIndexError] = useState(false);
  const [indexRevision, setIndexRevision] = useState(0);
  useEffect(() => {
    setIndexError(false);
    if (!indexEnabled) return;
    const controller = new AbortController();
    const indexParameters = new URLSearchParams({ kind, q: query, include_unavailable: 'true' });
    if (kind === 'tracks') {
      for (const [key, value] of Object.entries(trackFilters)) indexParameters.set(key, value);
    }
    if (selectedArtist) indexParameters.set('artist_id', selectedArtist.id);
    if (view === 'artists' && artistRole) indexParameters.set('role', artistRole);
    api<BrowseIndex>(`/browse-index?${indexParameters}`, {
      signal: controller.signal,
      headers: browseLibraryId ? { 'X-Wildstring-Library': browseLibraryId } : undefined,
    })
      .then((index) => {
        if (!controller.signal.aborted) setBrowseIndex({ identity: browseIdentity, index });
      })
      .catch(() => {
        if (!controller.signal.aborted) setIndexError(true);
      });
    return () => controller.abort();
  }, [browseIdentity, browseLibraryId, indexEnabled, indexRevision]);
  const listRoot = useRef<HTMLDivElement>(null);
  const listEnd = useRef<HTMLDivElement>(null);
  const trackMeasurements = useRef<TrackBlockMeasurements>(new Map());
  const listStart = useRef<HTMLDivElement>(null);
  const scrollToRestore = useRef<number | null>(null);
  const restoredY = useRef<number | null>(null);
  const pendingJump = useRef(false);
  const prependAnchor = useRef<{ id: string; top: number } | null>(null);
  const lastScroll = useRef(0);
  const upwardScroll = useRef(false);
  function repositionList(scroll: () => void) {
    scroll();
    // Jump/retry, prepend anchors and history restoration move the document too.
    // Record their final position before the queued scroll event is delivered so
    // only a later user scroll can trigger loading the previous window.
    lastScroll.current = window.scrollY;
    upwardScroll.current = false;
  }
  useEffect(() => {
    const scroll = () => {
      upwardScroll.current = window.scrollY < lastScroll.current;
      lastScroll.current = window.scrollY;
      if (
        upwardScroll.current &&
        browse.hasPrevious &&
        !browse.busy &&
        !browse.error &&
        listStart.current &&
        listStart.current.getBoundingClientRect().bottom > -200
      )
        loadPrevious();
    };
    window.addEventListener('scroll', scroll, { passive: true });
    return () => window.removeEventListener('scroll', scroll);
  });
  useLayoutEffect(() => {
    // Async workspaces consume the offset when their first page is ready.
    if (
      manageOpen ||
      accountOpen ||
      view === 'discover' ||
      view === 'books' ||
      view === 'podcasts' ||
      (!visible && !specialView)
    )
      return;
    if (prependAnchor.current) {
      const anchor = prependAnchor.current;
      const element = Array.from(
        listRoot.current?.querySelectorAll<HTMLElement>('[data-browse-id]') || [],
      ).find((item) => item.dataset.browseId === anchor.id);
      if (element)
        repositionList(() =>
          window.scrollBy({
            top: element.getBoundingClientRect().top - anchor.top,
            behavior: 'instant',
          }),
        );
      prependAnchor.current = null;
    } else if (pendingJump.current) {
      repositionList(() =>
        listRoot.current?.scrollIntoView({ block: 'start', behavior: 'instant' }),
      );
      pendingJump.current = false;
    } else if (scrollToRestore.current !== null) {
      const top = scrollToRestore.current;
      repositionList(() => window.scrollTo({ top, behavior: 'instant' }));
      restoredY.current = top > 0 ? window.scrollY : null;
      scrollToRestore.current = null;
    }
  }, [visible, lyricsOpen, navigation.length, manageOpen, accountOpen, specialView, view]);
  useEffect(() => {
    pendingJump.current = false;
    prependAnchor.current = null;
  }, [browseIdentity]);
  function loadPrevious() {
    if (browse.busy || !browse.hasPrevious) return;
    const first = listRoot.current?.querySelector<HTMLElement>('[data-browse-id]');
    if (first)
      prependAnchor.current = {
        id: first.dataset.browseId!,
        top: first.getBoundingClientRect().top,
      };
    void browse.loadPrevious();
  }
  useEffect(() => {
    if (!browse.hasNext || browse.busy || browse.error || !listEnd.current) return;
    const observer = new IntersectionObserver(
      ([entry]) => {
        // Clamping to page one must not count as scrolling into the next page.
        if (entry.isIntersecting && restoredY.current !== window.scrollY) void browse.loadNext();
        restoredY.current = null;
      },
      { rootMargin: '350px' },
    );
    observer.observe(listEnd.current);
    return () => observer.disconnect();
  }, [browseIdentity, visible, browse.busy, browse.error]);

  function catalogLocation(): CatalogLocation {
    return {
      entryId: catalogEntry.current?.id,
      view,
      manageOpen,
      accountOpen,
      album,
      selectedArtist,
      artistLibraryId,
      artistRole,
      trackFilters,
      artistView,
      playlist,
      query,
      draft,
      scroll: window.scrollY,
      space: temporary,
      libraryId: selectedLibrary(),
      playerOpen: lyricsOpen,
      queueOpen,
      managementTab,
      settingsLocation,
      intakeLocation,
    };
  }
  const bookDestination = useRef('');
  const archivePosition = useRef<ReaderPosition | null>(null);
  const detailToRestore = useRef<string | undefined>(undefined);
  const catalogSession = useRef<number>(
    window.history.state?.catalog?.userId === user.id && window.history.state.catalog.session
      ? window.history.state.catalog.session
      : performance.timeOrigin + performance.now(),
  );
  const catalogEntry = useRef<{ route: string; id: number; hasBack: boolean } | null>(null);
  const restoringCatalog = useRef(false);
  const catalogRoute = new URLSearchParams({ view });
  if (temporary) catalogRoute.set('space', temporary.id);
  if (manageOpen) catalogRoute.set('manage', '1');
  if (accountOpen) catalogRoute.set('settings', '1');
  if (album) catalogRoute.set('album', album.id);
  if (selectedArtist) catalogRoute.set('artist', selectedArtist.id);
  if (view === 'artists' && artistRole) catalogRoute.set('role', artistRole);
  for (const [key, value] of Object.entries(trackFilters)) catalogRoute.set(key, value);
  if (playlist) catalogRoute.set('playlist', playlist.id);
  if (query) catalogRoute.set('q', query);
  const agentHash =
    !manageOpen && !accountOpen && selectedAgentItem && selectedAgentItem.kind === view
      ? `#agent/${selectedAgentItem.kind}/${selectedAgentItem.id}`
      : '';
  const catalogPath = `/?${catalogRoute}${agentHash}`;
  function captureCatalogScroll() {
    const entry = window.history.state?.catalog;
    if (!entry || entry.session !== catalogSession.current) return;
    const current = catalogLocation();
    const tab = primaryEntries.find((item) => item === activeEntry);
    if (!manageOpen && !accountOpen && tab) {
      const params = new URLSearchParams(location.search);
      const detail =
        (view === 'books' && (params.has('book') || readingBookId())) ||
        (view === 'podcasts' && (params.has('show') || params.has('publisher')));
      tabs.current.set(tab, {
        location: current,
        navigation,
        selection: music ? selection.ids : null,
        detail: detail ? location.pathname + location.search : undefined,
      });
    }
    window.history.replaceState(
      { ...window.history.state, catalog: { ...entry, location: current, navigation } },
      '',
    );
  }
  useLayoutEffect(() => {
    const existing = window.history.state?.catalog;
    if (
      !catalogEntry.current &&
      !offlineStart &&
      existing?.userId === user.id &&
      existing.session === catalogSession.current
    ) {
      catalogEntry.current = existing;
      restoringCatalog.current = true;
      restoreLocation(existing.location, existing.id);
      setNavigation(existing.navigation);
      return;
    }
    const previous = catalogEntry.current;
    if (restoringCatalog.current) {
      restoringCatalog.current = false;
      return;
    }
    if (previous?.route === catalogPath) {
      if (
        existing?.id === previous.id &&
        ((album && existing.location.album?.track_count !== album.track_count) ||
          (manageOpen && existing.location.managementTab !== managementTab) ||
          (accountOpen && existing.location.settingsLocation.section !== settingsLocation.section))
      ) {
        captureCatalogScroll();
      }
      return;
    }
    const entry = {
      route: catalogPath,
      id: performance.timeOrigin + performance.now(),
      hasBack: previous !== null,
    };
    const state = {
      catalog: {
        ...entry,
        userId: user.id,
        session: catalogSession.current,
        location: catalogLocation(),
        navigation,
      },
    };
    if (bookDestination.current) {
      const readerPosition = archivePosition.current;
      window.history.pushState(
        { ...state, workspaceDetail: readerPosition ? 'assistant' : 'discover', readerPosition },
        '',
        bookDestination.current,
      );
      bookDestination.current = '';
      archivePosition.current = null;
    } else if (previous) window.history.pushState(state, '', catalogPath);
    else window.history.replaceState({ ...state, workspaceDetail: false }, '');
    if (detailToRestore.current) {
      window.history.pushState({ ...state, workspaceDetail: true }, '', detailToRestore.current);
      detailToRestore.current = undefined;
    }
    catalogEntry.current = entry;
  }, [catalogPath, album, managementTab, settingsLocation, navigation, user.id]);
  useEffect(() => {
    // The list restores its own scroll after the catalog window has rendered.
    const previousRestoration = window.history.scrollRestoration;
    window.history.scrollRestoration = 'manual';
    const rememberScroll = () => {
      const entry = catalogEntry.current;
      if (entry) sessionStorage.setItem(scrollPrefix + entry.id, String(window.scrollY));
    };
    const restore = (event: PopStateEvent) => {
      const entry = event.state?.catalog;
      if (!entry) return;
      if (entry.userId !== user.id || entry.session !== catalogSession.current) {
        window.history.replaceState(null, '', '/');
        return;
      }
      if (entry.id === catalogEntry.current?.id) return;
      rememberScroll();
      catalogEntry.current = entry;
      restoringCatalog.current = true;
      navigationRequest.current?.abort();
      collectionRequest.current?.abort();
      setCollectionBusy(false);
      setFocusPodcastId(null);
      setManagementAction(null);
      setNotificationsOpen(false);
      restoreLocation(entry.location, entry.id);
      setNavigation(entry.navigation);
    };
    window.addEventListener('pagehide', rememberScroll);
    window.addEventListener('popstate', restore);
    return () => {
      window.removeEventListener('pagehide', rememberScroll);
      window.removeEventListener('popstate', restore);
      window.history.scrollRestoration = previousRestoration;
    };
  }, [user.id]);
  function closeSettingsWorkspace() {
    if (window.history.state?.catalog?.hasBack) window.history.back();
    else {
      setManageOpen(false);
      setAccountOpen(false);
      selectLibrary(temporary?.kind === 'music' ? temporary.id : '');
    }
    setManagementAction(null);
  }
  function rememberLocation() {
    captureCatalogScroll();
    const location = catalogLocation();
    setNavigation((items) => [...items, location]);
    return location;
  }
  function restoreLocation(previous: CatalogLocation, historyId?: number) {
    selectLibrary(previous.libraryId || '');
    setTemporary(previous.space);
    setView(previous.view);
    setManageOpen(previous.manageOpen);
    setAccountOpen(previous.accountOpen);
    setManagementTab(previous.managementTab);
    setSettingsLocation({
      ...previous.settingsLocation,
      section: lastPersonalSection(previous.settingsLocation.section),
    });
    setIntakeLocation(previous.intakeLocation ?? {});
    setAlbumLoading(false);
    setAlbum(previous.album);
    setSelectedArtist(previous.selectedArtist);
    setArtistLibraryId(previous.artistLibraryId);
    setArtistRole(previous.artistRole);
    setTrackFilters(previous.trackFilters ?? {});
    setViewingTrackInfo(null);
    setArtistView(previous.artistView);
    setPlaylist(previous.playlist);
    setQuery(previous.query);
    setDraft(previous.draft);
    setLyricsOpen(previous.playerOpen);
    setQueueOpen(previous.queueOpen);
    setError('');
    scrollToRestore.current = previous.scroll;
    if (historyId !== undefined) {
      const key = scrollPrefix + historyId;
      const saved = sessionStorage.getItem(key);
      if (saved !== null) {
        scrollToRestore.current = Number(saved);
        sessionStorage.removeItem(key);
      }
    }
  }
  function backToLocation() {
    const previous = navigation.at(-1);
    if (
      previous?.entryId &&
      previous.entryId !== catalogEntry.current?.id &&
      catalogEntry.current?.hasBack
    ) {
      window.history.back();
      return;
    }
    if (!previous) {
      if (album) {
        setAlbumLoading(false);
        setAlbum(null);
        clearSearch();
      } else if (selectedArtist) switchView('artists');
      else switchView('playlists');
      return;
    }
    navigationRequest.current?.abort();
    setNavigation((items) => items.slice(0, -1));
    restoreLocation(previous);
  }
  function clearQuery() {
    navigationRequest.current?.abort();
    setDraft('');
    setQuery('');
    setError('');
  }
  function clearSearch() {
    clearQuery();
    setTrackFilters({});
  }
  const [context, setContext] = useState<AssistantContext>();
  const [assistantId, setAssistantId] = useState<string>();
  function ask(context: AssistantContext) {
    switchView('assistant');
    setContext(context);
  }
  function switchView(target: View, resetHistory = true) {
    if (target === 'notifications') {
      setNotificationsOpen(true);
      return;
    }
    setNotificationsOpen(false);
    if (target === 'assistant-settings') return openPersonalSettings('assistant');
    if (target === 'devices') return openPersonalSettings('downloads');
    if (!Object.hasOwn(labels, target)) return;
    captureCatalogScroll();
    if (
      target === view &&
      !manageOpen &&
      !accountOpen &&
      (target === 'books' || target === 'podcasts')
    )
      resetWorkspaceDetail(target);
    if (resetHistory) {
      setTemporary(undefined);
      selectLibrary('');
    }
    setAccountOpen(false);
    writePreference('wildstring:active_view', target);
    collectionRequest.current?.abort();
    collectionRequest.current = null;
    setCollectionBusy(false);
    setManageOpen(false);
    if (resetHistory) setNavigation([]);
    window.scrollTo(0, 0);
    setContext(undefined);
    setAssistantId(undefined);
    setReviewScope(undefined);
    setView(target);
    setAlbumLoading(false);
    setAlbum(null);
    setSelectedArtist(null);
    setArtistLibraryId(undefined);
    setPlaylist(null);
    clearSearch();
  }
  useEffect(() => {
    const openLink = () => {
      const match = /^#agent\/(drafts|tasks)\/([A-Za-z0-9_-]{1,128})$/.exec(location.hash);
      if (!match) return;
      const kind = match[1] as 'drafts' | 'tasks';
      openAgentItem(kind, match[2]);
    };
    openLink();
    window.addEventListener('hashchange', openLink);
    return () => window.removeEventListener('hashchange', openLink);
  }, []);
  function switchArtistTab(target: 'tracks' | 'albums') {
    setArtistView(target);
    setAlbum(null);
    clearSearch();
  }
  function openArtist(item: Artist, libraryId?: string) {
    rememberLocation();
    switchView('artists', false);
    setSelectedArtist(item);
    setArtistLibraryId(libraryId);
    setArtistView('tracks');
  }
  function openTrackFilter(filter: TrackFilter, value: string) {
    rememberLocation();
    switchView('tracks', false);
    setTrackFilters({ [filter]: value });
    setRevision((value) => value + 1);
    setLyricsOpen(false);
    setQueueOpen(false);
  }
  async function openArtistName(name: string, role = '', libraryId?: string) {
    const query = richMetadataFilters ? name : name.trim();
    if (!query) return;
    navigationRequest.current?.abort();
    if ([...query].length > (richMetadataFilters ? 1024 : 256)) {
      setNotice(t('library.artistNotFound', { name: query }));
      return;
    }
    const controller = new AbortController();
    navigationRequest.current = controller;
    setNotice(t('library.openingArtist', { name: query }));
    try {
      const params = new URLSearchParams({ q: query, limit: '20', offset: '0' });
      if (role) params.set('role', role);
      if (richMetadataFilters) params.set('exact', 'true');
      const normalized = richMetadataFilters ? '' : normalizeArtistName(query);
      let item: Artist | undefined;
      let offset = 0;
      while (true) {
        params.set('offset', String(offset));
        const result = await api<ArtistPage>(`/artists?${params}`, {
          signal: controller.signal,
          headers: libraryId ? { 'X-Wildstring-Library': libraryId } : undefined,
        });
        if (controller.signal.aborted) return;
        item = richMetadataFilters
          ? result.items[0]
          : result.items.find((candidate) => normalizeArtistName(candidate.name) === normalized);
        offset += result.items.length;
        if (richMetadataFilters || item || !result.items.length || offset >= result.total) break;
      }
      if (!item) {
        setNotice(t('library.artistNotFound', { name: query }));
        return;
      }
      openArtist(item, libraryId);
      setArtistRole(role);
      setLyricsOpen(false);
      setQueueOpen(false);
    } catch (error) {
      if (!controller.signal.aborted) {
        setNotice(error instanceof ApiError ? error.message : t('library.artistOpenFailed'));
      }
    } finally {
      if (navigationRequest.current === controller) navigationRequest.current = null;
    }
  }
  function openPlayerTrackInfo(track: Track) {
    setViewingTrackInfo(track);
    if (track.label !== undefined || usingOfflineAccess() || !navigator.onLine) return;
    void api<Track>(`/tracks/${encodeURIComponent(track.id)}`)
      .then((full) => {
        player.refreshTrack(full);
        setViewingTrackInfo((current) => (current === track ? full : current));
      })
      .catch(() => {
        // The dialog can still display the queue's basic metadata.
      });
  }
  function openPlaylist(item: Playlist) {
    rememberLocation();
    window.scrollTo(0, 0);
    setView(item.kind === 'favorites' ? 'favorites' : 'playlists');
    setPlaylist(item.kind === 'favorites' ? null : item);
    setSelectedArtist(null);
    setArtistLibraryId(undefined);
    setAlbumLoading(false);
    setAlbum(null);
    clearSearch();
  }
  async function openTrackAlbum(
    track: Pick<Track, 'id' | 'album_id' | 'album' | 'artists' | 'cover_id'>,
  ) {
    if (!track.album_id) return;
    navigationRequest.current?.abort();
    const previousLocation = rememberLocation();
    switchView('albums', false);
    const controller = new AbortController();
    navigationRequest.current = controller;
    setAlbum({
      id: track.album_id,
      title: track.album || t('library.unknownAlbum'),
      artists: track.artists,
      track_count: 0,
      duration_ms: 0,
      cover_track_id: track.id,
      cover_id: track.cover_id,
    });
    setAlbumLoading(true);
    setLyricsOpen(false);
    setQueueOpen(false);
    try {
      const target = await api<Album>(
        `/albums/${encodeURIComponent(track.album_id)}?include_unavailable=true`,
        {
          signal: controller.signal,
        },
      );
      if (controller.signal.aborted) return;
      setAlbum(target);
      setAlbumLoading(false);
    } catch {
      if (!controller.signal.aborted) {
        setAlbumLoading(false);
        // A missing album should leave the caller where they were and offer a
        // stable, user-facing retry message. In particular, callers opened
        // from the player need the player dialog restored so the message is
        // visible there instead of being hidden behind the album view.
        navigationRequest.current?.abort();
        if (previousLocation.entryId !== catalogEntry.current?.id) window.history.back();
        else {
          setNavigation((items) => items.slice(0, -1));
          restoreLocation(previousLocation);
        }
        setNotice(t('library.albumGone'));
      }
    } finally {
      if (navigationRequest.current === controller) navigationRequest.current = null;
    }
  }
  function search(event: FormEvent) {
    event.preventDefault();
    navigationRequest.current?.abort();
    captureCatalogScroll();
    setNavigation([]);
    setError('');
    window.scrollTo(0, 0);
    setAlbumLoading(false);
    setAlbum(null);
    setQuery(draft.trim());
    setRevision((value) => value + 1);
  }
  const uploads = useMusicUploads();
  useEffect(() => {
    if (
      uploads.libraryId &&
      sharing.data &&
      !sharing.data.spaces.some(
        (s) => s.kind === 'music' && s.id === uploads.libraryId && s.role === 'manager',
      )
    )
      resetMusicUploadManager();
  }, [sharing.data, uploads.libraryId]);
  const showUploadPill = uploads.uploading && !(manageOpen && managementTab === 'intake');
  const uploadPillLabel =
    uploads.speedBps > 0
      ? t('musicUploader.miniProgressSpeed', {
          completed: uploads.completedCount,
          total: uploads.items.length,
          percent: uploads.percent,
          speed: formatBytes(uploads.speedBps),
        })
      : t('musicUploader.miniProgress', {
          completed: uploads.completedCount,
          total: uploads.items.length,
          percent: uploads.percent,
        });
  function logout() {
    resetMusicUploadManager();
    void onLogout().catch(() => setError(t('library.logoutFailed')));
  }
  function updateList(list: Playlist) {
    setPlaylist((current) => (current?.id === list.id ? list : current));
    setCatalog((current) => current.map((item) => (item.id === list.id ? list : item)));
    setCollectionRevision((value) => value + 1);
  }
  async function addToPlaylist(track: Track, list: Playlist) {
    if (playlistPending.current.has(list.id)) return;
    playlistPending.current.add(list.id);
    mutationEpoch.current++;
    setNotice(t('library.addingTo', { name: list.name }));
    try {
      const updated = await api<Playlist>(`/playlists/${list.id}/tracks`, {
        method: 'POST',
        body: JSON.stringify({ version: list.version, track_ids: [track.id] }),
      });
      updateList(updated);
      setNotice(t('library.addedTo', { name: list.name }));
    } catch (reason) {
      setNotice(reason instanceof ApiError ? reason.message : t('library.addFailed'));
      setCollectionRevision((value) => value + 1);
    } finally {
      playlistPending.current.delete(list.id);
    }
  }
  async function editPlaylistTrack(tracks: Track[], direction?: -1 | 1) {
    const [track] = tracks;
    if (!activePlaylist || playlistPending.current.has(activePlaylist.id)) return;
    const list = activePlaylist;
    playlistPending.current.add(list.id);
    mutationEpoch.current++;
    const before = result;
    let optimistic = before;
    if (tracks.length === 1 && before?.kind === 'tracks') {
      const items = [...before.page.items];
      const from = items.findIndex((item) => item.id === track.id);
      if (from >= 0) {
        if (direction) {
          const to = from + direction;
          if (to >= 0 && to < items.length) [items[from], items[to]] = [items[to], items[from]];
        } else items.splice(from, 1);
        optimistic = {
          kind: 'tracks',
          page: { ...before.page, items, total: before.page.total - (direction ? 0 : 1) },
        };
        setResult(optimistic);
      }
    }
    setNotice(direction ? t('library.savingOrder') : t('library.removing'));
    try {
      const updated = await api<Playlist>(
        `/playlists/${list.id}/${direction ? 'move' : 'tracks'}`,
        {
          method: direction ? 'POST' : 'DELETE',
          body: JSON.stringify(
            direction
              ? { version: list.version, track_id: track.id, direction }
              : { version: list.version, track_ids: tracks.map((item) => item.id) },
          ),
        },
      );
      updateList(updated);
      setNotice(direction ? t('library.orderUpdated') : t('library.removedFromPlaylist'));
    } catch (reason) {
      if (optimistic !== before)
        setResult((current) => (current?.page === optimistic?.page ? before : current));
      setNotice(reason instanceof ApiError ? reason.message : t('library.playlistChangeReverted'));
      setCollectionRevision((value) => value + 1);
    } finally {
      playlistPending.current.delete(list.id);
    }
  }
  async function completeCollection({
    target,
    primary,
    albumId,
    download = false,
  }: { target?: Track; primary?: Track; albumId?: string; download?: boolean } = {}) {
    if (collectionRequest.current && (download || savingCollection.current)) return;
    savingCollection.current = download;
    collectionRequest.current?.abort();
    const controller = new AbortController();
    collectionRequest.current = controller;
    setCollectionBusy(true);
    setNotice(download ? t('library.preparingOffline') : t('library.loadingFullQueue'));
    try {
      const source = albumId
        ? `/albums/${encodeURIComponent(albumId)}/tracks?fold_editions=1`
        : browseSource;
      if (download) {
        const collection = await collectTracks(source, controller.signal, browseLibraryId);
        if (controller.signal.aborted) return;
        const tracks = albumEditions(collection, editions).filter(
          (track) => !trackUnavailableReason(track),
        );
        if (!tracks.length) throw new Error(t('library.noPlayableTracks'));
        await saveDownloads(tracks);
        setNotice(t('library.offlineAdded', { count: tracks.length }));
      } else {
        // The card counts physical tracks. Only the folded page knows the playback total.
        const visible = albumId
          ? await api<TrackPage>(`${source}&limit=${MUSIC_QUEUE_LIMIT}`, {
              signal: controller.signal,
              libraryId: browseLibraryId,
            })
          : originalPage;
        if (!visible || controller.signal.aborted) return;
        const choices = target && primary ? new Map(editions).set(primary.id, target.id) : editions;
        const items = albumEditions(visible.items, choices);
        const row = target ? items.findIndex((track) => track.id === target.id) : 0;
        if (row < 0) throw new Error(t('library.trackRemovedFromCollection'));
        if (choices !== editions) setEditions(choices);
        const { total } = visible;
        const selected = target ? visible.offset + row : undefined;
        const count = await player.startCollection(
          { ...visible, items },
          selected,
          controller,
          async (offset, count, signal) =>
            albumEditions(
              await catalogMusicWindow(source, total, offset, count, signal, browseLibraryId),
              choices,
            ),
        );
        if (count && !controller.signal.aborted) setNotice(t('library.fullQueueReady', { count }));
      }
    } catch (e) {
      if (!controller.signal.aborted)
        setNotice(e instanceof Error ? e.message : t('library.fullCollectionFailed'));
    } finally {
      if (collectionRequest.current === controller) {
        collectionRequest.current = null;
        setCollectionBusy(false);
      }
    }
  }
  async function onSplit(track: Track) {
    if (!hasSplitTracks(track)) {
      setSplittingTrack(track);
      return;
    }
    if (!(await confirmAction(t('trackSplit.confirmUndo', { title: track.title })))) return;
    try {
      const { removed } = await api<{ removed: number }>(
        `/manage/tracks/${encodeURIComponent(track.id)}/unsplit`,
        { method: 'POST', libraryId: track.library_id },
      );
      refreshLibrary();
      setNotice(t('trackSplit.undone', { count: removed }));
    } catch (error) {
      setNotice(splitError(error));
    }
  }

  const operations: TrackOperations = {
    canSplit,
    onSplit,
    favorites,
    onOpenAlbum: (track) => void openTrackAlbum(track),
    onDownload: (tracks) => {
      void saveDownloads(tracks)
        .then(() =>
          setNotice(
            tracks.length === 1
              ? t('library.offlineDownloadAdded')
              : t('library.offlineAdded', { count: tracks.length }),
          ),
        )
        .catch((e) => setNotice(e instanceof Error ? e.message : t('library.offlineSaveFailed')));
    },
    playlists: catalog.filter((item) => item.kind === 'manual' && item.id !== activePlaylist?.id),
    onAdd: addToPlaylist,
    onChoosePlaylist: (tracks) => setTransfer({ kind: 'tracks', tracks }),
    onEdit: setEditingTrack,
    canEditTrack,
    canManageTrack,
    onFileInfo: setViewingFileTrack,
    onAsk: hasAI
      ? (track) =>
          ask({ kind: 'track', title: track.title, id: track.id, by: track.artists.join(' / ') })
      : undefined,
    onTrackInfo: setViewingTrackInfo,
    onRefresh: (track) =>
      setMetadataRefresh({
        scope: 'track',
        libraryId: track.library_id,
        id: track.id,
        label: track.title,
      }),
    ...(activePlaylist?.kind === 'manual'
      ? {
          onRemove: (tracks: Track[]) => void editPlaylistTrack(tracks),
          onMove: (track: Track, direction: -1 | 1) => void editPlaylistTrack([track], direction),
        }
      : {}),
  };
  const [panel, setPanel] = useState<'search' | 'help' | null>(null);
  function playNext(track: Track) {
    if (player.playNext(track)) setNotice(t('trackActions.playNextNotice', { title: track.title }));
    else setNotice(t('trackActions.queueFull'));
  }
  const volumeHintAnchor = () =>
    document.querySelector('.book-reader-layout[open]') ||
    document.querySelector('.fullscreen-player .volume input') ||
    document.querySelector('.player .volume input') ||
    document.body;
  useShortcuts(
    listRoot,
    setPanel,
    (id) => {
      const track = page?.items.find((item) => item.id === id);
      if (track) playNext(track);
    },
    {
      adjust: (deltaPercent) => {
        if (cast.activeTargetId && !offline) {
          if (!cast.activeDevice?.capabilities.can_set_volume) {
            castHint(volumeHintAnchor(), t('cast.noVolume'));
            return;
          }
          const current = cast.activeState?.volume ?? 25;
          void cast.setRemoteVolume(Math.max(0, Math.min(100, Math.round(current + deltaPercent))));
          return;
        }
        player.stepVolume(deltaPercent);
      },
      toggleMute: () => {
        if (cast.activeTargetId && !offline) {
          if (!cast.activeDevice?.capabilities.can_mute) {
            castHint(volumeHintAnchor(), t('cast.noMute'));
            return;
          }
          void cast.setRemoteMute(!cast.activeState?.muted);
          return;
        }
        player.toggleMute();
      },
    },
  );
  async function saveEditor(list: Playlist) {
    setEditor(null);
    setCollectionRevision((value) => value + 1);
    openPlaylist(list);
  }
  async function deletePlaylist(target = activePlaylist) {
    if (
      !target ||
      !(await confirmAction(t('library.deletePlaylistConfirm', { name: target.name })))
    )
      return;
    try {
      await api(`/playlists/${target.id}?version=${target.version}`, {
        method: 'DELETE',
      });
      switchView('playlists');
      followPlaylist(currentUser.id, target.id, false);
      setCollectionRevision((value) => value + 1);
    } catch (reason) {
      setNotice(reason instanceof ApiError ? reason.message : t('library.playlistDeleteFailed'));
    }
  }
  const playingTrack = bookAudio.book
    ? null
    : cast.activeTargetId
      ? cast.activeTrack
      : player.current;
  const spaceBack = space && navigation.at(-1)?.manageOpen && (
    <button
      className="text-button space-back"
      onClick={backToLocation}
      aria-label={t('library.backToName', { name: t('nav.manage') })}
    >
      <Icon name="back" />
      {space.name}
    </button>
  );
  const filterKind =
    music && view !== 'favorites' && view !== 'playlists' && !album && !selectedArtist
      ? 'music'
      : view === 'books'
        ? 'book'
        : null;
  const displayedLibraries = spaces.filter((item) => item.displayed && item.kind === filterKind);
  const libraryFilter = filterKind && displayedLibraries.length > 1 && (
    <FilterPill
      className="library-filter"
      aria-label={t(filterKind === 'music' ? 'sharing.filterMusic' : 'sharing.filterBook')}
      value={space?.id ?? ''}
      title={space?.name}
      onValueChange={(selectedValue) => {
        captureCatalogScroll();
        const id = selectedValue;
        selectLibrary(filterKind === 'music' ? id : '');
        setTemporary(id ? { kind: filterKind, id } : undefined);
      }}
      items={[
        { value: '', label: t(filterKind === 'music' ? 'sharing.allMusic' : 'sharing.allBooks') },
        ...displayedLibraries.map((item) => ({ value: item.id, label: item.name })),
      ]}
    />
  );
  const isMusicOverview = music && !album && !selectedArtist && !playlist && view !== 'favorites';
  const collectionCount = t(`collection.count.${kind}`, {
    count: visible?.total ?? 0,
    value: visible?.total ?? '—',
  });
  const title =
    album?.title ||
    selectedArtist?.name ||
    (view === 'favorites' ? t('views.favorites') : activePlaylist?.name);
  const albumMeta = [album?.release_date?.slice(0, 4), album?.label, album?.genres?.join(' / ')]
    .filter(Boolean)
    .join(' · ');
  const albumArtists = album && (selectedArtist ? [selectedArtist.name] : album.artists);
  const subtitle =
    album && albumArtists ? (
      <>
        {albumArtists.length
          ? albumArtists.map((name, index) => (
              <Fragment key={name}>
                {index > 0 && ' / '}
                <button
                  className="track-artist-link"
                  onClick={() => void openArtistName(name, '', album.library_id ?? browseLibraryId)}
                >
                  {name}
                </button>
              </Fragment>
            ))
          : t('library.unknownArtist')}
        {' · '}
        {collectionCount}
        {' · '}
        {time(
          (page?.discs?.reduce((total, disc) => total + disc.duration_ms, 0) ?? album.duration_ms) /
            1000,
        )}
      </>
    ) : selectedArtist ? (
      t('library.artistSubtitle', {
        albums: selectedArtist.album_count,
        tracks: selectedArtist.track_count,
        duration: time(selectedArtist.duration_ms / 1000),
      })
    ) : activePlaylist ? (
      t('library.playlistSubtitle', {
        count: activePlaylist.track_count,
        duration: time(activePlaylist.duration_ms / 1000),
      })
    ) : query ? (
      `“${query}”`
    ) : (
      ''
    );
  function enterSpace(item: { kind: 'book' | 'music'; id: string }) {
    rememberLocation();
    switchView(item.kind === 'music' ? 'tracks' : 'books', false);
    selectLibrary(item.kind === 'music' ? item.id : '');
    setTemporary({ kind: item.kind, id: item.id });
  }
  function openOrganize(
    target: OrganizeView,
    location: IntakeLocation = {},
    draftsFilter?: 'pending',
  ) {
    setSelectedAgentItem(null);
    setIntakeLocation(location);
    setOrganizeDraftsFilter(draftsFilter);
    switchView(target);
    if (target === 'folders') selectLibrary(folderSpace?.id ?? '');
  }
  function openPodcastShow(id: string) {
    setLyricsOpen(false);
    setQueueOpen(false);
    setFocusPodcastId(id);
    switchView('podcasts');
  }
  const draftActions: DraftActions = {
    play: (tracks) => player.start(tracks, 0),
    append: (tracks) =>
      setNotice(player.addToQueue(tracks) ? t('companion.queued') : t('trackActions.queueFull')),
    next: playNext,
    onApplied: () => {
      refreshLibrary();
      setCollectionRevision((v) => v + 1);
      void inbox.refresh();
    },
    onDraft: (id) => openAgentItem('drafts', id),
  };
  const renderAssistant = (reader?: ReaderChat) => (
    <AssistantEntry
      {...draftActions}
      onOpenArchive={async (hit, conversationId, signal) => {
        if (hit.kind === 'podcast') {
          const track = await readPodcastTrack(hit.episode_id, signal);
          await player.playPodcastEpisode(track, { seconds: hit.start_sec });
        } else if (hit.kind === 'lyrics') {
          const track = await api<Track>('/tracks/' + encodeURIComponent(hit.track_id), { signal });
          player.start([track], 0, (hit.start_ms ?? 0) / 1000);
        } else if (hit.kind === 'audiobook' || hit.format === 'audiobook') {
          const book = await api<Book>('/books/' + encodeURIComponent(hit.book_id), { signal });
          bookAudio.open(book, true, hit.chapter_index, {
            position: Math.round(hit.start_sec * 1000),
          });
        } else {
          bookDestination.current = `/books/${encodeURIComponent(hit.book_id)}/read`;
          archivePosition.current =
            hit.format === 'pdf'
              ? { spine_index: hit.page, block_index: 0, char_offset: 0 }
              : {
                  spine_index: hit.spine_index,
                  block_index: hit.block_index,
                  char_offset: hit.char_offset,
                };
          switchView('books');
          setAssistantId(conversationId);
        }
      }}
      onOpenDrafts={openDrafts}
      initialContext={reader ? undefined : context}
      initialConversationId={reader ? undefined : assistantId}
      reader={reader}
    />
  );
  function quickAssistant(target: ComponentProps<typeof QuickAssistant>['target']) {
    return (
      <Suspense fallback={null}>
        <QuickAssistant
          key={target.id}
          target={target}
          actions={draftActions}
          onContinue={(id) => {
            switchView('assistant');
            setAssistantId(id);
          }}
        />
      </Suspense>
    );
  }
  const activeEntry = music ? 'music' : footprint ? 'profile' : organizing ? 'organize' : view;
  // A different tab's library must not remount the hidden shelf and discard its filters.
  const shelfSpace = view === 'books' ? temporary : tabs.current.get('books')?.location.space;
  const shelfId = shelfSpace?.kind === 'book' ? shelfSpace.id : undefined;
  const organizerTitle = canOrganize
    ? t('nav.organize')
    : view === 'drafts'
      ? t('nav.personalDrafts')
      : t(labels[view]);
  const workspaceEntries: Array<'assistant' | 'organize'> = [];
  if (hasAI) workspaceEntries.push('assistant');
  if (canOrganize) workspaceEntries.push('organize');
  function enter(entry: Entry) {
    if (entry === 'account') return openPersonalSettings();
    if (entry === 'manage') return openManagement();
    if (entry === 'organize') return openOrganize(organizeViews[0]);
    if (entry === 'profile' || entry === 'assistant') return switchView(entry);
    const reselect = entry === activeEntry && !manageOpen && !accountOpen;
    const saved = tabs.current.get(entry);
    if (saved && !reselect) {
      captureCatalogScroll();
      navigationRequest.current?.abort();
      collectionRequest.current?.abort();
      setNotificationsOpen(false);
      setManagementAction(null);
      setContext(undefined);
      setFocusPodcastId(null);
      writePreference('wildstring:active_view', saved.location.view);
      detailToRestore.current = saved.detail;
      restoreLocation({ ...saved.location, playerOpen: false, queueOpen: false });
      // The parent belongs to this tab, not to the last browser history entry.
      setNavigation(saved.navigation.map((item) => ({ ...item, entryId: undefined })));
      selection.restore(saved.selection);
      return;
    }
    switchView(entry === 'music' ? 'albums' : entry);
    if (reselect) {
      tabs.current.delete(entry);
      scrollToRestore.current = null;
      if (entry !== 'music') setResets((before) => ({ ...before, [entry]: before[entry] + 1 }));
    }
  }
  const nav = (target: Entry) => {
    const { icon, label } = navigationEntries[target];
    const current = target === (manageOpen ? 'manage' : accountOpen ? 'account' : activeEntry);
    return (
      <button
        key={target}
        className={`nav-button ${target}-entry ${current ? 'nav-current' : ''}`}
        aria-current={current ? 'page' : undefined}
        onClick={() => enter(target)}
      >
        <span className="nav-icon" aria-hidden="true">
          {icon ? <Icon name={icon} /> : <AccountAvatar user={currentUser} />}
        </span>
        <span className="nav-label">{t(label)}</span>
      </button>
    );
  };
  const searchField = (
    <form className="search" onSubmit={search} role="search" autoComplete="off">
      <label className="sr-only" htmlFor="search">
        {t('nav.searchLabel')}
      </label>
      <input
        id="search"
        type="search"
        name="wildstring-library-query"
        autoComplete="off"
        spellCheck={false}
        placeholder={
          artistGrid
            ? t('nav.searchArtists')
            : playlistGrid
              ? t('nav.searchPlaylists')
              : selectedArtist
                ? t('nav.searchInArtist', { name: selectedArtist.name })
                : t('nav.searchAll')
        }
        maxLength={256}
        value={draft}
        onChange={(event) => setDraft(event.target.value)}
      />
      <button type="submit" aria-label={t('nav.search')}>
        <Icon name="search" />
      </button>
    </form>
  );
  const headingId =
    view === 'favorites' ? '' : (album?.id ?? selectedArtist?.id ?? activePlaylist?.id ?? view);
  const headingKind = view === 'favorites' ? 'favorite' : activePlaylist ? 'playlist' : 'music';
  const headingCover =
    album?.cover_track_id || selectedArtist?.cover_track_id || activePlaylist?.cover_track_id;
  const playCollection = kind === 'tracks' && (
    <button
      className="primary collection-play"
      disabled={loading || !!error || !page?.items.length || collectionBusy}
      onClick={() => void completeCollection()}
    >
      <Icon name="play" />
      <ActionLabel
        active={collectionBusy}
        alternate={t('library.preparing')}
        label={
          (page?.total ?? 0) > MUSIC_QUEUE_LIMIT
            ? t('library.playFromStart')
            : album
              ? t('library.playAlbum')
              : selectedArtist
                ? t('library.playArtist')
                : activePlaylist
                  ? t('library.playPlaylist')
                  : t('library.playAll')
        }
      />
    </button>
  );
  const orderFiltered = !!query || !!draft.trim() || hasTrackFilter;
  const multiSelect = kind === 'tracks' && (
    <button
      className="collection-select"
      aria-pressed={selection.active}
      disabled={!page?.items.length}
      onClick={() => selection.setIds(selection.active ? null : new Set())}
    >
      <Icon name="select" />
      {t('library.multiSelect')}
    </button>
  );
  const moreCollection = kind === 'tracks' && (
    <details
      className="collection-menu"
      ref={collectionMenu}
      onKeyDown={(event) => {
        if (event.key !== 'Escape' || !event.currentTarget.open) return;
        event.stopPropagation();
        closeCollectionMenu(event.currentTarget);
      }}
      onToggle={(event) => fitCollectionMenu(event.currentTarget)}
    >
      <summary aria-label={t('library.collectionMoreAria')}>
        <Icon name="more" />
      </summary>
      <div>
        {activePlaylist && (
          <button
            disabled={!activePlaylist.track_count}
            onClick={(event) => {
              closeCollectionMenu(event.currentTarget);
              setTransfer({ kind: 'copy', source: activePlaylist });
            }}
          >
            <Icon name="playlist" />
            {t('library.copyPlaylist')}
          </button>
        )}
        {activePlaylist?.kind === 'manual' && (
          <>
            <button
              disabled={orderFiltered}
              aria-describedby={orderFiltered ? 'order-filter' : undefined}
              onClick={(event) => {
                closeCollectionMenu(event.currentTarget);
                setReordering(activePlaylist);
              }}
            >
              <Icon name="queue" />
              {t('order.edit')}
            </button>
            {orderFiltered && (
              <small id="order-filter" className="muted">
                {t('order.filtered')}
              </small>
            )}
          </>
        )}
        {activePlaylist && activePlaylist.kind !== 'favorites' && (
          <button
            onClick={(event) => {
              closeCollectionMenu(event.currentTarget);
              setEditor({ initial: activePlaylist });
            }}
          >
            <Icon name="edit" />
            {t('library.editPlaylist')}
          </button>
        )}
        {hasAI && activePlaylist && (
          <button
            onClick={(event) => {
              closeCollectionMenu(event.currentTarget);
              ask({ kind: 'playlist', id: activePlaylist.id, title: activePlaylist.name });
            }}
          >
            <Icon name="assistant" />
            {t('companion.ask')}
          </button>
        )}
        <button
          disabled={loading || collectionBusy || !page?.items.length}
          onClick={(event) => {
            closeCollectionMenu(event.currentTarget);
            void completeCollection({ download: true });
          }}
        >
          <Icon name="download" />
          {t('library.saveCollectionOffline')}
        </button>
        {album && hasRole(musicRole(album), 'editor') && (
          <button
            onClick={(event) => {
              closeCollectionMenu(event.currentTarget);
              setEditingAlbum(album);
            }}
          >
            <Icon name="edit" />
            {t('library.editAlbumAndCover')}
          </button>
        )}
        {album && musicRole(album) === 'manager' && (
          <button
            disabled={albumLoading}
            onClick={(event) => {
              closeCollectionMenu(event.currentTarget);
              setLyricScanAlbum(album.id);
            }}
          >
            <Icon name="music" />
            {t('library.updateAlbumLyrics')}
          </button>
        )}
        {album && musicRole(album) === 'manager' && (
          <button
            onClick={(event) => {
              closeCollectionMenu(event.currentTarget);
              setMetadataRefresh({
                scope: 'album',
                libraryId: album.library_id,
                id: album.id,
                label: album.title,
              });
            }}
          >
            <Icon name="refresh" />
            {t('library.refreshAlbumMetadata')}
          </button>
        )}
        {activePlaylist && activePlaylist.kind !== 'favorites' && (
          <button
            className="danger-text"
            onClick={(event) => {
              closeCollectionMenu(event.currentTarget);
              void deletePlaylist();
            }}
          >
            <Icon name="remove" />
            {t('library.deletePlaylist')}
          </button>
        )}
      </div>
    </details>
  );
  return (
    <Spaces.Provider value={spaces}>
      {panel === 'help' && <ShortcutHelp close={() => setPanel(null)} />}
      {panel === 'search' && (
        <CommandSearch
          close={() => setPanel(null)}
          operations={operations}
          play={player.playSearch}
          next={playNext}
          openCollection={(result) => {
            setLyricsOpen(false);
            setQueueOpen(false);
            if (result.group === 'artists') openArtist(result.item);
            else if (result.group === 'albums') {
              rememberLocation();
              switchView('albums', false);
              setAlbum(result.item);
            } else {
              setManageOpen(false);
              setAccountOpen(false);
              openPlaylist(result.item);
            }
          }}
        />
      )}
      <div className="app-shell" inert={lyricsOpen} aria-hidden={lyricsOpen || undefined}>
        <aside className="sidebar">
          <Brand onClick={() => switchView('discover')} />
          <button
            className="nav-button command-trigger"
            onClick={() => setPanel('search')}
            aria-keyshortcuts="Control+k Meta+k"
          >
            <span className="nav-icon" aria-hidden="true">
              <Icon name="search" />
            </span>
            <span className="nav-label">{t('commands.search')}</span>
            <kbd>{searchKey}</kbd>
          </button>
          {draggedTrack && (
            <nav
              className="sidebar-navigation playlist-targets"
              aria-label={t('trackActions.addToPlaylist')}
            >
              <p className="sidebar-group-label">{t('trackActions.addToPlaylist')}</p>
              {operations.playlists.map((list) => (
                <button
                  key={list.id}
                  className="nav-button"
                  data-drop={dropTarget === list.id}
                  onDragOver={(event) => {
                    event.preventDefault();
                    event.dataTransfer.dropEffect = 'copy';
                    setDropTarget(list.id);
                  }}
                  onDragLeave={(event) => {
                    if (!event.currentTarget.contains(event.relatedTarget as Node | null))
                      setDropTarget('');
                  }}
                  onDrop={(event) => {
                    event.preventDefault();
                    setDraggedTrack(null);
                    setDropTarget('');
                    void addToPlaylist(draggedTrack, list);
                  }}
                >
                  <Icon name="playlist" />
                  <span className="ellipsis">{list.name}</span>
                </button>
              ))}
            </nav>
          )}
          <nav aria-label={t('nav.main')} className="sidebar-navigation" hidden={!!draggedTrack}>
            <div className="sidebar-group" role="group" aria-label={t('nav.content')}>
              {primaryEntries.map(nav)}
            </div>
            {workspaceEntries.length > 0 && (
              <div className="sidebar-group" role="group" aria-label={t('nav.workspace')}>
                {workspaceEntries.map(nav)}
              </div>
            )}
          </nav>
          <div className="sidebar-bottom">
            {canManage && nav('manage')}
            {nav('profile')}
            <div className="sidebar-account">
              {nav('account')}
              <button
                type="button"
                className="nav-button shortcut-help-entry"
                aria-label={t('commands.shortcutsNav')}
                title={t('commands.shortcutsNav') + ' (?)'}
                onClick={() => setPanel('help')}
                aria-keyshortcuts="Shift+Slash"
              >
                <span className="nav-icon" aria-hidden="true">
                  <Icon name="keyboard" />
                </span>
              </button>
            </div>
            {!accountOpen && <DesktopInstall compact playing={playing} />}
            {showUploadPill && (
              <button
                type="button"
                className="sidebar-upload-pill tnum"
                onClick={() => openManagement('intake')}
                aria-label={uploadPillLabel}
                title={uploadPillLabel}
              >
                <Icon name="upload" />
                <span>{uploadPillLabel}</span>
              </button>
            )}
            <ControlRow className="sidebar-bottom-actions">
              <ThemeToggleCompact />
              <button
                className="text-button logout-link"
                aria-label={t('nav.logout')}
                onClick={logout}
                title={t('nav.logout')}
              >
                {t('nav.logoutArrow')}
              </button>
            </ControlRow>
          </div>
        </aside>
        {manageOpen && !canManage && sharing.feedback}
        {manageOpen && canManage && (
          <Suspense
            fallback={
              <LoadingPlaceholder as="p" role="status" className="workspace-empty">
                {t('library.openingWorkspace')}
              </LoadingPlaceholder>
            }
          >
            <Management
              player={player}
              onOpenDrafts={openDrafts}
              requestedTab={managementTab}
              onTabChanged={(tab) => {
                setManagementTab(tab);
                setManagementAction(null);
              }}
              revision={revision}
              onBack={closeSettingsWorkspace}
              canEditTrack={canEditTrack}
              onSplit={onSplit}
              canSplit={canSplit}
              onEdit={setEditingTrack}
              onChanged={refreshLibrary}
              onRefresh={() =>
                setMetadataRefresh({
                  scope: 'library',
                  libraryId: managementLibrary(),
                  label: t('library.entireLibrary'),
                })
              }
              onViewPodcast={openPodcastShow}
              onOpenAlbums={() => {
                const id = managementLibrary();
                rememberLocation();
                switchView('albums', false);
                selectLibrary(id);
                setTemporary({ kind: 'music', id });
              }}
              onOpenMusicLibrary={(id) => {
                setFocusPodcastId(null);
                enterSpace({ kind: 'music', id });
              }}
              onOpenBookLibrary={(id) => {
                setFocusPodcastId(null);
                enterSpace({ kind: 'book', id });
              }}
              profile={profile}
              initialAction={managementAction}
            />
          </Suspense>
        )}
        {accountOpen && (
          <PersonalSettings
            key={connectionSettingsRevision}
            playing={playing}
            user={currentUser}
            player={player}
            cast={cast}
            section={settingsLocation.section}
            onSection={(section) => setSettingsLocation({ section })}
            sharingFeedback={sharing.feedback}
            initialSubmission={settingsLocation.submission}
            initialAssistantTab={settingsLocation.assistantTab}
            onUserChange={setCurrentUser}
            onBack={closeSettingsWorkspace}
            onPodcasts={() => switchView('podcasts')}
            onOpenShortcuts={() => setPanel('help')}
          />
        )}
        <main
          className={`library library-context ${album ? 'is-album' : ''}`}
          hidden={manageOpen || accountOpen}
        >
          <header className="topbar topbar-context">
            <div className="topbar-brand">
              {footprint && view !== 'profile' ? (
                <button className="text-button" onClick={() => switchView('profile')}>
                  <Icon name="back" />
                  {t('views.profile')}
                </button>
              ) : (
                <span className="mobile-brand">{t('nav.mobileBrand')}</span>
              )}
              <button className="mobile-logout text-button" onClick={logout}>
                {t('nav.logout')}
              </button>
            </div>
            {showUploadPill && (
              <button
                type="button"
                className="sidebar-upload-pill mobile-upload-pill tnum"
                onClick={() => openManagement('intake')}
                aria-label={uploadPillLabel}
              >
                <Icon name="upload" />
                <span>{uploadPillLabel}</span>
              </button>
            )}
            <Select
              className="mobile-section"
              aria-label={t('nav.browseMode')}
              value={organizing && !canOrganize ? null : activeEntry}
              placeholder={organizerTitle}
              onValueChange={(entry) => enter(entry as Entry)}
              onReselect={(entry) => {
                if (primaryEntries.some((tab) => tab === entry)) enter(entry as Primary);
              }}
              items={[
                ...primaryEntries,
                ...workspaceEntries,
                ...(canManage ? ['manage' as const] : []),
                'profile' as const,
                'account' as const,
              ].map((entry) => ({ value: entry, label: t(navigationEntries[entry].label) }))}
            />
            <ControlRow size="lg" className="topbar-actions">
              <div className="notification-popover-wrap" ref={notificationWrapRef}>
                <button
                  ref={notificationTriggerRef}
                  type="button"
                  className={`notification-entry icon-button ${notificationsOpen ? 'selected' : ''}`}
                  aria-label={t('views.notifications')}
                  aria-expanded={notificationsOpen}
                  aria-controls={notificationsOpen ? 'notification-popover' : undefined}
                  data-help={
                    inbox.unread
                      ? t('nav.unread', { count: inbox.unread })
                      : t('views.notifications')
                  }
                  onClick={() => setNotificationsOpen((open) => !open)}
                >
                  <Icon name="bell" />
                  {inbox.unread > 0 && (
                    <span aria-hidden="true" className="notification-corner-count">
                      {inbox.unread > 99 ? '99+' : inbox.unread}
                    </span>
                  )}
                </button>
                {notificationsOpen && (
                  <Notifications
                    showPersonalDrafts={!!sharing.data && !canOrganize}
                    onOpenDrafts={openDrafts}
                    inbox={inbox}
                    onOpen={openNotificationAction}
                    onChanged={() => {
                      refreshLibrary();
                      setCollectionRevision((value) => value + 1);
                      void inbox.refresh();
                    }}
                    onClose={() => {
                      setNotificationsOpen(false);
                      notificationTriggerRef.current?.focus();
                    }}
                  />
                )}
              </div>
            </ControlRow>
          </header>
          <BookAudioElement session={bookAudio} />
          {space?.kind === 'music' && !album && !selectedArtist && !playlist && spaceBack}
          {(view === 'discover' || isMusicOverview || view === 'listening') && <AmbientGlow />}
          <Workspace
            active={view === 'discover' && !manageOpen && !accountOpen}
            key={resets.discover}
          >
            <Discover
              key={JSON.stringify([
                currentUser.id,
                ...spaces.filter((item) => item.displayed).map((item) => [item.kind, item.id]),
              ])}
              onDisplay={() => openPersonalSettings('display')}
              sharing={sharing}
              restoreScroll={scrollToRestore}
              owner={profile === 'owner'}
              onAssistant={hasAI ? () => switchView('assistant') : undefined}
              onPodcasts={() => switchView('podcasts')}
              onOpenMusicLibraries={() => openManagement('libraries')}
              onBook={(book, resume) => {
                if (resume && book.resume_kind === 'listening') {
                  if (bookAudio.book?.id === book.id) bookAudio.togglePlay();
                  else bookAudio.open(book, true);
                  return;
                }
                bookDestination.current = resume
                  ? `/books/${book.id}/read`
                  : `/?view=books&book=${book.id}`;
                switchView('books');
              }}
              onAlbum={(item) => {
                rememberLocation();
                switchView('albums', false);
                setAlbum(item);
              }}
              cast={cast}
              playingBookId={bookAudio.playing ? bookAudio.book?.id : undefined}
              playlists={operations.playlists}
              onOpenAlbum={operations.onOpenAlbum!}
              player={player}
              favorites={favorites}
              onConnections={owner ? openModelConnections : undefined}
              onSaved={(list) => {
                setCollectionRevision((v) => v + 1);
                setNotice(t('library.savedName', { name: list.name }));
              }}
            />
          </Workspace>
          {(view === 'profile' || view === 'stats') && (
            <PersonalFootprint
              user={currentUser}
              view={view}
              onOpen={switchView}
              player={player}
              favorites={favorites}
            />
          )}
          {view === 'offline' && (
            <OfflinePanel
              player={player}
              onSettings={() => openPersonalSettings('downloads')}
              onBrowse={() => switchView('tracks')}
            />
          )}
          <Suspense
            fallback={
              <LoadingPlaceholder as="p" role="status" className="workspace-empty">
                {t('library.openingWorkspace')}
              </LoadingPlaceholder>
            }
          >
            <Workspace active={view === 'books' && !focusPodcastId} key={'books-' + resets.books}>
              <Bookshelf
                restoreScroll={scrollToRestore}
                onAsk={hasAI ? ask : undefined}
                renderQuick={
                  hasAI
                    ? (book) =>
                        quickAssistant({
                          kind: 'book',
                          id: book.id,
                          title: book.title,
                          by: book.authors?.join(' / ') || '',
                        })
                    : undefined
                }
                renderAssistant={renderAssistant}
                onOpenDrafts={openDrafts}
                key={`${currentUser.id}:${shelfId ?? ''}`}
                spaceBack={spaceBack}
                libraryFilter={libraryFilter}
                initialLibraryId={shelfId}
                owner={currentUser.profile === 'owner'}
                onOpenBookIntake={(bookLibraryId) =>
                  openOrganize('intake', { scope: 'books', bookLibraryId })
                }
                audioSession={bookAudio}
                focusedBook={focusedAudioBook}
                onFocusBookHandled={() => setFocusedAudioBook(null)}
                onConnections={owner ? openModelConnections : undefined}
                onNotice={setNotice}
              />
            </Workspace>
            <Workspace
              active={view === 'podcasts' || !!focusPodcastId}
              key={'podcasts-' + resets.podcasts}
            >
              <PodcastsPage
                restoreScroll={scrollToRestore}
                sharingFeedback={sharing.feedback}
                favorites={favorites.episodes}
                userId={currentUser.id}
                onNotice={setNotice}
                owner={owner}
                currentPodcastId={playingTrack?.podcast_id}
                currentEpisodeId={
                  playingTrack?.podcast_id ? playingTrack.id.replace(/^podcast_ep_/, '') : null
                }
                isPlayingPodcast={Boolean(
                  playingTrack?.podcast_id && (cast.activeTargetId ? cast.playing : player.playing),
                )}
                queuedEpisodeIds={player.podcastQueueItems.map((item) => item.episode_id)}
                focusPodcastId={focusPodcastId}
                onFocusHandled={() => {
                  setFocusPodcastId(null);
                }}
                onQueueTrack={(track, next) => {
                  if (next) return player.playNext(track);
                  return player.enqueue(track);
                }}
                onPlayTrack={(track, restart) => void player.playPodcastEpisode(track, { restart })}
                onPlaySegment={
                  cast.activeTargetId && !cast.activeDevice?.capabilities.can_seek
                    ? undefined
                    : (track, seconds) => void player.playPodcastEpisode(track, { seconds })
                }
                onPlayQueue={player.playPodcastQueue}
                onRemoveQueuedEpisode={(id) => {
                  player.removePodcastQueueEpisode(id);
                }}
              />
            </Workspace>
            {view === 'assistant' && hasAI && renderAssistant()}
            {organizing && !accountOpen && !manageOpen && (
              <BrowseShell
                className="workspace-page"
                header={<PageHeader className="organize-heading" title={organizerTitle} />}
              >
                {canOrganize && (
                  <ControlStrip>
                    <SegmentedControl<OrganizeView>
                      label={t('nav.organize')}
                      value={view}
                      onValueChange={(target) => openOrganize(target)}
                      items={organizeViews.map((target) => ({
                        value: target,
                        label: t(labels[target]),
                      }))}
                    />
                  </ControlStrip>
                )}
                {view === 'review' && canReview && (
                  <MetadataQueue
                    onChanged={() => {
                      refreshLibrary();
                      void inbox.refresh();
                    }}
                  />
                )}
                {view === 'folders' && folderSpace && (
                  <>
                    {editableMusic.length > 1 && (
                      <FilterPill
                        aria-label={t('manageScope.music')}
                        value={folderSpace.id}
                        onValueChange={selectLibrary}
                        items={editableMusic.map((item) => ({ value: item.id, label: item.name }))}
                      />
                    )}
                    <FolderMetadataEditor
                      key={folderSpace.id}
                      local={
                        folderSpace.role === 'manager' && folderSpace.storage_backend === 'local'
                      }
                      onChanged={refreshLibrary}
                      onOpenAlbums={() => {
                        rememberLocation();
                        switchView('albums', false);
                        setTemporary({ kind: 'music', id: folderSpace.id });
                      }}
                      onViewJob={(id) => {
                        writePreference('wildstring:management-library:music', folderSpace.id);
                        setManagementAction({ type: 'job', id });
                        openManagement('jobs');
                      }}
                    />
                  </>
                )}
                {view === 'drafts' && (
                  <Drafts
                    reviewScope={reviewScope}
                    onExitScope={() => openDrafts()}
                    onGenerated={(draft) => openAgentItem('drafts', draft.id)}
                    selectedId={
                      selectedAgentItem?.kind === 'drafts' ? selectedAgentItem.id : undefined
                    }
                    initialFilter={organizeDraftsFilter}
                    onChanged={() => {
                      refreshLibrary();
                      setCollectionRevision((value) => value + 1);
                      void inbox.refresh();
                    }}
                  />
                )}
                {view === 'intake' && canImport && (
                  <OrganizeIntake
                    location={intakeLocation}
                    owner={profile === 'owner'}
                    onBookSettings={() => openManagement('book-libraries')}
                    onMusicSettings={(id) => {
                      selectLibrary(id);
                      openManagement('intake');
                    }}
                    onMusicLibraries={() => openManagement('libraries')}
                  />
                )}
                {view === 'tasks' && (
                  <AgentTasks
                    onDraft={(id) => openAgentItem('drafts', id)}
                    onAlbum={(track, id) => {
                      setSelectedAgentItem({ kind: 'tasks', id });
                      void openTrackAlbum(track);
                    }}
                    selectedId={
                      selectedAgentItem?.kind === 'tasks' ? selectedAgentItem.id : undefined
                    }
                  />
                )}
                {!organizeViews.includes(view) &&
                  view !== 'tasks' &&
                  (sharing.feedback ?? <p role="alert">{t('metadataReview.permissionError')}</p>)}
              </BrowseShell>
            )}
          </Suspense>
          {!specialView && (
            <PageHeader
              className="topbar-music-overview"
              title={
                isMusicOverview
                  ? t('views.music')
                  : view === 'listening'
                    ? t('views.listening')
                    : undefined
              }
              search={searchField}
              action={
                playlistGrid && (
                  <Button onClick={() => setEditor({ initial: null })}>
                    <Icon name="add" /> {t('library.newPlaylist')}
                  </Button>
                )
              }
            />
          )}
          <div hidden={specialView} className={album ? 'album-layout' : undefined}>
            {music && !isMusicOverview && (
              <DetailHeroShell
                artworkId={headingId}
                className={`collection-heading ${album ? 'album-detail' : ''} ${album || selectedArtist ? 'album-heading' : ''}`}
              >
                <div className="collection-heading-main">
                  <div>
                    <button className="back-button text-button" onClick={backToLocation}>
                      <Icon name="back" />{' '}
                      {navigation.at(-1)?.playerOpen
                        ? t('library.backToPlayer')
                        : navigation.at(-1)?.manageOpen
                          ? t('library.backToName', { name: t('nav.manage') })
                          : navigation.at(-1)?.accountOpen
                            ? t('library.backToName', { name: t('nav.account') })
                            : navigation.at(-1)?.view === 'discover'
                              ? t('library.backToName', { name: t('views.discover') })
                              : album
                                ? selectedArtist
                                  ? t('library.backToName', { name: selectedArtist.name })
                                  : t('library.backToAlbum')
                                : selectedArtist
                                  ? t('library.backToArtists')
                                  : t('library.backToPlaylists')}
                    </button>
                    <h1>{title}</h1>
                    {subtitle && <p className="muted">{subtitle}</p>}
                    {albumMeta && <p className="muted album-meta">{albumMeta}</p>}
                  </div>
                  {view === 'favorites' || !headingCover ? (
                    <span className="cover album-heading-cover">
                      <Artwork kind={headingKind} entityId={headingId} />
                    </span>
                  ) : (
                    <Cover
                      key={`${headingCover}-${revision}`}
                      trackId={headingCover}
                      coverId={(album ?? selectedArtist ?? activePlaylist)?.cover_id}
                      entityId={headingId}
                      kind={headingKind}
                      size={320}
                      className={`album-heading-cover ${selectedArtist && !album ? 'artist-portrait' : ''}`}
                    />
                  )}
                </div>
                {album && (
                  <ControlRow className="album-actions">
                    {playCollection}
                    {moreCollection}
                  </ControlRow>
                )}
                {album?.description && <AlbumDescription key={album.id} text={album.description} />}
              </DetailHeroShell>
            )}
            <div className={album ? 'album-songs' : undefined}>
              {hasTrackFilter && (
                <ControlRow className="track-filter-bar">
                  {(['tag', 'genre', 'label'] as const).map((key) => {
                    const value = trackFilters[key];
                    if (!value) return null;
                    const label = t(`trackInfo.filters.${key}`, { value });
                    return (
                      <button
                        key={key}
                        type="button"
                        className="track-info-chip"
                        aria-label={t('trackInfo.removeFilter', { label })}
                        onClick={() => {
                          captureCatalogScroll();
                          setTrackFilters((current) => {
                            const next = { ...current };
                            delete next[key];
                            return next;
                          });
                        }}
                      >
                        {label} <Icon name="close" />
                      </button>
                    );
                  })}
                </ControlRow>
              )}
              <ControlRow size="lg" className="library-toolbar">
                {isMusicOverview && (
                  <ControlStrip className="music-modes" filters={libraryFilter}>
                    <SegmentedControl<MusicTab>
                      label={t('nav.musicViews')}
                      value={view}
                      items={musicTabs.map((tab) => ({ value: tab, label: t(labels[tab]) }))}
                      onValueChange={(tab) => switchView(tab, tab === 'playlists')}
                    />
                    <span className="collection-stat tnum">{collectionCount}</span>
                    {query && <span className="music-search-term muted">{subtitle}</span>}
                  </ControlStrip>
                )}

                {album && <h2 className="album-track-heading">{t('library.tabTracks')}</h2>}
                <ControlRow size="lg" className="toolbar-actions">
                  {selectedArtist && !album && (
                    <div
                      className="view-switch"
                      role="group"
                      aria-label={t('library.viewSwitchAria')}
                    >
                      <button
                        aria-pressed={artistView === 'tracks'}
                        onClick={() => switchArtistTab('tracks')}
                      >
                        {t('library.tabTracks')}
                      </button>
                      <button
                        aria-pressed={artistView === 'albums'}
                        onClick={() => switchArtistTab('albums')}
                      >
                        {t('library.tabAlbums')}
                      </button>
                    </div>
                  )}
                  {view === 'artists' && !album && (
                    <label className="artist-role">
                      <span className="sr-only">{t('library.roleLabel')}</span>
                      <FilterPill
                        aria-label={t('library.roleSelectAria')}
                        value={artistRole}
                        onValueChange={(selectedValue) => {
                          setArtistRole(selectedValue);
                          setSelectedArtist(null);
                          setArtistLibraryId(undefined);
                          setAlbum(null);
                        }}
                        items={[
                          { value: '', label: t('library.roleAll') },
                          { value: 'album_artist', label: t('library.roleAlbumArtist') },
                          { value: 'artist', label: t('library.roleArtist') },
                          { value: 'vocalist', label: t('library.roleVocalist') },
                          { value: 'lyricist', label: t('library.roleLyricist') },
                          { value: 'composer', label: t('library.roleComposer') },
                          { value: 'arranger', label: t('library.roleArranger') },
                        ]}
                      />
                    </label>
                  )}
                  {!album && !compactHistory && playCollection}
                  {activePlaylist?.kind === 'manual' && (
                    <button
                      className="collection-add"
                      onClick={() => setTransfer({ kind: 'search', target: activePlaylist })}
                    >
                      <Icon name="add" />
                      {t('library.addSongs')}
                    </button>
                  )}
                  {!compactHistory && multiSelect}
                  {hasAI && album && (
                    <button
                      onClick={() =>
                        ask({
                          kind: 'album',
                          title: album.title,
                          id: album.id,
                          by: album.artists.join(' / '),
                        })
                      }
                    >
                      {t('companion.ask')}
                    </button>
                  )}
                  {!album && (!compactHistory || (activePlaylist && hasAI)) && moreCollection}
                  {view === 'tracks' && !album && !hasTrackFilter && (
                    <AddMusic onChanged={refreshLibrary} />
                  )}
                  {sortable && !compactHistory && (
                    <CatalogSortControl
                      context={sortContext}
                      selection={catalogSort}
                      change={changeCatalogSort}
                    />
                  )}
                  {query && !album && (
                    <button className="text-button" onClick={clearQuery}>
                      {t('library.clearSearch')}
                    </button>
                  )}
                </ControlRow>
                <button
                  className="icon-button library-refresh"
                  onClick={() => setRevision((value) => value + 1)}
                  title={t('library.refreshLibrary')}
                  aria-label={t('library.refreshLibrary')}
                  aria-busy={loading}
                  disabled={loading}
                >
                  <Icon name="refresh" />
                </button>
              </ControlRow>
              {hasAI &&
                album &&
                quickAssistant({
                  kind: 'album',
                  id: album.id,
                  title: album.title,
                  by: album.artists.join(' / '),
                  library: album.library_id || '',
                  canEdit: hasRole(musicRole(album), 'editor'),
                })}
              {!specialView &&
                (activePlaylist?.kind === 'manual' || activePlaylist?.kind === 'favorites') && (
                  <MissingTracks
                    key={activePlaylist.id}
                    playlistId={activePlaylist.id}
                    onChanged={refreshLibrary}
                    revision={revision}
                  />
                )}
              {localError && visible && (
                <div className="browse-error" role="alert">
                  <span>{localError}</span>
                  <button onClick={() => setError('')}>{t('library.close')}</button>
                </div>
              )}
              {error && !visible ? (
                <div className="empty" role="alert">
                  <h2>{t('library.libraryUnavailable')}</h2>
                  <p>{error}</p>
                  <button
                    onClick={() => {
                      setError('');
                      if (view === 'favorites' && !activePlaylist)
                        setCollectionRevision((value) => value + 1);
                      else browse.retry();
                    }}
                  >
                    {t('library.reconnect')}
                  </button>
                </div>
              ) : loading ? (
                albumLoading ? (
                  <AlbumSkeleton />
                ) : (
                  <LoadingPlaceholder className="empty" role="status">
                    {t('library.loadingMusic')}
                  </LoadingPlaceholder>
                )
              ) : !activePlaylist &&
                !playlistGrid &&
                view !== 'listening' &&
                sharing.data &&
                !spaces.some((item) => item.kind === 'music' && item.displayed) ? (
                <div className="empty">
                  <h2>
                    {t(
                      spaces.some((item) => item.kind === 'music')
                        ? 'sharing.noneDisplayed'
                        : 'musicLibraries.noPlayableMusic',
                    )}
                  </h2>
                  <button onClick={() => openPersonalSettings('display')}>
                    {t('settings.display')}
                  </button>
                </div>
              ) : !visible?.items.length ? (
                <div className="empty">
                  <span className="empty-symbol">≋</span>
                  <h2>
                    {query || hasTrackFilter
                      ? kind === 'artists'
                        ? t('library.noMatchArtists')
                        : kind === 'albums'
                          ? t('library.noMatchAlbums')
                          : kind === 'playlists'
                            ? t('library.noMatchPlaylists')
                            : t('library.noMatchTracks')
                      : activePlaylist?.kind === 'favorites'
                        ? t('library.emptyFavorites')
                        : activePlaylist?.kind === 'smart'
                          ? t('library.emptySmart')
                          : activePlaylist
                            ? t('library.emptyPlaylist')
                            : view === 'listening'
                              ? t('library.emptyListening')
                              : artistGrid
                                ? t('library.emptyArtists')
                                : t('library.emptyLibrary')}
                  </h2>
                  {!hasTrackFilter && (
                    <p>
                      {query
                        ? t('library.noMatchHint')
                        : activePlaylist?.kind === 'favorites'
                          ? t('library.favoritesHint')
                          : activePlaylist?.kind === 'smart'
                            ? t('library.smartHint')
                            : activePlaylist
                              ? t('library.playlistHint')
                              : view === 'listening'
                                ? t('library.listeningHint')
                                : t('library.libraryHint')}
                    </p>
                  )}
                </div>
              ) : (
                <div
                  ref={listRoot}
                  tabIndex={-1}
                  className={`continuous-content ${indexEnabled ? 'has-alphabet' : ''}`}
                  data-testid="continuous-list"
                >
                  <div ref={listStart} className="browse-boundary">
                    {browse.hasPrevious && (
                      <button disabled={browse.busy} onClick={loadPrevious}>
                        {kind === 'tracks'
                          ? t('library.loadPrevTracks')
                          : kind === 'albums'
                            ? t('library.loadPrevAlbums')
                            : t('library.loadPrevArtists')}
                      </button>
                    )}
                  </div>
                  {kind === 'artists' ? (
                    <div className="artist-grid" aria-label={t('library.artistsGridAria')}>
                      {(visible as ArtistPage).items.map((item) => (
                        <MediaCard key={item.id} data-browse-id={item.id}>
                          <button
                            className="artist-card"
                            aria-label={t('library.viewArtistAria', { name: item.name })}
                            onClick={() => openArtist(item)}
                          >
                            <Cover
                              trackId={item.cover_track_id}
                              coverId={item.cover_id}
                              entityId={item.id}
                              size={320}
                            />
                            <strong>{item.name}</strong>
                            <small>
                              {t('library.artistCardStats', {
                                albums: item.album_count,
                                tracks: item.track_count,
                              })}
                            </small>
                          </button>
                        </MediaCard>
                      ))}
                    </div>
                  ) : kind === 'playlists' ? (
                    <div className="playlist-grid" aria-label={t('library.playlistsGridAria')}>
                      {(visible as PlaylistPage).items.map((item) => (
                        <MediaCard className="playlist-tile" key={item.id}>
                          <button
                            className={`playlist-card ${item.kind}`}
                            data-browse-id={item.id}
                            aria-label={t('library.openPlaylistAria', {
                              name: item.kind === 'favorites' ? t('views.favorites') : item.name,
                            })}
                            onClick={() => openPlaylist(item)}
                            onContextMenu={(event) => {
                              if (keepNativeContextMenu(event.target)) return;
                              event.preventDefault();
                              event.currentTarget.focus({ preventScroll: true });
                              setPlaylistMenu({
                                item,
                                anchor: menuPoint(event.clientX, event.clientY),
                              });
                            }}
                          >
                            {item.kind !== 'favorites' && item.cover_track_id ? (
                              <Cover
                                trackId={item.cover_track_id}
                                coverId={item.cover_id}
                                entityId={item.id}
                                kind="playlist"
                                size={320}
                              />
                            ) : (
                              <span className="playlist-art">
                                <Artwork
                                  kind={item.kind === 'favorites' ? 'favorite' : 'playlist'}
                                  entityId={item.id}
                                />
                              </span>
                            )}
                            <strong>
                              {item.kind === 'favorites' ? t('views.favorites') : item.name}
                            </strong>
                            <span>
                              {item.kind === 'favorites'
                                ? t('library.kindFavorites')
                                : item.kind === 'smart'
                                  ? t('library.kindSmart')
                                  : t('library.kindManual')}{' '}
                              {t('library.playlistCardCount', { count: item.track_count })}
                            </span>
                          </button>
                          <button
                            className="playlist-menu-trigger icon-button"
                            aria-haspopup="menu"
                            aria-expanded={playlistMenu?.item.id === item.id}
                            aria-label={t('library.playlistActionsAria', { name: item.name })}
                            onClick={(event) => {
                              setPlaylistMenu({ item, anchor: event.currentTarget });
                            }}
                          >
                            <Icon name="more" />
                          </button>
                        </MediaCard>
                      ))}
                    </div>
                  ) : kind === 'albums' ? (
                    <div className="album-grid" aria-label={t('library.albumsGridAria')}>
                      {(visible as AlbumPage).items.map((item) => (
                        <MediaCard
                          className="album-card"
                          key={item.id}
                          data-browse-id={item.id}
                          onContextMenu={(event) => {
                            if (keepNativeContextMenu(event.target)) return;
                            event.preventDefault();
                            event.currentTarget
                              .querySelector<HTMLButtonElement>('.album-card-action')
                              ?.focus({ preventScroll: true });
                            setAlbumMenu({ item, anchor: menuPoint(event.clientX, event.clientY) });
                          }}
                        >
                          <button
                            type="button"
                            className="album-card-action"
                            aria-haspopup="menu"
                            aria-expanded={albumMenu?.item.id === item.id}
                            aria-label={t('library.albumActionsAria', { name: item.title })}
                            onClick={(event) => {
                              event.stopPropagation();
                              setAlbumMenu({ item, anchor: event.currentTarget });
                            }}
                          >
                            <Icon name="more" />
                          </button>
                          <button
                            className="album-card-main"
                            aria-label={t('library.openAlbumAria', { name: item.title })}
                            onClick={() => {
                              navigationRequest.current?.abort();
                              rememberLocation();
                              window.scrollTo(0, 0);
                              setAlbumLoading(false);
                              setAlbum(item);
                            }}
                          >
                            <Cover
                              key={`${item.id}-${revision}`}
                              trackId={item.cover_track_id}
                              coverId={item.cover_id}
                              entityId={item.id}
                              size={320}
                            />
                            <strong>{item.title}</strong>
                            <small>
                              {t('library.albumCardStats', {
                                count: item.track_count,
                                duration: time(item.duration_ms / 1000),
                              })}
                            </small>
                          </button>
                          <span className="album-card-artists">
                            {item.artists.length
                              ? item.artists.map((name, artistIndex) => (
                                  <span key={`${name}-${artistIndex}`}>
                                    {artistIndex > 0 && <span aria-hidden="true"> / </span>}
                                    <button
                                      type="button"
                                      className="album-artist-link"
                                      onClick={() =>
                                        void openArtistName(
                                          name,
                                          '',
                                          item.library_id ?? browseLibraryId,
                                        )
                                      }
                                    >
                                      {name}
                                    </button>
                                  </span>
                                ))
                              : t('library.unknownArtist')}
                          </span>
                        </MediaCard>
                      ))}
                    </div>
                  ) : (
                    page && (
                      <TrackList
                        selection={selection}
                        onTrackDrag={(track) => {
                          setDraggedTrack(track);
                          setDropTarget('');
                        }}
                        page={page}
                        player={player}
                        onNotice={setNotice}
                        revision={revision}
                        operations={operations}
                        measurements={trackMeasurements.current}
                        anchorID={prependAnchor.current?.id}
                        onPlay={(target, primary) => void completeCollection({ target, primary })}
                        onOpenArtist={(name, track) =>
                          void openArtistName(name, '', track.library_id)
                        }
                        showStats={view === 'listening'}
                        statsSort={statsSort}
                        album={
                          albumArtists && originalPage
                            ? { artists: albumArtists, page: originalPage }
                            : undefined
                        }
                        groupDiscs={!!album && ['track_number', 'title'].includes(catalogSort.sort)}
                      />
                    )
                  )}
                  <div ref={listEnd} className="browse-boundary" aria-live="polite">
                    {browse.busy ? (
                      <span>{t('library.loadingMore')}</span>
                    ) : browse.error ? (
                      <>
                        <span role="alert">{browse.error}</span>
                        <button onClick={browse.retry}>{t('library.retryLoad')}</button>
                      </>
                    ) : browse.hasNext ? (
                      <button onClick={() => void browse.loadNext()}>
                        {t('library.loadMore')}
                      </button>
                    ) : (
                      <span>{t('library.endOfList', { count: visible.total, unit })}</span>
                    )}
                  </div>
                  {indexEnabled && browseIndex?.identity === browseIdentity && (
                    <AlphabetRail
                      index={browseIndex.index}
                      onJump={(offset) => {
                        selection.setIds(null);
                        pendingJump.current = true;
                        void browse.jump(offset);
                      }}
                    />
                  )}
                  {indexEnabled && indexError && (
                    <button
                      className="text-button"
                      onClick={() => setIndexRevision((value) => value + 1)}
                    >
                      {t('library.indexRetry')}
                    </button>
                  )}
                </div>
              )}
            </div>
          </div>
        </main>
        {queueOpen && (
          <button
            className="queue-dismiss-scrim"
            tabIndex={-1}
            aria-label={t('library.closeQueueAria')}
            onClick={() => setQueueOpen(false)}
          />
        )}
        <AnimatePresence>
          {queueOpen && (
            <QueuePanel
              player={player}
              cast={cast}
              onClose={() => setQueueOpen(false)}
              onNotice={setNotice}
            />
          )}
        </AnimatePresence>
        <PlayerBar
          handoff={<PlaybackSync player={player} bookAudio={bookAudio} userId={currentUser.id} />}
          hidden={!!offline}
          onOpenPodcast={openPodcastShow}
          player={player}
          cast={cast}
          queueOpen={queueOpen}
          onQueue={() => {
            setQueueOpen(!queueOpen);
            setLyricsOpen(false);
            setNotificationsOpen(false);
          }}
          onLyrics={() => {
            setLyricsOpen(!lyricsOpen);
            setQueueOpen(false);
          }}
          lyricsOpen={lyricsOpen}
          favorites={favorites}
          onOpenArtist={(name, track) => void openArtistName(name, '', track.library_id)}
          onOpenAlbum={(track) => void openTrackAlbum(track)}
          bookAudio={bookAudio}
          onOpenBook={(book) => {
            setFocusedAudioBook(book);
            setFocusPodcastId(null);
            switchView('books');
          }}
        />
      </div>
      <Feedback
        position={lyricsOpen ? 'top-center' : cast.activeTargetId ? 'top-right' : 'bottom-center'}
        offset={{
          top: lyricsOpen ? 12 : 94,
          bottom: 'var(--feedback-bottom)',
        }}
        mobileOffset={{
          top: lyricsOpen ? 12 : 100,
          bottom: 'var(--feedback-bottom)',
        }}
      />
      <AnimatePresence>
        {(lyricsOpen || navigation.some((location) => location.playerOpen)) && (
          <NowPlaying
            onOpenPodcast={openPodcastShow}
            active={lyricsOpen}
            player={player}
            cast={cast}
            onClose={closePlayer}
            favorites={favorites}
            onOpenAlbum={(track) => void openTrackAlbum(track)}
            onOpenArtist={(name, track) => void openArtistName(name, '', track.library_id)}
            onTrackInfo={openPlayerTrackInfo}
          />
        )}
      </AnimatePresence>
      {lyricScanAlbum && (
        <LyricScanDialog
          player={player}
          libraryId={album?.library_id}
          albumId={lyricScanAlbum}
          albumTitle={album?.id === lyricScanAlbum ? album.title : undefined}
          onClose={() => setLyricScanAlbum(null)}
        />
      )}
      {lyricScanBatch && (
        <LyricScanDialog
          player={player}
          libraryId={lyricScanBatch.libraryId}
          batchId={lyricScanBatch.id}
          onClose={() => setLyricScanBatch(null)}
        />
      )}
      {metadataRefresh && (
        <MetadataRefreshDialog
          target={metadataRefresh}
          onClose={() => setMetadataRefresh(null)}
          onReviewBatch={(batchId) => {
            setMetadataRefresh(null);
            setMetadataReviewBatch(batchId);
          }}
        />
      )}
      {metadataReviewBatch && (
        <MetadataReviewDialog
          batchId={metadataReviewBatch}
          onClose={() => setMetadataReviewBatch(null)}
          onApplied={() => {
            refreshLibrary();
            setCollectionRevision((value) => value + 1);
            void inbox.refresh();
          }}
        />
      )}
      <PodcastProgressDialog player={player} />
      {playlistMenu && (
        <PlaylistMenu
          playlist={playlistMenu.item}
          anchor={playlistMenu.anchor}
          following={followedPlaylists(currentUser.id).includes(playlistMenu.item.id)}
          onClose={closePlaylistMenu}
          onOpen={() => {
            openPlaylist(playlistMenu.item);
          }}
          onEdit={() => {
            void api<Playlist>(`/playlists/${playlistMenu.item.id}?include_unavailable=true`)
              .then((initial) => setEditor({ initial }))
              .catch(() => setNotice(t('library.playlistLoadFailed')));
          }}
          onDelete={() => {
            void deletePlaylist(playlistMenu.item);
          }}
          onFollow={() => {
            const enabled = !followedPlaylists(currentUser.id).includes(playlistMenu.item.id);
            followPlaylist(currentUser.id, playlistMenu.item.id, enabled);
            setNotice(enabled ? t('library.autoDownloadOn') : t('library.autoDownloadOff'));
          }}
        />
      )}
      {albumMenu && (
        <AlbumMenu
          album={albumMenu.item}
          anchor={albumMenu.anchor}
          canManage={hasRole(musicRole(albumMenu.item), 'editor')}
          onClose={closeAlbumMenu}
          onNotice={setNotice}
          onOpen={() => {
            navigationRequest.current?.abort();
            rememberLocation();
            window.scrollTo(0, 0);
            setAlbumLoading(false);
            setAlbum(albumMenu.item);
          }}
          onPlay={() => void completeCollection({ albumId: albumMenu.item.id })}
          onEdit={() => {
            setEditingAlbum(albumMenu.item);
          }}
        />
      )}
      {editingAlbum && (
        <AlbumEditor
          albumId={editingAlbum.id}
          initialTitle={editingAlbum.title}
          onClose={() => setEditingAlbum(null)}
          onSaved={async (savedAlbumId?: string) => {
            refreshLibrary();
            const targetId = savedAlbumId || editingAlbum.id;
            if (album && (album.id === editingAlbum.id || album.id === targetId)) {
              try {
                const updated = await api<Album>(
                  `/albums/${encodeURIComponent(targetId)}?include_unavailable=true`,
                );
                setAlbum(updated);
              } catch {
                // ignore
              }
            }
            setNotice(t('library.albumSaved'));
          }}
        />
      )}
      {transfer && (
        <PlaylistTransferDialog
          transfer={transfer}
          playlists={operations.playlists}
          loading={collectionsLoading}
          failed={collectionsFailed}
          reload={() => setCollectionRevision((v) => v + 1)}
          close={() => setTransfer(null)}
          saved={(list) => {
            mutationEpoch.current++;
            updateList(list);
            setTransfer(null);
            if (transfer.kind === 'tracks' && selection.ids?.has(transfer.tracks[0].id))
              selection.setIds(null);
            setNotice(t('library.addedTo', { name: list.name }));
          }}
        />
      )}
      {reordering && (
        <PlaylistReorder
          playlist={reordering}
          close={() => setReordering(null)}
          updated={(list) => {
            mutationEpoch.current++;
            updateList(list);
            setNotice(t('order.saved'));
          }}
        />
      )}
      {editor && (
        <PlaylistEditor
          key={editor.initial?.id || 'new'}
          initial={editor.initial}
          onClose={() => setEditor(null)}
          onSaved={saveEditor}
        />
      )}
      {viewingFileTrack && (
        <TrackFileInfoDialog
          track={viewingFileTrack}
          canManage={canManageTrack(viewingFileTrack)}
          onClose={() => setViewingFileTrack(null)}
          onRebound={() => setRevision((v) => v + 1)}
          onReorganized={() => {
            setRevision((v) => v + 1);
            setNotice(t('library.filesReorganized'));
          }}
        />
      )}
      {viewingTrackInfo && (
        <TrackInfoDialog
          track={viewingTrackInfo}
          onClose={() => setViewingTrackInfo(null)}
          onFilter={(filter, value) => {
            setViewingTrackInfo(null);
            openTrackFilter(filter, value);
          }}
          onArtist={(name, role) => {
            setViewingTrackInfo(null);
            void openArtistName(name, role, viewingTrackInfo.library_id);
          }}
          onAlbum={() => {
            setViewingTrackInfo(null);
            void openTrackAlbum(viewingTrackInfo);
          }}
          onEdit={
            canEditTrack(viewingTrackInfo)
              ? () => {
                  setViewingTrackInfo(null);
                  setEditingTrack(viewingTrackInfo);
                }
              : undefined
          }
        />
      )}
      {splittingTrack && canSplit(splittingTrack) && (
        <SplitDialog
          track={splittingTrack}
          pausePlayback={() => {
            if (offline) offline.current?.pause();
            else if (bookAudio.playing) bookAudio.togglePlay();
            else if (cast.playing) void cast.toggleRemote();
            else if (player.playing || player.wantsPlayback || player.pendingPlay()) player.pause();
          }}
          onClose={() => setSplittingTrack(null)}
          onCreated={(count) => {
            setSplittingTrack(null);
            refreshLibrary();
            setNotice(t('trackSplit.created', { count }));
          }}
        />
      )}
      {editingTrack && (
        <MetadataEditor
          track={editingTrack}
          canManage={canManageTrack(editingTrack)}
          player={player}
          onClose={() => setEditingTrack(null)}
          onSaved={async (id) => {
            const updated = await api<Track>(`/tracks/${id}`);
            player.refreshTrack(updated);
            setAlbum(null);
            setSelectedArtist(null);
            setArtistLibraryId(undefined);
            refreshLibrary();
            setNotice(t('library.trackInfoSaved'));
          }}
        />
      )}
    </Spaces.Provider>
  );
}
