import { Icon } from './icons';
import { LoadingPlaceholder } from './ui/feedback';
import { Button, ControlRow, Input, Select } from './ui/controls';
import { useEffect, useRef, useState } from 'react';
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

type Group = Result['group'];
const sources: Group[] = ['tracks', 'artists', 'albums', 'playlists'];

async function searchGroup(group: Group, params: string, signal: AbortSignal): Promise<Result[]> {
  const path = '/' + group + params;
  switch (group) {
    case 'tracks':
      return (await api<TrackPage>(path, { signal })).items.map((item) => ({ group, item }));
    case 'artists':
      return (await api<ArtistPage>(path, { signal })).items.map((item) => ({ group, item }));
    case 'albums':
      return (await api<AlbumPage>(path, { signal })).items.map((item) => ({ group, item }));
    case 'playlists':
      return (await api<PlaylistPage>(path, { signal })).items.map((item) => ({ group, item }));
  }
}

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
  const [groups, setGroups] = useState<
    Partial<Record<Group, Result[] | 'commands.failed' | 'commands.denied'>>
  >({});
  const [selected, select] = useState<Result>();
  const [focus, setFocus] = useState<'input' | 'row' | 'actions'>('input');
  const pending = useRef<'open' | 'next' | null>(null);
  const term = query.trim();
  const results = sources.flatMap((key) => {
    const rows = groups[key];
    return Array.isArray(rows) ? rows : [];
  });
  // A slower group can arrive above a result already chosen with the keyboard.
  const index = selected ? Math.max(0, results.indexOf(selected)) : 0;
  const loading = sources.some((key) => !groups[key]);
  const errors = Object.values(groups).filter((response) => typeof response === 'string');
  useEffect(() => {
    if (!term) return;
    const controller = new AbortController();
    const { signal } = controller;
    const timer = window.setTimeout(() => {
      const params = '?' + new URLSearchParams({ q: term, limit: '6' });
      for (const group of sources) {
        if (groups[group]) continue;
        searchGroup(group, params, signal).then(
          (rows) => {
            if (!signal.aborted) setGroups((prev) => ({ ...prev, [group]: rows }));
          },
          (reason) => {
            if (signal.aborted) return;
            const error =
              reason instanceof ApiError && reason.status === 403
                ? 'commands.denied'
                : 'commands.failed';
            setGroups((prev) => ({ ...prev, [group]: error }));
          },
        );
      }
    }, 200);
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [term, retry]);
  useEffect(() => {
    if (!pending.current) return;
    const later = pending.current === 'next';
    const row = results[0];
    if (row && (!later || row.group === 'tracks')) choose(row, later);
    else if (!loading || (later && groups.tracks)) pending.current = null;
  }, [groups]);
  function dismiss() {
    pending.current = null;
    close();
  }
  function choose(row: Result, later = false) {
    if (later && row.group !== 'tracks') return;
    dismiss();
    if (row.group === 'tracks') return later ? next(row.item) : play(row.item);
    openCollection(row);
  }
  const label = t('commands.search');
  return (
    <DesktopDialog hideTitle title={label} close={dismiss} className="command-search">
      <header>
        <Input
          data-initial-focus
          role="combobox"
          aria-expanded={!!results.length}
          aria-haspopup="grid"
          aria-controls="command-results"
          aria-activedescendant={results[index] ? 'match-' + index : undefined}
          aria-label={label}
          value={query}
          placeholder={t('commands.placeholder')}
          maxLength={256}
          onCompositionStart={() => {
            pending.current = null;
          }}
          onChange={(e) => {
            pending.current = null;
            const value = e.target.value;
            if (value.trim() !== term) {
              setGroups({});
              select(undefined);
            }
            setQuery(value);
          }}
          onKeyDown={(e) => {
            if (e.nativeEvent.isComposing || e.keyCode === 229 || e.key === 'Escape') {
              pending.current = null;
              return;
            }
            if (e.defaultPrevented) return;
            if (e.key === 'Enter') {
              e.preventDefault();
              if (e.shiftKey && !groups.tracks && term) pending.current = 'next';
              else if (results.length) choose(results[index], e.shiftKey);
              else if (term && loading) pending.current = 'open';
              return;
            }
            if (!results.length) return;
            if (e.key === 'Tab' && !e.shiftKey && !e.ctrlKey && !e.metaKey && !e.altKey) {
              e.preventDefault();
              document
                .querySelector<HTMLButtonElement>('#match-' + index + ' .command-open')
                ?.focus();
            }
            if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
              e.preventDefault();
              const i =
                (index + (e.key === 'ArrowDown' ? 1 : -1) + results.length) % results.length;
              select(results[i]);
              document.getElementById('match-' + i)?.scrollIntoView({ block: 'nearest' });
            }
          }}
        />
        <Button iconOnly variant="ghost" aria-label={t('common.close')} onClick={dismiss}>
          <Icon name="close" />
        </Button>
      </header>
      {errors.length > 0 && (
        <div role="alert">
          {t(errors[0])}
          {errors.includes('commands.failed') && (
            <button
              onClick={() => {
                document.querySelector<HTMLInputElement>('.command-search input')?.focus();
                setGroups((prev) => {
                  const keep = { ...prev };
                  for (const group of sources)
                    if (keep[group] === 'commands.failed') delete keep[group];
                  return keep;
                });
                setRetry((n) => n + 1);
              }}
            >
              {t('library.retryLoad')}
            </button>
          )}
        </div>
      )}
      {term &&
        !results.length &&
        !errors.length &&
        (loading ? (
          <LoadingPlaceholder as="p" role="status">
            {t('common.loading')}
          </LoadingPlaceholder>
        ) : (
          <p role="status">{t('commands.empty')}</p>
        ))}
      <div
        id="command-results"
        role="grid"
        aria-label={label}
        onFocus={(event) => setFocus(event.target.closest('.command-actions') ? 'actions' : 'row')}
        onBlur={() => setFocus('input')}
      >
        {results.map((row, i) => {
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
                onFocus={() => select(results[i])}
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
                    e.currentTarget.querySelectorAll<HTMLElement>('button:enabled'),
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
                  <ControlRow size="sm" role="gridcell" className="command-actions">
                    <span>{time(track.duration_ms / 1000)}</span>
                    <button tabIndex={-1} onClick={() => choose(row, true)}>
                      {t('trackActions.playNext')}
                    </button>
                    <Select
                      tabIndex={-1}
                      aria-label={t('trackActions.addToPlaylistAria', { title })}
                      value=""
                      disabled={!operations.playlists.length}
                      onValueChange={(selectedValue) => {
                        const list = operations.playlists.find((p) => p.id === selectedValue);
                        if (list) {
                          dismiss();
                          void operations.onAdd(track, list);
                        }
                      }}
                      items={[
                        {
                          value: '',
                          label: t(
                            operations.playlists.length
                              ? 'trackActions.addToPlaylist'
                              : 'trackActions.noPlaylists',
                          ),
                        },
                        ...operations.playlists.map((p) => ({ value: p.id, label: p.name })),
                      ]}
                    />
                  </ControlRow>
                )}
              </div>
            </div>
          );
        })}
      </div>
      {results[index] && (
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
