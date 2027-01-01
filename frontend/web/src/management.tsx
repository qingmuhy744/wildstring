import { confirmAction } from './ui/confirmation';
import { LoadingPlaceholder } from './ui/feedback';
import { Button, ControlRow, ControlStrip, FilterPill, SegmentedControl } from './ui';
import { SharingAccess, SpaceAccess } from './sharing-access';
import { SharingSubmissions, BookTrash } from './sharing-submissions';
import { AiServices } from './assistant-settings';
import { useSpaces, Spaces } from './sharing';
import { readPreference, writePreference } from './user-preferences';
import { managementLibrary } from './library-context';
import { useVisiblePoll, visibleInterval } from './visible-interval';
import type { OpenDrafts } from './agent-api';
import { DriveAccounts, type DriveBinding } from './remote-storage';
import { MusicUploader, type UploadBatch } from './music-uploader';
import { SettingsLayout, type SettingsCategory } from './settings-layout';
import { PodcastResourceManager } from './podcast-resources';
import { PodcastDownloadManager } from './podcast-downloads';
import { HelpText } from './desktop-help';
import { importCounterHelp } from './help-content';
import { SystemDiagnostics } from './system-diagnostics';
import { ProviderSettings } from './providers';
import type { Player } from './player';
import { LyricScanDialog, LyricScanEntry } from './lyric-scans';
import { UsersPanel } from './accounts';
import { TranscodingSettings } from './transcoding-settings';
import { ServerSettings } from './server-settings';
import { HostSettings } from './host-settings';
import { useEffect, useRef, useState } from 'react';
import {
  api,
  ApiError,
  localizedErrorCodeMessage,
  hasSplitTracks,
  type Track,
  type TrackPage,
  type User,
} from './api';
import { Icon } from './icons';
import { Pagination, useTrackSelection } from './track-list';
import { TagWritebackDialog, TagWritebackReport, type TagReport } from './tag-writeback';
import { IntakePanel } from './intake-panel';
import { MetadataJobs } from './metadata-tasks';
import { MetadataReviewDialog } from './metadata-review';
import { FolderMetadataEditor } from './folder-metadata';
import { LibrarySources } from './library-sources';
import {
  ManagementRange,
  LibrarySummary,
  ManagedBooks,
  type ManagementScope,
} from './management-scope';
import { MusicLibraryManager } from './music-libraries';
import { BookLibraryManager, BookMetadataSourcesAdmin } from './book-libraries-admin';
import { ReaderFontsManager } from './reader-fonts';
import { PodcastIdentityAdmin } from './podcast-identity-admin';
import { PodcastProgrammesAdmin } from './podcast-programmes-admin';
import { PodcastSearchSettings } from './podcast-search-settings';
import { TranscriptionWorkerSettings } from './transcription-worker-settings';
import { ModelMirrorSettings } from './model-mirror-settings';
import { useTranslation } from 'react-i18next';
import { useWorkspaceResource } from './workspace-ui';

type Directory = {
  path: string;
  available: boolean;
  free_bytes: number | null;
  total_bytes: number | null;
};
type Run = {
  status: string;
  counts: Record<string, number>;
  errors: { path: string; code: string }[];
};
type Job = {
  library_id: string;
  id: string;
  scope_path: string | null;
  full: boolean;
  status: string;
  created_at: string;
  started_at: string | null;
  finished_at: string | null;
  error: string | null;
  import: Run | null;
  scan: Run | null;
} & (
  | { kind: 'import' | 'scan' | 'reorganize'; result: Run | null }
  | { kind: 'tag_writeback'; result: TagReport | { code: string } | null }
);
const jobActive = (job: Job) => job.status === 'queued' || job.status === 'running';
interface Jobs {
  items: Job[];
  total: number;
  limit: number;
  offset: number;
}
interface Overview {
  library_configured?: boolean;
  active_job: string | null;
  version: string;
  schema_version: number;
  storage_backend?: 'local' | 'gdrive';
  remote?: DriveBinding;
  preferences: { name: string; version: number };
  counts: { tracks: number; size_bytes: number; unavailable: number };
  albums: number;
  artists: number;
  source: Directory;
  library: Directory;
  data: Directory;
  last_scan: Run | null;
  deployment: {
    host: string;
    port: number;
    cookie_secure: boolean;
    connection_policy?: string;
    metadata_writeback: boolean;
  };
}
const jobLabels = {
  import: { title: 'management.importMusic', progress: 'librarySources.importProgressTitle' },
  scan: { title: 'management.scanLibrary', progress: 'management.jobProgress' },
  reorganize: { title: 'reorganize.title', progress: 'reorganize.progress' },
  tag_writeback: { title: 'tagWriteback.title', progress: 'tagWriteback.progress' },
};
const statuses: Record<string, string> = {
  queued: 'management.statusQueued',
  running: 'management.statusRunning',
  completed: 'management.statusCompleted',
  completed_with_errors: 'management.statusCompletedWithErrors',
  failed: 'management.statusFailed',
  interrupted: 'management.statusInterrupted',
};
const counterLabels: Record<string, string> = {
  organized: 'reorganize.organized',
  missing_metadata: 'reorganize.missing_metadata',
  moved: 'reorganize.moved',
  visited: 'management.counterVisited',
  added: 'management.counterAdded',
  updated: 'management.counterUpdated',
  unchanged: 'management.counterUnchanged',
  errors: 'management.counterErrors',
  missing: 'management.counterMissing',
  skipped: 'management.counterSkipped',
  copied: 'management.counterCopied',
  duplicates: 'management.counterDuplicates',
  assets_copied: 'management.counterAssetsCopied',
  conflicts: 'management.counterConflicts',
  review: 'management.counterReview',
  waiting: 'management.counterWaiting',
  converted: 'management.counterConverted',
};
const errorLabels: Record<string, string> = {
  reorganize_preview_changed: 'reorganize.stale',
  reorganize_sidecar_failed: 'reorganize.sidecarError',
  reorganize_move_failed: 'reorganize.moveError',
  managed_path_unavailable: 'reorganize.moveError',
  metadata_invalid: 'management.errorMetadataInvalid',
  file_unreadable: 'management.errorFileUnreadable',
  file_changed: 'management.errorFileChanged',
  root_unavailable: 'management.errorRootUnavailable',
  source_unavailable: 'management.errorSourceUnavailable',
  source_directory_unreadable: 'management.errorSourceDirectoryUnreadable',
  import_failed: 'management.errorImportFileUnavailable',
  intake_file_unavailable: 'management.errorIntakeFileUnavailable',
  source_changed_managed_copy_preserved: 'management.errorSourceChangedManagedCopyPreserved',
  source_changed_during_import: 'management.errorSourceChangedDuringImport',
  directory_unreadable: 'management.errorDirectoryUnreadable',
};
function bytes(value: number | null) {
  if (value === null) return 'management.sizeUnavailable';
  if (value < 1024 ** 2) return `${(value / 1024).toFixed(1)} KB`;
  if (value < 1024 ** 3) return `${(value / 1024 ** 2).toFixed(1)} MB`;
  return `${(value / 1024 ** 3).toFixed(1)} GB`;
}
type CleanupReport = {
  preview: boolean;
  counts: Record<string, number>;
  artwork_bytes: number;
};

