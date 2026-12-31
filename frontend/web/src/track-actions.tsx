import { ControlRow } from './ui/controls';
import { useTranslation } from 'react-i18next';
import { hasSplitTracks, trackUnavailableReason, type Playlist, type Track } from './api';
import { FavoriteButton, type Favorites } from './favorites';
import type { Player } from './player';
import { Icon } from './icons';
import { ActionPopover, Button } from './ui';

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
  onSplit: (track: Track) => void;
  canSplit: (track: Track) => boolean;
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
  const Action = hide ? 'button' : Button;
  return (
    <>
      <Action
        disabled={unavailable}
        onClick={() => {
          hide?.();
          operations.onChoosePlaylist(tracks);
        }}
      >
        <Icon name="playlist" />
        <span>{t('trackActions.addToPlaylist')}</span>
      </Action>
      <Action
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
      </Action>
      {operations.onRemove && (
        <Action
          disabled={!tracks.length}
          variant={hide ? undefined : 'danger'}
          className="danger-text"
          onClick={() => {
            hide?.();
            operations.onRemove!(tracks);
          }}
        >
          <Icon name="remove" />
          <span>{t('trackActions.removeFromPlaylist')}</span>
        </Action>
      )}
    </>
  );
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
  const multiple = selected && selected.length > 1;
  const title = multiple ? t('order.selected', { count: selected.length }) : track.title;
  return (
    <ControlRow size="sm" className="track-actions">
      <FavoriteButton track={track} favorites={operations.favorites} />
      <ActionPopover
        label={t('trackActions.operationsFor', { title })}
        className="track-popover"
        trigger={
          <button
            className="icon-button track-more"
            aria-label={t('trackActions.trackOperations', { title: track.title })}
            data-help={t('trackActions.moreOperations')}
          >
            <Icon name="more" />
          </button>
        }
      >
        {(hide) => (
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
                {operations.canSplit(track) && (
                  <button
                    onClick={() => {
                      hide();
                      operations.onSplit(track);
                    }}
                  >
                    <Icon name={hasSplitTracks(track) ? 'undo' : 'split'} />
                    <span>{t(hasSplitTracks(track) ? 'trackSplit.undo' : 'trackSplit.title')}</span>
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
      </ActionPopover>
    </ControlRow>
  );
}
