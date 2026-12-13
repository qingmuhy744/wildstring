import { useContextMenu } from './context-menu';
import { useTranslation } from 'react-i18next';
import type { Playlist } from './api';
import { Icon } from './icons';

export function PlaylistMenu({
  playlist,
  x,
  y,
  following,
  onClose,
  onOpen,
  onEdit,
  onDelete,
  onFollow,
}: {
  playlist: Playlist;
  x: number;
  y: number;
  following: boolean;
  onClose: () => void;
  onOpen: () => void;
  onEdit: () => void;
  onDelete: () => void;
  onFollow: () => void;
}) {
  const { t } = useTranslation();
  const menu = useContextMenu(onClose);
  return (
    <div
      className="playlist-context"
      role="menu"
      aria-label={t('playlistMenu.ariaLabel', { name: playlist.name })}
      ref={menu}
      style={{
        left: Math.max(8, Math.min(x, window.innerWidth - 228)),
        top: Math.max(8, Math.min(y, window.innerHeight - 260)),
      }}
    >
      <strong>{playlist.name}</strong>
      <button role="menuitem" onClick={onOpen}>
        <Icon name="playlist" />
        {t('playlistMenu.open')}
      </button>
      <button role="menuitem" onClick={onFollow}>
        <Icon name="download" />
        {following ? t('playlistMenu.disableAutoDownload') : t('playlistMenu.enableAutoDownload')}
      </button>
      {playlist.kind !== 'favorites' && (
        <>
          <button role="menuitem" onClick={onEdit}>
            <Icon name="edit" />
            {t('playlistMenu.edit')}
          </button>
          <button role="menuitem" className="error" onClick={onDelete}>
            <Icon name="remove" />
            {t('playlistMenu.delete')}
          </button>
        </>
      )}
    </div>
  );
}
