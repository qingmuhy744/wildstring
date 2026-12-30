import { ContextMenu as BaseContextMenu } from '@base-ui/react/context-menu';
import { Menu } from '@base-ui/react/menu';
import { Tooltip as BaseTooltip } from '@base-ui/react/tooltip';
import {
  useId,
  useLayoutEffect,
  useRef,
  useState,
  type ReactElement,
  type ReactNode,
  type RefObject,
} from 'react';
import { DialogTitleBar } from '../dialog-title-bar';
import { Icon } from '../icons';
import { openModalDialog } from '../modal-dialog';
import './overlays.css';

type ModalProps = {
  open: boolean;
  title: string;
  onClose: () => void;
  closeLabel?: string;
  closeDisabled?: boolean;
  className?: string;
  children: ReactNode;
  footer?: ReactNode;
};

export function ModalShell({
  open,
  title,
  onClose,
  closeLabel,
  closeDisabled,
  className = '',
  children,
  footer,
}: ModalProps) {
  const titleId = useId();
  const dialog = useRef<HTMLDialogElement>(null);
  const [mounted, setMounted] = useState(open);
  if (open && !mounted) setMounted(true);

  // Keep the native focus trap and page scroll lock through the exit transition.
  useLayoutEffect(() => {
    if (mounted) return openModalDialog(dialog.current);
  }, [mounted]);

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
  }, [open]);

  if (!mounted) return null;
  return (
    <dialog
      ref={dialog}
      className={`ws-modal ${className}`.trim()}
      aria-labelledby={titleId}
      tabIndex={-1}
      closedby="any"
      data-closing={!open || undefined}
      onCancel={(event) => {
        event.preventDefault();
        event.stopPropagation();
        if (open && !closeDisabled) onClose();
      }}
    >
      <DialogTitleBar
        title={title}
        titleId={titleId}
        closeLabel={closeLabel}
        disabled={closeDisabled || !open}
        onClose={onClose}
      />
      <div className="ws-modal-body">{children}</div>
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

type MenuProps = {
  label: string;
  children: ReactElement;
  actions: readonly MenuAction[];
};

function ActionMenu({
  label,
  actions,
  opener,
}: Pick<MenuProps, 'label' | 'actions'> & { opener: RefObject<HTMLElement | null> }) {
  return (
    <Menu.Popup className="ws-menu" aria-label={label}>
      {actions.map(({ label, run, icon, danger, disabled }) => (
        <Menu.Item
          key={label}
          nativeButton
          render={<button type="button" />}
          className="ws-menu-item"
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
      ))}
    </Menu.Popup>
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
        <Menu.Positioner
          className="ws-menu-positioner"
          positionMethod="fixed"
          align={align}
          sideOffset={4}
          collisionPadding={8}
        >
          <ActionMenu {...menu} opener={opener} />
        </Menu.Positioner>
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
          if (
            (event.target instanceof Element &&
              event.target.closest('input,textarea,[contenteditable]')) ||
            window.getSelection()?.toString()
          ) {
            event.preventBaseUIHandler();
            event.stopPropagation();
          }
        }}
      />
      <BaseContextMenu.Portal container={container}>
        <BaseContextMenu.Positioner className="ws-menu-positioner" collisionPadding={8}>
          <ActionMenu {...menu} opener={opener} />
        </BaseContextMenu.Positioner>
      </BaseContextMenu.Portal>
    </BaseContextMenu.Root>
  );
}

export function TooltipProvider({ children }: { children: ReactNode }) {
  return (
    <BaseTooltip.Provider delay={320} timeout={500}>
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
