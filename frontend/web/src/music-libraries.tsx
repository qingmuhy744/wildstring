import type { SharingMode } from './sharing';
import { visibleInterval } from './visible-interval';
import { useCallback, useEffect, useId, useRef, useState } from 'react';
import { toast } from 'sonner';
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
  mode: SharingMode;
  can_edit?: boolean;
  can_manage?: boolean;
  can_add_track?: boolean;
  can_manage_adders?: boolean;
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

export function LibrarySwitcher({
  onChanged,
  onLoaded,
  management = false,
  visible = true,
}: {
  onChanged: () => void;
  onLoaded?: (items: MusicLibrary[]) => void;
  management?: boolean;
  visible?: boolean;
}) {
  const { t } = useTranslation();
  const [libraries, setLibraries] = useState<MusicLibrary[]>([]);
  const [selected, setSelected] = useState(selectedLibrary());
  const [supported, setSupported] = useState(false);
  useEffect(() => {
    let active = true;
    async function load() {
      try {
        const items = await api<MusicLibrary[]>('/libraries');
        if (!active) return;
        setSupported(true);
        setLibraries(items);
        onLoaded?.(items);
        if (management && visible && selectedLibrary() === 'all' && items[0])
          selectLibrary(items[0].id);
        if (selectedLibrary() !== 'all' && !items.some((item) => item.id === selectedLibrary()))
          selectLibrary('all');
        setSelected(selectedLibrary());
      } catch {
        /* Older servers keep their single-library interface. */
      }
    }
    const changed = () => {
      setSelected(selectedLibrary());
      onChanged();
    };
    void load();
    window.addEventListener('focus', load);
    window.addEventListener('wildstring:library-changed', changed);
    window.addEventListener('wildstring:library-access-changed', load);
    window.addEventListener('wildstring:libraries-updated', load);
    const interval = visibleInterval(() => void load(), 30_000);
    return () => {
      active = false;
      interval?.();
      window.removeEventListener('focus', load);
      window.removeEventListener('wildstring:library-changed', changed);
      window.removeEventListener('wildstring:library-access-changed', load);
      window.removeEventListener('wildstring:libraries-updated', load);
    };
  }, [onChanged, onLoaded, management, visible]);
  if (!supported || !visible) return null;
  const current =
    libraries.length === 1 ? libraries[0] : libraries.find((item) => item.id === selected);
  const add =
    !management && current?.can_add_track ? (
      <MemberTrackUpload key={current.id} library={current} onChanged={onChanged} />
    ) : null;
  if (!management && libraries.length === 1) return add;
  if (management && libraries.length === 0) return null;
  if (!management && libraries.length === 0)
    return <small className="music-access-empty">{t('musicLibraries.noPlayableMusic')}</small>;
  if (management && libraries.length === 1)
    return (
      <div className="music-library-switcher music-library-switcher-management">
        <span>{t('musicLibraries.currentLibrary')}</span>
        <strong>{libraries[0].name}</strong>
        {libraries[0].mode === 'collaboration' && <span>{t('sharing.collaboration')}</span>}
      </div>
    );
  return (
    <>
      <label
        className={`music-library-switcher ${management ? 'music-library-switcher-management' : 'music-library-switcher-browse'}`}
      >
        {management ? t('musicLibraries.currentLibrary') : t('musicLibraries.browseScope')}
        <select
          aria-label={t('musicLibraries.selectLibraryAria')}
          value={selected}
          onChange={(event) => selectLibrary(event.target.value)}
        >
          {!management && <option value="all">{t('musicLibraries.allMusic')}</option>}
          {libraries.map((item) => (
            <option key={item.id} value={item.id}>
              {item.name}
            </option>
          ))}
        </select>
        {management && current?.mode === 'collaboration' && (
          <span>{t('sharing.collaboration')}</span>
        )}
      </label>
      {add}
    </>
  );
}

