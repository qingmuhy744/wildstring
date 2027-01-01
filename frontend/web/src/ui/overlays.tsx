import { ContextMenu as BaseContextMenu } from '@base-ui/react/context-menu';
import { Menu } from '@base-ui/react/menu';
import { Tooltip as BaseTooltip } from '@base-ui/react/tooltip';
import {
  cloneElement,
  useEffect,
  useId,
  useLayoutEffect,
  useRef,
  useState,
  type ComponentProps,
  type MouseEvent,
  type ReactElement,
  type ReactNode,
  type Ref,
  type RefObject,
} from 'react';
import { DialogTitleBar } from '../dialog-title-bar';
import { Icon } from '../icons';
import './overlays.css';

type ModalProps = Omit<ComponentProps<'dialog'>, 'ref' | 'onClose' | 'onCancel'> & {
  ref?: RefObject<HTMLDialogElement | null>;
  layout?: 'panel' | 'custom';
  titleId?: string;
  titleRef?: Ref<HTMLHeadingElement>;
  onClose: () => void;
  onEscape?: () => void;
  closeLabel?: string;
  closeDisabled?: boolean;
  restoreFocus?: boolean;
  children: ReactNode;
  footer?: ReactNode;
};

export function ModalShell({
  ref,
  open = true,
  layout = 'panel',
  title,
  titleId,
  titleRef,
  onClose,
  onEscape = onClose,
  closeLabel,
  closeDisabled,
  restoreFocus = true,
  className = '',
  children,
  footer,
  ...props
}: ModalProps) {
  const id = useId();
  const internalRef = useRef<HTMLDialogElement>(null);
  const dialog = ref ?? internalRef;
  const [mounted, setMounted] = useState(open);
  if (open && !mounted) setMounted(true);

  // Keep the native focus trap and page scroll lock through the exit transition.
  useLayoutEffect(() => {
    const element = dialog.current;
    if (!mounted || !element) return;
    const trigger = document.activeElement;
    const root = document.documentElement;
    // Reserving a classic scrollbar also changes the CSS viewport unit on Chromium.
    const gutter = window.innerWidth - root.clientWidth;
    if (gutter && !document.querySelector('dialog:modal')) {
      root.style.setProperty('--modal-gutter', gutter + 'px');
      root.style.scrollbarGutter = 'stable';
    }
    element.showModal();
    const target = element.querySelector<HTMLElement>('[data-initial-focus]') ?? element;
    target.focus({ preventScroll: true });
    return () => {
      element.close();
      if (!document.querySelector('dialog:modal')) {
        root.style.removeProperty('--modal-gutter');
        root.style.removeProperty('scrollbar-gutter');
      }
      if (restoreFocus && trigger instanceof HTMLElement && trigger.isConnected)
        trigger.focus({ preventScroll: true });
    };
  }, [mounted, dialog, restoreFocus]);

  useLayoutEffect(() => {
    if (open || !dialog.current) return;
    const animations = dialog.current.getAnimations();
    if (!animations.length) {
      setMounted(false);
      return;
    }
    let cancelled = false;
    void Promise.allSettled(animations.map((animation) => animation.finished)).then(() => {
      if (!cancelled) setMounted(false);
    });
    return () => {
      cancelled = true;
    };
  }, [open, dialog]);

  if (!mounted) return null;
  return (
    <dialog
      ref={dialog}
      className={`ws-modal ${className}`.trim()}
      aria-labelledby={title && !props['aria-label'] ? (titleId ?? id) : undefined}
      tabIndex={-1}
      closedby={layout === 'panel' ? 'any' : 'closerequest'}
      {...props}
      data-layout={layout}
      data-closing={!open || undefined}
      onPointerDown={(event) => {
        props.onPointerDown?.(event);
        // WebKit may ignore closedby="any". A backdrop press targets the dialog itself.
        if (
          event.defaultPrevented ||
          event.button !== 0 ||
          event.target !== event.currentTarget ||
          !open ||
          closeDisabled ||
          event.currentTarget.getAttribute('closedby') !== 'any'
        )
          return;
        const { left, right, top, bottom } = event.currentTarget.getBoundingClientRect();
        if (
          event.clientX < left ||
          event.clientX > right ||
          event.clientY < top ||
          event.clientY > bottom
        ) {
          event.preventDefault();
          onEscape();
        }
      }}
      onCancel={(event) => {
        if (event.target !== event.currentTarget) return;
        event.preventDefault();
        event.stopPropagation();
        if (open && !closeDisabled) onEscape();
      }}
    >
      {title && (
        <DialogTitleBar
          title={title}
          titleId={titleId ?? id}
          titleRef={titleRef}
          closeLabel={closeLabel}
          disabled={closeDisabled || !open}
          onClose={onClose}
        />
      )}
      {layout === 'panel' ? <div className="ws-modal-body">{children}</div> : children}
      {footer && <footer className="ws-modal-footer">{footer}</footer>}
    </dialog>
  );
}

