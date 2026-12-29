import { useId, useLayoutEffect, useRef, useState, type MouseEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { trackUnavailableReason, type Playlist, type Track } from './api';
import { FavoriteButton, type Favorites } from './favorites';
import type { Player } from './player';
import { Icon } from './icons';

export interface TrackOperations {
  favorites: Favorites;
  playlists: Playlist[];
  onAdd: (track: Track, playlist: Playlist) => Promise<void>;
  onChoosePlaylist: (tracks: Track[]) => void;
  onOpenAlbum?: (track: Track) => void;
  onAsk?: (track: Track) => void;
  onTrackInfo?: (track: Track) => void;
  canEditTrack: (track: Track) => boolean;
  canManageTrack: (track: Track) => boolean;
  onEdit?: (track: Track) => void;
  onRefresh?: (track: Track) => void;
  onDownload: (tracks: Track[]) => void;
  onRemove?: (tracks: Track[]) => void;
  onMove?: (track: Track, direction: -1 | 1) => void;
  onFileInfo?: (track: Track) => void;
}
export function TrackBatchActions({
  tracks,
  operations,
  hide,
}: {
  tracks: Track[];
  operations: TrackOperations;
  hide?: () => void;
}) {
  const { t } = useTranslation();
  const unavailable = !tracks.length || tracks.some(trackUnavailableReason);
  return (
    <>
      <button
        disabled={unavailable}
        onClick={() => {
          hide?.();
          operations.onChoosePlaylist(tracks);
        }}
      >
        <Icon name="playlist" />
        <span>{t('trackActions.addToPlaylist')}</span>
      </button>
      <button
        disabled={unavailable}
        onClick={() => {
          hide?.();
          operations.onDownload(tracks);
        }}
      >
        <Icon name="download" />
        <span>
          {t(hide && tracks.length === 1 ? 'trackActions.saveOffline' : 'library.downloadSelected')}
        </span>
      </button>
      {operations.onRemove && (
        <button
          disabled={!tracks.length}
          className="danger-text"
          onClick={() => {
            hide?.();
            operations.onRemove!(tracks);
          }}
        >
          <Icon name="remove" />
          <span>{t('trackActions.removeFromPlaylist')}</span>
        </button>
      )}
    </>
  );
}

function placeMenu(panel: HTMLElement, x: number, y: number) {
  const { width, height } = panel.getBoundingClientRect();
  panel.style.left = `${Math.max(12, Math.min(innerWidth - width - 12, x))}px`;
  panel.style.top = `${Math.max(12, Math.min(innerHeight - height - 12, y))}px`;
}

export function openTrackContextMenu(event: MouseEvent<HTMLElement>) {
  if (
    (event.target instanceof Element &&
      event.target.closest('input,select,textarea,[contenteditable],.track-popover')) ||
    window.getSelection()?.toString()
  )
    return;
  const panel = event.currentTarget.querySelector<HTMLElement>('.track-popover');
  if (!panel) return;
  event.preventDefault();
  event.currentTarget.querySelector<HTMLElement>('.track-more')?.focus({ preventScroll: true });
  panel.showPopover();
  placeMenu(panel, event.clientX, event.clientY);
}

export function TrackActions({
  selected,
  track,
  player,
  operations,
  onNotice,
}: {
  selected?: Track[];
  track: Track;
  player: Player;
  operations: TrackOperations;
  onNotice: (message: string) => void;
}) {
  const { t } = useTranslation();
  const id = useId(),
    panel = useRef<HTMLDivElement>(null);
  const [open, setOpen] = useState(false);
  const trigger = useRef<HTMLButtonElement>(null);
  const multiple = selected && selected.length > 1;
  const title = multiple ? t('order.selected', { count: selected.length }) : track.title;
  useLayoutEffect(() => {
    const node = panel.current;
    if (!open || !node) return;
    // Both entry points set the anchor before lazy menu contents are measured.
    placeMenu(node, parseFloat(node.style.left), parseFloat(node.style.top));
    node.querySelector<HTMLButtonElement>('button:enabled')?.focus({ preventScroll: true });
    const close = (event: Event) => {
      if (!panel.current?.contains(event.target as Node)) hide();
    };
    window.addEventListener('scroll', close, true);
    window.addEventListener('resize', close);
    return () => {
      window.removeEventListener('scroll', close, true);
      window.removeEventListener('resize', close);
    };
  }, [open]);
  function hide() {
    panel.current?.hidePopover();
    trigger.current?.focus({ preventScroll: true });
  }
  return (
    <div className="track-actions">
      <FavoriteButton track={track} favorites={operations.favorites} />
      <button
        ref={trigger}
        className="icon-button track-more"
        popoverTarget={id}
        aria-label={t('trackActions.trackOperations', { title: track.title })}
        data-help={t('trackActions.moreOperations')}
        onClick={(event) => {
          const box = event.currentTarget.getBoundingClientRect();
          if (panel.current) placeMenu(panel.current, box.right - 240, box.bottom + 8);
        }}
      >
        <Icon name="more" />
      </button>
      <div
        id={id}
        ref={panel}
        popover="auto"
        onBeforeToggle={(event) => setOpen(event.newState === 'open')}
        className="track-popover"
        role="group"
        aria-label={t('trackActions.operationsFor', { title })}
      >
        {open && (
          <>
            <p className="ellipsis">{title}</p>
            {!multiple && (
              <>
                {operations.onOpenAlbum && track.album_id && (
                  <button
                    onClick={() => {
                      operations.onOpenAlbum!(track);
                      hide();
                    }}
                  >
                    <Icon name="album" />
                    <span>{t('trackActions.viewAlbum')}</span>
                    <Icon name="chevron" className="menu-chevron" />
                  </button>
                )}
                {operations.onAsk && (
                  <button
                    onClick={() => {
                      hide();
                      operations.onAsk?.(track);
                    }}
                  >
                    <Icon name="assistant" />
                    <span>{t('companion.ask')}</span>
                  </button>
                )}
                {operations.onTrackInfo && (
                  <button
                    onClick={() => {
                      hide();
                      operations.onTrackInfo?.(track);
                    }}
                  >
                    <Icon name="info" />
                    <span>{t('trackInfo.title')}</span>
                  </button>
                )}
                {operations.onEdit && operations.canEditTrack(track) && (
                  <button
                    onClick={() => {
                      operations.onEdit!(track);
                      hide();
                    }}
                  >
                    <Icon name="edit" />
                    <span>{t('trackActions.editTrack')}</span>
                  </button>
                )}
                {operations.onRefresh && operations.canManageTrack(track) && (
                  <button
                    onClick={() => {
                      operations.onRefresh!(track);
                      hide();
                    }}
                  >
                    <Icon name="refresh" />
                    <span>{t('trackActions.refreshMetadata')}</span>
                  </button>
                )}
                {operations.onFileInfo && (
                  <button
                    onClick={() => {
                      operations.onFileInfo!(track);
                      hide();
                    }}
                  >
                    <Icon name="info" />
                    <span>{t('trackActions.fileInfo')}</span>
                  </button>
                )}
                <button
                  onClick={() => {
                    if (player.playNext(track))
                      onNotice(t('trackActions.playNextNotice', { title: track.title }));
                    else onNotice(t('trackActions.queueFull'));
                    hide();
                  }}
                >
                  <Icon name="next" />
                  <span>{t('trackActions.playNext')}</span>
                </button>
                <button
                  aria-label={t('trackActions.addToQueueAria', { title: track.title })}
                  onClick={() => {
                    if (player.enqueue(track))
                      onNotice(t('trackActions.enqueuedNotice', { title: track.title }));
                    else onNotice(t('trackActions.queueFull'));
                    hide();
                  }}
                >
                  <Icon name="queue" />
                  <span>{t('trackActions.addToQueue')}</span>
                </button>
                {operations.onMove && (
                  <div className="playlist-move">
                    <button
                      onClick={() => {
                        operations.onMove!(track, -1);
                        hide();
                      }}
                    >
                      <Icon name="up" />
                      <span>{t('trackActions.moveUp')}</span>
                    </button>
                    <button
                      onClick={() => {
                        operations.onMove!(track, 1);
                        hide();
                      }}
                    >
                      <Icon name="down" />
                      <span>{t('trackActions.moveDown')}</span>
                    </button>
                  </div>
                )}
              </>
            )}
            <TrackBatchActions
              tracks={multiple ? selected : [track]}
              operations={operations}
              hide={hide}
            />
          </>
        )}
      </div>
    </div>
  );
}
