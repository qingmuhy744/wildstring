import { confirmAction } from './ui/confirmation';
import { ControlRow } from './ui/controls';
import { useEffect, useRef, useState } from 'react';
import {
  api,
  ApiError,
  NetworkError,
  type AlbumCoverUpdate,
  type AlbumMetadataRecord,
} from './api';
import { EditHistory } from './edit-history';
import { Artwork } from './ui/artwork';
import { Icon } from './icons';
import { ModalShell } from './ui/overlays';
import { splitMultiValue } from './metadata-parser';
import { useTranslation } from 'react-i18next';
import {
  FieldComparison,
  matchesOverrides,
  needsRecovery,
  readTrackOverrides,
  RecoveryPanel,
  sameValue,
  trackChanges,
  TrackChanges,
  type Recovery,
  type Values,
} from './edit-recovery';

const labels = {
  album: 'albumEditor.fieldAlbum',
  album_artists: 'albumEditor.fieldAlbumArtist',
  release_date: 'albumEditor.fieldReleaseDate',
  original_date: 'albumEditor.fieldOriginalDate',
  genres: 'albumEditor.fieldGenre',
  label: 'albumEditor.fieldLabel',
  catalog_number: 'albumEditor.fieldCatalogNumber',
  disc_total: 'albumEditor.fieldDiscTotal',
  description: 'albumEditor.fieldDescription',
} as const;

const albumPath = '/manage/metadata/albums';
const readAlbum = (id: string) =>
  api<AlbumMetadataRecord>(`${albumPath}?album_id=${encodeURIComponent(id)}`);

function notifyCovers(covers: AlbumCoverUpdate['covers']) {
  window.dispatchEvent(new CustomEvent('wildstring:artwork-updated', { detail: { covers } }));
}

type CoverTarget = Pick<AlbumMetadataRecord, 'membership' | 'has_custom_cover'> &
  Partial<Pick<AlbumMetadataRecord, 'tracks' | 'discs'>>;
type CoverScope =
  | { kind: 'split' }
  | { kind: 'confirm'; count: number; changed?: true }
  | { kind: 'recheck'; target: string };

function valuesFrom(record: AlbumMetadataRecord, fallback = '') {
  return {
    album: record.primary_title || fallback,
    album_artists: record.primary_artists.join(', '),
    release_date: record.release_date || '',
    original_date: record.original_date || '',
    genres: record.genres.join(', '),
    label: record.label || '',
    catalog_number: record.catalog_number || '',
    disc_total: record.disc_total || record.discs.length || 1,
    description: record.description || '',
  };
}