function HistoryCleanup() {
  const { t } = useTranslation();
  const [report, setReport] = useState<CleanupReport>();
  const [busy, setBusy] = useState<'preview' | 'cleanup'>();
  const [error, setError] = useState('');
  const empty = report && Object.values(report.counts).every((count) => !count);

  async function run(preview: boolean) {
    if (!preview && !(await confirmAction(t('historyCleanup.confirm')))) return;
    setBusy(preview ? 'preview' : 'cleanup');
    setError('');
    try {
      setReport(
        await api<CleanupReport>('/manage/history/cleanup', {
          method: 'POST',
          body: JSON.stringify({ preview }),
        }),
      );
    } catch (reason) {
      setReport(undefined);
      setError(reason instanceof Error ? reason.message : t('common.actionError'));
    } finally {
      setBusy(undefined);
    }
  }

  return (
    <section className="management-card history-cleanup" aria-label={t('historyCleanup.title')}>
      <h2>{t('historyCleanup.title')}</h2>
      <p className="muted">{t('historyCleanup.note')}</p>
      {report && !busy && (
        <>
          <p role="status">
            {t(
              !report.preview
                ? 'historyCleanup.done'
                : empty
                  ? 'historyCleanup.empty'
                  : 'historyCleanup.previewed',
            )}
          </p>
          {!empty && (
            <dl>
              {Object.entries(report.counts).map(([category, count]) => (
                <div key={category}>
                  <dt>{t(`historyCleanup.items.${category}`)}</dt>
                  <dd>
                    {count.toLocaleString()}
                    {category === 'artwork' && ` · ${bytes(report.artwork_bytes)}`}
                  </dd>
                </div>
              ))}
            </dl>
          )}
        </>
      )}
      {busy && (
        <p role="status">
          {t(busy === 'preview' ? 'historyCleanup.previewing' : 'historyCleanup.cleaning')}
        </p>
      )}
      {error && (
        <p role="alert" className="error">
          {error}
        </p>
      )}
      <ControlRow className="history-cleanup-actions">
        <button disabled={!!busy} onClick={() => void run(true)}>
          {t('historyCleanup.preview')}
        </button>
        {report?.preview && !empty && (
          <button className="danger-text" disabled={!!busy} onClick={() => void run(false)}>
            {t('historyCleanup.execute')}
          </button>
        )}
      </ControlRow>
    </section>
  );
}

function timestamp(value: string | null) {
  return value ? new Date(value).toLocaleString() : '—';
}
function RunDetail({ title, run, folder }: { title: string; run: Run | null; folder?: string }) {
  const { t } = useTranslation();
  return (
    run && (
      <section className="run-detail">
        <h4>
          {title} · {folder || t(statuses[run.status] || run.status)}
        </h4>
        <div className="run-counters">
          {Object.entries(run.counts).map(([key, n]) => (
            <HelpText key={key} text={folder ? undefined : importCounterHelp[key]}>
              {t(counterLabels[key] || key)} <b>{n}</b>
            </HelpText>
          ))}
        </div>
        {run.errors.length > 0 && (
          <ul className="run-errors">
            {run.errors.map((item, i) => (
              <li key={i}>
                <code>{item.path}</code>
                <span>{t(errorLabels[item.code] || item.code)}</span>
              </li>
            ))}
          </ul>
        )}
      </section>
    )
  );
}

function JobDetail({ job, open, library }: { job: Job; open?: boolean; library?: string }) {
  const { t } = useTranslation();
  const tags = job.kind === 'tag_writeback' ? job.result : null;
  const error = tags && 'code' in tags ? tags.code : job.error;
  return (
    <details className="management-job" data-job-id={job.id} open={open}>
      <summary>
        <div>
          <strong>
            {t(jobLabels[job.kind]?.title || 'management.jobsTitle')}
            {job.full ? t('management.fullTags') : ''}
            {library && ' · ' + library}
          </strong>
          <small>{timestamp(job.created_at)}</small>
        </div>
        <span className={`job-status ${job.status}`}>{t(statuses[job.status])}</span>
      </summary>
      <div className="management-job-body">
        <p className="muted">
          {t('management.jobTimes', {
            start: timestamp(job.started_at),
            end: timestamp(job.finished_at),
          })}
        </p>
        {error && (
          <p role="status">
            {error === 'waiting_for_library'
              ? t('management.jobWaitingForLibrary')
              : error === 'worker_interrupted'
                ? t('management.jobWorkerInterrupted')
                : localizedErrorCodeMessage(error) || t('management.jobIncomplete')}
          </p>
        )}
        {job.kind === 'reorganize' && (
          <RunDetail
            title={t('reorganize.result')}
            folder={job.scope_path || t('reorganize.wholeLibrary')}
            run={job.result}
          />
        )}
        {tags && 'counts' in tags && <TagWritebackReport report={tags} />}
        <RunDetail title={t('management.runImport')} run={job.import} />
        <RunDetail title={t('management.runScan')} run={job.scan} />
        {job.status === 'queued' && !job.error && (
          <p className="muted">{t('management.jobQueuedNote')}</p>
        )}
      </div>
    </details>
  );
}