function MemberTrackUpload({
  library,
  onChanged,
}: {
  library: MusicLibrary;
  onChanged: () => void;
}) {
  const { t } = useTranslation();
  const input = useRef<HTMLInputElement>(null);
  const [busy, setBusy] = useState(false);
  async function upload(file: File) {
    setBusy(true);
    const body = new FormData();
    body.append('file', file);
    try {
      const result = await api<{ status: string }>(
        `/manage/library/upload?library_id=${encodeURIComponent(library.id)}`,
        {
          method: 'POST',
          body,
        },
      );
      if (result.status === 'pending' || result.status === 'conflict') {
        toast(
          <span role="status">
            {t(result.status === 'pending' ? 'sharing.submitted' : 'sharing.conflictNotice', {
              name: library.name,
            })}
          </span>,
        );
      } else {
        onChanged();
        toast(<span role="status">{t('musicLibraries.trackAdded', { name: library.name })}</span>);
      }
    } catch (reason) {
      toast(
        <span role="alert">
          {reason instanceof Error ? reason.message : t('musicUploader.uploadFailed')}
        </span>,
      );
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      <input
        ref={input}
        type="file"
        hidden
        accept="audio/*"
        onChange={(event) => {
          const file = event.currentTarget.files?.[0];
          event.currentTarget.value = '';
          if (file) void upload(file);
        }}
      />
      <button
        type="button"
        disabled={busy}
        onClick={() => {
          if (
            window.confirm(
              t(
                library.mode === 'collaboration'
                  ? 'sharing.confirmSubmit'
                  : 'musicLibraries.confirmAdd',
                { name: library.name },
              ),
            )
          )
            input.current?.click();
        }}
      >
        {t(busy ? 'musicLibraries.addingTrack' : 'musicLibraries.addTrack')}
      </button>
    </>
  );
}

type Contributor = { id: string; username: string; can_add: boolean };

function MusicContributors({ library }: { library: MusicLibrary }) {
  const { t } = useTranslation();
  const [members, setMembers] = useState<Contributor[] | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const endpoint = `/library-contributors/${encodeURIComponent(library.id)}`;
  async function read() {
    setBusy(true);
    setError('');
    try {
      setMembers((await api<{ members: Contributor[] }>(endpoint)).members);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('common.actionError'));
    } finally {
      setBusy(false);
    }
  }
  async function save(member: Contributor, allow: boolean) {
    setBusy(true);
    setError('');
    try {
      const result = await api<{ can_add: boolean }>(
        `${endpoint}/${encodeURIComponent(member.id)}`,
        { method: 'PUT', body: JSON.stringify({ can_add: allow }) },
      );
      setMembers(
        (rows) =>
          rows &&
          rows.map((row) => (row.id === member.id ? { ...row, can_add: result.can_add } : row)),
      );
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('common.actionError'));
    } finally {
      setBusy(false);
    }
  }
  return (
    <details
      className="book-library-section"
      onToggle={(event) => {
        if (event.currentTarget.open && !busy) void read();
      }}
    >
      <summary>{t('musicLibraries.addPermissions')}</summary>
      {error && <p role="alert">{error}</p>}
      {busy && !members && <p role="status">{t('userLibraryAccess.loading')}</p>}
      {members?.length === 0 && <p className="muted">{t('musicLibraries.assignFirst')}</p>}
      {members?.map((member) => (
        <label key={member.id} className="music-library-grant-option">
          <input
            type="checkbox"
            checked={member.can_add}
            disabled={busy}
            onChange={(event) => void save(member, event.currentTarget.checked)}
          />
          <span>{member.username}</span>
        </label>
      ))}
    </details>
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
              ...(await createDriveLibrary(drive, name, 'music', defaultAccess)),
              name: name.trim(),
              mode: 'family',
              enabled: true,
              default_access: defaultAccess,
              version: 1,
            }
          : await api<MusicLibrary>(`/libraries${base ? `/${base.id}` : ''}`, {
              method: base ? 'PUT' : 'POST',
              body: JSON.stringify({
                name,
                default_access: defaultAccess,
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
      if (selectedLibrary() === item.id) selectLibrary('all');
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
    item.enabled && item.storage_backend !== 'gdrive' && !!item.sources?.length;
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
                    disabled: !item.enabled,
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
              disabled={!selected.enabled || busy}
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
          {selected.can_manage_adders && <MusicContributors key={selected.id} library={selected} />}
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
