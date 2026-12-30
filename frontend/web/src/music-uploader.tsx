import { ControlRow, Select } from './ui/controls';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from './api';
import { managementLibrary } from './library-context';
import { Icon } from './icons';
import { SharingDialog, type Space } from './sharing';
import {
  managementFiles,
  addFiles,
  selectedFiles,
  droppedFiles,
  pairMusicFiles,
  type UploadFile,
} from './upload-files';

type Status = 'pending' | 'review' | 'conflict' | 'uploading' | 'imported' | 'duplicate' | 'error';
type UploadItem = UploadFile & { status: Status; error?: string };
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

export function MusicUploader({
  canImport,
  cloud = false,
  onUploaded,
  dialog,
}: {
  canImport: boolean;
  cloud?: boolean;
  onUploaded: () => void;
  dialog?: { targets: Space[]; close: () => void };
}) {
  const { t } = useTranslation();
  const [destination, setDestination] = useState('');
  const [items, setItems] = useState<UploadItem[]>([]);
  const [dragActive, setDragActive] = useState(false);
  const [reading, setReading] = useState(false);
  const [uploading, setUploading] = useState(false);
  const [message, setMessage] = useState('');
  const [overrideArtist, setOverrideArtist] = useState('');
  const [overrideAlbum, setOverrideAlbum] = useState('');
  const folder = useRef<HTMLInputElement>(null);
  const files = useRef<HTMLInputElement>(null);
  const active = useRef<AbortController | null>(null);
  useEffect(() => () => active.current?.abort(), []);

  const target = dialog?.targets.find((space) => space.id === destination);
  const libraryId = dialog ? target?.id : managementLibrary();
  const locked = uploading || reading;
  const canPick = canImport && !locked && !!libraryId;
  const accept = dialog
    ? addFiles
    : cloud
      ? [...managementFiles, '.ogg', '.opus']
      : managementFiles;
  function stage(selection: UploadFile[]) {
    const additions = dialog
      ? pairMusicFiles(selection)
      : selection.filter(({ file }) => accept.some((ext) => file.name.toLowerCase().endsWith(ext)));
    setMessage(additions.length ? '' : t('musicUploader.noAudio'));
    setItems((previous) => [
      ...previous,
      ...additions.map((item) => ({ ...item, status: 'pending' as const })),
    ]);
  }
  async function drop(event: React.DragEvent) {
    event.preventDefault();
    setDragActive(false);
    if (!canPick) return;
    setReading(true);
    try {
      stage(await droppedFiles(event.dataTransfer));
    } catch {
      setMessage(t('musicUploader.readFailed'));
    } finally {
      setReading(false);
    }
  }

  async function startUpload() {
    if (!canPick || !libraryId || active.current) return;
    const controller = new AbortController();
    active.current = controller;
    setUploading(true);
    setMessage('');
    const queue = items
      .map((item, index) => ({ item, index }))
      .filter(({ item }) => item.status === 'pending' || item.status === 'error');
    if (!dialog) {
      const lyric = (file: File) => Number(/\.(lrc|lryc|txt)$/i.test(file.name));
      queue.sort((a, b) => lyric(a.item.file) - lyric(b.item.file));
    }
    function update(index: number, status: Status, error?: string) {
      setItems((prev) => {
        const next = prev.slice();
        next[index] = { ...next[index], status, error };
        return next;
      });
    }

    let imported = false;
    for (const { item, index } of queue) {
      if (controller.signal.aborted) break;
      update(index, 'uploading');
      const body = new FormData();
      body.append('file', item.file, item.file.name);
      if (dialog) {
        body.append('intent', 'add');
        if (item.lyrics) body.append('lyrics', item.lyrics, item.lyrics.name);
        if (item.cover) body.append('cover', item.cover, item.cover.name);
      } else {
        body.append('relative_path', item.relativePath);
        if (overrideArtist.trim()) body.append('override_artist', overrideArtist.trim());
        if (overrideAlbum.trim()) body.append('override_album', overrideAlbum.trim());
      }
      try {
        const { status } = await api<{ status: 'imported' | 'duplicate' | 'pending' | 'conflict' }>(
          '/manage/library/upload?library_id=' + encodeURIComponent(libraryId),
          {
            method: 'POST',
            libraryId,
            body,
            signal: controller.signal,
            timeoutMs: 0,
          },
        );
        update(index, status === 'pending' ? 'review' : status);
        if (status === 'imported') imported = true;
      } catch (reason) {
        if (controller.signal.aborted) {
          update(index, 'pending');
          break;
        }
        update(
          index,
          'error',
          reason instanceof Error ? reason.message : t('musicUploader.uploadFailed'),
        );
      }
    }
    active.current = null;
    setUploading(false);
    if (controller.signal.aborted) setMessage(t('musicUploader.stopped'));
    if (imported) onUploaded();
  }

  const pending = items.filter((i) => i.status === 'pending').length;
  const failed = items.filter((i) => i.status === 'error').length;
  const completed = items.length - pending - items.filter((i) => i.status === 'uploading').length;
  const total = items.reduce(
    (n, i) => n + i.file.size + (i.lyrics?.size ?? 0) + (i.cover?.size ?? 0),
    0,
  );
  const actions = uploading ? (
    <>
      <span className="tnum" role="status">
        {t('musicUploader.uploadingProgress', { completed, total: items.length })}
      </span>
      <button type="button" onClick={() => active.current?.abort()}>
        {t('musicUploader.cancel')}
      </button>
    </>
  ) : pending || failed ? (
    <button
      type="button"
      className="primary"
      disabled={!canPick}
      onClick={() => void startUpload()}
    >
      {t(pending ? 'musicUploader.startUpload' : 'musicUploader.retry', { count: failed })}
    </button>
  ) : dialog && items.length ? (
    <button type="button" className="primary" onClick={dialog.close}>
      {t('common.close')}
    </button>
  ) : null;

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
              <button
                type="button"
                className="text-button"
                onClick={() => {
                  setItems([]);
                  setMessage('');
                }}
              >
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
                      onChange={(e) => setOverrideArtist(e.target.value)}
                    />
                  </label>
                  <label>
                    <span>{t('musicUploader.overrideAlbumLabel')}</span>
                    <input
                      type="text"
                      value={overrideAlbum}
                      placeholder={t('musicUploader.overrideAlbumPlaceholder')}
                      disabled={uploading}
                      onChange={(e) => setOverrideAlbum(e.target.value)}
                    />
                  </label>
                </div>
              </details>
            </div>
          )}
          {uploading && (
            <div className="progress-track">
              <div
                className="progress-fill"
                style={{ width: (100 * completed) / items.length + '%' }}
              />
            </div>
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
                <span className={'status-tag ' + item.status}>
                  {item.error || t(labels[item.status])}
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
        onClose={() => {
          if ((uploading || pending || failed) && !window.confirm(t('musicUploader.discard')))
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