export function Drawer({ className = '', ...props }: ModalProps) {
  return <ModalShell {...props} className={`ws-drawer ${className}`} />;
}

// A native modal makes every portal outside it inert.
function usePopupContainer() {
  const container = useRef<HTMLElement | null>(null);
  const opener = useRef<HTMLElement | null>(null);
  function triggerRef(trigger: HTMLElement | null) {
    opener.current = trigger;
    container.current = trigger?.closest('dialog') ?? trigger?.ownerDocument.body ?? null;
  }
  return { container, triggerRef, opener };
}

export type MenuAction = {
  label: string;
  run: () => void;
  icon?: Parameters<typeof Icon>[0]['name'];
  danger?: boolean;
  disabled?: boolean;
};

export { Menu };

export function keepNativeContextMenu(target: EventTarget | null) {
  return (
    (target instanceof Element &&
      target.closest('input,select,textarea,[contenteditable],[role="menu"],[popover]')) ||
    window.getSelection()?.isCollapsed === false
  );
}

export function menuPoint(x: number, y: number) {
  return new DOMRect(
    Math.max(8, Math.min(x, innerWidth - 8)),
    Math.max(12, Math.min(y, innerHeight - 12)),
  );
}

/** The row and its overflow button both open the same, lazily populated action group. */
export function openActionContextMenu(event: MouseEvent<HTMLElement>) {
  if (keepNativeContextMenu(event.target)) return;
  const panel = event.currentTarget.querySelector<HTMLElement>('.ws-action-popover');
  if (!panel) return;
  event.preventDefault();
  const trigger = panel.previousElementSibling as HTMLButtonElement;
  trigger.focus({ preventScroll: true });
  panel.dataset.pointX = String(event.clientX);
  panel.dataset.pointY = String(event.clientY);
  panel.showPopover({ source: trigger });
}

