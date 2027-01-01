import { confirmAction } from './ui/confirmation';
import { LoadingPlaceholder } from './ui/feedback';
import { ControlRow } from './ui/controls';
import { useTranslation } from 'react-i18next';
import { useEffect, useRef, useState } from 'react';
import { api, ApiError, NetworkError } from './api';
import { FileReorganization } from './file-reorganization';
import {
  matchesOverrides,
  needsRecovery,
  RecoveryPanel,
  trackChanges,
  TrackChanges,
  type Recovery,
  type Values,
} from './edit-recovery';
import { splitMultiValue } from './metadata-parser';

type FolderSummary = {
  folder: string;
  track_count: number;
  album_variants: string[];
  album_artist_variants: string[];
  warning: boolean;
  album_count: number;
  mixed: boolean;
  marked_mixed: boolean;
  automatic_mixed: boolean;
};
type FolderTrack = {
  track_id: string;
  title: string;
  metadata_version: number;
  album: string | null;
  album_artists: string[];
  track_number: number | null;
  disc_number: number | null;
  overrides: Values;
};
type FolderDetail = FolderSummary & { tracks: FolderTrack[] };

export function FolderMetadataEditor({
  onChanged,
  local,
  onOpenAlbums,
  onViewJob,
}: {
  onChanged: () => void;
  local: boolean;
  onOpenAlbums: () => void;
  onViewJob: (id: string) => void;
}) {
  const { t } = useTranslation();
  const [folders, setFolders] = useState<FolderSummary[]>([]);
  const [loading, setLoading] = useState(true);
  const [attempt, setAttempt] = useState(0);
  const [denied, setDenied] = useState(false);
  const editor = useRef<HTMLDivElement>(null);
  const [selected, setSelected] = useState<FolderDetail | null>(null);
  const [album, setAlbum] = useState('');
  const [artists, setArtists] = useState('');
  const [query, setQuery] = useState('');
  const [warningsOnly, setWarningsOnly] = useState(false);
  const [showAll, setShowAll] = useState(false);
  const [reorganize, setReorganize] = useState<string>();
  const [opening, setOpening] = useState('');
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  const [error, setError] = useState('');
  const [recovery, setRecovery] = useState<Recovery<FolderDetail | null>>();
  const [checkAgain, setCheckAgain] = useState<() => void>();

  useEffect(() => {
    const controller = new AbortController();
    setError('');
    setLoading(true);
    void api<{ items: FolderSummary[] }>('/manage/metadata/folders?all=true', {
      signal: controller.signal,
    })
      .then((result) => setFolders(result.items))
      .catch((reason) => {
        if (controller.signal.aborted) return;
        const forbidden = reason instanceof ApiError && reason.status === 403;
        setDenied(forbidden);
        setError(forbidden ? t('folderMetadata.denied') : t('folderMetadata.loadFoldersError'));
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, [attempt]);

  useEffect(() => {
    if (selected && !opening && reorganize === undefined)
      editor.current?.scrollIntoView({ block: 'nearest' });
  }, [selected, opening, reorganize]);

  function loadDetail(detail: FolderDetail | null) {
    setRecovery(undefined);
    setCheckAgain(undefined);
    setSelected(detail);
    setAlbum(detail && !detail.mixed ? detail.album_variants[0] || '' : '');
    setArtists(detail && !detail.mixed ? detail.album_artist_variants.join(' / ') : '');
    if (detail) {
      const { tracks, ...summary } = detail;
      setFolders((items) => items.map((item) => (item.folder === detail.folder ? summary : item)));
    }
  }

  function readFolder(folder: string) {
    return api<FolderDetail | null>(
      `/manage/metadata/folders?folder=${encodeURIComponent(folder)}`,
    );
  }

  async function canDiscard() {
    if (!selected || selected.mixed) return true;
    const dirty =
      recovery ||
      album !== (selected.album_variants[0] || '') ||
      artists !== selected.album_artist_variants.join(' / ');
    return !dirty || (await confirmAction(t('common.discardUnsavedChanges')));
  }

  function folderName(path: string) {
    if (path === '.') return t('folderMetadata.root');
    if (/^imported\/[0-9a-f]{32}$/.test(path)) return t('folderMetadata.managedRoot');
    const parts = path.split('/');
    return /^CD[0-9]+$/i.test(parts.at(-1)!) && parts.length > 1
      ? parts.slice(-2).join(' / ')
      : parts.at(-1)!;
  }

  async function open(folder: string) {
    if (folder === selected?.folder || !(await canDiscard())) return;
    setBusy(true);
    setOpening(folder);
    setError('');
    try {
      const detail = await readFolder(folder);
      loadDetail(detail);
      if (!detail) {
        setFolders((items) => items.filter((item) => item.folder !== folder));
        setError(t('folderMetadata.missing'));
      }
      setMessage('');
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('folderMetadata.loadTracksError'));
    } finally {
      setBusy(false);
      setOpening('');
    }
  }

  async function toggleMixed(detail: FolderDetail) {
    if (!(await canDiscard())) return;
    setBusy(true);
    setError('');
    setMessage('');
    try {
      await api('/manage/metadata/folders/mixed', {
        method: 'PUT',
        body: JSON.stringify({ folder: detail.folder, mixed: !detail.marked_mixed }),
      });
      loadDetail(await readFolder(detail.folder));
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('folderMetadata.updateFailed'));
    } finally {
      setBusy(false);
    }
  }

  async function apply(base: FolderDetail, tracks = base.tracks) {
    if (base.mixed || !tracks.length || (!album.trim() && !artists.trim())) return;
    setBusy(true);
    setError('');
    setMessage('');
    const overrides: Values = {
      ...(album.trim() ? { album: album.trim() } : {}),
      ...(artists.trim() ? { album_artists: splitMultiValue(artists) } : {}),
    };
    function complete(detail: FolderDetail | null, count: number) {
      loadDetail(detail);
      setMessage(t('folderMetadata.updatedNotice', { count }));
      onChanged();
    }
    async function inspect(uncertain: boolean) {
      let detail: FolderDetail | null;
      try {
        detail = await readFolder(base.folder);
      } catch {
        setRecovery({ kind: 'unchecked' });
        setCheckAgain(() => () => {
          setBusy(true);
          void inspect(uncertain).finally(() => setBusy(false));
        });
        return;
      }
      setCheckAgain(undefined);
      const current = new Map(detail?.tracks.map((track) => [track.track_id, track]));
      if (
        uncertain &&
        tracks.every(({ track_id }) => {
          const track = current.get(track_id);
          return track && matchesOverrides(track.overrides, overrides);
        })
      ) {
        complete(detail, tracks.length);
        return;
      }
      const changes = trackChanges(base.tracks, detail?.tracks ?? []);
      if (
        uncertain &&
        !changes.changed.length &&
        !changes.added.length &&
        !changes.removed.length
      ) {
        setRecovery(base === selected ? undefined : { kind: 'conflict', latest: detail });
        setError(t('editRecovery.retry'));
        return;
      }
      setRecovery({ kind: 'conflict', latest: detail });
    }
    try {
      let result: { updated: number };
      try {
        result = await api<typeof result>('/manage/metadata/folders', {
          method: 'PUT',
          body: JSON.stringify({
            folder: base.folder,
            tracks: tracks.map(({ track_id, metadata_version }) => ({
              track_id,
              version: metadata_version,
            })),
            overrides,
          }),
        });
      } catch (reason) {
        if (
          !needsRecovery(
            reason,
            'metadata_version_conflict',
            'folder_membership_changed',
            'folder_not_found',
            'mixed_folder',
          )
        )
          throw reason;
        await inspect(reason instanceof NetworkError);
        return;
      }
      const refreshed = await readFolder(base.folder).catch(() => null);
      complete(refreshed, result.updated);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('folderMetadata.updateFailed'));
    } finally {
      setBusy(false);
    }
  }
  const latest = recovery?.kind === 'conflict' ? recovery.latest : undefined;
  const changes =
    selected && latest !== undefined
      ? trackChanges(selected.tracks, latest?.tracks ?? [])
      : undefined;

  if (reorganize !== undefined) {
    return (
      <FileReorganization
        canDiscard={canDiscard}
        folder={reorganize}
        onCancel={() => setReorganize(undefined)}
        onViewJob={onViewJob}
      />
    );
  }
  const needle = query.trim().toLowerCase();
  const filteredFolders = folders.filter((item) => {
    if (!needle) return !warningsOnly || item.warning;
    const haystack = `${item.folder} ${item.album_variants.join(' ')} ${item.album_artist_variants.join(' ')}`;
    return haystack.toLowerCase().includes(needle) && (!warningsOnly || item.warning);
  });
  const visibleFolders = showAll ? filteredFolders : filteredFolders.slice(0, 8);
  const warningCount = folders.filter((item) => item.warning).length;
  const trackCount = folders.reduce((total, item) => total + item.track_count, 0);

  return (
    <section
      className="management-card folder-metadata"
      aria-label={t('folderMetadata.sectionAria')}
    >
      <div className="management-section-heading">
        <h2>{t('folderMetadata.headingTitle')}</h2>
        {local && folders.length > 0 && (
          <button disabled={busy} onClick={() => setReorganize('')}>
            {t('reorganize.libraryAction')}
          </button>
        )}
      </div>
      {!selected && error && (
        <p className="error" role="alert">
          {error}
          {!denied && (
            <button className="text-button" onClick={() => setAttempt((v) => v + 1)}>
              {t('common.refresh')}
            </button>
          )}
        </p>
      )}
      {message && (
        <p className="muted" role="status">
          {message}
        </p>
      )}
      {loading ? (
        <LoadingPlaceholder as="p" className="muted" role="status">
          {t('editRecovery.loadingFolders')}
        </LoadingPlaceholder>
      ) : !folders.length ? (
        !error && <p className="muted">{t('folderMetadata.noFolders')}</p>
      ) : (
        <>
          <div className="folder-metadata-summary" aria-label={t('folderMetadata.overviewAria')}>
            <div>
              <strong>{folders.length}</strong>
              <span>{t('folderMetadata.foldersCount')}</span>
            </div>
            <div>
              <strong>{trackCount}</strong>
              <span>{t('folderMetadata.tracksCount')}</span>
            </div>
            <div className={warningCount ? 'has-warning' : ''}>
              <strong>{warningCount}</strong>
              <span>{t('folderMetadata.pendingReviewCount')}</span>
            </div>
          </div>
          <div className="folder-metadata-layout">
            <div className="folder-metadata-browser">
              <ControlRow className="folder-metadata-toolbar">
                <input
                  value={query}
                  onChange={(event) => {
                    setQuery(event.target.value);
                    setShowAll(false);
                  }}
                  placeholder={t('folderMetadata.searchPlaceholder')}
                  aria-label={t('folderMetadata.searchAria')}
                />
                <button
                  aria-pressed={warningsOnly}
                  className={warningsOnly ? 'active' : ''}
                  onClick={() => {
                    setWarningsOnly((value) => !value);
                    setShowAll(false);
                  }}
                >
                  {warningsOnly
                    ? t('folderMetadata.showAll')
                    : t('folderMetadata.onlyWarnings', { count: warningCount })}
                </button>
              </ControlRow>
              <div className="folder-metadata-list-heading">
                <h3>{t('folderMetadata.groupsHeading')}</h3>
                <span>{t('folderMetadata.resultsCount', { count: filteredFolders.length })}</span>
              </div>
              <ul className="folder-metadata-list" aria-label={t('folderMetadata.groupsHeading')}>
                {visibleFolders.map((item) => (
                  <li key={item.folder}>
                    <button
                      type="button"
                      title={item.folder}
                      aria-pressed={(opening || selected?.folder) === item.folder}
                      disabled={busy}
                      onClick={() => void open(item.folder)}
                    >
                      <strong>{folderName(item.folder)}</strong>
                      <span>
                        {t('folderMetadata.folderItemSummary', {
                          count: item.track_count,
                          album:
                            item.album_variants.slice(0, 5).join(' / ') ||
                            t('folderMetadata.unnamedAlbum'),
                        })}
                        {item.album_count > 5 &&
                          t('folderMetadata.moreAlbums', { count: item.album_count })}
                      </span>
                      {item.mixed && <span>{t('folderMetadata.mixed')}</span>}
                      {item.warning && (
                        <small className="metadata-task-warning">
                          {t('folderMetadata.multiVersionWarning')}
                        </small>
                      )}
                    </button>
                  </li>
                ))}
              </ul>
              {!visibleFolders.length && (
                <p className="muted folder-metadata-empty">
                  {t('folderMetadata.noMatchingFolders')}
                </p>
              )}
              {filteredFolders.length > 8 && (
                <button
                  className="folder-metadata-more"
                  onClick={() => setShowAll((value) => !value)}
                >
                  {showAll
                    ? t('folderMetadata.collapseList')
                    : t('folderMetadata.showAllFolders', { count: filteredFolders.length })}
                </button>
              )}
            </div>
            <div ref={editor} className="folder-metadata-editor">
              {opening ? (
                <div className="folder-metadata-editor-empty" role="status">
                  <strong>{opening}</strong>
                  {t('folderMetadata.opening')}
                </div>
              ) : selected ? (
                <>
                  <div className="folder-metadata-editor-heading">
                    <div>
                      <h3>{folderName(selected.folder)}</h3>
                      {selected.folder.includes('/') && (
                        <p className="muted folder-path">{selected.folder}</p>
                      )}
                    </div>
                    <span>
                      {t('folderMetadata.selectedTracksCount', { count: selected.track_count })}
                    </span>
                  </div>
                  {selected.mixed ? (
                    <p className="muted">{t('folderMetadata.mixedHelp')}</p>
                  ) : (
                    <>
                      <p className="muted">
                        {t('folderMetadata.applyToPrefix')}
                        {selected.tracks
                          .slice(0, 5)
                          .map((track) => track.title)
                          .join('、')}
                        {selected.tracks.length > 5
                          ? t('folderMetadata.applyToEllipsis', { count: selected.track_count })
                          : ''}
                      </p>
                      {selected.warning && (
                        <p className="error">{t('folderMetadata.warningMultipleValues')}</p>
                      )}
                      <label className="metadata-field">
                        <span>{t('folderMetadata.fieldAlbum')}</span>
                        <input
                          disabled={busy || recovery?.kind === 'unchecked'}
                          value={album}
                          onChange={(event) => setAlbum(event.target.value)}
                          maxLength={1000}
                        />
                      </label>
                      <label className="metadata-field">
                        <span>{t('folderMetadata.fieldAlbumArtists')}</span>
                        <input
                          disabled={busy || recovery?.kind === 'unchecked'}
                          value={artists}
                          onChange={(event) => setArtists(event.target.value)}
                          maxLength={1000}
                        />
                      </label>
                      {recovery ? (
                        <RecoveryPanel
                          busy={busy}
                          onCheck={checkAgain}
                          message={
                            changes
                              ? t(latest ? 'editRecovery.tracksChanged' : 'editRecovery.noTracks')
                              : undefined
                          }
                        >
                          {changes && (
                            <>
                              <TrackChanges changes={changes} />
                              <ControlRow size="lg" className="edit-recovery-actions">
                                {latest && !latest.mixed && (
                                  <>
                                    <button
                                      type="button"
                                      disabled={busy || !changes.retained.length}
                                      onClick={() => void apply(latest, changes.retained)}
                                    >
                                      {t('editRecovery.keepTracks')}
                                    </button>
                                    <button
                                      type="button"
                                      className="primary"
                                      disabled={busy}
                                      onClick={() => void apply(latest)}
                                    >
                                      {t('editRecovery.includeTracks')}
                                    </button>
                                  </>
                                )}
                                <button
                                  type="button"
                                  disabled={busy}
                                  onClick={async () => {
                                    if (!(await confirmAction(t('common.discardUnsavedChanges'))))
                                      return;
                                    loadDetail(latest ?? null);
                                    setError('');
                                  }}
                                >
                                  {t('editRecovery.discard')}
                                </button>
                              </ControlRow>
                            </>
                          )}
                        </RecoveryPanel>
                      ) : (
                        <button
                          className="primary"
                          disabled={busy || (!album.trim() && !artists.trim())}
                          onClick={() => void apply(selected)}
                        >
                          {busy ? t('folderMetadata.updating') : t('folderMetadata.applyToGroup')}
                        </button>
                      )}
                    </>
                  )}
                  {error && (
                    <p className="error" role="alert">
                      {error}
                    </p>
                  )}
                  <ControlRow className="folder-metadata-actions">
                    {selected.mixed && (
                      <button onClick={onOpenAlbums} disabled={busy}>
                        {t('folderMetadata.openAlbums')}
                      </button>
                    )}
                    {local && (
                      <button disabled={busy} onClick={() => setReorganize(selected.folder)}>
                        {t('reorganize.folderAction')}
                      </button>
                    )}
                    {(!selected.automatic_mixed || selected.marked_mixed) && (
                      <button disabled={busy} onClick={() => void toggleMixed(selected)}>
                        {t(
                          selected.marked_mixed
                            ? 'folderMetadata.restore'
                            : 'folderMetadata.markMixed',
                        )}
                      </button>
                    )}
                  </ControlRow>
                </>
              ) : (
                <div className="folder-metadata-editor-empty">
                  <strong>{t('folderMetadata.selectFolderPrompt')}</strong>
                  <span>{t('folderMetadata.selectFolderHelp')}</span>
                </div>
              )}
            </div>
          </div>
        </>
      )}
    </section>
  );
}
