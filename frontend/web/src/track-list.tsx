import { AnimatePresence, usePresence } from 'motion/react';
import { Fragment, useEffect, useLayoutEffect, useMemo, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { trackUnavailableReason, listeningTime, time, type Track, type TrackPage } from './api';
import { TrackActions, TrackBatchActions, type TrackOperations } from './track-actions';
import { Cover } from './cover';
import { Icon } from './icons';
import type { Player } from './player';
import { AlbumLink } from './album-link';
import { beforeTrackListSizeChange, useTrackListSize } from './track-list-size';
import { PlaybackIndicator } from './playback-indicator';
import { TrackWindow, type TrackBlockMeasurements } from './track-window';
import { Button, ControlRow, openActionContextMenu } from './ui';

export function useTrackSelection(identity: string, page: TrackPage | null) {
  const [ids, setIds] = useState<Set<string> | null>(null);
  const anchor = useRef<string | null>(null);
  const pending = useRef<Set<string> | null>(null);
  const active = ids !== null;
  const tracks = useMemo(
    () => (ids && page ? page.items.filter((item) => ids.has(item.id)) : []),
    [ids, page],
  );
  useEffect(() => {
    setIds(pending.current);
    pending.current = null;
  }, [identity]);
  useEffect(() => {
    if (!active) {
      anchor.current = null;
      return;
    }
    const escape = (event: KeyboardEvent) => {
      if (
        event.key === 'Escape' &&
        !event.defaultPrevented &&
        !document.querySelector(
          'dialog[open], :popover-open, [role="menu"], .collection-menu[open], .queue-panel, .fullscreen-player',
        )
      )
        setIds(null);
    };
    window.addEventListener('keydown', escape);
    return () => window.removeEventListener('keydown', escape);
  }, [active]);
  function toggle(index: number, shift: boolean) {
    if (!page) return;
    const current = page.items[index];
    const start = shift ? page.items.findIndex((item) => item.id === anchor.current) : -1;
    const next = new Set(ids);
    if (start >= 0) {
      for (const track of page.items.slice(Math.min(start, index), Math.max(start, index) + 1))
        next.add(track.id);
    } else {
      anchor.current = current.id;
      if (next.has(current.id)) next.delete(current.id);
      else next.add(current.id);
    }
    setIds(next);
  }
  return {
    ids,
    active,
    tracks,
    toggle,
    setIds,
    restore: (value: Set<string> | null) => {
      pending.current = value;
    },
  };
}

function SelectionBar({
  selection,
  operations,
}: {
  selection: ReturnType<typeof useTrackSelection>;
  operations: TrackOperations;
}) {
  const { t } = useTranslation();
  const [present, remove] = usePresence();
  const bar = useRef<HTMLDivElement>(null);
  // Keep the last selection visible, but inert, until the CSS exit finishes.
  useLayoutEffect(() => {
    if (present) return;
    const exit = bar.current!.getAnimations();
    let cancelled = false;
    void Promise.allSettled(exit.map((a) => a.finished)).then(() => {
      if (!cancelled) remove();
    });
    return () => {
      cancelled = true;
    };
  }, [present, remove]);
  return (
    <ControlRow
      ref={bar}
      size="sm"
      className="track-selection"
      role="group"
      aria-label={t('library.batchActions')}
      inert={!present}
    >
      <span role="status">{t('order.selected', { count: selection.tracks.length })}</span>
      <TrackBatchActions tracks={selection.tracks} operations={operations} />
      <Button
        variant="ghost"
        iconOnly
        aria-label={t('library.cancelSelection')}
        onClick={() => selection.setIds(null)}
      >
        <Icon name="close" />
      </Button>
    </ControlRow>
  );
}

export function TrackList({
  page,
  selection,
  player,
  onNotice,
  revision,
  operations,
  measurements,
  anchorID,
  showStats = false,
  statsSort = 'last_played_at',
  albumArtists,
  groupDiscs = false,
  onTrackDrag,
  onPlay,
  onOpenArtist,
}: {
  page: TrackPage;
  selection: ReturnType<typeof useTrackSelection>;
  player: Player;
  onNotice: (notice: string) => void;
  revision: number;
  operations: TrackOperations;
  measurements: TrackBlockMeasurements;
  anchorID?: string;
  showStats?: boolean;
  statsSort?: string;
  albumArtists?: string[];
  groupDiscs?: boolean;
  onTrackDrag: (track: Track | null) => void;
  onPlay?: (track: TrackPage['items'][number]) => void;
  onOpenArtist?: (name: string, track: Track) => void;
}) {
  const { t } = useTranslation();
  const listSize = useTrackListSize();
  const allSelected = selection.tracks.length === page.items.length;
  const albumTracks = albumArtists !== undefined;
  const root = useRef<HTMLDivElement>(null);
  const anchor = useRef<{ id: string; top: number } | null>(null);
  useLayoutEffect(
    () =>
      beforeTrackListSizeChange(() => {
        const edge = Math.min(
          innerHeight,
          document.querySelector('.player')?.getBoundingClientRect().top ?? innerHeight,
        );
        const rows = Array.from(
          root.current?.querySelectorAll<HTMLElement>('[data-browse-id]') || [],
        );
        // A mostly clipped row may become entirely invisible when shrinking.
        // Prefer the first complete song so the visible reading anchor stays put.
        const row =
          rows.find((row) => {
            const box = row.getBoundingClientRect();
            return box.height > 0 && box.top >= 0 && box.bottom <= edge;
          }) ||
          rows.find((row) => {
            const box = row.getBoundingClientRect();
            return box.height > 0 && box.bottom > 0 && box.top < edge;
          });
        anchor.current = row
          ? { id: row.dataset.browseId!, top: row.getBoundingClientRect().top }
          : null;
      }),
    [],
  );
  useLayoutEffect(() => {
    if (!anchor.current) return;
    const previous = anchor.current;
    anchor.current = null;
    const row = Array.from(
      root.current?.querySelectorAll<HTMLElement>('[data-browse-id]') || [],
    ).find((row) => row.dataset.browseId === previous.id);
    if (row) window.scrollBy(0, row.getBoundingClientRect().top - previous.top);
  }, [listSize]);
  const multiDisc = (page.discs?.length || 0) > 1;
  const boundaries = useMemo(
    () => new Map(groupDiscs && multiDisc ? page.discs?.map((disc) => [disc.offset, disc]) : []),
    [groupDiscs, multiDisc, page.discs],
  );
  const discOffsets = useMemo(() => [...boundaries.keys()], [boundaries]);
  const playTrack = (track: TrackPage['items'][number], index: number) =>
    onPlay ? onPlay(track) : player.start(page.items, index);
  function renderTrack(i: number) {
    const track = page.items[i];
    const selected = selection.ids?.has(track.id);
    const absolute = page.offset + i;
    const disc = boundaries.get(absolute);
    const sameArtist =
      albumArtists &&
      albumArtists.length === track.artists.length &&
      track.artists.every((name, index) => name === albumArtists[index]);
    const rowIndex = absolute + 2 + discOffsets.filter((offset) => offset <= absolute).length;
    return (
      <Fragment key={track.id}>
        {disc && (
          <div
            className="disc-heading"
            role="row"
            aria-label={`Disc ${disc.number}`}
            aria-rowindex={rowIndex - 1}
          >
            <div role="cell" className="disc-heading-content">
              <strong>DISC {String(disc.number).padStart(2, '0')}</strong>
              <small>{t('trackList.discTrackCount', { count: disc.track_count })}</small>
              <span className="disc-rule" />
            </div>
          </div>
        )}
        <div
          className={`track-row ${player.current?.id === track.id ? 'current' : ''} ${trackUnavailableReason(track) ? 'track-unavailable' : ''}`}
          role="row"
          aria-current={player.current?.id === track.id ? 'true' : undefined}
          key={track.id}
          aria-rowindex={rowIndex}
          data-browse-id={track.id}
          aria-selected={selected}
          onContextMenu={openActionContextMenu}
          onMouseDown={(event) => {
            if (event.button === 0 && event.shiftKey) event.preventDefault();
          }}
          onClickCapture={(event) => {
            if (
              event.target instanceof Element &&
              event.target.closest('.track-actions,input,select,textarea,[contenteditable]')
            )
              return;
            if (selection.active || event.ctrlKey || event.metaKey || event.shiftKey) {
              event.preventDefault();
              event.stopPropagation();
              selection.toggle(i, event.shiftKey);
            }
          }}
          draggable={
            !selection.active && operations.playlists.length > 0 && !trackUnavailableReason(track)
          }
          onDragStart={(event) => {
            if (!event.currentTarget.draggable) {
              event.preventDefault();
              return;
            }
            event.dataTransfer.effectAllowed = 'copy';
            event.dataTransfer.setData('application/x-wildstring-track', track.id);
            onTrackDrag(track);
          }}
          onDragEnd={() => onTrackDrag(null)}
          onClick={(event) => {
            if (
              event.target instanceof Element &&
              event.target.closest('button, a, input, select, summary, label')
            )
              return;
            playTrack(track, i);
          }}
        >
          <span role="cell" className="track-number">
            {selection.active ? (
              <input
                type="checkbox"
                aria-label={t('library.selectTrack', { title: track.title })}
                checked={selected}
                onChange={(event) =>
                  selection.toggle(i, (event.nativeEvent as MouseEvent).shiftKey)
                }
              />
            ) : player.current?.id === track.id ? (
              <PlaybackIndicator playing={player.playing} buffering={player.buffering} />
            ) : (
              String(
                albumTracks ? track.track_number || page.offset + i + 1 : page.offset + i + 1,
              ).padStart(2, '0')
            )}
          </span>
          <div role="cell" className="track-identity">
            {!albumTracks && (
              <Cover
                key={`${track.id}-${revision}`}
                trackId={track.id}
                coverId={track.cover_id}
                source={track.cover_url}
                entityId={track.podcast_id}
              />
            )}
            <div className="track-title-group">
              <button
                className="track-title"
                onClick={() => playTrack(track, i)}
                aria-label={
                  selection.active
                    ? t('library.selectTrack', { title: track.title })
                    : t('trackList.playTrackAria', { title: track.title })
                }
              >
                <strong>{track.title}</strong>
                {trackUnavailableReason(track) && (
                  <span className="track-unavailable-label">{trackUnavailableReason(track)}</span>
                )}
              </button>
              <small className="track-artist-row">
                {albumTracks && multiDisc && !groupDiscs && (
                  <span className="disc-chip">Disc {track.disc_number || 1}</span>
                )}
                {sameArtist
                  ? null
                  : track.artists.length
                    ? track.artists.map((name, artistIndex) => (
                        <Fragment key={`${name}-${artistIndex}`}>
                          {artistIndex > 0 && <span aria-hidden="true"> / </span>}
                          {onOpenArtist ? (
                            <button
                              className="track-artist-link"
                              type="button"
                              onClick={(event) => {
                                event.stopPropagation();
                                onOpenArtist(name, track);
                              }}
                            >
                              {name}
                            </button>
                          ) : (
                            name
                          )}
                        </Fragment>
                      ))
                    : t('trackList.unknownArtist')}
                {showStats && (
                  <span className="track-stat">
                    {' '}
                    ·{' '}
                    {statsSort === 'play_count'
                      ? t('trackList.playCount', { count: track.play_count })
                      : statsSort === 'listened_ms'
                        ? t('trackList.listenedTime', { time: listeningTime(track.listened_ms) })
                        : track.last_played_at
                          ? t('trackList.playedAt', {
                              date: new Date(track.last_played_at).toLocaleDateString(),
                            })
                          : t('trackList.neverPlayed')}
                  </span>
                )}
              </small>
            </div>
          </div>
          <span className="album-column ellipsis" role="cell" title={track.album || ''}>
            {operations.onOpenAlbum && track.album_id ? (
              <AlbumLink track={track} onOpen={operations.onOpenAlbum} />
            ) : (
              track.album || t('trackList.unknownAlbum')
            )}
          </span>
          <span className="quality-column" role="cell">
            <span className="format">{track.format.toUpperCase()}</span>
          </span>
          <time role="cell">{time(track.duration_ms / 1000)}</time>
          <span role="cell">
            <TrackActions
              selected={selected ? selection.tracks : undefined}
              track={track}
              player={player}
              operations={operations}
              onNotice={onNotice}
            />
          </span>
        </div>
      </Fragment>
    );
  }
  return (
    <>
      <div
        className={`track-list ${albumTracks ? 'album-tracks' : ''}`}
        data-list-size={listSize}
        ref={root}
        role="table"
        aria-rowcount={page.total + 1 + discOffsets.length}
        aria-label={t('trackList.ariaLabel')}
      >
        <div className="track-header" role="row" aria-rowindex={1}>
          <span role="columnheader">
            {selection.active ? (
              <label>
                <input
                  type="checkbox"
                  checked={allSelected}
                  aria-label={t('library.selectLoaded')}
                  onChange={() =>
                    selection.setIds(new Set(allSelected ? [] : page.items.map((item) => item.id)))
                  }
                />
              </label>
            ) : (
              '#'
            )}
          </span>
          <span role="columnheader">{t('trackList.headerTitleArtist')}</span>
          <span className="album-column" role="columnheader">
            {t('trackList.headerAlbum')}
          </span>
          <span className="quality-column" role="columnheader">
            {t('trackList.headerFormat')}
          </span>
          <span role="columnheader">{t('trackList.headerDuration')}</span>
          <span role="columnheader">
            <span className="sr-only">{t('trackList.headerActions')}</span>
          </span>
        </div>
        <TrackWindow
          page={page}
          discOffsets={discOffsets}
          listSize={listSize}
          measurements={measurements}
          anchorID={anchorID}
          renderTrack={renderTrack}
        />
      </div>
      <AnimatePresence>
        {selection.active && <SelectionBar selection={selection} operations={operations} />}
      </AnimatePresence>
    </>
  );
}
export function Pagination({
  page,
  onOffset,
  unit,
}: {
  page: { total: number; limit: number; offset: number; items: unknown[] };
  onOffset: (offset: number) => void;
  unit: string;
}) {
  const { t } = useTranslation();
  return (
    <div className="pagination">
      <span>
        {t('trackList.paginationRange', {
          start: page.offset + 1,
          end: page.offset + page.items.length,
          total: page.total,
          unit,
        })}
      </span>
      <div>
        <button
          disabled={page.offset === 0}
          onClick={() => onOffset(Math.max(0, page.offset - page.limit))}
        >
          {t('trackList.prevPage')}
        </button>
        <button
          disabled={page.offset + page.items.length >= page.total}
          onClick={() => onOffset(page.offset + page.limit)}
        >
          {t('trackList.nextPage')}
        </button>
      </div>
    </div>
  );
}
