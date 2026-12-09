export async function copyTextToClipboard(text: string): Promise<boolean> {
  const clipboard = typeof navigator !== 'undefined' ? navigator.clipboard : undefined;
  if (clipboard?.writeText) {
    try {
      await clipboard.writeText(text);
      return true;
    } catch {
      // Clipboard access can be denied even when the API is available.
    }
  }

  if (typeof document === 'undefined') return false;
  const previousFocus = document.activeElement as HTMLElement | null;
  const modal = previousFocus?.closest('dialog:modal') ?? document.querySelector('dialog:modal');
  const host = modal ?? previousFocus?.closest('dialog[open]') ?? document.body;
  const textarea = document.createElement('textarea');
  textarea.value = text;
  textarea.readOnly = true;
  textarea.tabIndex = -1;
  textarea.style.cssText =
    'position:fixed;opacity:0;pointer-events:none;top:0;left:0;width:1px;height:1px;';
  host.append(textarea);
  try {
    textarea.focus({ preventScroll: true });
    textarea.select();
    textarea.setSelectionRange(0, text.length);
    return document.execCommand('copy');
  } catch {
    return false;
  } finally {
    textarea.remove();
    previousFocus?.focus({ preventScroll: true });
  }
}
