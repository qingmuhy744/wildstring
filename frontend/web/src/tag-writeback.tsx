import { useEffect, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, localizedErrorCodeMessage, type Track } from './api';
import { Pagination } from './track-list';
import { Button, ControlRow, ModalShell, Select, Switch } from './ui';
import { errorFeedback } from './workspace-ui';

const fields: Record<string, string> = {
  title: 'metadataEditor.fieldTitle',
  subtitle: 'metadataEditor.fieldVersion',
  artist: 'metadataEditor.fieldArtistCredit',
  artists: 'metadataEditor.fieldArtists',
  album: 'metadataEditor.fieldAlbum',
  album_artist: 'metadataEditor.fieldAlbumArtistCredit',
  albumartists: 'metadataEditor.fieldAlbumArtists',
  composer: 'metadataEditor.fieldComposers',
  lyricist: 'metadataEditor.fieldLyricists',
  arranger: 'metadataEditor.fieldArrangers',
  genre: 'metadataEditor.fieldGenres',
  date: 'metadataEditor.fieldReleaseDate',
  track: 'metadataEditor.fieldTrackNumber',
  partnumber: 'metadataEditor.fieldPartNumber',
  disc: 'metadataEditor.fieldDiscNumber',
  compilation: 'tagWriteback.compilation',
  lyrics: 'musicUploader.lyrics',
  cover: 'musicUploader.cover',
};

export type TagReport = {
  counts: {
    total: number;
    unchanged: number;
    unsupported: number;
    conflicts: number;
    errors: number;
  } & ({ changed: number } | { written: number });
  items?: {
    id: string;
    title: string;
    path: string;
    status: 'changed' | 'written' | 'unchanged' | 'unsupported' | 'conflict' | 'failed';
    fields: string[];
    code?: string;
  }[];
};

type Preview = TagReport & { counts: { changed: number }; preview_token: string };

export function TagWritebackReport({ report }: { report: TagReport }) {
  const { t } = useTranslation();
  const [offset, setOffset] = useState(0);
  const limit = 20;
  const { items: all = [], counts } = report;
  const items = all.slice(offset, offset + limit);
  const counters: [string, number][] = [
    ['tagWriteback.total', counts.total],
    'changed' in counts
      ? ['tagWriteback.changed', counts.changed]
      : ['tagWriteback.written', counts.written],
    ['management.counterUnchanged', counts.unchanged],
    ['tagWriteback.unsupported', counts.unsupported],
    ['management.counterConflicts', counts.conflicts],
    ['management.counterErrors', counts.errors],
  ];
  return (
    <div className="run-detail">
      <div className="run-counters" role="status">
        {counters.map(([key, value]) => (
          <span key={key}>
            {t(key)} <b>{value}</b>
          </span>
        ))}
      </div>
      <ul className="manage-track-list">
        {items.map((item) => (
          <li key={item.id}>
            <div>
              <strong>{item.title}</strong>
              <span>{item.path}</span>
              <div>
                {item.code === 'file_changed'
                  ? t('management.errorFileChanged')
                  : localizedErrorCodeMessage(item.code) || t(`tagWriteback.${item.status}`)}
                {!!item.fields.length &&
                  ' · ' + item.fields.map((key) => t(fields[key] || key)).join(' / ')}
              </div>
            </div>
          </li>
        ))}
      </ul>
      {all.length > limit && (
        <Pagination
          page={{ total: all.length, limit, offset, items }}
          onOffset={setOffset}
          unit={t('management.unitTracks')}
        />
      )}
    </div>
  );
}

export function TagWritebackDialog({
  library,
  ids,
  album,
  onClose,
  onDenied,
  onViewJob,
}: {
  library: string;
  ids: string[];
  album?: Track;
  onClose: () => void;
  onDenied: (message: string) => void;
  onViewJob: (id: string) => void;
}) {
  const { t } = useTranslation();
  const [options, setOptions] = useState({
    scope: ids.length ? 'tracks' : 'library',
    include_cover: false,
    include_lyrics: false,
  });
  const [preview, setPreview] = useState<Preview>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<ReactNode>();
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);

  function update(changes: Partial<typeof options>) {
    setOptions({ ...options, ...changes });
    setPreview(undefined);
    setError(undefined);
  }

  async function submit() {
    const body = {
      ...options,
      track_ids: options.scope === 'tracks' ? ids : undefined,
      album_id: options.scope === 'album' ? album?.album_id : undefined,
    };
    const controller = new AbortController();
    request.current = controller;
    const post = { method: 'POST', signal: controller.signal, timeoutMs: 120000 };
    setBusy(true);
    setError(undefined);
    try {
      if (!preview) {
        setPreview(
          await api<Preview>('/manage/tag-writeback/preview', {
            ...post,
            body: JSON.stringify(body),
          }),
        );
      } else {
        const job = await api<{ id: string }>('/manage/jobs', {
          ...post,
          body: JSON.stringify({
            kind: 'tag_writeback',
            tag_writeback: { ...body, preview_token: preview.preview_token },
          }),
        });
        onViewJob(job.id);
      }
    } catch (reason) {
      if (controller.signal.aborted) return;
      if (
        reason instanceof ApiError &&
        (reason.status === 403 ||
          reason.code === 'managed_copy_required' ||
          reason.code === 'remote_storage_read_only')
      ) {
        onDenied(reason.message);
        return;
      }
      setPreview(undefined);
      setError(errorFeedback(reason));
    } finally {
      setBusy(false);
    }
  }

  return (
    <ModalShell
      title={t('tagWriteback.title')}
      onClose={onClose}
      closeDisabled={busy && !!preview}
      footer={
        <ControlRow>
          <Button disabled={busy && !!preview} onClick={onClose}>
            {t(preview?.counts.changed === 0 ? 'common.close' : 'common.cancel')}
          </Button>
          {preview ? (
            preview.counts.changed > 0 && (
              <Button variant="primary" loading={busy} onClick={submit}>
                {t('tagWriteback.confirm', { count: preview.counts.changed })}
              </Button>
            )
          ) : (
            <Button variant="primary" loading={busy} onClick={submit}>
              {t(busy ? 'tagWriteback.checking' : 'tagWriteback.preview')}
            </Button>
          )}
        </ControlRow>
      }
    >
      <p>{t('tagWriteback.note', { library })}</p>
      {ids.length ? (
        <Select
          aria-label={t('tagWriteback.scope')}
          disabled={busy}
          value={options.scope}
          onValueChange={(scope) => update({ scope })}
          items={[
            { value: 'tracks', label: t('order.selected', { count: ids.length }) },
            ...(album?.album_id
              ? [{ value: 'album', label: t('tagWriteback.album', { album: album.album }) }]
              : []),
            { value: 'library', label: t('reorganize.wholeLibrary') },
          ]}
        />
      ) : (
        <strong>{t('reorganize.wholeLibrary')}</strong>
      )}
      <ControlRow>
        {(['include_cover', 'include_lyrics'] as const).map((key) => (
          <label key={key} className="management-checkbox">
            <Switch
              checked={options[key]}
              disabled={busy}
              aria-label={t(`tagWriteback.${key}`)}
              onCheckedChange={(checked) => update({ [key]: checked })}
            />
            {t(`tagWriteback.${key}`)}
          </label>
        ))}
      </ControlRow>
      {error && (
        <div role="alert" className="error">
          {error}
        </div>
      )}
      {preview && <TagWritebackReport report={preview} />}
    </ModalShell>
  );
}
