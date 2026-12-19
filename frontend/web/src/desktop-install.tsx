import { useState, useSyncExternalStore } from 'react';
import { useTranslation } from 'react-i18next';

interface InstallPrompt extends Event {
  prompt(): Promise<void>;
  userChoice: Promise<{ outcome: 'accepted' | 'dismissed' }>;
}

// Chrome can offer installation before the user opens Settings. A prompt is single-use.
let offer: InstallPrompt | null = null;
let installed = false;
window.addEventListener('beforeinstallprompt', (event) => {
  event.preventDefault();
  offer = event as InstallPrompt;
});
window.addEventListener('appinstalled', () => {
  installed = true;
  offer = null;
});

const standalone = matchMedia('(display-mode: standalone)');
function subscribe(refresh: () => void) {
  window.addEventListener('beforeinstallprompt', refresh);
  window.addEventListener('appinstalled', refresh);
  standalone.addEventListener('change', refresh);
  return () => {
    window.removeEventListener('beforeinstallprompt', refresh);
    window.removeEventListener('appinstalled', refresh);
    standalone.removeEventListener('change', refresh);
  };
}

export function DesktopInstall() {
  const { t } = useTranslation();
  const state = useSyncExternalStore(subscribe, () =>
    standalone.matches ? 'standalone' : installed ? 'installed' : offer,
  );
  const [pending, setPending] = useState(false);
  const [failed, setFailed] = useState(false);
  const safari =
    /Macintosh/.test(navigator.userAgent) && /Version\/.* Safari\//.test(navigator.userAgent);
  const prompt = state && typeof state !== 'string' ? state : null;

  async function install() {
    if (!prompt) return;
    setPending(true);
    setFailed(false);
    offer = null;
    try {
      await prompt.prompt();
      const choice = await prompt.userChoice;
      if (choice.outcome === 'accepted') installed = true;
    } catch {
      setFailed(true);
    } finally {
      setPending(false);
    }
  }

  let message = t('settings.desktopBrowser');
  if (state === 'standalone') message = t('settings.desktopRunning');
  else if (state === 'installed') message = t('settings.desktopInstalled');
  else if (!window.isSecureContext) message = t('settings.desktopSecure');
  else if (failed && !prompt) message = t('settings.desktopRetry');
  else if (safari) message = t('settings.desktopSafari');
  else if (prompt || pending) message = t('settings.desktopWindow');

  return (
    <section className="desktop-install" aria-label={t('settings.desktopApp')}>
      <img src="/icon-192.png" alt="" width="44" height="44" />
      <div>
        <h2>撒野 / WildString</h2>
        <p aria-live="polite">{message}</p>
      </div>
      {(prompt || pending) && (
        <button type="button" disabled={pending} onClick={install}>
          {t('settings.desktopInstall')}
        </button>
      )}
    </section>
  );
}
