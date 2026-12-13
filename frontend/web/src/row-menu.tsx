import { useEffect, useRef, useState, type ReactNode } from 'react';
import { Menu } from '@base-ui/react/menu';
import { useTranslation } from 'react-i18next';
import { Icon } from './icons';

type Action = {
  label: string;
  icon: Parameters<typeof Icon>[0]['name'];
  run: () => void;
  danger?: boolean;
  disabled?: boolean;
};

/** One compact menu for pointer, touch and keyboard users. */
export function RowMenu({
  label,
  actions,
  children,
  className = '',
  disabled = false,
}: {
  label: string;
  actions: Action[];
  children: ReactNode;
  className?: string;
  disabled?: boolean;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const [anchor, setAnchor] = useState<DOMRect>();
  const menu = useRef<HTMLDivElement>(null),
    trigger = useRef<HTMLButtonElement>(null),
    opener = useRef<HTMLElement | null>(null),
    timer = useRef<ReturnType<typeof setTimeout> | null>(null),
    origin = useRef({ x: 0, y: 0 }),
    held = useRef(false);
  const cancelHold = () => {
    if (timer.current) clearTimeout(timer.current);
    timer.current = null;
  };
  useEffect(() => cancelHold, []);

  useEffect(() => {
    if (!open) return;
    const outside = (event: Event) => {
      if (!menu.current?.contains(event.target as Node)) setOpen(false);
    };
    window.addEventListener('wheel', outside);
    window.addEventListener('touchmove', outside);
    return () => {
      window.removeEventListener('wheel', outside);
      window.removeEventListener('touchmove', outside);
    };
  }, [open]);
  function openMenu(point: { x: number; y: number }, from: HTMLElement | null) {
    opener.current = from;
    // Keep a virtual pointer anchor inside the collision padding even at viewport edges.
    setAnchor(
      new DOMRect(
        Math.max(8, Math.min(point.x, innerWidth - 8)),
        Math.max(12, Math.min(point.y, innerHeight - 12)),
        0,
        0,
      ),
    );
    setOpen(true);
  }
  return (
    <div
      className={`row-with-menu ${className}`}
      onContextMenu={(event) => {
        if (disabled || menu.current?.contains(event.target as Node)) return;
        event.preventDefault();
        const focused = document.activeElement;
        openMenu(
          { x: event.clientX, y: event.clientY },
          focused instanceof HTMLElement && event.currentTarget.contains(focused)
            ? focused
            : trigger.current,
        );
      }}
      onPointerDown={(event) => {
        if (
          disabled ||
          event.pointerType === 'mouse' ||
          menu.current?.contains(event.target as Node)
        )
          return;
        cancelHold();
        held.current = false;
        origin.current = { x: event.clientX, y: event.clientY };
        timer.current = setTimeout(() => {
          held.current = true;
          openMenu(origin.current, trigger.current);
        }, 500);
      }}
      onPointerMove={(event) => {
        if (Math.hypot(event.clientX - origin.current.x, event.clientY - origin.current.y) > 10)
          cancelHold();
      }}
      onPointerUp={cancelHold}
      onPointerCancel={cancelHold}
      onClickCapture={(event) => {
        if (held.current) {
          held.current = false;
          event.preventDefault();
          event.stopPropagation();
        }
      }}
    >
      {children}
      <Menu.Root
        modal={false}
        open={open}
        onOpenChange={(next, { reason }) => {
          if (reason === 'outside-press' || reason === 'focus-out') opener.current = null;
          if (next) {
            setAnchor(undefined);
            opener.current = trigger.current;
          }
          setOpen(next);
        }}
      >
        <Menu.Trigger
          ref={trigger}
          className="row-menu-trigger icon-button"
          aria-label={t('common.moreActions', { label })}
          disabled={disabled}
        >
          <Icon name="more" />
        </Menu.Trigger>
        <Menu.Portal>
          <Menu.Positioner
            className="menu-positioner"
            anchor={anchor ? { getBoundingClientRect: () => anchor } : undefined}
            align={anchor ? 'start' : 'end'}
            sideOffset={anchor ? 0 : 4}
            collisionPadding={8}
          >
            <Menu.Popup
              ref={menu}
              onKeyDownCapture={(event) => {
                if (event.key === 'Tab') {
                  // Let native Tab continue from the row instead of the portal.
                  trigger.current?.focus({ preventScroll: true });
                  opener.current = null;
                  setOpen(false);
                }
              }}
              onFocus={(event) => {
                if (event.target === event.currentTarget)
                  event.currentTarget
                    .querySelector<HTMLButtonElement>('button:not(:disabled)')
                    ?.focus({ preventScroll: true });
              }}
              finalFocus={() => {
                const active = document.activeElement;
                // Base UI treats a callback finalFocus as explicit and bypasses its
                // "focus moved elsewhere" guard; never steal focus if another dialog,
                // menu, or control already owns focus when the exit transition ends.
                if (
                  active &&
                  active !== document.body &&
                  active !== document.documentElement &&
                  !menu.current?.contains(active)
                ) {
                  return false;
                }
                return opener.current ?? false;
              }}
              aria-label={t('common.actions', { label })}
              className="row-action-menu"
            >
              {actions.map((action) => (
                <Menu.Item
                  key={action.label}
                  nativeButton
                  render={<button type="button" />}
                  className={action.danger ? 'destructive' : ''}
                  disabled={action.disabled}
                  onClick={action.run}
                >
                  <Icon name={action.icon} />
                  {action.label}
                </Menu.Item>
              ))}
            </Menu.Popup>
          </Menu.Positioner>
        </Menu.Portal>
      </Menu.Root>
    </div>
  );
}
