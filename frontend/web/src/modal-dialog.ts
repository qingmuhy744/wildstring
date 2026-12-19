export function openModalDialog(
  dialog: HTMLDialogElement | null,
  options?: { restoreFocus?: boolean },
): () => void {
  if (!dialog) return () => {};
  const trigger = document.activeElement instanceof HTMLElement ? document.activeElement : null;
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
    if (shouldRestore && trigger && trigger.isConnected) {
      trigger.focus({ preventScroll: true });
    }
  };
}