export function AlbumEditor({
  albumId,
  initialTitle,
  onClose,
  onSaved,
}: {
  albumId: string;
  initialTitle?: string;
  onClose: () => void;
  onSaved: (savedAlbumId?: string) => Promise<void> | void;
}) {
  const { t } = useTranslation();
  const fileInputRef = useRef<HTMLInputElement>(null);
  const [record, setRecord] = useState<AlbumMetadataRecord | null>(null);
  const [loading, setLoading] = useState(true);
  const [history, setHistory] = useState(false);
  const [revision, setRevision] = useState(0);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const [recovery, setRecovery] = useState<Recovery<AlbumMetadataRecord | null>>();
  const [checkAgain, setCheckAgain] = useState<() => void>();
  const [savedAlbumId, setSavedAlbumId] = useState<string>();
  const [coverRetry, setCoverRetry] = useState(false);
  const [coverScope, setCoverScope] = useState<CoverScope>();
  const [coverTarget, setCoverTarget] = useState<CoverTarget>();

  // FLAC 元数据字段
  const [title, setTitle] = useState(initialTitle || '');
  const [albumArtists, setAlbumArtists] = useState('');
  const [releaseDate, setReleaseDate] = useState('');
  const [originalDate, setOriginalDate] = useState('');
  const [genres, setGenres] = useState('');
  const [label, setLabel] = useState('');
  const [catalogNumber, setCatalogNumber] = useState('');
  const [discTotal, setDiscTotal] = useState<number>(1);
  const [description, setDescription] = useState('');
  const [showAdvanced, setShowAdvanced] = useState(false);

  // 封面相关
  const [newCoverFile, setNewCoverFile] = useState<File | null>(null);
  const [previewCoverUrl, setPreviewCoverUrl] = useState<string | null>(null);
  const [saveSidecar, setSaveSidecar] = useState(false);
  const [coverDeleted, setCoverDeleted] = useState(false);
  const coverReadOnly = coverScope?.kind === 'split';
  const coverTracks = coverTarget?.tracks ?? record?.tracks;
  const coverDiscs = coverTarget?.discs ?? record?.discs;
  const tracksAreEarlier =
    coverReadOnly ||
    coverScope?.kind === 'recheck' ||
    (coverScope?.kind === 'confirm' && !coverScope.changed);
  const [existingFailed, setExistingFailed] = useState(false);

  useEffect(() => {
    let active = true;
    setLoading(true);
    setError('');
    readAlbum(albumId)
      .then((data) => {
        if (!active) return;
        loadRecord(data);
        setLoading(false);
      })
      .catch((err) => {
        if (!active) return;
        setError(err.message || t('albumEditor.loadFailed'));
        setLoading(false);
      });
    return () => {
      active = false;
    };
  }, [albumId, initialTitle, revision]);

  function loadRecord(data: AlbumMetadataRecord) {
    const values = valuesFrom(data, initialTitle);
    setRecord(data);
    setTitle(values.album);
    setAlbumArtists(values.album_artists);
    setReleaseDate(values.release_date);
    setOriginalDate(values.original_date);
    setGenres(values.genres);
    setLabel(values.label);
    setCatalogNumber(values.catalog_number);
    setDiscTotal(values.disc_total);
    setDescription(values.description);
    setRecovery(undefined);
    setCheckAgain(undefined);
    setExistingFailed(false);
    setError('');
  }

  useEffect(
    () => () => {
      if (previewCoverUrl) URL.revokeObjectURL(previewCoverUrl);
    },
    [previewCoverUrl],
  );

  // 处理选择图片
  const handleFileSelect = (file: File) => {
    if (coverReadOnly || saving || recovery?.kind === 'unchecked') return;
    if (!file.type.startsWith('image/')) {
      setError(t('albumEditor.invalidImageType'));
      return;
    }
    setNewCoverFile(file);
    setCoverDeleted(false);
    setError('');
    const url = URL.createObjectURL(file);
    setPreviewCoverUrl(url);
  };

  const handleDrop = (e: React.DragEvent<HTMLDivElement>) => {
    e.preventDefault();
    if (coverReadOnly) return;
    if (e.dataTransfer.files && e.dataTransfer.files.length > 0) {
      handleFileSelect(e.dataTransfer.files[0]);
    }
  };

  const handleDragOver = (e: React.DragEvent<HTMLDivElement>) => {
    e.preventDefault();
  };

  const handleRemoveCover = () => {
    if (coverReadOnly) return;
    setNewCoverFile(null);
    setPreviewCoverUrl(null);
    setCoverDeleted(true);
  };

  const handleCancelNewCover = () => {
    if (coverReadOnly) return;
    setNewCoverFile(null);
    setPreviewCoverUrl(null);
    setCoverDeleted(false);
  };

  // 判定是否具备现有合法封面
  const hasOriginalCover =
    !existingFailed &&
    Boolean(record?.has_custom_cover || record?.tracks?.some((t) => t.has_cover));

  const existingCoverUrl =
    hasOriginalCover && record?.cover_track_id
      ? `/api/v1/tracks/${record.cover_track_id}/cover?size=768&t=${record.cover_version}`
      : null;

  async function closeEditor() {
    if (saving) return;
    if (changed && !(await confirmAction(t('common.discardUnsavedChanges')))) return;
    if (savedAlbumId) {
      setSaving(true);
      try {
        await onSaved(savedAlbumId);
      } catch (reason) {
        setError(reason instanceof Error ? reason.message : t('albumEditor.saveFailed'));
        return;
      } finally {
        setSaving(false);
      }
    }
    onClose();
  }

  const originalValues = record && valuesFrom(record, initialTitle);
  const draft: Values = {
    album: title,
    album_artists: albumArtists,
    release_date: releaseDate,
    original_date: originalDate,
    genres,
    label,
    catalog_number: catalogNumber,
    disc_total: discTotal,
  };
  const albumDescription = description.trim();
  const descriptionChanged = !!record && albumDescription !== originalValues?.description;
  const overrides = Object.fromEntries(
    Object.entries(draft).flatMap<[string, unknown]>(([key, value]) => {
      if (!originalValues || sameValue((originalValues as Values)[key], value)) return [];
      if (typeof value === 'number') return [[key, value > 0 ? value : null]];
      const text = String(value).trim();
      return [
        [key, key === 'album_artists' || key === 'genres' ? splitMultiValue(text) : text || null],
      ];
    }),
  ) as Values;
  const tracksChangedInDraft = Object.keys(overrides).length > 0;
  const changed =
    !!newCoverFile ||
    coverDeleted ||
    (!savedAlbumId &&
      !!record &&
      (tracksChangedInDraft || description !== originalValues?.description));
  const latest = recovery?.kind === 'conflict' ? recovery.latest : undefined;
  const changes =
    record && latest !== undefined ? trackChanges(record.tracks, latest?.tracks ?? []) : undefined;
  const conflictFields = Object.keys(overrides).flatMap((key) => {
    const different =
      changes?.changed.filter((track) => {
        const before = record!.tracks.find((item) => item.track_id === track.track_id)!;
        return (
          !sameValue(before.metadata[key], track.metadata[key]) ||
          !sameValue(before.overrides[key], track.overrides[key])
        );
      }) ?? [];
    return different.length ? [{ key, tracks: different }] : [];
  });

  async function checkCoverScope(target: string) {
    setCoverRetry(false);
    try {
      const latest = await readAlbum(target);
      setCoverTarget(latest);
      setCoverScope({ kind: 'confirm', count: latest.tracks.length, changed: true });
    } catch (reason) {
      setCoverScope({ kind: 'recheck', target });
      setError(
        t(
          reason instanceof ApiError && reason.status === 404
            ? 'editRecovery.coverAlbumMissing'
            : 'editRecovery.coverScopeUnavailable',
        ),
      );
    }
  }

  async function saveCover(target: string, snapshot: CoverTarget | null, metadataSaved: boolean) {
    const path = `/manage/albums/${encodeURIComponent(target)}/cover`;
    try {
      if (coverDeleted && snapshot?.has_custom_cover) {
        const query = new URLSearchParams({ expected_membership: snapshot.membership });
        const result = await api<AlbumCoverUpdate>(`${path}?${query}`, { method: 'DELETE' });
        notifyCovers(result.covers);
        setCoverDeleted(false);
      }
      if (newCoverFile && snapshot) {
        const form = new FormData();
        form.append('file', newCoverFile);
        form.append('save_sidecar', String(saveSidecar));
        form.append('expected_membership', snapshot.membership);
        const result = await api<AlbumCoverUpdate>(path, {
          method: 'POST',
          body: form,
        });
        notifyCovers(result.covers);
        setNewCoverFile(null);
      }
    } catch (reason) {
      if (reason instanceof ApiError && reason.code === 'album_membership_changed') {
        await checkCoverScope(target);
        return;
      }
      setCoverRetry(metadataSaved);
      throw reason;
    }
    setCoverRetry(false);
    await onSaved(target);
    onClose();
  }

  async function save(base: AlbumMetadataRecord, tracks = base.tracks) {
    if (coverReadOnly) return;
    if (!title.trim() && Object.hasOwn(overrides, 'album') && !savedAlbumId) {
      setError(t('albumEditor.titleRequired'));
      return;
    }
    setSaving(true);
    setError('');
    const pendingCover = newCoverFile || (coverDeleted && base.has_custom_cover);
    function markCommitted(id: string, snapshot: CoverTarget | null) {
      setSavedAlbumId(id);
      setCoverTarget(snapshot ?? undefined);
      setRecovery(undefined);
      setCheckAgain(undefined);
    }
    async function committed(id: string, snapshot: CoverTarget | null) {
      markCommitted(id, snapshot);
      await saveCover(id, snapshot, true);
    }
    async function inspect(uncertain: boolean) {
      let current: AlbumMetadataRecord | null;
      let confirmed: AlbumMetadataRecord | undefined;
      try {
        const readCurrentAlbum = async (id: string) =>
          readAlbum(id).catch((reason) => {
            if (reason instanceof ApiError && reason.code === 'album_not_found') return null;
            throw reason;
          });
        current = await readCurrentAlbum(base.album_id);
        const matching = new Map(current?.tracks.map((track) => [track.track_id, track]));
        const checked = await Promise.all(
          tracks.map(async ({ track_id }) => {
            const found = matching.get(track_id);
            if (found) return { album_id: base.album_id, overrides: found.overrides };
            return readTrackOverrides(track_id);
          }),
        );
        const uniqueId = checked[0]?.album_id;
        if (uniqueId && checked.every((track) => track?.album_id === uniqueId)) {
          const destination =
            current?.album_id === uniqueId ? current : await readCurrentAlbum(uniqueId);
          if (!current) current = destination;
          const ids = new Set(destination?.tracks.map((track) => track.track_id));
          const retained = tracks.every((track) => ids.has(track.track_id));
          const coverScopeConfirmed = !pendingCover || ids.size === tracks.length;
          if (
            uncertain &&
            destination &&
            (!descriptionChanged || destination.description === albumDescription) &&
            retained &&
            coverScopeConfirmed &&
            checked.every((track) => track && matchesOverrides(track.overrides, overrides))
          ) {
            confirmed = destination;
          }
        }
      } catch {
        setRecovery({ kind: 'unchecked' });
        setCheckAgain(() => () => {
          setSaving(true);
          setError('');
          void inspect(uncertain)
            .catch(reportError)
            .finally(() => setSaving(false));
        });
        return;
      }
      setCheckAgain(undefined);
      if (confirmed) {
        await committed(confirmed.album_id, confirmed);
        return;
      }
      const delta = trackChanges(base.tracks, current?.tracks ?? []);
      if (
        uncertain &&
        current?.album_metadata_version === base.album_metadata_version &&
        !delta.changed.length &&
        !delta.added.length &&
        !delta.removed.length
      ) {
        setRecovery(base === record ? undefined : { kind: 'conflict', latest: current });
        setError(t('editRecovery.retry'));
        return;
      }
      setRecovery({ kind: 'conflict', latest: current });
    }
    function reportError(reason: unknown) {
      setError(reason instanceof Error ? reason.message : t('albumEditor.saveFailed'));
    }
    try {
      if (coverScope?.kind === 'recheck') {
        await checkCoverScope(coverScope.target);
        return;
      }

      if (
        coverScope?.kind === 'confirm' ||
        savedAlbumId ||
        (!tracksChangedInDraft && !descriptionChanged)
      ) {
        setCoverScope(undefined);
        await saveCover(savedAlbumId ?? base.album_id, coverTarget ?? base, !!savedAlbumId);
        return;
      }
      let result: {
        album_id: string;
        album_ids: string[];
        destination_track_count: number | null;
        destination_membership: string | null;
      };
      try {
        result = await api<typeof result>(albumPath, {
          method: 'PUT',
          body: JSON.stringify({
            album_id: base.album_id,
            ...(descriptionChanged && {
              album_description: albumDescription,
              album_metadata_version: base.album_metadata_version ?? 0,
            }),
            ...(tracksChangedInDraft && {
              tracks: tracks.map(({ track_id, metadata_version }) => ({
                track_id,
                version: metadata_version,
              })),
              overrides,
            }),
          }),
        });
      } catch (reason) {
        if (
          !needsRecovery(
            reason,
            'metadata_version_conflict',
            'album_metadata_version_conflict',
            'album_membership_changed',
            'album_not_found',
          )
        )
          throw reason;
        await inspect(reason instanceof NetworkError);
        return;
      }
      const destination =
        result.destination_membership === null
          ? null
          : { membership: result.destination_membership, has_custom_cover: base.has_custom_cover };
      if (
        pendingCover &&
        (result.album_ids.length !== 1 || result.destination_track_count !== tracks.length)
      ) {
        markCommitted(result.album_id, destination);
        setCoverScope(
          result.album_ids.length === 1 && result.destination_track_count !== null
            ? { kind: 'confirm', count: result.destination_track_count }
            : { kind: 'split' },
        );
      } else {
        await committed(result.album_id, destination);
      }
    } catch (reason) {
      reportError(reason);
    } finally {
      setSaving(false);
    }
  }

  return (
    <ModalShell
      layout="custom"
      className="playlist-editor album-editor-dialog scroll-dialog"
      aria-label={t('albumEditor.title')}
      title={t('albumEditor.title')}
      closeLabel={t('albumEditor.closeAria')}
      onClose={closeEditor}
      closeDisabled={saving}
    >
      <div className="scroll-dialog-header">
        <p className="ellipsis" title={initialTitle || record?.primary_title}>
          {initialTitle || record?.primary_title || albumId}
        </p>
      </div>
      <div className="scroll-dialog-body">
        <nav className="management-tabs" aria-label={t('editHistory.albumTabs')}>
          <button disabled={saving} aria-pressed={!history} onClick={() => setHistory(false)}>
            {t('editHistory.albumInfo')}
          </button>
          <button
            disabled={saving || loading || !record || !!savedAlbumId || !!coverScope}
            aria-pressed={history}
            onClick={() => setHistory(true)}
          >
            {t('editHistory.title')}
          </button>
        </nav>
        {history && record ? (
          <EditHistory
            album={record}
            dirty={changed || !!recovery}
            busy={saving}
            setBusy={setSaving}
            onReload={() => {
              setHistory(false);
              setRecord(null);
              setRevision((value) => value + 1);
            }}
            onRestored={async (_, covers) => {
              if (covers) notifyCovers(covers);
              await onSaved(albumId);
              onClose();
            }}
          />
        ) : loading ? (
          <div style={{ padding: '40px 0', textAlign: 'center' }} className="muted" role="status">
            {t('albumEditor.loading')}
          </div>
        ) : (
          record && (
            <div className="album-editor-content" inert={saving || recovery?.kind === 'unchecked'}>
              {record?.warning && (
                <div className="album-warning-banner" role="alert">
                  <Icon name="info" />
                  <span>{t('albumEditor.inconsistentWarning')}</span>
                </div>
              )}

              <div className="album-editor-grid">
                {/* 左侧：封面管理区 */}
                <div className="album-cover-column">
                  <span className="metadata-field-label">{t('albumEditor.coverLabel')}</span>
                  <div
                    className="album-cover-dropzone"
                    aria-disabled={coverReadOnly || undefined}
                    onDrop={handleDrop}
                    onDragOver={handleDragOver}
                    onClick={coverReadOnly ? undefined : () => fileInputRef.current?.click()}
                  >
                    {previewCoverUrl ? (
                      <img
                        src={previewCoverUrl}
                        alt={t('albumEditor.newCoverAlt')}
                        className="album-cover-preview ws-art-edge"
                      />
                    ) : existingCoverUrl && !coverDeleted ? (
                      <img
                        src={existingCoverUrl}
                        alt={t('albumEditor.coverAlt')}
                        className="album-cover-preview ws-art-edge"
                        onError={() => setExistingFailed(true)}
                      />
                    ) : (
                      <Artwork entityId={albumId} />
                    )}
                    {!coverReadOnly && (
                      <div className="cover-hover-overlay">
                        <span>{t('albumEditor.coverDropHint')}</span>
                      </div>
                    )}
                  </div>

                  <input
                    ref={fileInputRef}
                    type="file"
                    disabled={coverReadOnly}
                    accept="image/jpeg,image/png,image/webp"
                    style={{ display: 'none' }}
                    onChange={(e) => {
                      if (e.target.files && e.target.files[0]) {
                        handleFileSelect(e.target.files[0]);
                      }
                    }}
                  />

                  <ControlRow size="lg" className="album-cover-actions">
                    <button
                      type="button"
                      className="text-button"
                      disabled={saving || coverReadOnly}
                      onClick={() => fileInputRef.current?.click()}
                    >
                      <Icon name="download" />
                      {previewCoverUrl || (existingCoverUrl && !coverDeleted)
                        ? t('albumEditor.changeCover')
                        : t('albumEditor.uploadCover')}
                    </button>

                    {newCoverFile && (
                      <button
                        type="button"
                        className="text-button"
                        disabled={saving || coverReadOnly}
                        onClick={handleCancelNewCover}
                      >
                        {t('albumEditor.cancelNewCover')}
                      </button>
                    )}

                    {!newCoverFile && existingCoverUrl && !coverDeleted && (
                      <button
                        type="button"
                        className="text-button danger-text"
                        disabled={saving || coverReadOnly}
                        onClick={handleRemoveCover}
                      >
                        <Icon name="remove" /> {t('albumEditor.removeCover')}
                      </button>
                    )}
                  </ControlRow>

                  <label className="sidecar-checkbox-label">
                    <input
                      type="checkbox"
                      disabled={coverReadOnly}
                      checked={saveSidecar}
                      onChange={(e) => setSaveSidecar(e.target.checked)}
                    />
                    <span>{t('albumEditor.saveSidecarLabel')}</span>
                  </label>
                  <p className="field-hint">{t('albumEditor.sidecarHint')}</p>
                </div>

                {/* 右侧：FLAC 元数据表单 */}
                <div className="album-fields-column" inert={!!savedAlbumId || !!coverScope}>
                  <label className="metadata-field">
                    <span className="metadata-field-label">{t('albumEditor.fieldAlbum')}</span>
                    <input
                      type="text"
                      value={title}
                      placeholder={t('albumEditor.albumPlaceholder')}
                      disabled={saving}
                      onChange={(e) => setTitle(e.target.value)}
                    />
                  </label>

                  <label className="metadata-field">
                    <span className="metadata-field-label">
                      {t('albumEditor.fieldAlbumArtist')}
                    </span>
                    <input
                      type="text"
                      value={albumArtists}
                      placeholder={t('albumEditor.artistsPlaceholder')}
                      disabled={saving}
                      onChange={(e) => setAlbumArtists(e.target.value)}
                    />
                  </label>

                  <div className="fields-row-2">
                    <label className="metadata-field">
                      <span className="metadata-field-label">
                        {t('albumEditor.fieldReleaseDate')}
                      </span>
                      <input
                        type="text"
                        value={releaseDate}
                        placeholder={t('albumEditor.releaseDatePlaceholder')}
                        disabled={saving}
                        onChange={(e) => setReleaseDate(e.target.value)}
                      />
                    </label>

                    <label className="metadata-field">
                      <span className="metadata-field-label">
                        {t('albumEditor.fieldOriginalDate')}
                      </span>
                      <input
                        type="text"
                        value={originalDate}
                        placeholder={t('albumEditor.originalDatePlaceholder')}
                        disabled={saving}
                        onChange={(e) => setOriginalDate(e.target.value)}
                      />
                    </label>
                  </div>

                  <label className="metadata-field">
                    <span className="metadata-field-label">{t('albumEditor.fieldGenre')}</span>
                    <input
                      type="text"
                      value={genres}
                      placeholder={t('albumEditor.genrePlaceholder')}
                      disabled={saving}
                      onChange={(e) => setGenres(e.target.value)}
                    />
                  </label>

                  <label className="metadata-field">
                    <span className="metadata-field-label">
                      {t('albumEditor.fieldDescription')}
                    </span>
                    <textarea
                      rows={3}
                      value={description}
                      placeholder={t('albumEditor.descriptionPlaceholder')}
                      disabled={saving}
                      onChange={(e) => setDescription(e.target.value)}
                    />
                  </label>
                  <div className="advanced-fields-toggle">
                    <button
                      type="button"
                      className="text-button"
                      onClick={() => setShowAdvanced(!showAdvanced)}
                    >
                      <Icon name={showAdvanced ? 'up' : 'down'} />
                      {showAdvanced
                        ? t('albumEditor.collapseAdvanced')
                        : t('albumEditor.expandAdvanced')}
                    </button>
                  </div>

                  {showAdvanced && (
                    <div className="advanced-fields-box">
                      <div className="fields-row-2">
                        <label className="metadata-field">
                          <span className="metadata-field-label">
                            {t('albumEditor.fieldLabel')}
                          </span>
                          <input
                            type="text"
                            value={label}
                            placeholder={t('albumEditor.labelPlaceholder')}
                            disabled={saving}
                            onChange={(e) => setLabel(e.target.value)}
                          />
                        </label>

                        <label className="metadata-field">
                          <span className="metadata-field-label">
                            {t('albumEditor.fieldCatalogNumber')}
                          </span>
                          <input
                            type="text"
                            value={catalogNumber}
                            placeholder={t('albumEditor.catalogPlaceholder')}
                            disabled={saving}
                            onChange={(e) => setCatalogNumber(e.target.value)}
                          />
                        </label>
                      </div>

                      <div className="fields-row-2">
                        <label className="metadata-field">
                          <span className="metadata-field-label">
                            {t('albumEditor.fieldDiscTotal')}
                          </span>
                          <input
                            type="number"
                            min="1"
                            max="99"
                            value={discTotal}
                            disabled={saving}
                            onChange={(e) =>
                              setDiscTotal(Math.max(1, parseInt(e.target.value) || 1))
                            }
                          />
                        </label>
                      </div>
                    </div>
                  )}
                </div>
              </div>

              {/* 包含曲目预览 */}
              {coverTracks && coverTracks.length > 0 && (
                <div className="album-tracks-summary">
                  <span className="metadata-field-label">
                    {tracksAreEarlier
                      ? t('albumEditor.earlierTracksSummary', { count: coverTracks.length })
                      : coverDiscs && coverDiscs.length > 1
                        ? t('albumEditor.tracksSummaryMulti', {
                            count: coverTracks.length,
                            discs: coverDiscs.length,
                          })
                        : t('albumEditor.tracksSummary', { count: coverTracks.length })}
                  </span>
                  <div className="album-tracks-table-wrap">
                    <table className="album-tracks-table">
                      <thead>
                        <tr>
                          <th style={{ width: 44 }}>{t('albumEditor.colDisc')}</th>
                          <th style={{ width: 50 }}>{t('albumEditor.colTrackNo')}</th>
                          <th>{t('albumEditor.colTitle')}</th>
                          <th>{t('albumEditor.colArtists')}</th>
                        </tr>
                      </thead>
                      <tbody>
                        {coverTracks.map((t) => (
                          <tr key={t.track_id}>
                            <td className="muted">{t.disc_number || 1}</td>
                            <td className="muted">{t.track_number ?? '-'}</td>
                            <td className="track-title-cell">{t.title}</td>
                            <td className="muted">{t.artists.join(', ')}</td>
                          </tr>
                        ))}
                      </tbody>
                    </table>
                  </div>
                </div>
              )}
            </div>
          )
        )}
        {!history && recovery && (
          <RecoveryPanel
            busy={saving}
            onCheck={checkAgain}
            message={
              changes
                ? t(
                    !latest
                      ? 'editRecovery.noTracks'
                      : latest.album_metadata_version !== record?.album_metadata_version ||
                          !tracksChangedInDraft
                        ? 'albumEditor.descriptionConflict'
                        : 'editRecovery.tracksChanged',
                  )
                : undefined
            }
          >
            {changes && (
              <>
                {latest && (descriptionChanged || record?.description !== latest.description) && (
                  <FieldComparison
                    label={t(labels.description)}
                    mine={description}
                    server={latest.description}
                  />
                )}
                {tracksChangedInDraft && <TrackChanges changes={changes} />}
                {conflictFields.map(({ key, tracks }) => (
                  <FieldComparison
                    key={key}
                    label={t(labels[key as keyof typeof labels])}
                    mine={overrides[key]}
                    server={tracks.map((track) => {
                      const value = track.metadata[key];
                      const text = Array.isArray(value) ? value.join(' / ') : value;
                      return `${track.title} · ${text || t('editRecovery.empty')}`;
                    })}
                  />
                ))}
                <ControlRow size="lg" className="edit-recovery-actions">
                  {latest && (
                    <>
                      {tracksChangedInDraft && (
                        <button
                          type="button"
                          disabled={saving || !changes.retained.length}
                          onClick={() => void save(latest, changes.retained)}
                        >
                          {t('editRecovery.keepTracks')}
                        </button>
                      )}
                      <button
                        type="button"
                        className="primary"
                        disabled={saving}
                        onClick={() => void save(latest)}
                      >
                        {t(
                          tracksChangedInDraft
                            ? 'editRecovery.includeTracks'
                            : 'albumEditor.retryDescription',
                        )}
                      </button>
                    </>
                  )}
                  <button
                    type="button"
                    disabled={saving}
                    onClick={async () => {
                      if (!(await confirmAction(t('common.discardUnsavedChanges')))) return;
                      if (!latest) {
                        onClose();
                        return;
                      }
                      loadRecord(latest);
                      handleCancelNewCover();
                    }}
                  >
                    {t('editRecovery.discard')}
                  </button>
                </ControlRow>
              </>
            )}
          </RecoveryPanel>
        )}
      </div>
      {!history && (
        <div
          className={`editor-footer scroll-dialog-footer${coverScope !== undefined ? ' album-cover-scope' : ''}`}
        >
          {(coverRetry || coverReadOnly || coverScope?.kind === 'confirm') && (
            <p role="status" className="album-cover-retry">
              {coverReadOnly
                ? t('editRecovery.coverSplit')
                : coverScope?.kind === 'confirm'
                  ? t(
                      coverScope.changed
                        ? 'editRecovery.coverMembershipChanged'
                        : 'editRecovery.coverExpanded',
                    )
                  : t('editRecovery.metadataSaved')}
            </p>
          )}
          {error && (
            <p className="error" role="alert">
              {error}
            </p>
          )}
          <button type="button" className="text-button" disabled={saving} onClick={closeEditor}>
            {coverReadOnly ? t('common.close') : t('albumEditor.cancel')}
          </button>
          {!recovery && !coverReadOnly && (
            <button
              type="button"
              className="primary"
              disabled={saving || !record}
              onClick={() => record && void save(record)}
            >
              {saving
                ? t('albumEditor.saving')
                : coverScope?.kind === 'confirm'
                  ? t('editRecovery.applyCoverToAll', { count: coverScope.count })
                  : coverScope?.kind === 'recheck'
                    ? t('editRecovery.check')
                    : coverRetry
                      ? t('editRecovery.coverRetry')
                      : t('albumEditor.save')}
            </button>
          )}
        </div>
      )}
    </ModalShell>
  );
}
