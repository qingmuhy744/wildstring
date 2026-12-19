import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import {
  api,
  ApiError,
  artist,
  time,
  type Track,
  type Artist,
  type Album,
  type Playlist,
  type TrackPage,
  type ArtistPage,
  type AlbumPage,
  type PlaylistPage,
} from './api';
import { DesktopDialog } from './shortcuts';
import type { TrackOperations } from './track-actions';

type Result =
  | { group: 'tracks'; item: Track }
  | { group: 'artists'; item: Artist }
  | { group: 'albums'; item: Album }
  | { group: 'playlists'; item: Playlist };

export function CommandSearch({
  close,
  play,
  next,
  openCollection,
  operations,
}: {
  close: () => void;
  play: (track: Track) => void;
  next: (track: Track) => void;
  openCollection: (result: Exclude<Result, { group: 'tracks' }>) => void;
  operations: TrackOperations;
}) {
  const { t } = useTranslation();
  const [query, setQuery] = useState('');
  const [retry, setRetry] = useState(0);
  const [results, setResults] = useState<Result[] | null>(null);
  const [error, setError] = useState('');
  const [index, setIndex] = useState(0);
  const [focus, setFocus] = useState<'input' | 'row' | 'actions'>('input');
  const term = query.trim();
  useEffect(() => {
    if (!term) return;
    const controller = new AbortController();
    const { signal } = controller;
    const timer = window.setTimeout(async () => {
      const params = '?' + new URLSearchParams({ q: term, limit: '6' });
      try {
        const [tracks, artists, albums, playlists] = await Promise.all([
          api<TrackPage>('/tracks' + params, { signal }),
          api<ArtistPage>('/artists' + params, { signal }),
          api<AlbumPage>('/albums' + params, { signal }),
          api<PlaylistPage>('/playlists' + params, { signal }),
        ]);
        if (!signal.aborted)
          setResults([
            ...tracks.items.map((item) => ({ group: 'tracks' as const, item })),
            ...artists.items.map((item) => ({ group: 'artists' as const, item })),
            ...albums.items.map((item) => ({ group: 'albums' as const, item })),
            ...playlists.items.map((item) => ({ group: 'playlists' as const, item })),
          ]);
      } catch (reason) {
        if (!signal.aborted)
          setError(
            reason instanceof ApiError && reason.status === 403
              ? 'commands.denied'
              : 'commands.failed',
          );
      }
    }, 200);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [term, retry]);
  function choose(row: Result, later = false) {
    if (later && row.group !== 'tracks') return;
    close();
    if (row.group === 'tracks') return later ? next(row.item) : play(row.item);
    openCollection(row);
  }
  const label = t('commands.search');
  return (
    <DesktopDialog title={label} close={close} className="command-search">
      <header>
        <input
          data-initial-focus
          role="combobox"
          aria-expanded={!!results?.length}
          aria-haspopup="grid"
          aria-controls="command-results"
          aria-activedescendant={results?.[index] ? 'match-' + index : undefined}
          aria-label={label}
          value={query}
          placeholder={t('commands.placeholder')}
          maxLength={256}
          onChange={(e) => {
            const value = e.target.value;
            if (value.trim() !== term) {
              setResults(null);
              setError('');
              setIndex(0);
            }
            setQuery(value);
          }}
          onKeyDown={(e) => {
            if (
              e.nativeEvent.isComposing ||
              e.keyCode === 229 ||
              e.defaultPrevented ||
              !results?.length
            )
              return;
            if (e.key === 'Tab' && !e.shiftKey && !e.ctrlKey && !e.metaKey && !e.altKey) {
              e.preventDefault();
              document
                .querySelector<HTMLButtonElement>('#match-' + index + ' .command-open')
                ?.focus();
            }
            if (e.key === 'Enter') {
              e.preventDefault();
              choose(results[index], e.shiftKey);
            }
            if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
              e.preventDefault();
              const i =
                (index + (e.key === 'ArrowDown' ? 1 : -1) + results.length) % results.length;
              setIndex(i);
              document.getElementById('match-' + i)?.scrollIntoView({ block: 'nearest' });
            }
          }}
        />
        <button onClick={close} aria-label={t('common.close')}>
          <kbd>Esc</kbd>
        </button>
      </header>
      {term &&
        (error ? (
          <div role="alert">
            {t(error)}
            {error !== 'commands.denied' && (
              <button
                onClick={() => {
                  document.querySelector<HTMLInputElement>('.command-search input')?.focus();
                  setError('');
                  setRetry((n) => n + 1);
                }}
              >
                {t('library.retryLoad')}
              </button>
            )}
          </div>
        ) : !results ? (
          <p role="status">{t('common.loading')}</p>
        ) : !results.length ? (
          <p role="status">{t('commands.empty')}</p>
        ) : null)}
      <div
        id="command-results"
        role="grid"
        aria-label={label}
        onFocus={(event) => setFocus(event.target.closest('.command-actions') ? 'actions' : 'row')}
        onBlur={() => setFocus('input')}
      >
        {results?.map((row, i) => {
          const track = row.group === 'tracks' ? row.item : null;
          const title = 'title' in row.item ? row.item.title : row.item.name;
          const detail = track
            ? artist(track)
            : row.group === 'albums'
              ? row.item.artists.join(' / ')
              : 'track_count' in row.item
                ? t('library.playlistCardCount', { count: row.item.track_count })
                : '';
          return (
            <div role="rowgroup" key={row.group + row.item.id}>
              {row.group !== results[i - 1]?.group && (
                <div role="row">
                  <h3 role="columnheader">
                    {t(row.group === 'tracks' ? 'commands.tracks' : 'views.' + row.group)}
                  </h3>
                </div>
              )}
              <div
                role="row"
                className="command-result"
                aria-selected={i === index}
                id={'match-' + i}
                onFocus={() => setIndex(i)}
                onKeyDown={(e) => {
                  if (!track || e.altKey || e.ctrlKey || e.metaKey) return;
                  if (e.key === 'Enter' && e.shiftKey && e.target instanceof HTMLButtonElement) {
                    e.preventDefault();
                    choose(row, true);
                    return;
                  }
                  if (e.key !== 'ArrowLeft' && e.key !== 'ArrowRight') return;
                  e.preventDefault();
                  const actions = Array.from(
                    e.currentTarget.querySelectorAll<HTMLElement>('button, select:enabled'),
                  );
                  const start = actions.findIndex((action) => action === e.target);
                  actions[start + (e.key === 'ArrowRight' ? 1 : -1)]?.focus();
                }}
              >
                <div role="gridcell">
                  <button className="command-open" onClick={() => choose(row)}>
                    <strong>{title}</strong>
                    <small>{detail}</small>
                  </button>
                </div>
                {track && (
                  <div role="gridcell" className="command-actions">
                    <span>{time(track.duration_ms / 1000)}</span>
                    <button tabIndex={-1} onClick={() => choose(row, true)}>
                      {t('trackActions.playNext')}
                    </button>
                    <select
                      tabIndex={-1}
                      aria-label={t('trackActions.addToPlaylistAria', { title })}
                      value=""
                      disabled={!operations.playlists.length}
                      onChange={(e) => {
                        const list = operations.playlists.find((p) => p.id === e.target.value);
                        if (list) {
                          close();
                          void operations.onAdd(track, list);
                        }
                      }}
                    >
                      <option value="">
                        {t(
                          operations.playlists.length
                            ? 'trackActions.addToPlaylist'
                            : 'trackActions.noPlaylists',
                        )}
                      </option>
                      {operations.playlists.map((p) => (
                        <option key={p.id} value={p.id}>
                          {p.name}
                        </option>
                      ))}
                    </select>
                  </div>
                )}
              </div>
            </div>
          );
        })}
      </div>
      {results?.[index] && (
        <footer>
          {focus === 'input' && (
            <>
              <kbd>↑ ↓</kbd>
              {t('commands.select')}
              <kbd>Tab</kbd>
              {t('commands.focusResult')}
            </>
          )}
          {focus !== 'input' && results[index].group === 'tracks' && (
            <>
              <kbd>← →</kbd>
              {t('trackActions.moreOperations')}
            </>
          )}
          {focus !== 'actions' && (
            <>
              <kbd>Enter</kbd>
              {t('commands.open')}
            </>
          )}
          {focus !== 'actions' && results[index].group === 'tracks' && (
            <>
              <kbd>Shift + Enter</kbd>
              {t('trackActions.playNext')}
            </>
          )}
        </footer>
      )}
    </DesktopDialog>
  );
}
