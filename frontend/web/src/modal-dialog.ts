export function openModalDialog(
  dialog: HTMLDialogElement | null,
  options?: { restoreFocus?: boolean },
): () => void {
  if (!dialog) return () => {};
  const trigger = document.activeElement instanceof HTMLElement ? document.activeElement : null;
  const root = document.documentElement;
  // Reserving a classic scrollbar also changes the CSS viewport unit on Chromium.
  const gutter = window.innerWidth - root.clientWidth;
  if (gutter && !document.querySelector('dialog:modal')) {
    root.style.setProperty('--modal-gutter', gutter + 'px');
    root.style.scrollbarGutter = 'stable';
  }
  if (!dialog.open) dialog.showModal();
  const preferred = dialog.querySelector<HTMLElement>('[data-initial-focus]');
  if (preferred) {
    preferred.focus({ preventScroll: true });
  } else {
    if (!dialog.hasAttribute('tabindex')) dialog.tabIndex = -1;
    dialog.focus({ preventScroll: true });
  }
  const shouldRestore = options?.restoreFocus !== false;
  return () => {
    if (dialog.open) dialog.close();
    if (!document.querySelector('dialog:modal')) {
      root.style.removeProperty('--modal-gutter');
      root.style.removeProperty('scrollbar-gutter');
    }
    if (shouldRestore && trigger && trigger.isConnected) {
      trigger.focus({ preventScroll: true });
    }
  };
}
