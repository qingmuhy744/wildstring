import { confirmAction } from './ui/confirmation';
import { Button, ControlRow, Select } from './ui/controls';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { TFunction } from 'i18next';
import { managementLibrary } from './library-context';
import { api, ApiError } from './api';
import { Icon } from './icons';
import { SharingDialog, useSpaces, type Space } from './sharing';
import {
  managementFiles,
  addFiles,
  selectedFiles,
  droppedFiles,
  pairMusicFiles,
  type UploadFile,
} from './upload-files';
import {
  cancelMusicUploads,
  clearMusicUploads,
  itemTotalBytes,
  setMusicUploadMessage,
  setMusicUploadOverrides,
  stageMusicUploads,
  startMusicUploads,
  uploadFormWithProgress,
  useMusicUploads,
  type UploadItem,
  type UploadStatus,
} from './upload-manager';

const labels = {
  pending: 'musicUploader.statusPending',
  uploading: 'musicUploader.statusUploading',
  imported: 'musicUploader.statusSuccess',
  duplicate: 'musicUploader.statusDuplicate',
  error: 'musicUploader.statusFailed',
  review: 'sharing.pending',
  conflict: 'sharing.conflict',
} as const;

export function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 ** 3) return `${(bytes / (1024 * 1024)).toFixed(1)} MB`;
  return `${(bytes / 1024 ** 3).toFixed(1)} GB`;
}

export function formatEta(seconds: number | null, t: TFunction): string {
  if (seconds === null || !Number.isFinite(seconds) || seconds <= 0) return '';
  if (seconds < 60) return t('musicUploader.etaSeconds', { count: Math.ceil(seconds) });
  return t('musicUploader.etaMinutes', { count: Math.ceil(seconds / 60) });
}

export type UploadBatch =
  { type: 'metadata-center'; batchId?: string } | { type: 'lyric-scan'; batchId: string };

function OrganizeUploads({
  libraryId,
  trackIds,
  onOpen,
}: {
  libraryId: string;
  trackIds: string[];
  onOpen: (batch: UploadBatch) => void;
}) {
  const { t } = useTranslation();
  const [busy, setBusy] = useState<UploadBatch['type']>();
  const [message, setMessage] = useState('');
  const hidden = useSpaces().some(
    (space) => space.kind === 'music' && space.id === libraryId && !space.displayed,
  );
  const pending = useRef<AbortController | null>(null);
  useEffect(() => () => pending.current?.abort(), []);

  async function start(type: UploadBatch['type']) {
    if (busy) return;
    if (type === 'metadata-center' && hidden) {
      setMessage(t('musicUploader.reviewHiddenLibrary'));
      return;
    }
    const controller = new AbortController();
    pending.current = controller;
    setBusy(type);
    setMessage('');
    const request = {
      libraryId,
      method: 'POST',
      body: JSON.stringify({ scope: 'tracks', track_ids: trackIds }),
      signal: controller.signal,
    };
    try {
      const batchId =
        type === 'metadata-center'
          ? (await api<{ batch_id: string }>('/manage/providers/refresh', request)).batch_id
          : (await api<{ id: string }>('/manage/lyric-scans', request)).id;
      if (!controller.signal.aborted) onOpen({ type, batchId });
    } catch (reason) {
      if (controller.signal.aborted) return;
      if (
        reason instanceof ApiError &&
        (reason.status === 403 || reason.code === 'library_not_found')
      ) {
        clearMusicUploads();
        setMusicUploadMessage(reason.message);
      } else setMessage(reason instanceof Error ? reason.message : t('common.actionError'));
    } finally {
      setBusy(undefined);
    }
  }

  const count = trackIds.length;
  if (count > 500) return <p className="muted tnum">{t('musicUploader.batchLimit', { count })}</p>;
  return (
    <>
      <ControlRow className="button-row tnum">
        <Button
          disabled={busy === 'lyric-scan'}
          aria-disabled={!!busy}
          aria-busy={busy === 'metadata-center'}
          onClick={() => void start('metadata-center')}
        >
          {t('musicUploader.completeMetadata', { count })}
        </Button>
        <Button
          disabled={busy === 'metadata-center'}
          aria-disabled={!!busy}
          aria-busy={busy === 'lyric-scan'}
          onClick={() => void start('lyric-scan')}
        >
          {t('musicUploader.scanLyrics', { count })}
        </Button>
      </ControlRow>
      {message && (
        <p className="muted" role="status">
          {message}
        </p>
      )}
    </>
  );
}