export function ActionPopover({
  label,
  trigger,
  children,
  className = '',
  align = 'end',
}: {
  label: string;
  trigger: ReactElement<ComponentProps<'button'>>;
  children: (close: () => void) => ReactNode;
  className?: string;
  align?: 'start' | 'end';
}) {
  const id = useId();
  const panel = useRef<HTMLDivElement>(null);
  const button = useRef<HTMLButtonElement>(null);
  const [anchor, setAnchor] = useState<DOMRect>();
  function close() {
    panel.current?.hidePopover();
    button.current?.focus({ preventScroll: true });
  }
  useLayoutEffect(() => {
    const node = panel.current;
    if (!anchor || !node) return;
    // Measure layout before scaling, then project the actual trigger onto the nearest edge.
    const gap = anchor.width ? 4 : 0;
    const { offsetWidth: width, offsetHeight: height } = node;
    const end = anchor.width ? align === 'end' : anchor.left + width > innerWidth - 8;
    const x = end ? anchor.right - width : anchor.left;
    const flip =
      anchor.bottom + gap + height > innerHeight - 8 && anchor.top > innerHeight - anchor.bottom;
    const y = flip ? anchor.top - gap - height : anchor.bottom + gap;
    const left = Math.max(8, Math.min(innerWidth - width - 8, x));
    const top = Math.max(8, Math.min(innerHeight - height - 8, y));
    node.style.left = left + 'px';
    node.style.top = top + 'px';
    node.style.transformOrigin = `${anchor.left + anchor.width / 2 - left}px ${anchor.top + anchor.height / 2 - top}px`;
    node.querySelector<HTMLButtonElement>('button:enabled')?.focus({ preventScroll: true });
    function outside(event: Event) {
      if (!(event.target instanceof Node) || !node?.contains(event.target)) close();
    }
    window.addEventListener('scroll', outside, true);
    window.addEventListener('resize', outside);
    return () => {
      window.removeEventListener('scroll', outside, true);
      window.removeEventListener('resize', outside);
    };
  }, [anchor, align]);
  return (
    <>
      {cloneElement(trigger, {
        ref: button,
        type: 'button',
        popoverTarget: id,
        'aria-expanded': !!anchor,
      })}
      <div
        ref={panel}
        id={id}
        role="group"
        aria-label={label}
        popover="auto"
        className={`ws-menu ws-action-popover ${className}`.trim()}
        onToggle={(event) => {
          const data = event.currentTarget.dataset;
          if (event.newState === 'closed') setAnchor(undefined);
          else if (data.pointX !== undefined) {
            setAnchor(menuPoint(Number(data.pointX), Number(data.pointY)));
            delete data.pointX;
            delete data.pointY;
          } else setAnchor(button.current!.getBoundingClientRect());
        }}
        onKeyDown={(event) => {
          const { key } = event;
          if (!['ArrowDown', 'ArrowUp', 'Home', 'End'].includes(key)) return;
          event.preventDefault();
          event.stopPropagation();
          const items = [
            ...event.currentTarget.querySelectorAll<HTMLButtonElement>('button:enabled'),
          ];
          const index = items.indexOf(document.activeElement as HTMLButtonElement);
          const next =
            key === 'Home'
              ? 0
              : key === 'End'
                ? items.length - 1
                : (index + (key === 'ArrowDown' ? 1 : -1) + items.length) % items.length;
          items[next]?.focus();
        }}
      >
        {anchor && children(close)}
      </div>
    </>
  );
}

type MenuSurfaceProps = Omit<ComponentProps<typeof Menu.Popup>, 'className'> & {
  className?: string;
  anchor?: HTMLElement | DOMRect;
  align?: 'start' | 'end';
  sideOffset?: number;
  avoidPlayer?: boolean;
};

/** Place inside Menu.Portal so the live player height is only read while open. */
export function MenuSurface({
  anchor,
  align = 'end',
  sideOffset = 4,
  avoidPlayer,
  className = '',
  ...props
}: MenuSurfaceProps) {
  const point = anchor instanceof DOMRect;
  const inset = avoidPlayer
    ? parseFloat(document.documentElement.style.getPropertyValue('--player-bar-height')) || 0
    : 0;
  return (
    <Menu.Positioner
      className="ws-menu-positioner"
      positionMethod="fixed"
      anchor={point ? { getBoundingClientRect: () => anchor } : anchor}
      align={point ? 'start' : align}
      sideOffset={point ? 0 : sideOffset}
      collisionPadding={{ top: 8, left: 8, right: 8, bottom: inset + 8 }}
    >
      <Menu.Popup
        className={`ws-menu ${className}`.trim()}
        onFocus={(event) => {
          if (event.target === event.currentTarget)
            event.currentTarget
              .querySelector<HTMLElement>('[role="menuitem"]:not([data-disabled])')
              ?.focus({ preventScroll: true });
        }}
        {...props}
      />
    </Menu.Positioner>
  );
}

type MenuProps = {
  label: string;
  children: ReactElement;
  actions: readonly MenuAction[];
};

