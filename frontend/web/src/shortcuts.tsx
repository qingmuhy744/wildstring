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

export const isMac = /Mac|iPhone|iPad|iPod/i.test(navigator.platform || navigator.userAgent);
export const searchKey = isMac ? '⌘ K' : 'Ctrl + K';
export const fineVolumeKey = isMac ? 'Option + ↑ / ↓' : 'Alt + ↑ / ↓';

export interface VolumeShortcutActions {
  adjust: (deltaPercent: number) => void;
  toggleMute: () => void;
}

export function ShortcutHelp({ close }: { close: () => void }) {
  const { t } = useTranslation();
  const columns: { title: string; items: [string, string][] }[][] = [
    [
      {
        title: t('commands.navigationSection'),
        items: [
          [searchKey, 'commands.search'],
          [t('commands.spaceKey'), 'commands.toggle'],
          ['Shift + ← / →', 'commands.seekStep'],
          ['J / K', 'commands.move'],
          ['Enter', 'commands.open'],
          ['Shift + Enter', 'trackActions.playNext'],
          ['Esc', 'common.close'],
          ['?', 'commands.help'],
        ],
      },
    ],
    [
      {
        title: t('commands.globalVolumeSection'),
        items: [
          ['Shift + ↑ / ↓', 'commands.volumeStep'],
          [fineVolumeKey, 'commands.volumeFine'],
          ['M', 'commands.muteToggle'],
        ],
      },
      {
        title: t('commands.volumeSliderSection'),
        items: [
          [t('commands.sliderFineKey'), 'commands.volumeFine'],
          [t('commands.sliderStepKey'), 'commands.volumeStep'],
          [
            t(isMac ? 'commands.sliderLargeKeyMac' : 'commands.sliderLargeKey'),
            'commands.volumeLarge',
          ],
          [
            t(isMac ? 'commands.sliderEdgeKeyMac' : 'commands.sliderEdgeKey'),
            'commands.volumeEdge',
          ],
        ],
      },
    ],
  ];
  return (
    <DesktopDialog title={t('commands.help')} close={close} className="shortcut-help">
      <header>
        <h2 tabIndex={-1} data-initial-focus>
          {t('commands.help')}
        </h2>
        <DialogCloseButton aria-label={t('common.close')} onClick={close} />
      </header>
      <div className="shortcut-help-body">
        {columns.map((column, columnIndex) => (
          <div key={columnIndex} className="shortcut-help-column">
            {column.map((section) => (
              <section key={section.title} className="shortcut-help-group">
                <h3>{section.title}</h3>
                <dl>
                  {section.items.map(([key, label]) => (
                    <div key={`${section.title}:${label}:${key}`}>
                      <dt>{t(label)}</dt>
                      <dd>
                        <kbd>{key}</kbd>
                      </dd>
                    </div>
                  ))}
                </dl>
              </section>
            ))}
          </div>
        ))}
      </div>
    </DesktopDialog>
  );
}

export function useShortcuts(
  root: RefObject<HTMLDivElement | null>,
  open: (panel: 'search' | 'help' | null) => void,
  next: (id: string) => void,
  volume?: VolumeShortcutActions,
) {
  const volumeRef = useRef(volume);
  volumeRef.current = volume;
  useEffect(() => {
    function keydown(e: KeyboardEvent) {
      if (e.defaultPrevented || e.isComposing || e.keyCode === 229) return;
      const key = e.key.toLowerCase();
      if (
        document.querySelector(
          'dialog[open]:not(.shortcut-help):not(.book-reader-layout), .lyrics-editor, .metadata-review',
        )
      )
        return;
      const help = document.querySelector('.shortcut-help[open]');
      const volumeTargetBlocked =
        e.target instanceof Element &&
        !!e.target.closest(
          'input, textarea, select, [contenteditable], [role="slider"], [role="textbox"], [role="combobox"], [role="menu"], [role="menuitem"], [aria-keyshortcuts="ArrowUp ArrowDown"]',
        );
      if (volumeRef.current && !help && !e.ctrlKey && !e.metaKey && !volumeTargetBlocked) {
        if ((e.key === 'ArrowUp' || e.key === 'ArrowDown') && e.shiftKey && !e.altKey) {
          e.preventDefault();
          volumeRef.current.adjust(e.key === 'ArrowUp' ? 5 : -5);
          return;
        }
        if ((e.key === 'ArrowUp' || e.key === 'ArrowDown') && e.altKey && !e.shiftKey) {
          e.preventDefault();
          volumeRef.current.adjust(e.key === 'ArrowUp' ? 1 : -1);
          return;
        }
        if (!e.shiftKey && !e.altKey && key === 'm') {
          e.preventDefault();
          if (!e.repeat) volumeRef.current.toggleMute();
          return;
        }
      }
      if (e.altKey) return;
      if (document.querySelector('.book-reader')) return;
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
      if (key === '?' || key === '？' || (e.shiftKey && e.code === 'Slash')) {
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
