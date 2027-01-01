import { confirmAction } from './ui/confirmation';
import { useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { LoadingPlaceholder, toast } from './ui/feedback';
import { api, ApiError, time, listeningTime, type Track, type TrackPage } from './api';
import { SharingDialog, useSharingResource } from './sharing';

interface MissingTrack {
  id: string;
  title: string;
  artists: string[];
  album: string;
  duration_ms: number;
  position?: number;
  play_count: number;
  listened_ms: number;
}
interface MissingPage {
  items: MissingTrack[];
  total: number;
}

export function MissingTracks({
  playlistId,
  onChanged,
  revision,
}: {
  playlistId?: string;
  onChanged: () => void;
  revision: number;
}) {
  const { t } = useTranslation();
  const [offset, setOffset] = useState(0);
  const [removing, setRemoving] = useState(false);
  const scope: Record<string, string> = playlistId ? { playlist_id: playlistId } : {};
  const { data, feedback, loading } = useSharingResource<MissingPage>(
    '/missing-tracks?' + new URLSearchParams({ ...scope, offset: String(offset), limit: '50' }),
    revision,
  );
  if (!data) return feedback;
  if (!data.total) return null;

  function changed() {
    if (data?.items.length === 1 && offset > 0) setOffset(offset - 50);
    onChanged();
  }

  async function remove(item: MissingTrack) {
    const message = !playlistId
      ? 'sharing.removeMissingEverywhere'
      : playlistId.startsWith('favorites-')
        ? 'sharing.removeMissingFavorite'
        : 'sharing.removeMissingPlaylist';
    if (!(await confirmAction(t(message, { title: item.title })))) return;
    setRemoving(true);
    try {
      const query = playlistId ? '?' + new URLSearchParams(scope) : '';
      await api('/missing-tracks/' + encodeURIComponent(item.id) + query, { method: 'DELETE' });
      changed();
    } catch (cause) {
      if (cause instanceof ApiError && cause.status === 404) {
        toast.error(t('sharing.missingGone'));
        changed();
      } else {
        toast.error((cause as Error).message);
      }
    } finally {
      setRemoving(false);
    }
  }

  const busy = removing || loading;
  return (
    <section
      className="management-card sharing-stack missing-tracks"
      aria-label={t('sharing.missing')}
      aria-busy={busy}
    >
      <h3 className="tnum">
        {t('sharing.missing')} · {data.total}
      </h3>
      {data.items.map((item) => (
        <div key={item.id} className="sharing-line sharing-row">
          <div>
            <strong>{item.title}</strong>
            <p className="muted tnum">
              {[item.artists.join(' / '), item.album, time(item.duration_ms / 1000)]
                .filter(Boolean)
                .join(' · ')}{' '}
              <span className="missing-history">
                ·{' '}
                {t('sharing.history', {
                  count: item.play_count,
                  duration: listeningTime(item.listened_ms),
                })}
              </span>
            </p>
          </div>
          <div className="sharing-line">
            <Replacement item={item} disabled={busy} onReplaced={changed} />
            <button className="danger" disabled={busy} onClick={() => void remove(item)}>
              {t('sharing.removeMissing')}
            </button>
          </div>
        </div>
      ))}
      {(offset > 0 || offset + 50 < data.total) && (
        <div className="sharing-line">
          <button disabled={busy || !offset} onClick={() => setOffset(offset - 50)}>
            {t('sharing.previous')}
          </button>
          <button
            disabled={busy || offset + 50 >= data.total}
            onClick={() => setOffset(offset + 50)}
          >
            {t('sharing.next')}
          </button>
        </div>
      )}
    </section>
  );
}

function Replacement({
  item,
  disabled,
  onReplaced,
}: {
  item: MissingTrack;
  disabled: boolean;
  onReplaced: () => void;
}) {
  const { t } = useTranslation();
  const [query, setQuery] = useState<string>();
  const [result, setResult] = useState<TrackPage>();
  const [searching, setSearching] = useState(false);
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);

  function resetSearch(value?: string) {
    request.current?.abort();
    setQuery(value);
    setResult(undefined);
    setError('');
    setSearching(false);
  }

  async function search(value: string, offset: number) {
    const q = value.trim();
    if (!q || searching) return;
    const controller = new AbortController();
    request.current = controller;
    setSearching(true);
    setResult(undefined);
    setError('');
    try {
      const page = await api<TrackPage>(
        '/tracks?' + new URLSearchParams({ q, limit: '20', offset: String(offset) }),
        { signal: controller.signal },
      );
      if (!controller.signal.aborted) setResult(page);
    } catch (cause) {
      if (!controller.signal.aborted) setError((cause as Error).message);
    } finally {
      if (!controller.signal.aborted) setSearching(false);
    }
  }

  async function replace(track: Track) {
    if (
      !(await confirmAction(
        t('sharing.confirmReplace', {
          title: item.title,
          target: track.title,
          artist: track.artists.join(' / '),
        }),
      ))
    )
      return;
    setSaving(true);
    setError('');
    try {
      await api('/missing-tracks/' + encodeURIComponent(item.id), {
        method: 'PUT',
        body: JSON.stringify({ track_id: track.id }),
      });
      resetSearch();
      onReplaced();
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setSaving(false);
    }
  }

  return (
    <>
      <button
        disabled={disabled}
        onClick={() => {
          setQuery(item.title);
          void search(item.title, 0);
        }}
      >
        {t('sharing.replace')}
      </button>
      {query !== undefined && (
        <SharingDialog title={t('sharing.replace')} busy={saving} onClose={() => resetSearch()}>
          <div>
            <strong>{item.title}</strong>
            <p className="muted">{item.artists.join(' / ')}</p>
          </div>
          <form
            className="sharing-line"
            onSubmit={(event) => {
              event.preventDefault();
              void search(query, 0);
            }}
          >
            <input
              value={query}
              type="search"
              disabled={saving}
              aria-label={t('sharing.searchTrack')}
              placeholder={t('sharing.searchTrack')}
              data-initial-focus
              onChange={(e) => resetSearch(e.target.value)}
              onKeyDown={(event) => {
                if (event.key === 'Escape' && !event.nativeEvent.isComposing) {
                  event.preventDefault();
                  resetSearch();
                }
              }}
            />
            <button className="primary" disabled={saving || searching || !query.trim()}>
              {t('sharing.search')}
            </button>
          </form>
          {error && <p role="alert">{error}</p>}
          {(searching || saving) && (
            <LoadingPlaceholder as="p" role="status">
              {t('common.loading')}
            </LoadingPlaceholder>
          )}
          {result && !result.total && <p>{t('sharing.noMatches')}</p>}
          {result?.items.map((track) => (
            <div className="sharing-line sharing-row" key={track.id}>
              <div>
                <strong>{track.title}</strong>
                <p className="muted tnum">
                  {[track.artists.join(' / '), track.album, time(track.duration_ms / 1000)]
                    .filter(Boolean)
                    .join(' · ')}
                </p>
              </div>
              <button disabled={saving} onClick={() => void replace(track)}>
                {t('sharing.useTrack')}
              </button>
            </div>
          ))}
          {result && result.total > result.limit && (
            <div className="sharing-line">
              <button
                disabled={saving || !result.offset}
                onClick={() => void search(query, result.offset - result.limit)}
              >
                {t('sharing.previous')}
              </button>
              <button
                disabled={saving || result.offset + result.limit >= result.total}
                onClick={() => void search(query, result.offset + result.limit)}
              >
                {t('sharing.next')}
              </button>
            </div>
          )}
        </SharingDialog>
      )}
    </>
  );
}
