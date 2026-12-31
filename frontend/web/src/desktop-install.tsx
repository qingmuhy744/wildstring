import { useState, useSyncExternalStore } from 'react';
import { useTranslation } from 'react-i18next';
import { DesktopButton, desktopEnabled } from './desktop';
import { Icon } from './icons';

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

let update: ServiceWorker | null = null;
const changed = new EventTarget();
if (!desktopEnabled && 'serviceWorker' in navigator) {
  window.addEventListener('load', async () => {
    const registration = await navigator.serviceWorker
      .register('/sw.js', { updateViaCache: 'none' })
      .catch(() => null);
    if (!registration) return;
    const sync = () => {
      update = navigator.serviceWorker.controller && registration.waiting;
      changed.dispatchEvent(new Event('change'));
    };
    const watch = () => registration.installing?.addEventListener('statechange', sync);
    registration.addEventListener('updatefound', watch);
    navigator.serviceWorker.addEventListener('controllerchange', sync);
    watch();
    sync();
  });
}

const standalone = matchMedia('(display-mode: standalone)');
function subscribe(refresh: () => void) {
  window.addEventListener('beforeinstallprompt', refresh);
  window.addEventListener('appinstalled', refresh);
  standalone.addEventListener('change', refresh);
  changed.addEventListener('change', refresh);
  return () => {
    window.removeEventListener('beforeinstallprompt', refresh);
    window.removeEventListener('appinstalled', refresh);
    standalone.removeEventListener('change', refresh);
    changed.removeEventListener('change', refresh);
  };
}

export function DesktopInstall({
  compact = false,
  playing,
}: {
  compact?: boolean;
  playing: boolean;
}) {
  const { t } = useTranslation();
  const state = useSyncExternalStore(subscribe, () =>
    standalone.matches ? 'standalone' : installed ? 'installed' : offer,
  );
  const waiting = useSyncExternalStore(subscribe, () => update);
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

  function applyUpdate() {
    if (!waiting || playing) return;
    navigator.serviceWorker.addEventListener('controllerchange', () => location.reload(), {
      once: true,
    });
    waiting.postMessage('apply-update');
  }

  if (desktopEnabled) return compact ? null : <DesktopButton />;

  let message = t('settings.desktopBrowser');
  if (waiting) message = t(playing ? 'settings.updatePaused' : 'settings.updateReady');
  else if (state === 'standalone') message = t('settings.desktopRunning');
  else if (state === 'installed') message = t('settings.desktopInstalled');
  else if (!window.isSecureContext) message = t('settings.desktopSecure');
  else if (failed && !prompt) message = t('settings.desktopRetry');
  else if (safari) message = t('settings.desktopSafari');
  else if (prompt || pending) message = t('settings.desktopWindow');

  const action = (waiting || prompt || pending) && (
    <button
      type="button"
      className={compact ? 'nav-button desktop-action' : 'desktop-action'}
      disabled={pending || (!!waiting && playing)}
      onClick={waiting ? applyUpdate : install}
      title={message}
    >
      <Icon name={waiting ? 'refresh' : 'download'} />
      {waiting
        ? t(playing ? 'settings.updateLater' : 'settings.updateNow')
        : t('settings.desktopInstall')}
    </button>
  );
  if (compact) return action;

  return (
    <section className="desktop-install" aria-label={t('settings.desktopApp')}>
      <img src="/icon-192.png" alt="" width="44" height="44" />
      <div>
        <h2>撒野 / WildString</h2>
        <p aria-live="polite">{message}</p>
      </div>
      {action}
    </section>
  );
}