export function MenuActions({
  actions,
  opener,
}: Pick<MenuProps, 'actions'> & { opener: RefObject<HTMLElement | null> }) {
  return actions.map(({ label, run, icon, danger, disabled }) => (
    <Menu.Item
      key={label}
      nativeButton
      render={<button type="button" />}
      data-danger={danger || undefined}
      disabled={disabled}
      onClick={() => {
        // A dialog opened by this action must restore focus to a surviving control.
        opener.current?.focus({ preventScroll: true });
        run();
      }}
    >
      {icon && <Icon name={icon} />}
      {label}
    </Menu.Item>
  ));
}

export function CollectionMenu({
  label,
  title,
  actions,
  anchor,
  onClose,
}: Pick<MenuProps, 'label' | 'actions'> & {
  title: string;
  anchor: HTMLElement | DOMRect;
  onClose: () => void;
}) {
  const opener = useRef(
    document.activeElement instanceof HTMLElement ? document.activeElement : null,
  );
  useEffect(() => {
    window.addEventListener('resize', onClose);
    return () => window.removeEventListener('resize', onClose);
  }, [onClose]);
  return (
    <Menu.Root
      defaultOpen
      modal={false}
      onOpenChange={(open) => {
        if (!open) onClose();
      }}
    >
      <Menu.Portal>
        <MenuSurface anchor={anchor} className="playlist-context" aria-label={label}>
          <strong>{title}</strong>
          <MenuActions actions={actions} opener={opener} />
        </MenuSurface>
      </Menu.Portal>
    </Menu.Root>
  );
}

export function AnchoredMenu({
  children,
  align = 'end',
  ...menu
}: MenuProps & { align?: 'start' | 'end' }) {
  const { container, triggerRef, opener } = usePopupContainer();
  return (
    <Menu.Root modal={false}>
      <Menu.Trigger ref={triggerRef} render={children} />
      <Menu.Portal container={container}>
        <MenuSurface align={align} aria-label={menu.label}>
          <MenuActions actions={menu.actions} opener={opener} />
        </MenuSurface>
      </Menu.Portal>
    </Menu.Root>
  );
}

export function ContextMenu({ children, ...menu }: MenuProps) {
  const { container, triggerRef, opener } = usePopupContainer();
  return (
    <BaseContextMenu.Root>
      <BaseContextMenu.Trigger
        ref={triggerRef}
        render={children}
        aria-keyshortcuts="Shift+F10"
        onContextMenu={(event) => {
          if (keepNativeContextMenu(event.target)) {
            event.preventBaseUIHandler();
            event.stopPropagation();
          }
        }}
      />
      <BaseContextMenu.Portal container={container}>
        <MenuSurface align="start" sideOffset={0} aria-label={menu.label}>
          <MenuActions actions={menu.actions} opener={opener} />
        </MenuSurface>
      </BaseContextMenu.Portal>
    </BaseContextMenu.Root>
  );
}

export const TOOLTIP_DELAY = 320;

export function TooltipProvider({ children }: { children: ReactNode }) {
  return (
    <BaseTooltip.Provider delay={TOOLTIP_DELAY} timeout={500}>
      {children}
    </BaseTooltip.Provider>
  );
}

export function Tooltip({ label, children }: { label: string; children: ReactElement }) {
  const { container, triggerRef } = usePopupContainer();
  const id = useId();
  const [open, setOpen] = useState(false);
  return (
    <BaseTooltip.Root onOpenChange={setOpen}>
      <BaseTooltip.Trigger
        ref={triggerRef}
        render={children}
        aria-describedby={open ? id : undefined}
      />
      <BaseTooltip.Portal container={container}>
        <BaseTooltip.Positioner
          className="ws-tooltip-positioner"
          positionMethod="fixed"
          sideOffset={8}
          collisionPadding={8}
        >
          <BaseTooltip.Popup id={id} role="tooltip" className="ws-tooltip">
            {label}
          </BaseTooltip.Popup>
        </BaseTooltip.Positioner>
      </BaseTooltip.Portal>
    </BaseTooltip.Root>
  );
}
