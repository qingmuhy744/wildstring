import { useEffect, useLayoutEffect, useRef, type ReactNode, type RefObject } from 'react';
import { useTranslation } from 'react-i18next';
import { DialogCloseButton } from './dialog-close';
import './shortcuts.css';

export function DesktopDialog({
  title,
  close,
  children,
  className,
  busy = false,
}: {
  title: string;
  close: () => void;
  children: ReactNode;
  className: string;
  busy?: boolean;
}) {
  const ref = useRef<HTMLDialogElement>(null);
  useLayoutEffect(() => {
    const dialog = ref.current!;
    const trigger = document.activeElement;
    dialog.showModal();
    dialog.querySelector<HTMLElement>('[data-initial-focus]')?.focus();
    return () => {
      dialog.close();
      if (trigger instanceof HTMLElement && trigger.isConnected)
        trigger.focus({ preventScroll: true });
    };
  }, []);
  return (
    <dialog
      ref={ref}
      className={'desktop-dialog ' + className}
      aria-label={title}
      onCancel={(e) => {
        e.preventDefault();
        if (!busy) close();
      }}
      onKeyDown={(e) => {
        if (e.key === 'Escape') e.stopPropagation();
      }}
      onClick={(e) => {
        if (e.target === e.currentTarget && !busy) close();
      }}
    >
      <div className="desktop-content">{children}</div>
    </dialog>
  );
}

export const searchKey = navigator.platform.includes('Mac') ? '⌘ K' : 'Ctrl + K';
export function ShortcutHelp({ close }: { close: () => void }) {
  const { t } = useTranslation();
  return (
    <DesktopDialog title={t('commands.help')} close={close} className="shortcut-help">
      <header>
        <h2 tabIndex={-1} data-initial-focus>
          {t('commands.help')}
        </h2>
        <DialogCloseButton aria-label={t('common.close')} onClick={close} />
      </header>
      <dl>
        {[
          [searchKey, 'commands.search'],
          ['Space', 'commands.toggle'],
          ['J / K', 'commands.move'],
          ['Enter', 'commands.open'],
          ['Shift + Enter', 'trackActions.playNext'],
          ['Esc', 'common.close'],
          ['?', 'commands.help'],
        ].map(([key, label]) => (
          <div key={key}>
            <dt>{t(label)}</dt>
            <dd>
              <kbd>{key}</kbd>
            </dd>
          </div>
        ))}
      </dl>
    </DesktopDialog>
  );
}

export function useShortcuts(
  root: RefObject<HTMLDivElement | null>,
  open: (panel: 'search' | 'help' | null) => void,
  next: (id: string) => void,
) {
  useEffect(() => {
    function keydown(e: KeyboardEvent) {
      if (e.defaultPrevented || e.isComposing || e.keyCode === 229 || e.altKey) return;
      const key = e.key.toLowerCase();
      if (
        document.querySelector(
          'dialog[open]:not(.shortcut-help), .book-reader, .lyrics-editor, .metadata-review',
        )
      )
        return;
      const help = document.querySelector('.shortcut-help[open]');
      if (e.ctrlKey || e.metaKey) {
        if (!help && (key === 'k' || e.code === 'KeyK') && !e.shiftKey) {
          e.preventDefault();
          open('search');
        }
        return;
      }
      if (
        e.target instanceof Element &&
        e.target.closest(
          'input,textarea,select,[contenteditable],button,a,[role="slider"],[role="menuitem"],summary',
        )
      )
        return;
      if (key === '?') {
        e.preventDefault();
        if (!e.repeat) open(help ? null : 'help');
        return;
      }
      if (help || (e.shiftKey && key !== 'enter')) return;
      if (key === ' ') {
        // The transport owns output routing, including cast and book playback.
        const toggle = document.querySelector<HTMLButtonElement>(
          '.player .play-button:not(:disabled)',
        );
        if (toggle) {
          e.preventDefault();
          if (!e.repeat) toggle.click();
        }
        return;
      }
      const list = root.current;
      if (
        !list ||
        list.closest('[inert]') ||
        !['j', 'k', 'enter'].includes(key) ||
        document.querySelector('.queue-panel, [role="menu"]')
      )
        return;
      const rows = Array.from(list.querySelectorAll<HTMLElement>('[data-browse-id]'));
      if (!rows.length) return;
      const selected = list.querySelector<HTMLElement>('[data-key-selected]');
      if (key === 'enter') {
        if (!selected || list !== document.activeElement) return;
        e.preventDefault();
        if (e.repeat) return;
        if (e.shiftKey) {
          if (selected.matches('.track-row')) next(selected.dataset.browseId!);
        } else (selected.querySelector<HTMLElement>('.album-card-main') ?? selected).click();
        return;
      }
      e.preventDefault();
      const index = selected ? rows.indexOf(selected) : -1;
      const row =
        rows[
          index < 0 ? 0 : Math.max(0, Math.min(rows.length - 1, index + (key === 'j' ? 1 : -1)))
        ];
      selected?.removeAttribute('data-key-selected');
      row.dataset.keySelected = '';
      list.focus({ preventScroll: true });
      row.scrollIntoView({ block: 'nearest' });
    }
    window.addEventListener('keydown', keydown);
    return () => window.removeEventListener('keydown', keydown);
  }, [root, open, next]);
}
