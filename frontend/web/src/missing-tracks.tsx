import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, time, listeningTime, type Track, type TrackPage } from './api';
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
  playlistId: string;
  onChanged: () => void;
  revision: number;
}) {
  const { t } = useTranslation();
  const [offset, setOffset] = useState(0);
  const [selected, setSelected] = useState<MissingTrack>();
  const { data, feedback } = useSharingResource<MissingPage>(
    '/missing-tracks?' +
      new URLSearchParams({ playlist_id: playlistId, offset: String(offset), limit: '50' }),
    revision,
  );
  if (!data) return feedback;
  if (!data.total) return null;
  return (
    <section className="management-card sharing-stack" aria-label={t('sharing.missing')}>
      <h3 className="tnum">
        {t('sharing.missing')} · {data.total}
      </h3>
      {data.items.map((item) => (
        <div key={item.id} className="sharing-line sharing-row">
          <div>
            <strong>{item.title}</strong>
            <p className="muted tnum">
              {[
                item.artists.join(' / '),
                item.album,
                time(item.duration_ms / 1000),
                t('sharing.history', {
                  count: item.play_count,
                  duration: listeningTime(item.listened_ms),
                }),
              ]
                .filter(Boolean)
                .join(' · ')}
            </p>
          </div>
          <button onClick={() => setSelected(item)}>{t('sharing.replace')}</button>
        </div>
      ))}
      {(offset > 0 || offset + 50 < data.total) && (
        <div className="sharing-line">
          <button disabled={!offset} onClick={() => setOffset(offset - 50)}>
            {t('sharing.previous')}
          </button>
          <button disabled={offset + 50 >= data.total} onClick={() => setOffset(offset + 50)}>
            {t('sharing.next')}
          </button>
        </div>
      )}
      {selected && (
        <Replacement
          item={selected}
          close={() => setSelected(undefined)}
          onReplaced={() => {
            setSelected(undefined);
            if (data.items.length === 1 && offset > 0) setOffset(offset - 50);
            onChanged();
          }}
        />
      )}
    </section>
  );
}

function Replacement({
  item,
  close,
  onReplaced,
}: {
  item: MissingTrack;
  close: () => void;
  onReplaced: () => void;
}) {
  const { t } = useTranslation();
  const [query, setQuery] = useState('');
  const [result, setResult] = useState<TrackPage>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  async function search(offset: number) {
    setBusy(true);
    setError('');
    try {
      setResult(
        await api<TrackPage>(
          '/tracks?' +
            new URLSearchParams({ q: query.trim(), limit: '20', offset: String(offset) }),
        ),
      );
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }
  async function replace(track: Track) {
    if (
      !window.confirm(
        t('sharing.confirmReplace', {
          title: item.title,
          target: track.title,
          artist: track.artists.join(' / '),
        }),
      )
    )
      return;
    setBusy(true);
    setError('');
    try {
      await api('/missing-tracks/' + encodeURIComponent(item.id), {
        method: 'PUT',
        body: JSON.stringify({ track_id: track.id }),
      });
      onReplaced();
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <SharingDialog title={t('sharing.replace')} busy={busy} onClose={close}>
      <div>
        <strong>{item.title}</strong>
        <p className="muted">{item.artists.join(' / ')}</p>
      </div>
      <form
        className="sharing-line"
        onSubmit={(event) => {
          event.preventDefault();
          if (query.trim()) void search(0);
        }}
      >
        <input
          value={query}
          type="search"
          disabled={busy}
          aria-label={t('sharing.searchTrack')}
          placeholder={t('sharing.searchTrack')}
          data-initial-focus
          onChange={(e) => {
            setQuery(e.target.value);
            setResult(undefined);
          }}
        />
        <button className="primary" disabled={busy || !query.trim()}>
          {t('sharing.search')}
        </button>
      </form>
      {error && <p role="alert">{error}</p>}
      {busy && <p role="status">{t('common.loading')}</p>}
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
          <button disabled={busy} onClick={() => void replace(track)}>
            {t('sharing.useTrack')}
          </button>
        </div>
      ))}
      {result && result.total > result.limit && (
        <div className="sharing-line">
          <button
            disabled={busy || !result.offset}
            onClick={() => void search(result.offset - result.limit)}
          >
            {t('sharing.previous')}
          </button>
          <button
            disabled={busy || result.offset + result.limit >= result.total}
            onClick={() => void search(result.offset + result.limit)}
          >
            {t('sharing.next')}
          </button>
        </div>
      )}
    </SharingDialog>
  );
}
