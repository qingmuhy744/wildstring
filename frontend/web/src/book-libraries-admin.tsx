import { confirmAction } from './ui/confirmation';
import { LoadingPlaceholder, Progress } from './ui/feedback';
import { ControlRow, Input, Select } from './ui/controls';
import { InitialMember } from './sharing-access';
import type { Role } from './sharing';
import { useVisiblePoll } from './visible-interval';
import type { OpenDrafts } from './agent-api';
import { useCallback, useEffect, useId, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, errorCodeMessage, NetworkError } from './api';
import {
  BookCurationAdvancedFields,
  BookCurationBatchStatus,
  BookCurationConnectionField,
  DEFAULT_BOOK_CURATION_MAX_CALLS,
  parseBookCurationMaxCalls,
  useBookCurationBatch,
} from './book-curation-batch';
import { activeModelChoice, useModelConnections } from './model-connection';
import { StorageActions } from './library-storage';
import { BookLibraryRules } from './book-library-rules';
import { BookIntakeQueue } from './book-intake';
import { FolderPicker, parentFolder } from './folder-picker';
import { LibraryManagementCard } from './library-management-card';
import {
  createDriveLibrary,
  defaultDriveDraft,
  DriveFields,
  DriveLibraryControls,
  StorageBackendField,
  type DriveBinding,
} from './remote-storage';
import { useLibraryList } from './use-library-list';
import './music-libraries.css';
import { FieldComparison, needsRecovery, RecoveryPanel, sameValue } from './edit-recovery';
import { sourceStates, useLibraryEditRecovery } from './library-edit-recovery';

interface BookLibrarySource {
  id: string;
  root: string;
  watch_enabled?: number;
}

interface BookLibrary {
  id: string;
  name: string;
  storage_mode: 'copy' | 'hardlink';
  storage_backend?: 'local' | 'gdrive';
  remote?: DriveBinding;
  role: Role | '';
  displayed: boolean;
  auto_pair: boolean;
  external_metadata_mode: 'sanitized' | 'off';
  ignore_patterns: string[];
  version: number;
  managed_root?: string;
  sources?: BookLibrarySource[];
  source_count?: number;
}

interface MetadataSource {
  id: string;
  name: string;
  kind: string;
  enabled: boolean;
}

interface MigrationJob {
  id: string;
  status: 'queued' | 'running' | 'completed' | 'failed';
  target_root: string;
  target_storage_mode: 'copy' | 'hardlink' | null;
  copied_files: number;
  total_files: number;
  copied_bytes: number;
  total_bytes: number;
  relinked_files: number;
  reclaimed_bytes: number;
  kept_standalone_files: number;
  sidecars_written: number;
  error?: string;
}

interface ScanJob {
  id: string;
  status: 'running' | 'completed' | 'completed_with_errors' | 'failed';
  scanned_files: number;
  added_books: number;
  updated_books: number;
  error_message?: string | null;
}

