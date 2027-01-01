import { confirmAction } from './ui/confirmation';
import { LoadingPlaceholder } from './ui/feedback';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import {
  api,
  ApiError,
  NetworkError,
  type AlbumCoverUpdate,
  type AlbumMetadataRecord,
} from './api';
import { changedFields, type Values } from './edit-recovery';
import { Pagination } from './track-list';
import { errorText, localDate } from './workspace-ui';
import './edit-history.css';

type Kind = 'track_metadata' | 'track_lyrics' | 'album_metadata' | 'cover';
type Entry = {
  id: string;
  object_kind: Kind;
  source: string;
  username: string;
  created_at: string;
  before_version: number | null;
  after_version: number | null;
};
type HistoryPage = { items: Entry[]; total: number; offset: number; limit: number };
type Target = 'before' | 'after';
type Snapshots<T> = { before_snapshot: T; after_snapshot: T };
type LyricsSnapshot = {
  text: string | null;
  selected_candidate: string | null;
  portable_bundle: string | null;
};
type LyricsVersion = { version: number; file_version: string };
type CoverSnapshot = { tracks: { track_id: string; filename: string | null }[] };
type Detail =
  | ({ object_kind: 'track_metadata' } & Snapshots<{ overrides: Values }>)
  | ({ object_kind: 'track_lyrics' } & Snapshots<LyricsSnapshot>)
  | ({ object_kind: 'album_metadata' } & Snapshots<{ description: string }>)
  | ({ object_kind: 'cover' } & Snapshots<CoverSnapshot>);

type Props = {
  dirty: boolean;
  busy: boolean;
  setBusy: (busy: boolean) => void;
  onRestored: (kind: Kind, covers?: AlbumCoverUpdate['covers']) => Promise<void>;
  onReload: () => void;
} & (
  | {
      track: { track_id: string; version: number; overrides: Values };
      label: (key: string) => string;
      album?: never;
    }
  | { album: AlbumMetadataRecord; track?: never }
);

const targets = ['before', 'after'] as const;

export function EditHistory(props: Props) {
  const { t } = useTranslation();
  const path = props.track
    ? `/manage/tracks/${encodeURIComponent(props.track.track_id)}/history`
    : `/manage/albums/${encodeURIComponent(props.album.album_id)}/history`;
  const [page, setPage] = useState<HistoryPage>();
  const [selected, setSelected] = useState<Entry>();
  const [offset, setOffset] = useState(0);
  const [refresh, setRefresh] = useState(0);
  const [error, setError] = useState('');
  useEffect(() => {
    const controller = new AbortController();
    setPage(undefined);
    setSelected(undefined);
    setError('');
    api<HistoryPage>(`${path}?limit=10&offset=${offset}`, { signal: controller.signal })
      .then((result) => {
        if (controller.signal.aborted) return;
        if (!result.items.length && offset) {
          setOffset(0);
          return;
        }
        setPage(result);
        setSelected(result.items[0]);
      })
      .catch((reason) => {
        if (!controller.signal.aborted) setError(errorText(reason));
      });
    return () => controller.abort();
  }, [path, offset, refresh]);

  if (error || (page && !selected))
    return (
      <div className="history-message">
        {error ? (
          <span role="alert" className="error">
            {error}
          </span>
        ) : (
          <span role="status">{t('editHistory.empty')}</span>
        )}
        <button onClick={() => setRefresh(refresh + 1)}>{t('common.refresh')}</button>
      </div>
    );
  if (!page || !selected)
    return (
      <LoadingPlaceholder as="p" role="status">
        {t('editHistory.loading')}
      </LoadingPlaceholder>
    );
  return (
    <section className="edit-history" aria-label={t('editHistory.title')}>
      {page.total > page.limit && (
        <div inert={props.busy}>
          <Pagination page={page} unit={t('editHistory.unit')} onOffset={setOffset} />
        </div>
      )}
      <div className="history-layout">
        <div className="history-list">
          {page.items.map((entry) => (
            <button
              key={entry.id}
              disabled={props.busy}
              aria-pressed={selected.id === entry.id}
              onClick={() => setSelected(entry)}
            >
              <strong>
                {t(`editHistory.kind.${entry.object_kind}`)}
                {entry.after_version != null && <small> v{entry.after_version}</small>}
              </strong>
              <time dateTime={entry.created_at}>{localDate(entry.created_at)}</time>
              <span>
                {t(`editHistory.source.${entry.source}`, { defaultValue: t('editHistory.online') })}{' '}
                · {entry.username}
              </span>
            </button>
          ))}
        </div>
        <HistoryComparison
          key={selected.id}
          entry={selected}
          path={`${path}/${selected.id}`}
          editor={props}
        />
      </div>
    </section>
  );
}

