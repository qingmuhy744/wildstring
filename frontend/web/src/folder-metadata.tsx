import { useTranslation } from 'react-i18next';
import { useEffect, useState } from 'react';
import { api, NetworkError } from './api';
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

export function FolderMetadataEditor({ onChanged }: { onChanged: () => void }) {
  const { t } = useTranslation();
  const [folders, setFolders] = useState<FolderSummary[]>([]);
  const [loading, setLoading] = useState(true);
  const [selected, setSelected] = useState<FolderDetail | null>(null);
  const [album, setAlbum] = useState('');
  const [artists, setArtists] = useState('');
  const [query, setQuery] = useState('');
  const [warningsOnly, setWarningsOnly] = useState(false);
  const [showAll, setShowAll] = useState(false);
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState('');
  const [error, setError] = useState('');
  const [recovery, setRecovery] = useState<Recovery<FolderDetail | null>>();
  const [checkAgain, setCheckAgain] = useState<() => void>();

  useEffect(() => {
    const controller = new AbortController();
    api<{ items: FolderSummary[] }>('/manage/metadata/folders?limit=200', {
      signal: controller.signal,
    })
      .then((result) => setFolders(result.items))
      .catch((reason) => {
        if (!controller.signal.aborted)
          setError(reason instanceof Error ? reason.message : t('folderMetadata.loadFoldersError'));
      })
      .finally(() => {
        if (!controller.signal.aborted) setLoading(false);
      });
    return () => controller.abort();
  }, []);

  function loadDetail(detail: FolderDetail | null) {
    setRecovery(undefined);
    setCheckAgain(undefined);
    setSelected(detail);
    setAlbum(detail?.album_variants[0] || '');
    setArtists(detail?.album_artist_variants.join(' / ') || '');
  }

  function readFolder(folder: string) {
    return api<FolderDetail | null>(
      `/manage/metadata/folders?folder=${encodeURIComponent(folder)}`,
    );
  }

  async function open(folder: string) {
    if (
      selected &&
      (recovery ||
        album !== (selected.album_variants[0] || '') ||
        artists !== selected.album_artist_variants.join(' / ')) &&
      !window.confirm(t('common.discardUnsavedChanges'))
    )
      return;
    setBusy(true);
    setError('');
    try {
      const detail = await readFolder(folder);
      loadDetail(detail);
      setMessage('');
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('folderMetadata.loadTracksError'));
    } finally {
      setBusy(false);
    }
  }

  async function apply(base: FolderDetail, tracks = base.tracks) {
    if (!tracks.length || (!album.trim() && !artists.trim())) return;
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

  const filteredFolders = folders.filter((item) => {
    const haystack = `${item.folder} ${item.album_variants.join(' ')} ${item.album_artist_variants.join(' ')}`;
    return (
      haystack.toLowerCase().includes(query.trim().toLowerCase()) && (!warningsOnly || item.warning)
    );
  });
  const visibleFolders = showAll ? filteredFolders : filteredFolders.slice(0, 8);
  const warningCount = folders.filter((item) => item.warning).length;
  const trackCount = folders.reduce((total, item) => total + item.track_count, 0);

  return (
    <section className="management-card" aria-label={t('folderMetadata.sectionAria')}>
      <div className="management-section-heading">
        <div>
          <h2>{t('folderMetadata.headingTitle')}</h2>
          <p className="muted">{t('folderMetadata.headingMuted')}</p>
        </div>
      </div>
      {!selected && error && (
        <p className="error" role="alert">
          {error}
        </p>
      )}
      {message && (
        <p className="muted" role="status">
          {message}
        </p>
      )}
      {loading ? (
        <p className="muted" role="status">
          {t('editRecovery.loadingFolders')}
        </p>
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
              <div className="folder-metadata-toolbar">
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
              </div>
              <div className="folder-metadata-list-heading">
                <h3>{t('folderMetadata.groupsHeading')}</h3>
                <span>{t('folderMetadata.resultsCount', { count: filteredFolders.length })}</span>
              </div>
              <ul className="manage-track-list folder-metadata-list">
                {visibleFolders.map((item) => (
                  <li
                    key={item.folder}
                    className={selected?.folder === item.folder ? 'selected' : ''}
                  >
                    <div>
                      <strong>{item.folder}</strong>
                      <span>
                        {t('folderMetadata.folderItemSummary', {
                          count: item.track_count,
                          album:
                            item.album_variants.join(' / ') || t('folderMetadata.unnamedAlbum'),
                        })}
                      </span>
                      {item.warning && (
                        <small className="metadata-task-warning">
                          {t('folderMetadata.multiVersionWarning')}
                        </small>
                      )}
                    </div>
                    <button disabled={busy} onClick={() => void open(item.folder)}>
                      {selected?.folder === item.folder
                        ? t('folderMetadata.selectedButton')
                        : t('folderMetadata.editButton')}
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
            <div className="folder-metadata-editor">
              {selected ? (
                <>
                  <div className="folder-metadata-editor-heading">
                    <div>
                      <span className="eyebrow">{t('folderMetadata.eyebrowSelected')}</span>
                      <h3>{selected.folder}</h3>
                    </div>
                    <span>
                      {t('folderMetadata.selectedTracksCount', { count: selected.tracks.length })}
                    </span>
                  </div>
                  <p className="muted">
                    {t('folderMetadata.applyToPrefix')}
                    {selected.tracks
                      .slice(0, 5)
                      .map((track) => track.title)
                      .join('、')}
                    {selected.tracks.length > 5
                      ? t('folderMetadata.applyToEllipsis', { count: selected.tracks.length })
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
                  {error && (
                    <p className="error" role="alert">
                      {error}
                    </p>
                  )}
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
                          <div className="edit-recovery-actions">
                            {latest && (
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
                              onClick={() => {
                                if (!window.confirm(t('common.discardUnsavedChanges'))) return;
                                loadDetail(latest ?? null);
                                setError('');
                              }}
                            >
                              {t('editRecovery.discard')}
                            </button>
                          </div>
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
