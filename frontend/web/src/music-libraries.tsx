import { InitialMember } from './sharing-access';
import { SharingDialog, hasRole, useSpaces, type Role } from './sharing';
import { toast } from 'sonner';
import { useCallback, useEffect, useId, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, NetworkError } from './api';
import { selectLibrary, selectedLibrary } from './library-context';
import { LibraryStorage } from './library-storage';
import { FolderPicker } from './folder-picker';
import { LibraryManagementCard } from './library-management-card';
import {
  createDriveLibrary,
  defaultDriveDraft,
  DriveFields,
  DriveLibraryControls,
  driveAccountChanged,
  StorageBackendField,
  type DriveBinding,
} from './remote-storage';
import { useLibraryList } from './use-library-list';
import './music-libraries.css';
import { FieldComparison, needsRecovery, RecoveryPanel, sameValue } from './edit-recovery';
import { sourceStates, useLibraryEditRecovery } from './library-edit-recovery';

export interface MusicLibrary {
  role: Role | '';
  displayed: boolean;
  require_confirmation: boolean;
  id: string;
  name: string;
  enabled: boolean;
  version: number;
  default_access?: boolean;
  sources?: { id: string; root: string; watch_enabled?: number }[];
  managed_root?: string;
  storage_mode?: 'copy' | 'hardlink';
  storage_backend?: 'local' | 'gdrive';
  remote?: DriveBinding;
}

export function LibrarySwitcher({ managerOnly = false }: { managerOnly?: boolean }) {
  const { t } = useTranslation();
  const libraries = useSpaces().filter(
    (space) => space.kind === 'music' && hasRole(space.role, managerOnly ? 'manager' : 'editor'),
  );
  const selected = selectedLibrary();
  const current = libraries.find((space) => space.id === selected);
  useEffect(() => {
    if (!current && libraries.length) selectLibrary(libraries[0].id);
  }, [current, libraries]);
  if (!libraries.length) return null;
  return (
    <label className="music-library-switcher music-library-switcher-management">
      {t('musicLibraries.currentLibrary')}
      {libraries.length === 1 ? (
        <strong>{libraries[0].name}</strong>
      ) : (
        <select
          aria-label={t('musicLibraries.selectLibraryAria')}
          value={selected}
          onChange={(event) => selectLibrary(event.target.value)}
        >
          {libraries.map((item) => (
            <option key={item.id} value={item.id}>
              {item.name}
            </option>
          ))}
        </select>
      )}
    </label>
  );
}