export function BookLibraryManager({
  canOwner,
  onOpenLibrary,
  onOpenDrafts,
}: {
  canOwner: boolean;
  onOpenDrafts?: OpenDrafts;
  onOpenLibrary: (id: string) => void;
}) {
  const { t } = useTranslation();
  const id = useId();
  const readBookLibraries = useCallback(
    async (signal: AbortSignal) => {
      const { items } = await api<{ items: BookLibrary[] }>(
        '/book-libraries' + (canOwner ? '?include_disabled=true' : ''),
        { signal },
      );
      return canOwner ? items : items.filter((item) => item.role === 'manager');
    },
    [canOwner],
  );
  const {
    libraries,
    load: loadLibraries,
    loading,
    readError,
    updateLibraries,
  } = useLibraryList(readBookLibraries);
  const [editBase, setEditBase] = useState<BookLibrary>();
  const {
    latest,
    recovery,
    checking,
    checkAgain,
    reset: resetRecovery,
    inspect,
  } = useLibraryEditRecovery(readBookLibraries);
  const [view, setView] = useState<'list' | 'create' | 'detail' | 'edit'>('list');
  const viewTitle = useRef<HTMLHeadingElement>(null);
  const sectionTitle = useRef<HTMLHeadingElement>(null);
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [name, setName] = useState('');
  const [initialMember, setInitialMember] = useState('');
  const [autoPair, setAutoPair] = useState(true);
  const [metadataMode, setMetadataMode] =
    useState<BookLibrary['external_metadata_mode']>('sanitized');
  const [ignoreRules, setIgnoreRules] = useState('');
  const [folders, setFolders] = useState('');
  const [paused, setPaused] = useState<string[]>([]);
  const [managedRoot, setManagedRoot] = useState('');
  const [backend, setBackend] = useState<'local' | 'gdrive'>('local');
  const [drive, setDrive] = useState(defaultDriveDraft);
  const [storageMode, setStorageMode] = useState<'copy' | 'hardlink'>('copy');
  const [migrateMode, setMigrateMode] = useState<'copy' | 'hardlink'>('copy');
  const [migrateRoot, setMigrateRoot] = useState('');
  const [picker, setPicker] = useState<'source' | 'managed' | 'migrate' | null>(null);
  const [scanJob, setScanJob] = useState<ScanJob | null>(null);
  const [scanFailures, setScanFailures] = useState<{ id: string; count: number } | null>(null);
  const [pending, setPending] = useState<'scan' | 'migration' | null>(null);
  const scanPending = pending === 'scan';
  const [scanAi, setScanAi] = useState(false);
  const [scanConnection, setScanConnection] = useState('');
  const [scanMaxCalls, setScanMaxCalls] = useState(String(DEFAULT_BOOK_CURATION_MAX_CALLS));
  const { backgroundModels: enabledConnections } = useModelConnections();
  const connectionId = activeModelChoice(enabledConnections, scanConnection);
  const scanCuration = useBookCurationBatch();
  const curationLibrary = useRef<string | null>(null);
  const scanLimit = parseBookCurationMaxCalls(scanMaxCalls);
  const scanConfigured = !scanAi || !connectionId || scanLimit !== null;
  const [jobs, setJobs] = useState<MigrationJob[]>([]);
  const [exported, setExported] = useState<number | null>(null);
  const [notice, setNotice] = useState('');
  const [error, setError] = useState('');
  const [migrationError, setMigrationError] = useState('');
  const migrationAlert = useRef<HTMLParagraphElement>(null);
  const [busy, setBusy] = useState(false);
  const formLocked = busy || checking || recovery?.kind === 'unchecked';

  const selected = libraries.find((item) => item.id === selectedId) ?? null;
  const migrationChanged =
    !!selected && (migrateMode !== selected.storage_mode || !!migrateRoot.trim());
  const detailId = view === 'detail' ? selectedId : null;
  const editing = editBase;
  const currentMode = selected?.storage_mode;
  const currentRoot = selected?.managed_root;
  const activeJob = jobs.find((job) => job.status === 'queued' || job.status === 'running') ?? null;

  useEffect(() => {
    if (!migrationError) return;
    const alert = migrationAlert.current;
    alert?.focus({ preventScroll: true });
    alert?.scrollIntoView({ block: 'center', behavior: 'instant' });
  }, [migrationError]);

  const show = useCallback(
    (next: typeof view, library?: BookLibrary) => {
      resetRecovery();
      setEditBase(next === 'edit' ? library : undefined);
      setPicker(null);
      if (next === 'list') sectionTitle.current?.focus();
      setView(next);
      setSelectedId(library?.id ?? null);
      setScanAi(false);
      setScanConnection('');
      setScanMaxCalls(String(DEFAULT_BOOK_CURATION_MAX_CALLS));
      setScanJob(null);
      setScanFailures(null);
      setJobs([]);
      setMigrateMode(library?.storage_mode ?? 'copy');
      setMigrateRoot('');
      setExported(null);
      setError('');
      setMigrationError('');
      setNotice('');
      if (next !== 'create' && next !== 'edit') return;

      setBackend(library?.storage_backend || 'local');
      setDrive(defaultDriveDraft);
      setName(library?.name || '');
      setInitialMember('');
      setAutoPair(library?.auto_pair ?? true);
      setMetadataMode(library?.external_metadata_mode ?? 'sanitized');
      setIgnoreRules(library?.ignore_patterns?.join('\n') ?? '');
      setFolders(library?.sources?.map((src) => src.root).join('\n') || '');
      setPaused(
        library?.sources?.filter((src) => src.watch_enabled === 0).map((src) => src.root) || [],
      );
      setManagedRoot('');
      setStorageMode(library?.storage_mode || 'copy');
    },
    [resetRecovery],
  );

  useEffect(() => {
    if (selectedId && !selected) {
      show('list');
      setNotice(t('libraryLifecycle.libraryUnavailable'));
    }
  }, [selected, selectedId, show, t]);

  useEffect(() => {
    void loadLibraries();
  }, [loadLibraries]);

  useEffect(() => {
    if (view !== 'list') viewTitle.current?.focus();
  }, [view, selectedId]);

  const localDetail = selected?.storage_backend === 'gdrive' ? null : detailId;
  const refreshMigrations = useVisiblePoll(
    canOwner ? localDetail : null,
    pending === 'migration' || activeJob ? 2500 : null,
    async (signal) => {
      try {
        const { items } = await api<{ items: MigrationJob[] }>(
          `/book-libraries/${detailId}/migrations`,
          { signal },
        );
        if (signal.aborted) return;
        const latest = items[0];
        if (
          latest?.status === 'completed' &&
          (latest.target_root !== currentRoot ||
            (latest.target_storage_mode && latest.target_storage_mode !== currentMode))
        ) {
          await loadLibraries((updated) => {
            if (signal.aborted) return;
            const library = updated.find((item) => item.id === detailId);
            if (library) setMigrateMode(library.storage_mode);
          });
        }
        if (!signal.aborted) setJobs(items);
      } catch (cause) {
        if (signal.aborted) return;
        if (cause instanceof ApiError && cause.status === 403) setJobs([]);
        setError((cause as Error).message);
      }
    },
  );

  const refreshScans = useVisiblePoll(
    selected?.role === 'manager' ? localDetail : null,
    scanPending || scanJob?.status === 'running' ? 1000 : null,
    async (signal) => {
      try {
        const { items } = await api<{ items: ScanJob[] }>(`/book-libraries/${detailId}/scans`, {
          signal,
        });
        if (!signal.aborted) setScanJob(items[0] ?? null);
      } catch (cause) {
        if (signal.aborted) return;
        if (cause instanceof ApiError && cause.status === 403) setScanJob(null);
        setError((cause as Error).message);
      }
    },
  );

  const parsedSources = folders
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean);

  const draftSources = sourceStates(
    parsedSources.map((root) => ({
      root,
      watch_enabled: paused.includes(root) ? 0 : 1,
    })),
  );
  const sourceLabels = (sources: ReturnType<typeof sourceStates>) =>
    sources.map(
      ({ root, watching }) =>
        `${root} · ${t(watching ? 'editRecovery.watchOn' : 'editRecovery.watchOff')}`,
    );
  const rules = ignoreRules
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean);
  const config = (current: BookLibrary) => [
    current.name,
    current.auto_pair,
    ...(backend === 'local' ? [current.external_metadata_mode, current.ignore_patterns] : []),
    ...sourceLabels(sourceStates(current.sources ?? [])),
  ];
  async function saveLibrary(base = editing) {
    if (!canOwner) return;
    setBusy(true);
    setError('');
    setNotice('');
    const done = (saved: BookLibrary) => {
      updateLibraries((items) =>
        base ? items.map((item) => (item.id === saved.id ? saved : item)) : [...items, saved],
      );
      show('detail', saved);
      setNotice(base ? t('bookshelf.savedNotice') : t('bookshelf.createdNotice'));
    };
    const desired = [
      name.trim(),
      autoPair,
      ...(backend === 'local' ? [metadataMode, rules] : []),
      ...sourceLabels(draftSources),
    ];
    try {
      const saved: BookLibrary =
        !base && backend === 'gdrive'
          ? {
              ...(await createDriveLibrary(drive, name, 'books', {
                auto_pair: autoPair,
                initial_member_id: initialMember || undefined,
              })),
              name: name.trim(),
              role: '',
              displayed: false,
              auto_pair: autoPair,
              storage_mode: 'copy',
              external_metadata_mode: 'sanitized',
              ignore_patterns: [],
              version: 1,
            }
          : await api<BookLibrary>(`/book-libraries${base ? `/${base.id}` : ''}`, {
              method: base ? 'PUT' : 'POST',
              body: JSON.stringify({
                name,
                ...(!base && initialMember ? { initial_member_id: initialMember } : {}),
                auto_pair: autoPair,
                ...(backend === 'local'
                  ? {
                      external_metadata_mode: metadataMode,
                      ignore_patterns: ignoreRules
                        .split('\n')
                        .map((line) => line.trim())
                        .filter(Boolean),
                    }
                  : {}),
                source_roots: parsedSources,
                paused_source_roots: paused.filter((root) => parsedSources.includes(root)),
                ...(!base && managedRoot.trim() ? { managed_root: managedRoot.trim() } : {}),
                ...(base ? { version: base.version } : { storage_mode: storageMode }),
              }),
            });
      done(saved);
      window.dispatchEvent(new Event('wildstring:libraries-updated'));
      if (!base) await loadLibraries();
    } catch (reason) {
      if (base && needsRecovery(reason, 'library_version_conflict', 'book_library_not_found')) {
        void inspect(
          base,
          reason instanceof NetworkError,
          (current) => sameValue(config(current), desired),
          updateLibraries,
          () => {
            show('list');
            setNotice(t('libraryLifecycle.libraryUnavailable'));
          },
          done,
          () => setError(t('editRecovery.retry')),
        );
      } else {
        setError((reason as Error).message);
      }
    } finally {
      setBusy(false);
    }
  }

  async function deleteLibrary(library: BookLibrary) {
    if (!(await confirmAction(t('bookshelf.confirmDeleteLibrary', { name: library.name })))) return;
    setBusy(true);
    setError('');
    try {
      await api(`/book-libraries/${library.id}`, { method: 'DELETE' });
      updateLibraries((items) => items.filter((item) => item.id !== library.id));
      show('list');
      window.dispatchEvent(new Event('wildstring:libraries-updated'));
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }

  async function runScan(library: BookLibrary, repair = false) {
    if (view !== 'detail') show('detail', library);
    setBusy(true);
    setPending('scan');
    if (!scanCuration.running) {
      scanCuration.clear();
      curationLibrary.current = null;
    }
    setError('');
    setNotice('');
    try {
      const result = await api<
        ScanJob & { errors: number; affected_book_ids?: string[]; ai_candidate_count?: number }
      >(`/book-libraries/${library.id}/${repair ? 'repair' : 'scan'}`, {
        method: 'POST',
        timeoutMs: 0,
      });
      setScanJob(result);
      setScanFailures({ id: result.id, count: result.errors });
      if (
        !repair &&
        view === 'detail' &&
        scanAi &&
        connectionId &&
        scanLimit !== null &&
        (result.status === 'completed' || result.status === 'completed_with_errors')
      ) {
        curationLibrary.current = library.id;
        void scanCuration.run(
          library.id,
          {
            mode: 'scan',
            seed_book_ids: result.affected_book_ids ?? [],
          },
          connectionId,
          scanLimit,
        );
      }
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : t('common.actionError'));
    } finally {
      setPending(null);
      refreshScans();
      setBusy(false);
    }
  }

  async function exportSidecars() {
    if (!selected) return;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      const result = await api<{ sidecars_written: number }>(
        `/book-libraries/${selected.id}/export-sidecars`,
        { method: 'POST', timeoutMs: 0 },
      );
      setExported(result.sidecars_written);
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : t('common.actionError'));
    } finally {
      setBusy(false);
    }
  }

  async function migrate(retryId?: string) {
    if (!selected || !canOwner || (!retryId && !migrationChanged)) return;
    setBusy(true);
    setPending('migration');
    setMigrationError('');
    const path = `/book-libraries/${selected.id}/migrations`;
    try {
      if (retryId) {
        await api(`${path}/${retryId}/retry`, { method: 'POST' });
      } else {
        await api(path, {
          method: 'POST',
          body: JSON.stringify({
            version: selected.version,
            target_storage_mode: migrateMode,
            ...(migrateRoot.trim() ? { managed_root: migrateRoot.trim() } : {}),
          }),
        });
        setMigrateRoot('');
      }
    } catch (cause) {
      setMigrationError(cause instanceof Error ? cause.message : t('common.actionError'));
    } finally {
      setPending(null);
      refreshMigrations();
      setBusy(false);
    }
  }

  const sourceCount = (library: BookLibrary) =>
    library.sources?.length ?? library.source_count ?? 0;
  const canScan = (library: BookLibrary) =>
    library.role === 'manager' && library.storage_backend !== 'gdrive' && sourceCount(library) > 0;

  return (
    <section
      className="management-card music-library-manager"
      onFocus={(event) => {
        if (event.target.matches(':focus-visible')) {
          event.target.scrollIntoView({ block: 'nearest' });
        }
      }}
      aria-label={t('bookshelf.configAria')}
    >
      <header className="library-management-header">
        <h2 tabIndex={-1} ref={sectionTitle}>
          {t('bookshelf.configAria')}
        </h2>
        {view === 'list' && canOwner && (
          <button
            type="button"
            className="primary"
            disabled={busy || loading}
            onClick={() => show('create')}
          >
            {t('bookshelf.newLibrary')}
          </button>
        )}
      </header>
      {readError && (
        <div className="library-read-error">
          <p role="alert" className="error">
            {readError}
          </p>
          <button type="button" disabled={busy} onClick={() => void loadLibraries()}>
            {t('musicLibraries.reloadConfig')}
          </button>
        </div>
      )}
      {error && view !== 'create' && view !== 'edit' && (
        <p role="alert" className="error">
          {error}
        </p>
      )}
      {notice && <p role="status">{notice}</p>}
      {view === 'list' &&
        (loading && libraries.length === 0 ? (
          <LoadingPlaceholder as="p" role="status">
            {t('libraryLifecycle.loading')}
          </LoadingPlaceholder>
        ) : libraries.length > 0 ? (
          <div className="music-library-list">
            {libraries.map((item) => (
              <LibraryManagementCard
                key={item.id}
                name={item.name}
                summary={[
                  item.storage_backend === 'gdrive'
                    ? 'Google Drive'
                    : t('libraryLifecycle.sources', { count: sourceCount(item) }),
                  item.storage_backend !== 'gdrive' && t(`bookshelf.${item.storage_mode}`),
                ].filter((label): label is string => typeof label === 'string')}
                disabled={busy}
                onOpen={() => show('detail', item)}
                actions={[
                  {
                    label: t('libraryLifecycle.details'),
                    icon: 'info',
                    run: () => show('detail', item),
                  },
                  {
                    label: t('libraryLifecycle.openBooks'),
                    icon: 'book',
                    disabled: !item.role || !item.displayed,
                    run: () => onOpenLibrary(item.id),
                  },
                  ...(canOwner
                    ? [
                        {
                          label: t('libraryLifecycle.edit'),
                          icon: 'edit' as const,
                          run: () => show('edit', item),
                        },
                      ]
                    : []),
                  ...(canScan(item)
                    ? [
                        {
                          label: t('libraryLifecycle.scan'),
                          icon: 'refresh' as const,
                          run: () => void runScan(item),
                        },
                      ]
                    : []),
                  ...(canOwner
                    ? [
                        {
                          label: t('bookshelf.deleteLibrary'),
                          icon: 'remove' as const,
                          danger: true,
                          run: () => void deleteLibrary(item),
                        },
                      ]
                    : []),
                ]}
              />
            ))}
          </div>
        ) : (
          !readError && (
            <p className="management-empty">
              {t(canOwner ? 'libraryLifecycle.noBooks' : 'bookshelf.noPermission')}
            </p>
          )
        ))}
      {canOwner && (view === 'create' || editing) && (
        <form
          onSubmit={(event) => {
            event.preventDefault();
            if (!recovery && !formLocked) void saveLibrary();
          }}
        >
          <h3 tabIndex={-1} ref={viewTitle}>
            {editing
              ? t('bookshelf.editLibraryTitle', { name: editing.name })
              : t('bookshelf.create')}
          </h3>

          <fieldset className="library-form-group">
            <legend>{t('bookshelf.libraryBasics')}</legend>
            <label htmlFor={`${id}-name`}>{t('bookshelf.name')}</label>
            <Input
              id={`${id}-name`}
              value={name}
              onChange={(event) => setName(event.target.value)}
              required
              maxLength={100}
              disabled={formLocked}
            />
            {!editing && (
              <InitialMember
                value={initialMember}
                onChange={setInitialMember}
                disabled={formLocked}
              />
            )}
          </fieldset>
          <fieldset className="library-form-group">
            <legend>{t('bookshelf.libraryStorage')}</legend>
            {!editing && (
              <StorageBackendField value={backend} onChange={setBackend} disabled={formLocked} />
            )}
            {!editing && backend === 'gdrive' && (
              <DriveFields draft={drive} onChange={setDrive} disabled={formLocked} />
            )}
            {!editing && backend === 'local' && (
              <>
                <label htmlFor={`${id}-mode`}>{t('bookshelf.storage')}</label>
                <Select
                  aria-label={t('bookshelf.storage')}
                  id={`${id}-mode`}
                  value={storageMode}
                  disabled={formLocked}
                  onValueChange={(selectedValue) =>
                    setStorageMode(selectedValue as 'copy' | 'hardlink')
                  }
                  items={[
                    { value: 'copy', label: t('bookshelf.copy') },
                    { value: 'hardlink', label: t('bookshelf.hardlink') },
                  ]}
                />
                {storageMode === 'hardlink' && (
                  <p className="muted">{t('bookshelf.hardlinkMountHint')}</p>
                )}
                <label htmlFor={`${id}-managed`}>{t('bookshelf.managedRoot')}</label>
                <Input
                  id={`${id}-managed`}
                  value={managedRoot}
                  onChange={(event) => setManagedRoot(event.target.value)}
                  placeholder={t('musicLibraries.managedDirPlaceholder')}
                  disabled={formLocked}
                />
                <button type="button" disabled={formLocked} onClick={() => setPicker('managed')}>
                  {t('musicLibraries.browseManagedDir')}
                </button>
                <p className="muted">{t('bookshelf.managedDirHint')}</p>
              </>
            )}

            {editing && (
              <span className="storage-path">
                {backend === 'gdrive'
                  ? editing.remote?.root_folder_name || 'Google Drive'
                  : [t(`bookshelf.${editing.storage_mode}`), editing.managed_root]
                      .filter(Boolean)
                      .join(' · ')}
              </span>
            )}
          </fieldset>
          {backend === 'local' && (
            <fieldset className="library-form-group">
              <legend>{t('bookshelf.libraryImport')}</legend>
              <div className="library-folder-heading">
                <label htmlFor={`${id}-sources`}>{t('bookshelf.sources')}</label>
                <button type="button" disabled={formLocked} onClick={() => setPicker('source')}>
                  {t('musicLibraries.browseSourceFolders')}
                </button>
              </div>
              <textarea
                id={`${id}-sources`}
                value={folders}
                onChange={(event) => setFolders(event.target.value)}
                rows={3}
                disabled={formLocked}
              />
              {parsedSources.length > 0 && (
                <fieldset className="watch-folders" disabled={formLocked}>
                  <legend>{t('musicLibraries.watchFoldersLegend')}</legend>
                  {parsedSources.map((root, index) => (
                    <label className="music-library-grant-option" key={`${root}:${index}`}>
                      <input
                        type="checkbox"
                        checked={!paused.includes(root)}
                        onChange={(event) =>
                          setPaused(
                            event.target.checked
                              ? paused.filter((item) => item !== root)
                              : [...paused, root],
                          )
                        }
                      />
                      <span className="storage-path">{root}</span>
                    </label>
                  ))}
                  <p className="muted">{t('bookshelf.watchFoldersHint')}</p>
                </fieldset>
              )}
            </fieldset>
          )}
          <fieldset className="library-form-group">
            <legend>{t('bookshelf.libraryRules')}</legend>
            <label className="music-library-grant-option">
              <input
                type="checkbox"
                checked={autoPair}
                disabled={formLocked}
                onChange={(event) => setAutoPair(event.target.checked)}
              />
              <span>{t('bookshelf.autoPairCheckbox')}</span>
            </label>
            {backend === 'local' && (
              <>
                <label htmlFor={`${id}-metadata-mode`}>{t('bookshelf.intake.metadataMode')}</label>
                <Select
                  aria-label={t('bookshelf.intake.metadataMode')}
                  id={`${id}-metadata-mode`}
                  className="book-intake-mode"
                  value={metadataMode}
                  onValueChange={(selectedValue) =>
                    setMetadataMode(selectedValue as BookLibrary['external_metadata_mode'])
                  }
                  disabled={formLocked}
                  items={[
                    { value: 'sanitized', label: t('bookshelf.intake.sanitized') },
                    { value: 'off', label: t('bookshelf.intake.off') },
                  ]}
                />
                <label htmlFor={`${id}-ignore-rules`}>{t('bookshelf.intake.ignoreRules')}</label>
                <textarea
                  id={`${id}-ignore-rules`}
                  value={ignoreRules}
                  onChange={(event) => setIgnoreRules(event.target.value)}
                  placeholder={t('bookshelf.intake.ignoreHint')}
                  rows={3}
                  disabled={formLocked}
                />
              </>
            )}
          </fieldset>
          {error && (
            <p role="alert" className="error">
              {error}
            </p>
          )}
          {recovery && (
            <RecoveryPanel
              busy={busy || checking}
              onCheck={checkAgain}
              message={latest ? t('editRecovery.bookConfig') : undefined}
            >
              {latest && (
                <>
                  {[
                    [t('bookshelf.name'), name.trim(), latest.name],
                    [
                      t('editRecovery.autoPair'),
                      t(autoPair ? 'editRecovery.on' : 'editRecovery.off'),
                      t(latest.auto_pair ? 'editRecovery.on' : 'editRecovery.off'),
                    ],
                    ...(backend === 'local'
                      ? [
                          [
                            t('editRecovery.external'),
                            t(metadataMode === 'off' ? 'editRecovery.off' : 'editRecovery.on'),
                            t(
                              latest.external_metadata_mode === 'off'
                                ? 'editRecovery.off'
                                : 'editRecovery.on',
                            ),
                          ],
                          [t('editRecovery.ignore'), rules, latest.ignore_patterns],
                        ]
                      : []),
                    [
                      t('editRecovery.sources'),
                      sourceLabels(draftSources),
                      sourceLabels(sourceStates(latest.sources ?? [])),
                    ],
                  ]
                    .filter(([, mine, server]) => !sameValue(mine, server))
                    .map(([label, mine, server]) => (
                      <FieldComparison
                        key={String(label)}
                        label={String(label)}
                        mine={mine}
                        server={server}
                      />
                    ))}
                  <ControlRow size="lg" className="edit-recovery-actions">
                    <button
                      type="button"
                      className="primary"
                      disabled={formLocked}
                      onClick={() => void saveLibrary(latest)}
                    >
                      {t('editRecovery.overwrite')}
                    </button>
                    <button
                      type="button"
                      disabled={formLocked}
                      onClick={async () => {
                        if (await confirmAction(t('common.discardUnsavedChanges')))
                          show('edit', latest);
                      }}
                    >
                      {t('editRecovery.discardConfig')}
                    </button>
                  </ControlRow>
                </>
              )}
            </RecoveryPanel>
          )}
          <ControlRow className="music-library-actions">
            {!recovery && (
              <button type="submit" className="primary" disabled={formLocked}>
                {editing ? t('bookshelf.saveLibrary') : t('bookshelf.create')}
              </button>
            )}
            <button
              type="button"
              disabled={busy}
              onClick={() => show(editing && selected ? 'detail' : 'list', selected ?? undefined)}
            >
              {t('common.cancel')}
            </button>
          </ControlRow>
        </form>
      )}

      {view === 'detail' && selected && (
        <>
          <button type="button" disabled={busy} onClick={() => show('list')}>
            {t('libraryLifecycle.back')}
          </button>
          <h3 className="library-detail-title" tabIndex={-1} ref={viewTitle}>
            {selected.name}
          </h3>
          <ControlRow className="music-library-actions">
            {canScan(selected) && (
              <button
                type="button"
                className="primary"
                disabled={
                  busy ||
                  !!activeJob ||
                  scanJob?.status === 'running' ||
                  scanCuration.running ||
                  !scanConfigured
                }
                onClick={() => void runScan(selected)}
              >
                {t('libraryLifecycle.scan')}
              </button>
            )}
            <button
              type="button"
              disabled={!selected.role || !selected.displayed}
              onClick={() => onOpenLibrary(selected.id)}
            >
              {t('libraryLifecycle.openBooks')}
            </button>
            {canOwner && (
              <button type="button" disabled={busy} onClick={() => show('edit', selected)}>
                {t('libraryLifecycle.edit')}
              </button>
            )}
          </ControlRow>
          {(busy || activeJob || scanJob?.status === 'running') && (
            <p role="status" className="muted">
              {t('bookshelf.waitForLibraryTask')}
            </p>
          )}
          {canScan(selected) && connectionId && (
            <div className="book-curation-scan">
              <label className="book-curation-scan-toggle">
                <input
                  type="checkbox"
                  checked={scanAi}
                  disabled={busy || scanCuration.running}
                  onChange={(event) => setScanAi(event.target.checked)}
                />
                {t('bookCurationBatch.scanOptIn')}
              </label>
              {scanAi && (
                <>
                  <BookCurationConnectionField
                    connections={enabledConnections}
                    connectionId={connectionId}
                    onConnection={setScanConnection}
                    disabled={busy || scanCuration.running}
                  />
                  <BookCurationAdvancedFields
                    maxCalls={scanMaxCalls}
                    onMaxCalls={setScanMaxCalls}
                    disabled={busy || scanCuration.running}
                  />
                </>
              )}
            </div>
          )}
          {curationLibrary.current === selected.id && (
            <BookCurationBatchStatus batch={scanCuration} scan onOpenDrafts={onOpenDrafts} />
          )}
          <dl className="library-overview">
            <dt>{t('libraryLifecycle.autoPair')}</dt>
            <dd>{t(selected.auto_pair ? 'libraryLifecycle.on' : 'libraryLifecycle.off')}</dd>
            {selected.storage_backend === 'gdrive' ? (
              <>
                <dt>Google Drive</dt>
                <dd>{selected.remote?.root_folder_name ?? 'Google Drive'}</dd>
              </>
            ) : (
              <>
                <dt>{t('libraryLifecycle.sourceFolders')}</dt>
                <dd>
                  {canOwner && selected.sources?.length ? (
                    <ul className="library-overview-paths">
                      {selected.sources.map((source) => (
                        <li key={source.id}>{source.root}</li>
                      ))}
                    </ul>
                  ) : sourceCount(selected) > 0 ? (
                    t('libraryLifecycle.sources', { count: sourceCount(selected) })
                  ) : (
                    t('libraryLifecycle.noSources')
                  )}
                </dd>
                {canOwner && selected.managed_root && (
                  <>
                    <dt>{t('bookshelf.currentManagedRoot')}</dt>
                    <dd className="storage-path">{selected.managed_root}</dd>
                  </>
                )}
                <dt>{t('bookshelf.currentStorage')}</dt>
                <dd>{t(`bookshelf.${selected.storage_mode}`)}</dd>
                <dt>{t('bookshelf.intake.metadataMode')}</dt>
                <dd>
                  {t(
                    selected.external_metadata_mode === 'off'
                      ? 'bookshelf.intake.off'
                      : 'bookshelf.intake.sanitized',
                  )}
                </dd>
              </>
            )}
          </dl>
          {selected.role === 'manager' && (
            <BookLibraryRules
              key={selected.id}
              id={selected.id}
              libraryVersion={selected.version}
              busy={scanPending || scanJob?.status === 'running' || !!activeJob}
              onOpenDrafts={onOpenDrafts}
              onSaved={(version, appliedCount) => {
                updateLibraries((items) =>
                  items.map((l) => (l.id === selected.id ? { ...l, version } : l)),
                );
                setNotice(
                  appliedCount > 0
                    ? t('bookRules.appliedNotice', { count: appliedCount })
                    : t('bookshelf.savedNotice'),
                );
              }}
            />
          )}
          <div
            className={
              selected.storage_backend === 'gdrive'
                ? 'book-library-storage'
                : 'library-storage book-library-storage'
            }
          >
            {selected.remote && canOwner && (
              <DriveLibraryControls
                key={selected.id}
                binding={selected.remote}
                refresh={loadLibraries}
              />
            )}
            {!canOwner && selected.storage_backend === 'gdrive' && (
              <p className="muted">{t('drive.ownerMaintenance')}</p>
            )}
            {selected.role === 'manager' && selected.storage_backend !== 'gdrive' && (
              <section className="book-library-section" aria-labelledby={`${id}-maintenance`}>
                <h3 id={`${id}-maintenance`}>{t('bookshelf.maintenanceTitle')}</h3>
                {scanJob && (
                  <p className="book-scan-status tnum" role="status">
                    {t(`bookshelf.scanStatus.${scanJob.status}`)} ·{' '}
                    {t('bookshelf.scanCounts', {
                      files: scanJob.scanned_files,
                      added: scanJob.added_books,
                      updated: scanJob.updated_books,
                    })}
                    {scanFailures?.id === scanJob.id && scanFailures.count > 0 && (
                      <> · {t('bookshelf.scanFailures', { count: scanFailures.count })}</>
                    )}
                    {scanJob.error_message && scanJob.status !== 'running' && (
                      <span> · {errorCodeMessage(scanJob.error_message)}</span>
                    )}
                  </p>
                )}
                <ControlRow className="music-library-actions">
                  <button
                    type="button"
                    disabled={
                      busy || !!activeJob || scanJob?.status === 'running' || scanCuration.running
                    }
                    onClick={() => void runScan(selected, true)}
                  >
                    {t('bookshelf.repair')}
                  </button>
                </ControlRow>
                <BookIntakeQueue
                  key={selected.id}
                  libraryId={selected.id}
                  updateKey={`${selected.version}:${scanJob?.id}:${scanJob?.status}`}
                  onResolved={({ add_pattern }) => {
                    if (add_pattern && canOwner) void loadLibraries();
                  }}
                />
              </section>
            )}
            {(canOwner || selected.role === 'manager') && selected.storage_backend !== 'gdrive' && (
              <section className="book-library-section" aria-labelledby={`${id}-storage`}>
                <h3 id={`${id}-storage`}>{t('bookshelf.storageAndMigration')}</h3>
                <StorageActions
                  key={selected.id + '-' + selected.version}
                  kind="book"
                  library={canOwner ? selected : { id: selected.id }}
                >
                  {selected.role === 'manager' && (
                    <button
                      type="button"
                      disabled={busy || !!activeJob}
                      onClick={() => void exportSidecars()}
                    >
                      {t('bookshelf.export')}
                    </button>
                  )}
                </StorageActions>
                {exported !== null && (
                  <span role="status">{t('bookshelf.exported', { count: exported })}</span>
                )}
                {canOwner && (
                  <>
                    <form
                      onSubmit={(event) => {
                        event.preventDefault();
                        void migrate();
                      }}
                    >
                      <label htmlFor={`${id}-migrate-mode`}>{t('bookshelf.targetStorage')}</label>
                      <Select
                        aria-label={t('bookshelf.targetStorage')}
                        id={`${id}-migrate-mode`}
                        className="book-migration-mode"
                        value={migrateMode}
                        disabled={busy || !!activeJob}
                        onValueChange={(selectedValue) =>
                          setMigrateMode(selectedValue as 'copy' | 'hardlink')
                        }
                        items={[
                          { value: 'copy', label: t('bookshelf.copy') },
                          { value: 'hardlink', label: t('bookshelf.hardlink') },
                        ]}
                      />
                      {migrateMode === 'hardlink' && migrationChanged && (
                        <p className="muted">{t('bookshelf.hardlinkMountHint')}</p>
                      )}
                      <label htmlFor={`${id}-migrate-root`}>
                        {t('bookshelf.targetManagedRoot')}
                      </label>
                      <div className="library-storage-target">
                        <input
                          id={`${id}-migrate-root`}
                          value={migrateRoot}
                          onChange={(event) => setMigrateRoot(event.target.value)}
                          placeholder={t('libraryStorage.newManagedDirPlaceholder')}
                          disabled={busy || !!activeJob}
                        />
                        <button
                          type="button"
                          disabled={busy || !!activeJob}
                          onClick={() => setPicker('migrate')}
                        >
                          {t('libraryStorage.browseMigrationTarget')}
                        </button>
                      </div>
                      {migrationError && (
                        <p ref={migrationAlert} role="alert" className="error" tabIndex={-1}>
                          {migrationError}
                        </p>
                      )}
                      <button type="submit" disabled={busy || !!activeJob || !migrationChanged}>
                        {t('bookshelf.migrate')}
                      </button>
                    </form>

                    {jobs.map((job) => (
                      <div key={job.id} className="library-migration-status" role="status">
                        <strong>{t(`bookshelf.job.${job.status}`)}</strong>
                        <p className="storage-path">{job.target_root}</p>
                        {(job.status === 'queued' || job.status === 'running') && (
                          <Progress
                            label={t('libraryStorage.migrationProgressAria')}
                            max={job.total_bytes}
                            value={job.copied_bytes}
                          />
                        )}
                        <p>
                          {t('bookshelf.relinked', { count: job.relinked_files })} ·{' '}
                          {t('bookshelf.estimate', { bytes: job.reclaimed_bytes.toLocaleString() })}{' '}
                          · {t('bookshelf.retained', { count: job.kept_standalone_files })} ·{' '}
                          {t('bookshelf.exported', { count: job.sidecars_written })}
                        </p>
                        {job.error && (
                          <p>{t(`errors.${job.error}`, { defaultValue: job.error })}</p>
                        )}
                        {job.status === 'failed' && (
                          <button
                            type="button"
                            disabled={busy}
                            onClick={() => void migrate(job.id)}
                          >
                            {t('bookshelf.retry')}
                          </button>
                        )}
                      </div>
                    ))}
                  </>
                )}
              </section>
            )}
            {canOwner && (
              <section className="book-library-section" aria-labelledby={`${id}-danger`}>
                <h3 id={`${id}-danger`}>{t('bookshelf.dangerActions')}</h3>
                <button
                  type="button"
                  className="danger"
                  disabled={busy || !!activeJob || scanJob?.status === 'running'}
                  onClick={() => void deleteLibrary(selected)}
                >
                  {t('bookshelf.deleteLibrary')}
                </button>
              </section>
            )}
          </div>
        </>
      )}

      {picker && (
        <FolderPicker
          purpose={picker === 'source' ? 'book_source' : 'book_managed'}
          title={
            picker === 'source'
              ? t('bookshelf.pickerSourceTitle')
              : picker === 'managed'
                ? t('bookshelf.pickerManagedTitle')
                : t('libraryStorage.selectTargetTitle')
          }
          initialPath={
            picker === 'source'
              ? parsedSources.at(-1)
              : picker === 'managed'
                ? managedRoot.trim()
                : migrateRoot.trim() || parentFolder(selected?.managed_root)
          }
          onClose={() => setPicker(null)}
          onSelect={(path) => {
            if (picker === 'source') {
              if (!parsedSources.includes(path)) {
                setFolders(folders + (folders && !folders.endsWith('\n') ? '\n' : '') + path);
              }
            } else if (picker === 'managed') {
              setManagedRoot(path);
            } else {
              setMigrateRoot(path);
            }
            setPicker(null);
          }}
        />
      )}
    </section>
  );
}