function HistoryComparison({ entry, path, editor }: { entry: Entry; path: string; editor: Props }) {
  const { t } = useTranslation();
  const [detail, setDetail] = useState<Detail>();
  const [lyrics, setLyrics] = useState<LyricsVersion>();
  const [error, setError] = useState('');
  const [reloadRequired, setReloadRequired] = useState(false);
  const [retry, setRetry] = useState(0);
  useEffect(() => {
    const controller = new AbortController();
    const options = { signal: controller.signal };
    setError('');
    Promise.all([
      api<Detail>(path, options),
      entry.object_kind === 'track_lyrics'
        ? api<LyricsVersion>(`/manage/tracks/${editor.track!.track_id}/lyrics`, options)
        : undefined,
    ])
      .then(([result, current]) => {
        if (controller.signal.aborted) return;
        setDetail(result);
        setLyrics(current);
      })
      .catch((reason) => {
        if (!controller.signal.aborted) setError(errorText(reason));
      });
    return () => controller.abort();
  }, [path, retry]);

  async function restore(target: Target) {
    if (
      !(await confirmAction(
        t(entry.object_kind === 'cover' ? 'editHistory.confirmCover' : 'editHistory.confirm', {
          kind: t(`editHistory.kind.${entry.object_kind}`),
          target: t(`editHistory.${target}`),
        }),
      ))
    )
      return;
    editor.setBusy(true);
    setError('');
    let restored = false;
    try {
      const guard =
        entry.object_kind === 'cover'
          ? { cover_version: editor.album!.cover_version }
          : lyrics
            ? { version: lyrics.version, file_version: lyrics.file_version }
            : { version: editor.track?.version ?? editor.album?.album_metadata_version };
      const result = await api<Partial<AlbumCoverUpdate>>(`${path}/restore`, {
        method: 'POST',
        body: JSON.stringify({ target, ...guard }),
      });
      restored = true;
      await editor.onRestored(entry.object_kind, result.covers);
    } catch (reason) {
      const conflict = reason instanceof ApiError && reason.status === 409;
      setReloadRequired(restored || conflict || reason instanceof NetworkError);
      setError(
        restored
          ? t('editHistory.refreshFailed')
          : reason instanceof ApiError && reason.code === 'album_membership_changed'
            ? t('editHistory.membersChanged')
            : conflict
              ? t('editHistory.conflict')
              : errorText(reason),
      );
    } finally {
      editor.setBusy(false);
    }
  }

  if (!detail)
    return error ? (
      <div className="history-message">
        <span className="error" role="alert">
          {error}
        </span>
        <button onClick={() => setRetry(retry + 1)}>{t('common.refresh')}</button>
      </div>
    ) : (
      <LoadingPlaceholder as="p" role="status">
        {t('editHistory.loadingDetail')}
      </LoadingPlaceholder>
    );

  const current = (target: Target) => {
    const side = `${target}_snapshot` as const;
    switch (detail.object_kind) {
      case 'track_metadata':
        return !changedFields(editor.track!.overrides, detail[side].overrides).length;
      case 'album_metadata':
        return editor.album!.description === detail[side].description;
      case 'track_lyrics':
        return lyrics?.version === entry[`${target}_version`];
      case 'cover': {
        const files = new Map(
          editor.album!.tracks.map((track) => [track.track_id, track.custom_cover]),
        );
        const tracks = detail[side].tracks;
        return tracks.every((track) => files.get(track.track_id) === track.filename);
      }
    }
  };

  return (
    <div className="history-comparison">
      <div className="history-columns">
        {targets.map((target) => (
          <strong key={target}>
            {t(`editHistory.${target}`)}
            {entry[`${target}_version`] != null && <small> v{entry[`${target}_version`]}</small>}
          </strong>
        ))}
      </div>
      <div className="history-values" tabIndex={0}>
        {detail.object_kind === 'track_metadata' && editor.track ? (
          [
            ...new Set([
              ...Object.keys(detail.before_snapshot.overrides),
              ...Object.keys(detail.after_snapshot.overrides),
              ...Object.keys(editor.track.overrides),
            ]),
          ].map((field) => (
            <div key={field}>
              <h3>
                {field === 'external_ids'
                  ? t('metadataReview.fieldExternalIds')
                  : editor.label(field)}
              </h3>
              <div className="history-columns">
                {targets.map((target) => {
                  const value = detail[`${target}_snapshot`].overrides[field];
                  const display = Array.isArray(value)
                    ? value.join('\n')
                    : typeof value === 'object' && value
                      ? JSON.stringify(value)
                      : String(value ?? '');
                  return (
                    <div key={target}>
                      {display || (
                        <em>
                          {t(value === undefined ? 'editHistory.fileValue' : 'editHistory.cleared')}
                        </em>
                      )}
                    </div>
                  );
                })}
              </div>
            </div>
          ))
        ) : (
          <div className="history-columns">
            {targets.map((target) => {
              const side = `${target}_snapshot` as const;
              if (detail.object_kind === 'cover')
                return (
                  <CoverVersion
                    key={target}
                    snapshot={detail[side]}
                    album={editor.album!}
                    path={path}
                    target={target}
                  />
                );
              if (detail.object_kind === 'track_lyrics') {
                const { text, selected_candidate, portable_bundle } = detail[side];
                return (
                  <div key={target}>
                    {(selected_candidate || portable_bundle) && (
                      <p className="muted">
                        {t(
                          selected_candidate ? 'editHistory.online' : 'editHistory.source.sidecar',
                        )}
                      </p>
                    )}
                    {text || (
                      <em>
                        {t(text === null ? 'editHistory.fileLyrics' : 'editHistory.hiddenLyrics')}
                      </em>
                    )}
                  </div>
                );
              }
              return (
                <div key={target}>
                  {detail.object_kind === 'album_metadata' &&
                    (detail[side].description || <em>{t('editHistory.cleared')}</em>)}
                </div>
              );
            })}
          </div>
        )}
      </div>
      {editor.dirty && <p role="status">{t('editHistory.unsaved')}</p>}
      {error && (
        <p className="error" role="alert">
          {error}
        </p>
      )}
      {reloadRequired ? (
        <button onClick={editor.onReload}>{t('editHistory.reload')}</button>
      ) : (
        <div className="history-columns">
          {targets.map((target) => {
            if (current(target))
              return (
                <span key={target} className="history-current">
                  {t('editHistory.current')}
                </span>
              );
            return (
              <button
                key={target}
                disabled={editor.dirty || editor.busy}
                onClick={() => void restore(target)}
              >
                {t(`editHistory.restore_${target}`)}
              </button>
            );
          })}
        </div>
      )}
    </div>
  );
}

