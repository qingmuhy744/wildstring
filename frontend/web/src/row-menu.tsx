import { useEffect, useLayoutEffect, useRef, useState, type ReactNode } from 'react';
import { createPortal } from 'react-dom';
import { useTranslation } from 'react-i18next';
import { Icon } from './icons';

const menuOpened = 'wildstring:row-menu-opened';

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
  const [position, setPosition] = useState<{ x: number; y: number; alignRight?: boolean } | null>(
    null,
  );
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

  function openMenu(next: NonNullable<typeof position>, from: HTMLElement | null) {
    document.dispatchEvent(new CustomEvent(menuOpened, { detail: trigger.current }));
    opener.current = from;
    setPosition(next);
  }

  useLayoutEffect(() => {
    const element = menu.current;
    if (!position || !element) return;
    const place = () => {
      const { width, height } = element.getBoundingClientRect();
      const left = position.x - (position.alignRight ? width : 0);
      element.style.left = `${Math.max(8, Math.min(left, window.innerWidth - width - 8))}px`;
      element.style.top = `${Math.max(8, Math.min(position.y, window.innerHeight - height - 8))}px`;
    };
    place();
    element
      .querySelector<HTMLButtonElement>('button:not(:disabled)')
      ?.focus({ preventScroll: true });
    const resizeObserver = new ResizeObserver(place);
    resizeObserver.observe(element);
    return () => resizeObserver.disconnect();
  }, [position]);

  useEffect(() => {
    if (!position) return;
    const close = () => setPosition(null);
    const isInsideMenu = (target: EventTarget | null) =>
      target instanceof Node && menu.current?.contains(target);
    const outside = (event: PointerEvent) => {
      if (!isInsideMenu(event.target) && !trigger.current?.contains(event.target as Node)) close();
    };
    const scrollOutside = (event: Event) => {
      if (!isInsideMenu(event.target)) close();
    };
    const otherMenuOpened = (event: Event) => {
      if ((event as CustomEvent).detail !== trigger.current) close();
    };
    const keyboard = (event: KeyboardEvent) => {
      if (event.key === 'Escape') {
        event.preventDefault();
        opener.current?.focus({ preventScroll: true });
        close();
      } else if (event.key === 'Tab') {
        // Let the browser continue sequential focus from the opener in the page.
        opener.current?.focus({ preventScroll: true });
        close();
      } else if (['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(event.key)) {
        event.preventDefault();
        const buttons = [
          ...(menu.current?.querySelectorAll<HTMLButtonElement>('button:not(:disabled)') || []),
        ];
        const index = buttons.indexOf(document.activeElement as HTMLButtonElement);
        const next =
          event.key === 'Home'
            ? 0
            : event.key === 'End'
              ? buttons.length - 1
              : (index + (event.key === 'ArrowDown' ? 1 : -1) + buttons.length) % buttons.length;
        buttons[next]?.focus();
      }
    };
    document.addEventListener('pointerdown', outside);
    document.addEventListener('keydown', keyboard);
    document.addEventListener(menuOpened, otherMenuOpened);
    window.addEventListener('resize', close);
    window.addEventListener('wheel', scrollOutside, { passive: true });
    window.addEventListener('touchmove', scrollOutside, { passive: true });
    return () => {
      document.removeEventListener('pointerdown', outside);
      document.removeEventListener('keydown', keyboard);
      document.removeEventListener(menuOpened, otherMenuOpened);
      window.removeEventListener('resize', close);
      window.removeEventListener('wheel', scrollOutside);
      window.removeEventListener('touchmove', scrollOutside);
    };
  }, [position]);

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
      <button
        ref={trigger}
        type="button"
        className="row-menu-trigger icon-button"
        aria-label={t('common.moreActions', { label })}
        aria-haspopup="menu"
        aria-expanded={!!position}
        disabled={disabled}
        onClick={(event) => {
          const rect = event.currentTarget.getBoundingClientRect();
          if (position) {
            opener.current?.focus({ preventScroll: true });
            setPosition(null);
          } else {
            openMenu({ x: rect.right, y: rect.bottom + 4, alignRight: true }, event.currentTarget);
          }
        }}
      >
        <Icon name="more" />
      </button>
      {position &&
        createPortal(
          <div
            ref={menu}
            role="menu"
            aria-label={t('common.actions', { label })}
            className="row-action-menu"
          >
            {actions.map((action) => (
              <button
                key={action.label}
                type="button"
                role="menuitem"
                tabIndex={-1}
                className={action.danger ? 'destructive' : ''}
                disabled={action.disabled}
                onClick={() => {
                  opener.current?.focus({ preventScroll: true });
                  setPosition(null);
                  action.run();
                }}
              >
                <Icon name={action.icon} />
                {action.label}
              </button>
            ))}
          </div>,
          document.body,
        )}
    </div>
  );
}
