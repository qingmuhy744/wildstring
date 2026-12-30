import { copyTextToClipboard } from './clipboard';
import { CollectionMenu, type MenuAction } from './ui/overlays';
import { useTranslation } from 'react-i18next';
import type { Album } from './api';
import { MUSIC_QUEUE_LIMIT } from './playback-state';

export function AlbumMenu({
  album,
  anchor,
  canManage,
  onClose,
  onOpen,
  onPlay,
  onEdit,
  onNotice,
}: {
  album: Album;
  anchor: HTMLElement | DOMRect;
  canManage: boolean;
  onClose: () => void;
  onOpen: () => void;
  onPlay: () => void;
  onEdit: () => void;
  onNotice: (message: string) => void;
}) {
  const { t } = useTranslation();
  const actions: MenuAction[] = [
    { label: t('albumMenu.open'), icon: 'album', run: onOpen },
    {
      label: t(
        album.track_count > MUSIC_QUEUE_LIMIT ? 'library.playFromStart' : 'albumMenu.playAll',
      ),
      icon: 'play',
      run: onPlay,
    },
  ];
  if (canManage) actions.push({ label: t('albumMenu.edit'), icon: 'edit', run: onEdit });
  actions.push({
    label: t('albumMenu.copyTitle'),
    icon: 'draft',
    run: async () => {
      const copied = await copyTextToClipboard(album.title);
      onNotice(t(copied ? 'common.copied' : 'common.copyFailed'));
    },
  });
  return (
    <CollectionMenu
      label={t('albumMenu.ariaLabel', { title: album.title })}
      title={album.title}
      anchor={anchor}
      actions={actions}
      onClose={onClose}
    />
  );
}