export type ManagementTab =
  | 'overview'
  | 'tracks'
  | 'jobs'
  | 'intake'
  | 'libraries'
  | 'library-settings'
  | 'users'
  | 'sharing'
  | 'reviews'
  | 'book-catalog'
  | 'book-trash'
  | 'diagnostics'
  | 'programmes'
  | 'search'
  | 'identity'
  | 'resources'
  | 'transcription'
  | 'downloads'
  | 'book-libraries'
  | 'book-metadata'
  | 'providers'
  | 'models'
  | 'transcoding'
  | 'access'
  | 'status';

type ManagementActions = {
  player: Player;
  revision: number;
  onEdit: (track: Track) => void;
  onChanged: () => void;
  onRefresh: () => void;
  onViewPodcast: (podcastId: string) => void;
  onOpenAlbums: () => void;
  onOpenMusicLibrary: (id: string) => void;
  onOpenBookLibrary: (id: string) => void;
  onOpenDrafts?: OpenDrafts;
  canSplit: (track: Track) => boolean;
  onSplit: (track: Track) => void;
  canEditTrack: (track: Track) => boolean;
  initialAction?:
    | { type: 'metadata-center'; batchId?: string }
    | { type: 'submission'; id: string }
    | { type: 'job'; id: string }
    | null;
  onTabChanged: (tab: ManagementTab) => void;
};

type TabItem = { value: ManagementTab; label: string };

function visibleTabs(...tabs: (TabItem | false)[]) {
  return tabs.filter((item) => item !== false);
}

const musicTabs: ManagementTab[] = ['overview', 'tracks', 'intake', 'jobs', 'library-settings'];

export function Management({
  profile,
  requestedTab,
  onBack,
  ...actions
}: ManagementActions & {
  profile: User['profile'];
  requestedTab: string;
  onBack: () => void;
}) {
  const canOwner = profile === 'owner';
  const spaces = useSpaces();
  const managed = spaces.filter((space) => space.role === 'manager');
  const canImport = managed.some((space) => space.kind === 'music');
  const canManageBooks = managed.some((space) => space.kind === 'book');
  const canPodcastAdmin = canOwner || managed.some((space) => space.kind === 'podcast');
  const { t } = useTranslation();
  const [downloadScope, setDownloadScope] = useState(
    () => readPreference('wildstring:management-library:podcast') ?? '',
  );
  const [downloadQueue, setDownloadQueue] = useState<{
    total_pending: number;
    failed_count: number;
  } | null>(null);
  const downloadPending = downloadQueue?.total_pending ?? 0;
  const mediaTypes: { value: string; label: string; tabs: TabItem[] }[] = [];
  if (canOwner || canImport)
    mediaTypes.push({
      value: 'music',
      label: t('management.mediaMusic'),
      tabs: visibleTabs(
        { value: 'overview', label: t('management.tabOverview') },
        { value: 'tracks', label: t('management.tabTracks') },
        canImport && { value: 'intake', label: t('management.tabIntake') },
        canOwner && { value: 'libraries', label: t('management.tabLibraries') },
        canOwner && { value: 'library-settings', label: t('management.tabLibrarySettings') },
      ),
    });
  if (canOwner || canManageBooks)
    mediaTypes.push({
      value: 'book',
      label: t('management.mediaBooks'),
      tabs: visibleTabs(
        { value: 'book-catalog', label: t('manageScope.catalog') },
        { value: 'book-libraries', label: t('management.tabBookLibraries') },
        canManageBooks && { value: 'book-trash', label: t('sharing.trash') },
      ),
    });
  if (canPodcastAdmin)
    mediaTypes.push({
      value: 'podcast',
      label: t('management.mediaPodcasts'),
      tabs: visibleTabs(
        { value: 'programmes', label: t('management.tabProgrammes') },
        {
          value: 'downloads',
          label:
            downloadPending > 0
              ? t('management.tabDownloadsPending', { pending: downloadPending })
              : downloadQueue && downloadQueue.failed_count > 0
                ? t('management.tabDownloadsFailed', { failed: downloadQueue.failed_count })
                : t('management.tabDownloads'),
        },
        canOwner && { value: 'identity', label: t('management.tabIdentity') },
        canOwner && { value: 'resources', label: t('management.tabResources') },
      ),
    });
  const groups: (SettingsCategory & { tabs: TabItem[] })[] = [];
  if (mediaTypes.length)
    groups.push({
      id: 'media',
      label: t('management.groupMedia'),
      description: t('management.groupMediaDescription'),
      icon: 'album',
      tabs: mediaTypes.flatMap((type) => type.tabs),
    });
  if (canOwner)
    groups.push({
      id: 'sources',
      label: t('management.groupSources'),
      description: t('management.groupSourcesDescription'),
      icon: 'assistant',
      tabs: [
        { value: 'models', label: t('management.tabModels') },
        { value: 'providers', label: t('management.tabProviders') },
        { value: 'book-metadata', label: t('management.tabBookMetadata') },
        { value: 'search', label: t('management.tabSearch') },
      ],
    });
  if (canOwner || canImport)
    groups.push({
      id: 'operations',
      label: t('management.groupOperations'),
      description: t('management.groupOperationsDescription'),
      icon: 'compute',
      tabs: visibleTabs(
        canOwner && { value: 'transcription', label: t('management.tabTranscription') },
        { value: 'jobs', label: t('management.tabJobs') },
        canOwner && { value: 'diagnostics', label: t('management.tabDiagnostics') },
        canOwner && { value: 'status', label: t('management.tabStatus') },
      ),
    });
  groups.push({
    id: 'users',
    label: t('management.groupUsers'),
    description: t('management.groupUsersDescription'),
    icon: 'artist',
    tabs: visibleTabs(
      canOwner && { value: 'users', label: t('management.tabUsers') },
      { value: 'sharing', label: t(canOwner ? 'sharing.access' : 'sharing.member') },
      managed.length > 0 && { value: 'reviews', label: t('sharing.reviewQueue') },
    ),
  });
  if (canOwner)
    groups.push({
      id: 'server',
      label: t('management.groupServer'),
      description: t('management.groupServerDescription'),
      icon: 'settings',
      tabs: [
        { value: 'transcoding', label: t('management.tabTranscoding') },
        { value: 'access', label: t('management.tabAccess') },
      ],
    });
  const group =
    groups.find((group) => group.tabs.some((item) => item.value === requestedTab)) ?? groups[0];
  const tab = (group.tabs.find((item) => item.value === requestedTab) ?? group.tabs[0]).value;
  const media = mediaTypes.find((type) => type.tabs.some((item) => item.value === tab));
  useVisiblePoll(
    canPodcastAdmin && tab !== 'downloads' ? 'downloads:' + downloadScope : null,
    downloadPending ? 5000 : media?.value === 'podcast' ? 12000 : null,
    async (signal) => {
      try {
        const queue = await api<{ total_pending: number; failed_count: number }>(
          '/podcasts/downloads/queue' +
            (downloadScope ? '?library_id=' + encodeURIComponent(downloadScope) : ''),
          { signal },
        );
        if (!signal.aborted) setDownloadQueue(queue);
      } catch (reason) {
        if (reason instanceof ApiError && reason.status === 403) setDownloadQueue(null);
      }
    },
    'podcast_download.updated',
  );
  useEffect(() => {
    writePreference('wildstring:management-tab', tab);
  }, [tab]);
  const scopeKind = musicTabs.includes(tab)
    ? 'music'
    : tab === 'programmes' || tab === 'downloads'
      ? 'podcast'
      : tab === 'book-catalog' || tab === 'book-trash'
        ? 'book'
        : undefined;
  function content(scope?: ManagementScope) {
    const current = scope?.selected;
    if (tab === 'downloads')
      return <PodcastDownloadManager library={current} onQueue={setDownloadQueue} />;
    const aggregate = scope && scope.libraries.length > 0 && !current;
    const singleMusic = scopeKind === 'music' && current?.role === 'manager';
    if (scopeKind === 'music' && scope?.libraries.length && !singleMusic) {
      if (tab === 'overview')
        return <LibrarySummary kind="music" scope={scope} formatSize={bytes} />;
      if (tab === 'intake' || tab === 'library-settings')
        return (
          <p className="management-empty">
            {t(aggregate ? 'manageScope.selectMusic' : 'manageScope.noAccess')}
          </p>
        );
    }
    if (scope && tab === 'book-catalog') {
      if (!scope.libraries.length)
        return (
          <div className="management-empty">
            <p>{t('manageScope.emptyBooks')}</p>
            {canOwner && (
              <button onClick={() => actions.onTabChanged('book-libraries')}>
                {t('management.tabBookLibraries')}
              </button>
            )}
          </div>
        );
      return (
        <>
          <LibrarySummary kind="book" scope={scope} formatSize={bytes} />
          {(current ? current.role === 'manager' : canManageBooks) ? (
            <ManagedBooks scope={scope} />
          ) : (
            <p className="management-empty">{t('manageScope.noAccess')}</p>
          )}
        </>
      );
    }
    if (
      scope &&
      (tab === 'book-trash' || tab === 'tracks' || tab === 'jobs') &&
      current &&
      current.role !== 'manager'
    )
      return <p className="management-empty">{t('manageScope.noAccess')}</p>;
    return (
      <ManagementContent
        {...actions}
        tab={tab}
        scope={scope}
        canManageMusic={singleMusic}
        canOwner={canOwner}
        canImport={canImport}
      />
    );
  }
  return (
    <main className="library management">
      <SettingsLayout
        title={t('management.title')}
        categories={groups}
        selected={group.id}
        onSelect={(id) => {
          const next = groups.find((item) => item.id === id);
          if (next && next !== group) actions.onTabChanged(next.tabs[0].value);
        }}
        onBack={onBack}
      >
        <ControlStrip className="management-sections">
          {media && mediaTypes.length > 1 && (
            <FilterPill
              aria-label={t('management.mediaType')}
              items={mediaTypes}
              value={media.value}
              onValueChange={(value) => {
                const next = mediaTypes.find((type) => type.value === value);
                if (next && next !== media) actions.onTabChanged(next.tabs[0].value);
              }}
            />
          )}
          <SegmentedControl
            label={t('management.categoryNav')}
            items={media?.tabs ?? group.tabs}
            value={tab}
            onValueChange={actions.onTabChanged}
          />
        </ControlStrip>
        <Spaces.Provider value={canOwner ? spaces : managed}>
          {scopeKind ? (
            <ManagementRange
              kind={scopeKind}
              onPodcastScope={setDownloadScope}
              key={
                scopeKind +
                (actions.initialAction?.type === 'metadata-center'
                  ? (actions.initialAction.batchId ?? 'batch')
                  : '')
              }
            >
              {(scope) => content(scope)}
            </ManagementRange>
          ) : (
            content()
          )}
        </Spaces.Provider>
      </SettingsLayout>
    </main>
  );
}