export function BookMetadataSourcesAdmin() {
  const { t } = useTranslation();
  const [sources, setSources] = useState<MetadataSource[]>([]);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');

  useEffect(() => {
    void api<{ items: MetadataSource[]; all_sources?: MetadataSource[] }>('/books/metadata/sources')
      .then((result) => setSources(result.all_sources || result.items))
      .catch((cause: Error) => setError(cause.message));
  }, []);

  async function toggleSource(source: MetadataSource, enabled: boolean) {
    setBusy(true);
    setError('');
    setNotice('');
    try {
      const updated = await api<{ items: MetadataSource[]; all_sources: MetadataSource[] }>(
        '/books/metadata/sources',
        {
          method: 'PUT',
          body: JSON.stringify({ [source.id]: enabled }),
        },
      );
      setSources(updated.all_sources);
      setNotice(t('bookshelf.metadataSourcesSaved'));
    } catch (cause) {
      setError(cause instanceof Error ? cause.message : t('common.actionError'));
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="management-card" aria-label={t('bookshelf.metadataSources')}>
      <h2>{t('bookshelf.metadataSources')}</h2>
      <p className="muted">{t('bookshelf.metadataSourcesHint')}</p>
      {error && (
        <p role="alert" className="error">
          {error}
        </p>
      )}
      {notice && <p role="status">{notice}</p>}
      <ul className="book-admin-access-list">
        {sources.map((source) => (
          <li key={source.id}>
            <label className="music-library-grant-option">
              <input
                type="checkbox"
                checked={source.enabled}
                disabled={busy}
                onChange={(event) => void toggleSource(source, event.currentTarget.checked)}
              />
              <span>{source.name}</span>
            </label>
          </li>
        ))}
      </ul>
    </section>
  );
}