function CoverVersion({
  snapshot,
  album,
  path,
  target,
}: {
  snapshot: CoverSnapshot;
  album: AlbumMetadataRecord;
  path: string;
  target: Target;
}) {
  const { t } = useTranslation();
  const [failed, setFailed] = useState(false);
  const titles = new Map(album.tracks.map((track) => [track.track_id, track.title]));
  const groups = new Map<string | null, string[]>();
  for (const { track_id, filename } of snapshot.tracks) {
    const tracks = groups.get(filename);
    if (tracks) tracks.push(track_id);
    else groups.set(filename, [track_id]);
  }
  return (
    <div className="history-covers">
      {[...groups].map(([filename, tracks]) => (
        <div key={tracks[0]}>
          {filename ? (
            <img
              className="ws-art-edge"
              src={`/api/v1${path}/cover?target=${target}&track_id=${encodeURIComponent(tracks[0])}`}
              alt={t('editHistory.kind.cover')}
              onError={() => setFailed(true)}
            />
          ) : (
            <em>{t('editHistory.defaultCover')}</em>
          )}
          <p>{t('editHistory.tracks', { count: tracks.length })}</p>
          {tracks.length !== album.tracks.length &&
            tracks.map((id) => <p key={id}>{titles.get(id) ?? t('editHistory.trackMoved')}</p>)}
        </div>
      ))}
      {failed && (
        <p role="alert" className="error">
          {t('editHistory.coverFailed')}
        </p>
      )}
    </div>
  );
}