function ManagementContent({
  player,
  revision,
  onEdit,
  onChanged,
  onRefresh,
  onViewPodcast,
  onOpenAlbums,
  onOpenMusicLibrary,
  onOpenBookLibrary,
  onOpenDrafts,
  canEditTrack,
  canSplit,
  onSplit,
  canManageMusic,
  scope,
  initialAction,
  onTabChanged: setTab,
  tab,
  canOwner,
  canImport,
}: ManagementActions & {
  scope?: ManagementScope;
  canManageMusic: boolean;
  tab: ManagementTab;
  canOwner: boolean;
  canImport: boolean;
}) {
  const { t } = useTranslation();
  const spaces = useSpaces();
  const [focusedJobId, setFocusedJobId] = useState<string | null>(null);
  useEffect(() => {
    if (tab !== 'jobs') setFocusedJobId(null);
    else if (initialAction?.type === 'job') viewJob(initialAction.id);
  }, [tab, initialAction]);
  const focusedJob = useWorkspaceResource<Job>(
    tab === 'jobs' && focusedJobId ? `/manage/jobs/${encodeURIComponent(focusedJobId)}` : null,
  );
  const watchFocused =
    focusedJob.value &&
    jobActive(focusedJob.value) &&
    !focusedJob.loading &&
    !focusedJob.error &&
    !focusedJob.unsupported;
  useEffect(() => {
    // useWorkspaceResource already refreshes once on resume.
    if (tab === 'jobs' && focusedJobId)
      return visibleInterval(focusedJob.reload, watchFocused ? 2000 : null, {
        topic: 'job.music',
        refreshOnResume: false,
      });
  }, [tab, focusedJobId, watchFocused, focusedJob.reload]);
  const focusedTitle = t(
    (focusedJob.value && jobLabels[focusedJob.value.kind]?.progress) || 'management.jobProgress',
  );
  function viewJob(id: string) {
    setFocusedJobId(id);
    setJobOffset(0);
    setTab('jobs');
  }
  const [review, setReview] = useState<UploadBatch>();
  const [metadataBatchId, setMetadataBatchId] = useState<string | undefined>(
    initialAction?.type === 'metadata-center' ? initialAction.batchId : undefined,
  );
  const finished = useRef<string | null>(null);
  const [overview, setOverview] = useState<Overview | null>(null),
    [jobs, setJobs] = useState<Jobs | null>(null),
    [tracks, setTracks] = useState<TrackPage | null>(null),
    [trackError, setTrackError] = useState<'failed' | 'denied' | null>(null),
    [trackAttempt, setTrackAttempt] = useState(0);
  const [jobOffset, setJobOffset] = useState(0),
    [offset, setOffset] = useState(0),
    [draft, setDraft] = useState(''),
    [query, setQuery] = useState('');
  const needsOverview = musicTabs.includes(tab) || tab === 'status';
  const selection = useTrackSelection(JSON.stringify([tab, query]), tracks);
  const selectedCount = selection.ids?.size ?? 0;
  const canWriteTags = canManageMusic && overview?.deployment.metadata_writeback;
  const [writeback, setWriteback] = useState<{ ids: string[]; album?: Track }>();
  const [name, setName] = useState(''),
    [busy, setBusy] = useState(false),
    [error, setError] = useState(''),
    [readDenied, setReadDenied] = useState(false),
    [loading, setLoading] = useState(true),
    [tick, setTick] = useState(0),
    [full, setFull] = useState(false);
  useEffect(() => {
    if (canManageMusic && initialAction?.type === 'metadata-center') {
      setTab('jobs');
      setMetadataBatchId(initialAction.batchId);
    }
  }, [initialAction, canManageMusic]);
  useEffect(() => {
    setError('');
    setReadDenied(false);
    if (!needsOverview) return;
    if (tab === 'tracks' && !canManageMusic) return;
    if (canImport && !canManageMusic && tab !== 'status' && tab !== 'jobs') return;
    if (document.hidden && ['overview', 'jobs', 'intake'].includes(tab)) return;
    setLoading(true);
    const controller = new AbortController();
    const request =
      tab === 'jobs'
        ? api<Jobs>(`/manage/jobs?limit=10&offset=${jobOffset}`, {
            signal: controller.signal,
          }).then(setJobs)
        : api<Overview>('/manage/overview', {
            signal: controller.signal,
            libraryId: tab === 'status' ? '' : undefined,
          }).then(setOverview);
    request
      .catch((reason) => {
        if (controller.signal.aborted) return;
        if (reason instanceof ApiError && reason.status === 403) {
          setReadDenied(true);
          if (tab === 'jobs') setJobs(null);
          else setOverview(null);
        }
        setError(reason.message);
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [tick, revision, jobOffset, tab, canImport, canManageMusic]);
  useEffect(() => {
    const refresh = () => setTick((v) => v + 1);
    window.addEventListener('wildstring:libraries-updated', refresh);
    return () => window.removeEventListener('wildstring:libraries-updated', refresh);
  }, []);
  useEffect(() => {
    if (!jobs) return;
    const signature = jobs.items
      .filter((job) => job.finished_at)
      .map((job) => job.id)
      .join(',');
    if (finished.current !== null && finished.current !== signature) onChanged();
    finished.current = signature;
  }, [jobs, onChanged]);
  useEffect(() => {
    if (overview) setName(overview.preferences.name);
  }, [overview?.preferences.name]);
  const active = !!overview?.active_job;
  const polling = !loading && (tab === 'jobs' ? jobs?.items.some(jobActive) : active);
  useEffect(() => {
    if (!['overview', 'jobs', 'intake'].includes(tab)) return;
    return visibleInterval(() => setTick((v) => v + 1), polling ? 2000 : null, {
      topic: 'job.music',
    });
  }, [tab, polling]);
  useEffect(() => {
    const controller = new AbortController();
    if (tab === 'tracks' && canImport) {
      setTracks(null);
      setTrackError(null);
      api<TrackPage>(`/manage/tracks?q=${encodeURIComponent(query)}&limit=25&offset=${offset}`, {
        signal: controller.signal,
      })
        .then(setTracks)
        .catch((reason) => {
          if (!controller.signal.aborted)
            setTrackError(
              reason instanceof ApiError && reason.status === 403 ? 'denied' : 'failed',
            );
        });
    }
    return () => controller.abort();
  }, [tab, query, offset, revision, trackAttempt, canImport]);
  async function start(kind: 'import' | 'scan') {
    setBusy(true);
    setError('');
    try {
      await api<Job>('/manage/jobs', {
        method: 'POST',
        body: JSON.stringify({ kind, full: kind === 'scan' && full }),
      });
      setJobOffset(0);
      setTab('jobs');
      setTick((v) => v + 1);
      onChanged();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('management.taskSubmitFailed'));
    } finally {
      setBusy(false);
    }
  }
  async function saveName() {
    if (!overview) return;
    setBusy(true);
    setError('');
    try {
      const preferences = await api<Overview['preferences']>('/manage/preferences', {
        method: 'PUT',
        body: JSON.stringify({ name, version: overview.preferences.version }),
      });
      setOverview({ ...overview, preferences });
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('management.settingsSaveFailed'));
    } finally {
      setBusy(false);
    }
  }
  const independent = tab === 'tracks' || tab === 'jobs';
  return (
    <>
      {tab === 'tracks' && canWriteTags && writeback && (
        <TagWritebackDialog
          {...writeback}
          library={overview.preferences.name}
          onClose={() => setWriteback(undefined)}
          onDenied={(message) => {
            setWriteback(undefined);
            setOverview(null);
            setReadDenied(true);
            setError(message);
          }}
          onViewJob={(id) => {
            setWriteback(undefined);
            viewJob(id);
          }}
        />
      )}
      {review?.type === 'metadata-center' && (
        <MetadataReviewDialog
          batchId={review.batchId}
          watchBatch
          onClose={() => setReview(undefined)}
          onApplied={onChanged}
        />
      )}
      {review?.type === 'lyric-scan' && (
        <LyricScanDialog
          player={player}
          libraryId={scope?.selected?.id}
          batchId={review.batchId}
          onClose={() => setReview(undefined)}
        />
      )}
      {tab === 'libraries' && canOwner && (
        <>
          <MusicLibraryManager onOpenLibrary={onOpenMusicLibrary} />
          <DriveAccounts />
        </>
      )}
      {tab === 'programmes' && (
        <PodcastProgrammesAdmin owner={canOwner} library={scope?.selected} onView={onViewPodcast} />
      )}
      {tab === 'search' && canOwner && <PodcastSearchSettings />}
      {tab === 'identity' && canOwner && <PodcastIdentityAdmin />}
      {tab === 'resources' && canOwner && <PodcastResourceManager />}
      {tab === 'transcription' && canOwner && (
        <>
          <TranscriptionWorkerSettings />
          <ModelMirrorSettings />
        </>
      )}
      {tab === 'book-libraries' && (
        <>
          <BookLibraryManager
            canOwner={canOwner}
            onOpenLibrary={onOpenBookLibrary}
            onOpenDrafts={onOpenDrafts}
          />
          {canOwner && <ReaderFontsManager />}
        </>
      )}
      {tab === 'book-metadata' && canOwner && <BookMetadataSourcesAdmin />}
      {tab === 'providers' && canOwner && <ProviderSettings />}
      {tab === 'models' && canOwner && <AiServices />}
      {tab === 'transcoding' && canOwner && <TranscodingSettings />}
      {tab === 'access' && canOwner && (
        <>
          <ServerSettings />
          <HostSettings />
        </>
      )}
      {tab === 'users' && canOwner && <UsersPanel />}
      {tab === 'sharing' &&
        (canOwner ? <SharingAccess /> : <SpaceAccess spaces={spaces} onChanged={onChanged} />)}
      {tab === 'reviews' && (
        <SharingSubmissions
          review
          initialId={initialAction?.type === 'submission' ? initialAction.id : undefined}
        />
      )}
      {tab === 'book-trash' && <BookTrash libraryId={scope?.selected?.id} />}
      {tab === 'diagnostics' && canOwner && <SystemDiagnostics />}
      {needsOverview && error && (
        <p role="alert" className="error">
          {error}
          {!readDenied && (
            <Button onClick={() => setTick((v) => v + 1)}>{t('management.reload')}</Button>
          )}
        </p>
      )}
      {needsOverview &&
        (loading && !overview && !independent ? (
          <LoadingPlaceholder as="p" role="status">
            {t('management.loadingOverview')}
          </LoadingPlaceholder>
        ) : (
          (overview || independent) && (
            <>
              {!independent && tab !== 'status' && overview?.library_configured === false ? (
                <section
                  className="management-card management-empty-state"
                  aria-label={t('management.libraryOverviewAria')}
                >
                  <p className="muted">{t('management.noMusicLibraryConfigured')}</p>
                  {canOwner && (
                    <button type="button" className="primary" onClick={() => setTab('libraries')}>
                      {t('management.goCreateMusicLibrary')}
                    </button>
                  )}
                </section>
              ) : (
                <>
                  {tab === 'intake' &&
                    overview &&
                    canManageMusic &&
                    canOwner &&
                    overview.storage_backend === 'gdrive' &&
                    (overview.remote?.scope_mode === 'drive_file' &&
                    overview.remote.account_status === 'connected' ? (
                      <MusicUploader
                        canImport
                        cloud
                        onUploaded={onChanged}
                        onOrganize={setReview}
                      />
                    ) : (
                      <p className="muted">
                        {t(
                          overview.remote?.scope_mode === 'drive_readonly'
                            ? 'drive.readonlyLibrary'
                            : 'drive.authRequired',
                        )}
                      </p>
                    ))}
                  {tab === 'intake' &&
                    overview &&
                    canManageMusic &&
                    overview.storage_backend !== 'gdrive' && (
                      <>
                        {spaces.some(
                          (space) =>
                            space.kind === 'music' &&
                            space.id === managementLibrary() &&
                            space.storage_mode === 'copy',
                        ) && (
                          <MusicUploader canImport onUploaded={onChanged} onOrganize={setReview} />
                        )}
                        <LibrarySources
                          canImport={canManageMusic}
                          canDelete={canManageMusic}
                          canPurge={canOwner}
                          onChanged={onChanged}
                          onViewJob={viewJob}
                        />
                        <IntakePanel polling={active} revision={revision} />
                      </>
                    )}
                  {tab === 'overview' && overview && (
                    <>
                      <section
                        className="management-metrics"
                        aria-label={t('management.libraryOverviewAria')}
                      >
                        {[
                          [overview.counts.tracks, t('management.metricTracks')],
                          [overview.albums, t('management.metricAlbums')],
                          [overview.artists, t('management.metricArtists')],
                          [t(bytes(overview.counts.size_bytes)), t('management.metricMusicSize')],
                        ].map(([n, label]) => (
                          <div key={label}>
                            <strong>{n}</strong>
                            <span>{label}</span>
                          </div>
                        ))}
                      </section>
                      <section className="management-card">
                        <h2>{overview.preferences.name}</h2>
                        {canManageMusic && (
                          <ControlRow className="button-row">
                            <button onClick={onRefresh}>
                              {t('management.refreshLibraryMetadata')}
                            </button>
                            <button onClick={() => setReview({ type: 'metadata-center' })}>
                              {t('management.batchMetadataReview')}
                            </button>
                          </ControlRow>
                        )}
                        {canOwner &&
                          (overview.storage_backend === 'gdrive' ? (
                            <p className="muted">
                              Google Drive
                              {overview.remote ? ` · ${overview.remote.root_folder_name}` : ''}
                            </p>
                          ) : (
                            <div className="library-locations">
                              {(
                                [
                                  [t('management.importSource'), overview.source],
                                  [t('management.managedLibrary'), overview.library],
                                ] as const
                              ).map(([label, item]) => (
                                <div key={label}>
                                  <strong>
                                    {label}
                                    <span
                                      className={`availability ${item.available ? '' : 'unavailable'}`}
                                    >
                                      {item.available
                                        ? t('management.available')
                                        : t('management.unavailable')}
                                    </span>
                                  </strong>
                                  <code>{item.path}</code>
                                  <small>
                                    {t('management.freeSpace')} {t(bytes(item.free_bytes))}
                                  </small>
                                </div>
                              ))}
                            </div>
                          ))}
                        {canManageMusic && (overview.storage_backend !== 'gdrive' || canOwner) && (
                          <ControlRow className="management-task-actions">
                            {overview.storage_backend !== 'gdrive' && (
                              <div>
                                <h3>{t('management.importNewMusic')}</h3>
                                <p className="muted">{t('management.importDescription')}</p>
                                <button
                                  className="primary"
                                  disabled={busy || active || !overview.source.available}
                                  onClick={() => void start('import')}
                                >
                                  {t('management.importMusic')}
                                </button>
                              </div>
                            )}
                            <div>
                              <h3>
                                {t(
                                  overview.storage_backend === 'gdrive'
                                    ? 'drive.sync'
                                    : 'management.scanLibraryTitle',
                                )}
                              </h3>
                              {overview.storage_backend !== 'gdrive' && (
                                <p className="muted">{t('management.scanDescription')}</p>
                              )}
                              <label className="management-checkbox">
                                <input
                                  type="checkbox"
                                  checked={full}
                                  onChange={(e) => setFull(e.target.checked)}
                                />
                                {t('management.rereadAllTags')}
                              </label>
                              <button
                                disabled={busy || active || !overview.library.available}
                                onClick={() => void start('scan')}
                              >
                                {t(
                                  overview.storage_backend === 'gdrive'
                                    ? 'drive.sync'
                                    : 'management.scanLibrary',
                                )}
                              </button>
                            </div>
                          </ControlRow>
                        )}
                        {active && (
                          <p role="status" className="muted">
                            {t('management.jobActiveNotice')}
                          </p>
                        )}
                        {!!overview.counts.unavailable && (
                          <p className="muted">
                            {t('management.unavailableTracks', {
                              count: overview.counts.unavailable,
                            })}
                          </p>
                        )}
                      </section>
                      <section className="management-card">
                        <h2>{t('management.lastScanTitle')}</h2>
                        {overview.last_scan ? (
                          <RunDetail title={t('management.runScan')} run={overview.last_scan} />
                        ) : (
                          <p className="muted">{t('management.noScanRecords')}</p>
                        )}
                      </section>
                      {canManageMusic && (
                        <FolderMetadataEditor
                          local={
                            overview.storage_backend !== 'gdrive' &&
                            spaces.some(
                              (space) =>
                                space.kind === 'music' &&
                                space.id === managementLibrary() &&
                                space.storage_backend === 'local',
                            )
                          }
                          onChanged={onChanged}
                          onOpenAlbums={onOpenAlbums}
                          onViewJob={viewJob}
                        />
                      )}
                    </>
                  )}
                  {tab === 'tracks' && (
                    <section className="management-card">
                      <div className="management-section-heading">
                        <div>
                          <h2>{t('management.editTracksTitle')}</h2>
                          <p className="muted">
                            {t(
                              canManageMusic
                                ? 'management.editTracksDescription'
                                : 'manageScope.selectToEdit',
                            )}
                          </p>
                        </div>
                        <form
                          className="manage-search"
                          onSubmit={(e) => {
                            e.preventDefault();
                            setQuery(draft);
                            setOffset(0);
                          }}
                        >
                          <input
                            aria-label={t('management.searchTracksAria')}
                            value={draft}
                            onChange={(e) => setDraft(e.target.value)}
                            placeholder={t('management.searchTracksPlaceholder')}
                            maxLength={256}
                          />
                          <button>{t('management.searchTracks')}</button>
                        </form>
                      </div>
                      {!scope?.selected && scope?.libraries.some((l) => l.role !== 'manager') && (
                        <p className="muted">{t('manageScope.limited')}</p>
                      )}
                      {!canImport ? (
                        <p className="management-empty">
                          {t('management.noMusicLibraryConfigured')}
                        </p>
                      ) : tracks ? (
                        <>
                          {canManageMusic && (
                            <ControlRow>
                              <Button
                                disabled={busy || !tracks.items.length}
                                onClick={() => {
                                  setBusy(true);
                                  setError(t('management.querySubmitting'));
                                  void api('/manage/providers/query', {
                                    method: 'POST',
                                    body: JSON.stringify({
                                      track_ids: tracks.items.map((t) => t.id),
                                    }),
                                  })
                                    .then(() => setError(t('management.querySubmitted')))
                                    .catch(() => setError(t('management.queryNotSubmitted')))
                                    .finally(() => setBusy(false));
                                }}
                              >
                                {t('management.queryPageMetadata')}
                              </Button>
                              {canWriteTags && (
                                <>
                                  <Button
                                    disabled={!tracks.total || selectedCount > 500}
                                    onClick={() =>
                                      setWriteback({
                                        ids: Array.from(selection.ids ?? []),
                                        album:
                                          selectedCount === 1 ? selection.tracks[0] : undefined,
                                      })
                                    }
                                  >
                                    {selectedCount
                                      ? t('tagWriteback.selected', { count: selectedCount })
                                      : t('tagWriteback.library')}
                                  </Button>
                                  {selectedCount > 0 && (
                                    <Button variant="ghost" onClick={() => selection.setIds(null)}>
                                      {t('library.cancelSelection')}
                                    </Button>
                                  )}
                                  {selectedCount > 500 && (
                                    <span role="alert" className="error">
                                      {t('tagWriteback.limit')}
                                    </span>
                                  )}
                                </>
                              )}
                            </ControlRow>
                          )}
                          <ul className="manage-track-list track-admin-rows">
                            {tracks.items.map((track, index) => (
                              <li key={track.id}>
                                {canWriteTags && (
                                  <label className="management-checkbox">
                                    <input
                                      type="checkbox"
                                      aria-label={t('library.selectTrack', { title: track.title })}
                                      checked={selection.ids?.has(track.id) ?? false}
                                      onChange={(event) =>
                                        selection.toggle(
                                          index,
                                          (event.nativeEvent as MouseEvent).shiftKey,
                                        )
                                      }
                                    />
                                  </label>
                                )}
                                <div>
                                  <strong>{track.title}</strong>
                                  <span>
                                    {track.artists.join(' / ') || t('management.unknownArtists')} ·{' '}
                                    {track.album || t('management.unknownAlbum')}
                                  </span>
                                </div>
                                {!scope?.selected && track.library_id && (
                                  <Button
                                    className="scope-link"
                                    onClick={() => scope?.choose(track.library_id!)}
                                  >
                                    {scope?.libraries.find((l) => l.id === track.library_id)?.name}
                                    <Icon name="chevron" />
                                  </Button>
                                )}
                                {canSplit(track) && (
                                  <Button size="sm" onClick={() => onSplit(track)}>
                                    <Icon name={hasSplitTracks(track) ? 'undo' : 'split'} />
                                    {t(
                                      hasSplitTracks(track)
                                        ? 'trackSplit.undo'
                                        : 'trackSplit.title',
                                    )}
                                  </Button>
                                )}
                                {canManageMusic && canEditTrack(track) && (
                                  <button
                                    aria-label={t('management.editTrackAria', {
                                      title: track.title,
                                    })}
                                    onClick={() => onEdit(track)}
                                  >
                                    {t('management.editInfo')}
                                  </button>
                                )}
                              </li>
                            ))}
                          </ul>
                          {!tracks.total && (
                            <p className="muted">{t('management.noTracksFound')}</p>
                          )}
                          <Pagination
                            page={tracks}
                            onOffset={setOffset}
                            unit={t('management.unitTracks')}
                          />
                        </>
                      ) : trackError ? (
                        <p role="alert" className="error">
                          {t(
                            trackError === 'denied'
                              ? 'errors.permission_required'
                              : 'management.tracksLoadFailed',
                          )}
                          {trackError !== 'denied' && (
                            <Button onClick={() => setTrackAttempt((n) => n + 1)}>
                              {t('management.reload')}
                            </Button>
                          )}
                        </p>
                      ) : (
                        <LoadingPlaceholder as="p" role="status">
                          {t('management.loadingTracks')}
                        </LoadingPlaceholder>
                      )}
                    </section>
                  )}
                  {tab === 'jobs' && focusedJobId && (
                    <section className="management-card" aria-label={focusedTitle}>
                      <h2>{focusedTitle}</h2>
                      {focusedJob.value ? (
                        <JobDetail key={focusedJob.value.id} job={focusedJob.value} open />
                      ) : focusedJob.error || focusedJob.unsupported ? (
                        <p className="error" role="alert">
                          {focusedJob.error || t('management.jobProgressUnavailable')}
                          <Button onClick={() => void focusedJob.reload()}>
                            {t('management.refreshJobs')}
                          </Button>
                        </p>
                      ) : (
                        <LoadingPlaceholder as="p" role="status">
                          {t('common.loading')}
                        </LoadingPlaceholder>
                      )}
                    </section>
                  )}
                  {tab === 'jobs' && (
                    <section className="management-card">
                      {canManageMusic && (
                        <MetadataJobs
                          batchId={metadataBatchId}
                          onInspect={(id) => {
                            void api<Track>(`/tracks/${id}`)
                              .then(onEdit)
                              .catch(() => setError(t('management.trackLoadFailed')));
                          }}
                        />
                      )}
                      <div className="management-section-heading">
                        <h2>{t('management.jobsTitle')}</h2>
                        <button onClick={() => setTick((v) => v + 1)}>
                          {t('management.refreshJobs')}
                        </button>
                      </div>
                      <p className="muted">{t('management.jobsServerNote')}</p>
                      {!jobs?.total && (
                        <p className="management-empty">
                          {canImport
                            ? t('management.noJobsImporter')
                            : t('management.noJobsViewer')}
                        </p>
                      )}
                      {jobs?.items
                        .filter((job) => !focusedJobId || job.id !== focusedJob.value?.id)
                        .map((job) => (
                          <JobDetail
                            key={job.id}
                            job={job}
                            library={
                              !scope?.selected
                                ? scope?.libraries.find((l) => l.id === job.library_id)?.name
                                : undefined
                            }
                          />
                        ))}
                      {jobs && jobs.total > 10 && (
                        <Pagination
                          page={jobs}
                          onOffset={setJobOffset}
                          unit={t('management.unitItems')}
                        />
                      )}
                    </section>
                  )}
                  {tab === 'library-settings' && canOwner && overview && (
                    <>
                      <section
                        className="management-library-settings"
                        aria-label={t('management.librarySettingsAria')}
                      >
                        {canManageMusic && <LyricScanEntry player={player} />}
                        <section className="management-card">
                          <h2>{t('management.librarySettingsTitle')}</h2>
                          <form
                            className="library-settings-form"
                            onSubmit={(e) => {
                              e.preventDefault();
                              void saveName();
                            }}
                          >
                            <label>
                              {t('management.libraryName')}
                              <input
                                required
                                maxLength={100}
                                value={name}
                                onChange={(e) => setName(e.target.value)}
                              />
                            </label>
                            <button
                              className="primary"
                              disabled={busy || name.trim() === overview.preferences.name}
                            >
                              {busy ? t('management.saving') : t('management.saveSettings')}
                            </button>
                          </form>
                        </section>
                      </section>
                    </>
                  )}
                </>
              )}
              {tab === 'status' && canOwner && overview && (
                <>
                  <section className="management-card">
                    <h2>{t('management.serverStatusTitle')}</h2>
                    <dl className="management-settings">
                      {[
                        [t('management.statusVersion'), overview.version],
                        [t('management.statusSchemaVersion'), String(overview.schema_version)],
                        [t('management.statusDataDir'), overview.data.path],
                        [
                          t('management.statusServerAddress'),
                          `${overview.deployment.host}:${overview.deployment.port}`,
                        ],
                        [
                          t('management.statusSecureCookie'),
                          overview.deployment.connection_policy &&
                          overview.deployment.connection_policy !== 'legacy'
                            ? t('management.cookieAuto')
                            : overview.deployment.cookie_secure
                              ? t('management.enabled')
                              : t('management.notEnabled'),
                        ],
                      ].map(([key, value]) => (
                        <div key={key}>
                          <dt>{key}</dt>
                          <dd>{value}</dd>
                        </div>
                      ))}
                    </dl>
                    <p className="muted">
                      {t('management.deployNote')} <code>make docker-admin</code>
                      {t('management.deployNotePeriod')}
                    </p>
                  </section>
                  <HistoryCleanup />
                </>
              )}
            </>
          )
        ))}
    </>
  );
}