export function AddMusic({ onChanged }: { onChanged: () => void }) {
  const { t } = useTranslation();
  const [libraryId, setLibraryId] = useState('');
  const [open, setOpen] = useState(false);
  const [busy, setBusy] = useState(false);
  const input = useRef<HTMLInputElement>(null);
  const targets = useSpaces().filter(
    (space) =>
      space.kind === 'music' &&
      hasRole(space.role, 'contributor') &&
      space.storage_backend !== 'gdrive' &&
      space.storage_mode !== 'hardlink',
  );
  const target = targets.find((space) => space.id === libraryId);
  if (!targets.length) return null;
  async function upload(file: File) {
    if (!target) return;
    setBusy(true);
    const body = new FormData();
    body.append('file', file);
    try {
      const result = await api<{ status: string }>(
        '/manage/library/upload?library_id=' + encodeURIComponent(target.id),
        { method: 'POST', body, headers: { 'X-Wildstring-Library': target.id } },
      );
      if (result.status === 'pending' || result.status === 'conflict')
        toast(
          t(result.status === 'pending' ? 'sharing.submitted' : 'sharing.conflictNotice', {
            name: target.name,
          }),
        );
      else if (result.status === 'duplicate') toast(t('musicUploader.statusDuplicate'));
      else {
        onChanged();
        toast(t('sharing.added', { name: target.name }));
      }
      setOpen(false);
      setLibraryId('');
    } catch (reason) {
      toast.error((reason as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      <button
        onClick={() => {
          setLibraryId('');
          setOpen(true);
        }}
      >
        {t('sharing.addTrack')}
      </button>
      {open && (
        <SharingDialog title={t('sharing.addTrack')} busy={busy} onClose={() => setOpen(false)}>
          <label>
            {t('sharing.destination')}
            <select
              value={target?.id ?? ''}
              disabled={busy}
              onChange={(e) => setLibraryId(e.target.value)}
            >
              <option value="">{t('sharing.chooseMusic')}</option>
              {targets.map((item) => (
                <option key={item.id} value={item.id}>
                  {item.name}
                </option>
              ))}
            </select>
          </label>
          {target && (
            <p>
              {t(
                target.require_confirmation && target.role !== 'manager'
                  ? 'sharing.uploadReview'
                  : 'sharing.uploadDirect',
                { name: target.name },
              )}
            </p>
          )}
          <input
            type="file"
            hidden
            ref={input}
            accept=".flac,.mp3,.m4a"
            onChange={(e) => {
              const file = e.target.files?.[0];
              if (file) void upload(file);
              e.target.value = '';
            }}
          />
          <button
            disabled={!target || busy}
            className="primary"
            onClick={() => input.current?.click()}
          >
            {t(busy ? 'common.loading' : 'musicUploader.selectAudioFiles')}
          </button>
        </SharingDialog>
      )}
    </>
  );
}

function readMusicLibraries(signal: AbortSignal) {
  return api<MusicLibrary[]>('/libraries?include_disabled=true', { signal });
}

export function MusicLibraryManager({ onOpenLibrary }: { onOpenLibrary: (id: string) => void }) {
  const { t } = useTranslation();
  const id = useId();
  const { libraries, load, loading, readError, updateLibraries } =
    useLibraryList(readMusicLibraries);
  const [initialMember, setInitialMember] = useState('');
  const [editBase, setEditBase] = useState<MusicLibrary>();
  const {
    latest,
    recovery,
    checking,
    checkAgain,
    reset: resetRecovery,
    inspect,
  } = useLibraryEditRecovery(readMusicLibraries);
  const [statusChoice, setEnabledChoice] = useState<{ version: number; enabled: boolean }>();
  const enabledChoice =
    statusChoice?.version === latest?.version ? statusChoice?.enabled : undefined;
  const [selectedId, setSelectedId] = useState<string | null>(null);
  const [view, setView] = useState<'list' | 'create' | 'detail' | 'edit'>('list');
  const viewTitle = useRef<HTMLHeadingElement>(null);
  const sectionTitle = useRef<HTMLHeadingElement>(null);
  const selected = libraries.find((item) => item.id === selectedId);
  const editing = editBase;
  const [name, setName] = useState('');
  const [folders, setFolders] = useState('');
  const [paused, setPaused] = useState<string[]>([]);
  const [managedRoot, setManagedRoot] = useState('');
  const [backend, setBackend] = useState<'local' | 'gdrive'>('local');
  const [drive, setDrive] = useState(defaultDriveDraft);
  const [storageMode, setStorageMode] = useState<'copy' | 'hardlink'>('copy');
  const [defaultAccess, setDefaultAccess] = useState(false);
  const [picker, setPicker] = useState<'source' | 'managed' | null>(null);
  const [busy, setBusy] = useState(false);
  const formLocked = busy || checking || recovery?.kind === 'unchecked';
  const [error, setError] = useState('');
  const [notice, setNotice] = useState('');
  const parsedSources = folders
    .split('\n')
    .map((line) => line.trim())
    .filter(Boolean);

  useEffect(() => {
    const refresh = () => void load();
    refresh();
    window.addEventListener(driveAccountChanged, refresh);
    return () => window.removeEventListener(driveAccountChanged, refresh);
  }, [load]);

  useEffect(() => {
    if (view !== 'list') {
      viewTitle.current?.focus({ preventScroll: true });
      window.scrollTo({ top: 0 });
    }
  }, [view, selectedId]);

  const show = useCallback(
    (next: typeof view, item?: MusicLibrary) => {
      resetRecovery();
      setEnabledChoice(undefined);
      setEditBase(next === 'edit' ? item : undefined);
      setPicker(null);
      if (next === 'list') sectionTitle.current?.focus();
      setView(next);
      setSelectedId(item?.id ?? null);
      setError('');
      setNotice('');
      if (next !== 'create' && next !== 'edit') return;
      setBackend(item?.storage_backend || 'local');
      setDrive(defaultDriveDraft);
      setName(item?.name || '');
      setInitialMember('');
      setDefaultAccess(item?.default_access ?? false);
      setFolders(item?.sources?.map((s) => s.root).join('\n') || '');
      setPaused(item?.sources?.filter((s) => s.watch_enabled === 0).map((s) => s.root) || []);
      setManagedRoot('');
      setStorageMode(item?.storage_mode || 'copy');
    },
    [resetRecovery],
  );

  useEffect(() => {
    if (selectedId && !selected) {
      show('list');
      setNotice(t('libraryLifecycle.libraryUnavailable'));
    }
  }, [selected, selectedId, show, t]);

  function updateLibrary(saved: MusicLibrary) {
    updateLibraries((items) =>
      items.some((item) => item.id === saved.id)
        ? items.map((item) => (item.id === saved.id ? saved : item))
        : [...items, saved],
    );
    window.dispatchEvent(new Event('wildstring:libraries-updated'));
  }

  const enabledChanged = !!latest && latest.enabled !== editing?.enabled;
  const editedEnabled = enabledChoice ?? editing?.enabled ?? true;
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
  const config = (current: MusicLibrary) => [
    current.name,
    Boolean(current.default_access),
    current.enabled,
    ...sourceLabels(sourceStates(current.sources ?? [])),
  ];
  async function save(base = editing) {
    setBusy(true);
    setError('');
    const done = (saved: MusicLibrary) => {
      updateLibrary(saved);
      show('detail', saved);
      setNotice(base ? t('musicLibraries.savedNotice') : t('musicLibraries.createdNotice'));
    };
    const desired = [name.trim(), defaultAccess, editedEnabled, ...sourceLabels(draftSources)];
    try {
      const saved: MusicLibrary =
        !base && backend === 'gdrive'
          ? {
              ...(await createDriveLibrary(drive, name, 'music', {
                default_access: defaultAccess,
                initial_member_id: initialMember || undefined,
              })),
              name: name.trim(),
              role: '',
              displayed: false,
              require_confirmation: false,
              enabled: true,
              default_access: defaultAccess,
              version: 1,
            }
          : await api<MusicLibrary>(`/libraries${base ? `/${base.id}` : ''}`, {
              method: base ? 'PUT' : 'POST',
              body: JSON.stringify({
                name,
                default_access: defaultAccess,
                ...(!base && initialMember ? { initial_member_id: initialMember } : {}),
                source_roots: parsedSources,
                paused_source_roots: paused.filter((root) => parsedSources.includes(root)),
                ...(!base && managedRoot.trim() ? { managed_root: managedRoot.trim() } : {}),
                ...(base
                  ? { version: base.version, enabled: editedEnabled }
                  : { storage_mode: storageMode }),
              }),
            });
      done(saved);
      setBusy(false);
      if (!base) await load();
    } catch (reason) {
      if (base && needsRecovery(reason, 'library_version_conflict', 'library_not_found')) {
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

  async function toggleEnabled(item: MusicLibrary) {
    setBusy(true);
    setError('');
    setNotice('');
    try {
      updateLibrary(
        await api<MusicLibrary>(`/libraries/${item.id}`, {
          method: 'PUT',
          body: JSON.stringify({
            name: item.name,
            source_roots: item.sources?.map((source) => source.root) ?? [],
            version: item.version,
            enabled: !item.enabled,
          }),
        }),
      );
      setNotice(t('musicLibraries.savedNotice'));
    } catch (reason) {
      setError((reason as Error).message);
    } finally {
      setBusy(false);
    }
  }

  async function deleteLibrary(item: MusicLibrary) {
    if (!window.confirm(t('musicLibraries.confirmDeleteLibrary', { name: item.name }))) return;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      await api(`/libraries/${item.id}`, { method: 'DELETE' });
      updateLibraries((items) => items.filter((entry) => entry.id !== item.id));
      if (selectedLibrary() === item.id) selectLibrary('');
      window.dispatchEvent(new Event('wildstring:libraries-updated'));
      show('list');
      setNotice(t('musicLibraries.deletedNotice'));
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }

  async function scan(item: MusicLibrary) {
    show('detail', item);
    setBusy(true);
    try {
      await api('/manage/jobs', {
        method: 'POST',
        headers: { 'X-Wildstring-Library': item.id },
        body: JSON.stringify({ kind: 'scan', full: false }),
      });
      setNotice(t('libraryLifecycle.scanQueued'));
    } catch (reason) {
      setError((reason as Error).message);
    } finally {
      setBusy(false);
    }
  }

  const canScan = (item: MusicLibrary) =>
    item.role === 'manager' &&
    item.enabled &&
    item.storage_backend !== 'gdrive' &&
    !!item.sources?.length;
  const toggleLabel = (item: MusicLibrary) =>
    t(item.enabled ? 'musicLibraries.disableLibrary' : 'musicLibraries.enableLibrary');

  return (
    <section
      className="management-card music-library-manager"
      aria-label={t('musicLibraries.configAria')}
    >
      <header className="library-management-header">
        <h2 tabIndex={-1} ref={sectionTitle}>
          {t('musicLibraries.configAria')}
        </h2>
        {view === 'list' && (
          <button
            type="button"
            className="primary"
            disabled={busy || loading}
            onClick={() => show('create')}
          >
            {t('musicLibraries.newLibrary')}
          </button>
        )}
      </header>
      {readError && (
        <div className="library-read-error">
          <p role="alert" className="error">
            {readError}
          </p>
          <button type="button" disabled={busy} onClick={() => void load()}>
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
          <p role="status">{t('libraryLifecycle.loading')}</p>
        ) : libraries.length > 0 ? (
          <div className="music-library-list">
            {libraries.map((item) => (
              <LibraryManagementCard
                key={item.id}
                name={item.name}
                summary={[
                  item.storage_backend === 'gdrive'
                    ? 'Google Drive'
                    : t('libraryLifecycle.sources', { count: item.sources?.length ?? 0 }),
                  item.storage_backend !== 'gdrive' &&
                    t(`bookshelf.${item.storage_mode ?? 'copy'}`),
                  t(
                    item.enabled ? 'musicLibraries.statusEnabled' : 'musicLibraries.statusDisabled',
                  ),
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
                    label: t('libraryLifecycle.openMusic'),
                    icon: 'music',
                    disabled: !item.enabled || !item.role || !item.displayed,
                    run: () => onOpenLibrary(item.id),
                  },
                  {
                    label: t('libraryLifecycle.edit'),
                    icon: 'edit',
                    run: () => show('edit', item),
                  },
                  ...(canScan(item)
                    ? [
                        {
                          label: t('libraryLifecycle.scan'),
                          icon: 'refresh' as const,
                          run: () => void scan(item),
                        },
                      ]
                    : []),
                  {
                    label: toggleLabel(item),
                    icon: 'select' as const,
                    run: () => void toggleEnabled(item),
                  },
                  {
                    label: t('musicLibraries.deleteLibrary'),
                    icon: 'remove' as const,
                    danger: true,
                    run: () => void deleteLibrary(item),
                  },
                ]}
              />
            ))}
          </div>
        ) : (
          !readError && <p className="management-empty">{t('libraryLifecycle.noMusic')}</p>
        ))}
      {(view === 'create' || editing) && (
        <form
          onSubmit={(event) => {
            event.preventDefault();
            if (!recovery && !formLocked) void save();
          }}
        >
          <h3 tabIndex={-1} ref={viewTitle}>
            {editing
              ? t('musicLibraries.editLibraryTitle', { name: editing.name })
              : t('musicLibraries.newLibrary')}
          </h3>
          <label htmlFor={`${id}-name`}>{t('musicLibraries.libraryName')}</label>
          <input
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
          <label className="music-library-grant-option">
            <input
              type="checkbox"
              checked={defaultAccess}
              disabled={formLocked}
              onChange={(event) => setDefaultAccess(event.target.checked)}
            />
            <span>{t('musicLibraries.defaultAccessCheckbox')}</span>
          </label>
          <p className="muted">{t('musicLibraries.defaultAccessHint')}</p>
          {!editing && (
            <StorageBackendField value={backend} onChange={setBackend} disabled={formLocked} />
          )}
          {!editing && backend === 'gdrive' && (
            <DriveFields draft={drive} onChange={setDrive} disabled={formLocked} />
          )}
          {backend === 'local' && (
            <>
              <div className="library-folder-heading">
                <label htmlFor={`${id}-folders`}>{t('musicLibraries.sourceFoldersLabel')}</label>
                <button type="button" disabled={formLocked} onClick={() => setPicker('source')}>
                  {t('musicLibraries.browseSourceFolders')}
                </button>
              </div>
              <textarea
                id={`${id}-folders`}
                value={folders}
                onChange={(event) => setFolders(event.target.value)}
                required
                rows={4}
                disabled={formLocked}
              />
              <fieldset className="watch-folders" disabled={formLocked}>
                <legend>{t('musicLibraries.watchFoldersLegend')}</legend>
                {parsedSources.map((root, index) => (
                  <label className="music-library-grant-option" key={`${root}:${index}`}>
                    <input
                      type="checkbox"
                      checked={!paused.includes(root)}
                      onChange={(e) =>
                        setPaused(
                          e.target.checked ? paused.filter((p) => p !== root) : [...paused, root],
                        )
                      }
                    />
                    <span className="storage-path">{root}</span>
                  </label>
                ))}
                <p className="muted">{t('musicLibraries.watchFoldersHint')}</p>
              </fieldset>
              {!editing && (
                <>
                  <label htmlFor={`${id}-mode`}>{t('bookshelf.storage')}</label>
                  <select
                    id={`${id}-mode`}
                    value={storageMode}
                    disabled={formLocked}
                    onChange={(event) => setStorageMode(event.target.value as 'copy' | 'hardlink')}
                  >
                    <option value="copy">{t('bookshelf.copy')}</option>
                    <option value="hardlink">{t('bookshelf.hardlink')}</option>
                  </select>
                  <label htmlFor={`${id}-managed`}>{t('musicLibraries.managedDirLabel')}</label>
                  <input
                    id={`${id}-managed`}
                    value={managedRoot}
                    onChange={(e) => setManagedRoot(e.target.value)}
                    placeholder={t('musicLibraries.managedDirPlaceholder')}
                    disabled={formLocked}
                  />
                  <button type="button" disabled={formLocked} onClick={() => setPicker('managed')}>
                    {t('musicLibraries.browseManagedDir')}
                  </button>
                  <p className="muted">{t('musicLibraries.managedDirHint')}</p>
                </>
              )}
            </>
          )}
          {error && (
            <p role="alert" className="error">
              {error}
            </p>
          )}
          {recovery && (
            <RecoveryPanel
              busy={busy || checking}
              onCheck={checkAgain}
              message={latest ? t('editRecovery.musicConfig') : undefined}
            >
              {latest && (
                <>
                  {[
                    [t('musicLibraries.libraryName'), name.trim(), latest.name],
                    [
                      t('editRecovery.access'),
                      t(defaultAccess ? 'editRecovery.all' : 'editRecovery.restricted'),
                      t(
                        Boolean(latest.default_access)
                          ? 'editRecovery.all'
                          : 'editRecovery.restricted',
                      ),
                    ],
                    [
                      t('editRecovery.status'),
                      t(editedEnabled ? 'editRecovery.enabled' : 'editRecovery.disabled'),
                      t(latest.enabled ? 'editRecovery.enabled' : 'editRecovery.disabled'),
                    ],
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
                  {enabledChanged && (
                    <fieldset>
                      <legend>{t('editRecovery.confirmEnabled')}</legend>
                      <div className="edit-recovery-actions">
                        {[true, false].map((enabled) => (
                          <button
                            key={String(enabled)}
                            type="button"
                            disabled={formLocked}
                            aria-pressed={enabledChoice === enabled}
                            onClick={() => setEnabledChoice({ version: latest.version, enabled })}
                          >
                            {t(enabled ? 'editRecovery.enabled' : 'editRecovery.disabled')}
                          </button>
                        ))}
                      </div>
                    </fieldset>
                  )}
                  <div className="edit-recovery-actions">
                    <button
                      type="button"
                      className="primary"
                      disabled={formLocked || (enabledChanged && enabledChoice === undefined)}
                      onClick={() => void save(latest)}
                    >
                      {t('editRecovery.overwrite')}
                    </button>
                    <button
                      type="button"
                      disabled={formLocked}
                      onClick={() => {
                        if (window.confirm(t('common.discardUnsavedChanges'))) show('edit', latest);
                      }}
                    >
                      {t('editRecovery.discardConfig')}
                    </button>
                  </div>
                </>
              )}
            </RecoveryPanel>
          )}
          <div className="music-library-actions">
            {!recovery && (
              <button type="submit" className="primary" disabled={formLocked}>
                {busy ? t('musicLibraries.saving') : t('musicLibraries.saveLibrary')}
              </button>
            )}
            <button
              type="button"
              disabled={busy}
              onClick={() => show(editing && selected ? 'detail' : 'list', selected ?? undefined)}
            >
              {t('common.cancel')}
            </button>
          </div>
        </form>
      )}
      {picker && (
        <FolderPicker
          purpose={picker === 'source' ? 'music_source' : 'music_managed'}
          title={
            picker === 'source'
              ? t('musicLibraries.pickerSourceTitle')
              : t('musicLibraries.pickerManagedTitle')
          }
          initialPath={picker === 'source' ? parsedSources.at(-1) : managedRoot.trim()}
          onClose={() => setPicker(null)}
          onSelect={(path) => {
            if (picker === 'source') {
              if (!parsedSources.includes(path)) {
                setFolders(folders + (folders && !folders.endsWith('\n') ? '\n' : '') + path);
              }
            } else setManagedRoot(path);
            setPicker(null);
          }}
        />
      )}
      {view === 'detail' && selected && (
        <>
          <button type="button" disabled={busy} onClick={() => show('list')}>
            {t('libraryLifecycle.back')}
          </button>
          <h3 className="library-detail-title" tabIndex={-1} ref={viewTitle}>
            {selected.name}
          </h3>
          <div className="music-library-actions">
            {canScan(selected) && (
              <button
                type="button"
                className="primary"
                disabled={busy}
                onClick={() => void scan(selected)}
              >
                {t('libraryLifecycle.scan')}
              </button>
            )}
            <button
              type="button"
              disabled={!selected.enabled || !selected.role || !selected.displayed || busy}
              onClick={() => onOpenLibrary(selected.id)}
            >
              {t('libraryLifecycle.openMusic')}
            </button>
            <button type="button" disabled={busy} onClick={() => show('edit', selected)}>
              {t('libraryLifecycle.edit')}
            </button>
          </div>
          <dl className="library-overview">
            <dt>{t('libraryLifecycle.state')}</dt>
            <dd>
              {t(
                selected.enabled ? 'musicLibraries.statusEnabled' : 'musicLibraries.statusDisabled',
              )}
            </dd>
            <dt>{t('libraryLifecycle.defaultMusicAccess')}</dt>
            <dd>{t(selected.default_access ? 'libraryLifecycle.on' : 'libraryLifecycle.off')}</dd>
            {selected.remote ? (
              <>
                <dt>Google Drive</dt>
                <dd>{selected.remote.root_folder_name}</dd>
              </>
            ) : (
              <>
                <dt>{t('libraryLifecycle.sourceFolders')}</dt>
                <dd>
                  {selected.sources?.length ? (
                    <ul className="library-overview-paths">
                      {selected.sources.map((source) => (
                        <li key={source.id}>{source.root}</li>
                      ))}
                    </ul>
                  ) : (
                    t('libraryLifecycle.noSources')
                  )}
                </dd>
                <dt>{t('bookshelf.managedRoot')}</dt>
                <dd className="storage-path">{selected.managed_root}</dd>
                <dt>{t('bookshelf.storage')}</dt>
                <dd>{t(`bookshelf.${selected.storage_mode ?? 'copy'}`)}</dd>
              </>
            )}
          </dl>
          {selected.remote ? (
            <DriveLibraryControls key={selected.id} binding={selected.remote} refresh={load} />
          ) : (
            <LibraryStorage key={selected.id} library={selected} onChanged={load} />
          )}
          <div className="music-library-actions">
            <button type="button" disabled={busy} onClick={() => void toggleEnabled(selected)}>
              {toggleLabel(selected)}
            </button>
          </div>
          <section className="book-library-section" aria-labelledby={`${id}-danger`}>
            <h3 id={`${id}-danger`}>{t('bookshelf.dangerActions')}</h3>
            <button
              type="button"
              className="danger"
              disabled={busy}
              onClick={() => void deleteLibrary(selected)}
            >
              {t('musicLibraries.deleteLibrary')}
            </button>
          </section>
        </>
      )}
    </section>
  );
}
