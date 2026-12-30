import { CollectionMenu, type MenuAction } from './ui/overlays';
import { useTranslation } from 'react-i18next';
import type { Playlist } from './api';

export function PlaylistMenu({
  playlist,
  anchor,
  following,
  onClose,
  onOpen,
  onEdit,
  onDelete,
  onFollow,
}: {
  playlist: Playlist;
  anchor: HTMLElement | DOMRect;
  following: boolean;
  onClose: () => void;
  onOpen: () => void;
  onEdit: () => void;
  onDelete: () => void;
  onFollow: () => void;
}) {
  const { t } = useTranslation();
  const actions: MenuAction[] = [
    { label: t('playlistMenu.open'), icon: 'playlist', run: onOpen },
    {
      label: t(following ? 'playlistMenu.disableAutoDownload' : 'playlistMenu.enableAutoDownload'),
      icon: 'download',
      run: onFollow,
    },
  ];
  if (playlist.kind !== 'favorites')
    actions.push(
      { label: t('playlistMenu.edit'), icon: 'edit', run: onEdit },
      { label: t('playlistMenu.delete'), icon: 'remove', danger: true, run: onDelete },
    );
  return (
    <CollectionMenu
      label={t('playlistMenu.ariaLabel', { name: playlist.name })}
      title={playlist.name}
      anchor={anchor}
      actions={actions}
      onClose={onClose}
    />
  );
}