export function MusicUploader({
  canImport,
  cloud = false,
  onUploaded,
  onOrganize,
  dialog,
}: {
  canImport: boolean;
  cloud?: boolean;
  onUploaded: () => void;
  onOrganize?: (batch: UploadBatch) => void;
  dialog?: { targets: Space[]; close: () => void };
}) {
  const { t } = useTranslation();
  const shared = useMusicUploads();

  // Dialog mode stays component-local with sequential 1-at-a-time uploads.
  const [destination, setDestination] = useState('');
  const [localItems, setLocalItems] = useState<UploadItem[]>([]);
  const [localUploading, setLocalUploading] = useState(false);
  const [localMessage, setLocalMessage] = useState('');
  const [localSpeed, setLocalSpeed] = useState(0);
  const [localEta, setLocalEta] = useState<number | null>(null);
  const localActive = useRef<AbortController | null>(null);
  const localSamples = useRef<{ t: number; bytes: number }[]>([]);

  const [dragActive, setDragActive] = useState(false);
  const [reading, setReading] = useState(false);
  const folder = useRef<HTMLInputElement>(null);
  const files = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (!dialog) return;
    return () => localActive.current?.abort();
  }, [dialog]);

  const isDialog = !!dialog;
  const items = isDialog ? localItems : shared.items;
  const uploading = isDialog ? localUploading : shared.uploading;
  const message = isDialog ? localMessage : shared.message;
  const overrideArtist = shared.overrideArtist;
  const overrideAlbum = shared.overrideAlbum;

  const target = dialog?.targets.find((space) => space.id === destination);
  const libraryId = dialog ? target?.id : managementLibrary();
  const locked = uploading || reading;
  const canPick = canImport && !locked && !!libraryId;
  const accept = dialog
    ? addFiles
    : cloud
      ? [...managementFiles, '.ogg', '.opus']
      : managementFiles;

  function setMsg(value: string) {
    if (isDialog) setLocalMessage(value);
    else setMusicUploadMessage(value);
  }

  function stage(selection: UploadFile[]) {
    if (!libraryId) return;
    const additions = dialog
      ? pairMusicFiles(selection)
      : selection.filter(({ file }) => accept.some((ext) => file.name.toLowerCase().endsWith(ext)));
    if (isDialog) {
      setLocalMessage(additions.length ? '' : t('musicUploader.noAudio'));
      setLocalItems((previous) => [
        ...previous,
        ...additions.map((item) => ({
          ...item,
          status: 'pending' as const,
          loadedBytes: 0,
          totalBytes: itemTotalBytes(item),
        })),
      ]);
    } else {
      stageMusicUploads(additions, libraryId, t('musicUploader.noAudio'));
    }
  }

  async function drop(event: React.DragEvent) {
    event.preventDefault();
    setDragActive(false);
    if (!canPick) return;
    setReading(true);
    try {
      stage(await droppedFiles(event.dataTransfer));
    } catch {
      setMsg(t('musicUploader.readFailed'));
    } finally {
      setReading(false);
    }
  }

  function recordLocalSpeed(uploaded: number, total: number) {
    const now = performance.now();
    const list = localSamples.current;
    const last = list[list.length - 1];
    if (!last || now - last.t >= 200) list.push({ t: now, bytes: uploaded });
    else last.bytes = uploaded;
    while (list.length > 2 && list[0].t < now - 3500) list.shift();
    if (list.length >= 2) {
      const dt = (now - list[0].t) / 1000;
      const db = uploaded - list[0].bytes;
      if (dt > 0.25 && db > 0) {
        const bps = db / dt;
        setLocalSpeed(bps);
        setLocalEta(total > uploaded ? Math.ceil((total - uploaded) / bps) : 0);
        return;
      }
    }
  }

  async function startLocalDialogUpload() {
    if (!canPick || !libraryId || localActive.current) return;
    const controller = new AbortController();
    localActive.current = controller;
    setLocalUploading(true);
    setLocalMessage('');
    setLocalSpeed(0);
    setLocalEta(null);
    localSamples.current = [{ t: performance.now(), bytes: 0 }];

    const queue = localItems
      .map((item, index) => ({ item, index }))
      .filter(({ item }) => item.status === 'pending' || item.status === 'error');
    const allTotal = localItems.reduce((n, i) => n + i.totalBytes, 0);
    let working = localItems.slice();

    function update(index: number, patch: Partial<UploadItem>) {
      working = working.slice();
      working[index] = { ...working[index], ...patch };
      setLocalItems(working);
      const bytesDone = working.reduce((sum, entry) => {
        if (entry.status === 'uploading')
          return sum + Math.min(entry.loadedBytes, entry.totalBytes);
        if (entry.status === 'pending') return sum;
        return sum + entry.totalBytes;
      }, 0);
      recordLocalSpeed(bytesDone, allTotal);
    }

    let imported = false;
    for (const { item, index } of queue) {
      if (controller.signal.aborted) break;
      update(index, { status: 'uploading', phase: 'uploading', loadedBytes: 0, error: undefined });
      const body = new FormData();
      body.append('file', item.file, item.file.name);
      body.append('intent', 'add');
      if (item.lyrics) body.append('lyrics', item.lyrics, item.lyrics.name);
      if (item.cover) body.append('cover', item.cover, item.cover.name);
      try {
        const { status } = await uploadFormWithProgress<{
          status: 'imported' | 'duplicate' | 'pending' | 'conflict';
        }>('/manage/library/upload?library_id=' + encodeURIComponent(libraryId), body, {
          libraryId,
          signal: controller.signal,
          onProgress: ({ loaded, total: reqTotal, phase }) => {
            const scaled =
              reqTotal > 0 && item.totalBytes > 0
                ? Math.min(item.totalBytes, Math.round((loaded / reqTotal) * item.totalBytes))
                : item.totalBytes;
            update(index, {
              phase,
              loadedBytes: phase === 'processing' ? item.totalBytes : scaled,
            });
          },
        });
        update(index, {
          status: status === 'pending' ? 'review' : status,
          phase: undefined,
          loadedBytes: item.totalBytes,
        });
        if (status === 'imported') imported = true;
      } catch (reason) {
        if (controller.signal.aborted) {
          update(index, { status: 'pending', phase: undefined, loadedBytes: 0 });
          break;
        }
        update(index, {
          status: 'error',
          phase: undefined,
          loadedBytes: 0,
          error: reason instanceof Error ? reason.message : t('musicUploader.uploadFailed'),
        });
      }
    }
    localActive.current = null;
    localSamples.current = [];
    setLocalSpeed(0);
    setLocalEta(null);
    setLocalUploading(false);
    if (controller.signal.aborted) setLocalMessage(t('musicUploader.stopped'));
    if (imported) onUploaded();
  }

  function start() {
    if (isDialog) {
      void startLocalDialogUpload();
    } else if (canPick && libraryId) {
      startMusicUploads(libraryId, onUploaded);
    }
  }

  function cancel() {
    if (isDialog) localActive.current?.abort();
    else cancelMusicUploads();
  }

  function clear() {
    if (isDialog) {
      setLocalItems([]);
      setLocalMessage('');
    } else {
      clearMusicUploads();
    }
  }

  const pending = items.filter((i) => i.status === 'pending').length;
  const failed = items.filter((i) => i.status === 'error').length;
  const total = items.reduce((n, i) => n + i.totalBytes, 0);
  const completed = isDialog
    ? items.length - pending - items.filter((i) => i.status === 'uploading').length
    : shared.completedCount;
  const uploadedBytes = isDialog
    ? items.reduce((sum, i) => {
        if (i.status === 'uploading') return sum + Math.min(i.loadedBytes, i.totalBytes);
        if (i.status === 'pending') return sum;
        return sum + i.totalBytes;
      }, 0)
    : shared.uploadedBytes;
  const percent = isDialog
    ? total > 0
      ? Math.min(100, Math.round((uploadedBytes / total) * 100))
      : 0
    : shared.percent;
  const speedBps = isDialog ? localSpeed : shared.speedBps;
  const etaSeconds = isDialog ? localEta : shared.etaSeconds;
  const etaLabel = formatEta(etaSeconds, t);
  const speedText =
    speedBps > 0
      ? etaLabel
        ? t('musicUploader.speedEta', { speed: formatBytes(speedBps), eta: etaLabel })
        : t('musicUploader.speedOnly', { speed: formatBytes(speedBps) })
      : '';

  const actions = uploading ? (
    <>
      <span className="tnum" role="status">
        {t('musicUploader.uploadingProgress', { completed, total: items.length })}
      </span>
      <button type="button" onClick={cancel}>
        {t('musicUploader.cancel')}
      </button>
    </>
  ) : pending || failed ? (
    <button type="button" className="primary" disabled={!canPick} onClick={start}>
      {t(pending ? 'musicUploader.startUpload' : 'musicUploader.retry', { count: failed })}
    </button>
  ) : dialog && items.length ? (
    <button type="button" className="primary" onClick={dialog.close}>
      {t('common.close')}
    </button>
  ) : null;

  function renderStatus(item: UploadItem) {
    if (item.error) return item.error;
    if (item.status === 'uploading') {
      if (item.phase === 'processing') return t('musicUploader.statusProcessing');
      const itemPercent =
        item.totalBytes > 0
          ? Math.min(99, Math.round((item.loadedBytes / item.totalBytes) * 100))
          : 0;
      return itemPercent > 0
        ? t('musicUploader.statusUploadingPercent', { percent: itemPercent })
        : t('musicUploader.statusUploading');
    }
    if (item.status === 'pending' && !uploading) return t('musicUploader.statusReady');
    return t(labels[item.status as UploadStatus]);
  }

  const body = (
    <>
      <input
        type="file"
        hidden
        ref={folder}
        webkitdirectory=""
        multiple
        disabled={!canPick}
        onChange={(e) => {
          if (e.target.files?.length) stage(selectedFiles(e.target.files));
          e.target.value = '';
        }}
      />
      <input
        type="file"
        hidden
        ref={files}
        accept={accept.join(',')}
        multiple
        disabled={!canPick}
        onChange={(e) => {
          if (e.target.files?.length) stage(selectedFiles(e.target.files));
          e.target.value = '';
        }}
      />
      <div
        className={`upload-dropzone` + (dragActive ? ' drag-active' : '')}
        onDragOver={(e) => {
          e.preventDefault();
          if (canPick) setDragActive(true);
        }}
        onDragLeave={() => setDragActive(false)}
        onDrop={drop}
      >
        <div className="dropzone-content">
          <strong>{t(reading ? 'common.loading' : 'musicUploader.dropzonePrompt')}</strong>
          <span className="muted">
            {t(dialog ? 'musicUploader.companions' : 'musicUploader.dropzoneFormats')}
          </span>
          <ControlRow className="dropzone-buttons">
            <button
              type="button"
              disabled={!canPick}
              className={items.length ? '' : 'primary'}
              onClick={() => files.current?.click()}
            >
              <Icon name="music" />
              {t('musicUploader.selectAudioFiles')}
            </button>
            <button type="button" disabled={!canPick} onClick={() => folder.current?.click()}>
              <Icon name="folder" />
              {t('musicUploader.selectFolder')}
            </button>
          </ControlRow>
        </div>
      </div>
      {message && (
        <p role="status" className="muted">
          {message}
        </p>
      )}
      {items.length > 0 && (
        <div className="upload-queue-panel">
          <div className="queue-header">
            <strong className="tnum">
              {t(dialog ? 'musicUploader.tracks' : 'musicUploader.queueSummary', {
                count: items.length,
                size: formatBytes(total),
              })}
            </strong>
            {!locked && (
              <button type="button" className="text-button" onClick={clear}>
                {t('musicUploader.clearList')}
              </button>
            )}
          </div>
          {!dialog && (
            <div className="upload-overrides">
              <details>
                <summary>{t('musicUploader.overrideSummary')}</summary>
                <div className="overrides-form">
                  <label>
                    <span>{t('musicUploader.overrideArtistLabel')}</span>
                    <input
                      type="text"
                      value={overrideArtist}
                      placeholder={t('musicUploader.overrideArtistPlaceholder')}
                      disabled={uploading}
                      onChange={(e) => setMusicUploadOverrides(e.target.value, overrideAlbum)}
                    />
                  </label>
                  <label>
                    <span>{t('musicUploader.overrideAlbumLabel')}</span>
                    <input
                      type="text"
                      value={overrideAlbum}
                      placeholder={t('musicUploader.overrideAlbumPlaceholder')}
                      disabled={uploading}
                      onChange={(e) => setMusicUploadOverrides(overrideArtist, e.target.value)}
                    />
                  </label>
                </div>
              </details>
            </div>
          )}
          {uploading && (
            <div className="upload-progress-summary">
              <div className="progress-track">
                <div className="progress-fill" style={{ width: `${percent}%` }} />
              </div>
              <div className="upload-progress-meta tnum" role="status">
                <span>
                  {t('musicUploader.byteProgress', {
                    uploaded: formatBytes(uploadedBytes),
                    total: formatBytes(total),
                    percent,
                  })}
                </span>
                {speedText && <span className="muted">{speedText}</span>}
              </div>
            </div>
          )}
          {!dialog && uploading && (
            <p className="upload-background-hint muted">{t('musicUploader.backgroundHint')}</p>
          )}
          {!uploading && completed > 0 && (
            <p role="status" className="upload-results tnum">
              {(['imported', 'duplicate', 'review', 'conflict', 'error'] as const).map((status) => {
                const count = items.filter((i) => i.status === status).length;
                return count ? (
                  <span key={status}>
                    {t(labels[status])} {count}
                  </span>
                ) : null;
              })}
            </p>
          )}
          {!locked &&
            onOrganize &&
            shared.libraryId === libraryId &&
            shared.importedTrackIds.length > 0 && (
              <OrganizeUploads
                libraryId={libraryId}
                trackIds={shared.importedTrackIds}
                onOpen={onOrganize}
              />
            )}
          <div className="upload-item-list">
            {items.map((item, index) => (
              <div className="upload-item-row" key={index}>
                <div className="item-meta">
                  <span className="item-name" title={item.relativePath}>
                    {item.relativePath}
                  </span>
                  <span className="item-size muted tnum">
                    {[
                      formatBytes(item.file.size),
                      item.lyrics && t('musicUploader.lyrics'),
                      item.cover && t('musicUploader.cover'),
                    ]
                      .filter(Boolean)
                      .join(' · ')}
                  </span>
                </div>
                <span
                  className={
                    'status-tag tnum ' +
                    item.status +
                    (item.status === 'uploading' && item.phase === 'processing'
                      ? ' processing'
                      : '')
                  }
                >
                  {renderStatus(item)}
                </span>
              </div>
            ))}
          </div>
          {!dialog && actions && <ControlRow className="source-actions">{actions}</ControlRow>}
        </div>
      )}
    </>
  );
  if (dialog)
    return (
      <SharingDialog
        title={t('sharing.addTrack')}
        footer={actions}
        onClose={async () => {
          if (
            (uploading || pending || failed) &&
            !(await confirmAction(t('musicUploader.discard')))
          )
            return;
          dialog.close();
        }}
      >
        <label>
          {t('sharing.destination')}
          <Select
            aria-label={t('sharing.destination')}
            value={target?.id ?? ''}
            disabled={locked || !!items.length}
            onValueChange={setDestination}
            items={[
              { value: '', label: t('sharing.chooseMusic') },
              ...dialog.targets.map((item) => ({ value: item.id, label: item.name })),
            ]}
          />
        </label>
        {target && (
          <p className="muted">
            {t(
              target.require_confirmation && target.role !== 'manager'
                ? 'sharing.uploadReview'
                : 'sharing.uploadDirect',
              { name: target.name },
            )}
          </p>
        )}
        {body}
      </SharingDialog>
    );
  return (
    <section className="management-card music-uploader" aria-label={t('musicUploader.sectionAria')}>
      <span className="eyebrow">{t('musicUploader.eyebrow')}</span>
      <h2>{t('musicUploader.title')}</h2>
      {body}
    </section>
  );
}
