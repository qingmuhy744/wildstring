import './ui/tokens.css';
import { LoadingPlaceholder } from './ui/feedback';
import { ConfirmationDialog } from './ui/confirmation';
import { TooltipProvider } from './ui/overlays';
import { MotionConfig } from 'motion/react';
import { lazy, Suspense, StrictMode, useEffect, useRef, useState, type FormEvent } from 'react';
import { createRoot } from 'react-dom/client';
import { useTranslation } from 'react-i18next';
import i18n, { applyLanguagePreference } from './i18n';
import { api, type User } from './api';
import { Brand } from './brand';
import { Icon } from './icons';
import { useQrLogin } from './qr-login';
import { ModelConnectionsProvider } from './model-connection';
import { ServerOwner } from './library-context';
import { Library } from './library';
import { OAuthAuthorize } from './oauth-authorize';
import { ThemeControl } from './theme';
import { DesktopButton, desktopEnabled } from './desktop';
import { DesktopHelpProvider } from './desktop-help';
import { clearOfflineAccount, offlineUser, setOfflineAccount } from './offline';
import { resetMusicUploadManager } from './upload-manager';
import './style.css';
import './completion.css';
import './browse.css';
import './podcasts.css';
import './podcast-player.css';
import './settings.css';
import './cast.css';

type AuthStatus = {
  configured: boolean;
  authenticated: boolean;
  user?: User;
  version?: string;
  capabilities?: string[];
};

function Login({
  configured,
  onLogin,
  notice,
}: {
  configured: boolean;
  onLogin: (user?: User) => Promise<void>;
  notice: string;
}) {
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const { t } = useTranslation();
  const qr = useQrLogin(() => onLogin());
  async function submit(event: FormEvent) {
    event.preventDefault();
    setBusy(true);
    setError('');
    try {
      const user = await api<User>('/auth/login', {
        method: 'POST',
        body: JSON.stringify({ username, password }),
      });
      setPassword('');
      await onLogin(user);
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('login.failed'));
    } finally {
      setBusy(false);
    }
  }
  return (
    <main className="login-page sign-in">
      <div className="sign-in-panel">
        <div className="login-topbar">
          <Brand />
          {desktopEnabled && <DesktopButton />}
          <ThemeControl />
        </div>
        <div className="sign-in-landscape" aria-hidden="true">
          <svg viewBox="0 0 480 540" preserveAspectRatio="xMidYMid slice" fill="none">
            <defs>
              <linearGradient id="sun" x2="0" y2="1">
                <stop stopColor="var(--sunset-high)" />
                <stop offset="1" stopColor="var(--sunset-low)" />
              </linearGradient>
              <linearGradient id="dusk" x2="0.3" y2="1">
                <stop stopColor="var(--sunset-hill)" />
                <stop offset="1" stopColor="var(--sunset-valley)" />
              </linearGradient>
            </defs>
            <circle cx="312" cy="228" r="78" fill="url(#sun)" />
            <path fill="var(--horizon)" d="M0 243C145 164 249 361 480 190V540H0Z" />
            <path fill="var(--sunset-slope)" d="M0 292C162 356 284 156 480 277V540H0Z" />
            <path fill="url(#dusk)" d="M0 310C218 115 270 472 480 282V540H0Z" />
            <path fill="var(--ridge)" d="M0 404C208 493 300 245 480 367V540H0Z" />
            <g stroke="var(--sunset-line)" strokeWidth="1.1" opacity=".66">
              {Array.from({ length: 40 }, (_, i) => (
                <path
                  key={i}
                  d={`M-5 ${277 + i * 5} C172 ${470 - i * 6} 321 ${156 + i * 9} 485 ${307 + i * 3}`}
                />
              ))}
            </g>
          </svg>
        </div>
        <div className="login-layout">
          <section
            className="login-card"
            aria-labelledby="login-title"
            onKeyDown={(event) => {
              if (event.key === 'Escape' && qr.active && qr.display !== 'approved') qr.close();
            }}
          >
            <div className="sign-in-heading">
              <h1 id="login-title">
                {!configured
                  ? t('login.setupTitle')
                  : qr.active
                    ? t('login.qr')
                    : t('login.welcomeBack')}
              </h1>
              {configured && (
                <button
                  type="button"
                  className="text-button"
                  disabled={busy || qr.display === 'approved'}
                  onClick={qr.active ? qr.close : qr.start}
                >
                  <Icon name={qr.active ? 'keyboard' : 'qr'} />
                  {qr.active ? t('login.byPassword') : t('login.qr')}
                </button>
              )}
            </div>
            {configured && notice && <p role="status">{notice}</p>}
            {qr.active ? (
              <div className="sign-in-qr" aria-live="polite">
                {typeof qr.display === 'object' ? (
                  <>
                    <img
                      src={`data:image/png;base64,${qr.display.qr_png}`}
                      alt={t('login.qrImage')}
                    />
                    <span>
                      {t('login.matchCode')} <strong className="tnum">{qr.display.code}</strong>
                    </span>
                    <p>{t('login.qrHint')}</p>
                  </>
                ) : qr.display === 'loading' ? (
                  <LoadingPlaceholder as="p" role="status">
                    {t('common.loading')}
                  </LoadingPlaceholder>
                ) : qr.display === 'approved' ? (
                  <p role="status">{t('login.submitting')}</p>
                ) : (
                  <>
                    <p role="alert">{t(`login.qrState.${qr.display}`)}</p>
                    <button onClick={qr.start}>{t('login.newQr')}</button>
                  </>
                )}
              </div>
            ) : configured ? (
              <form onSubmit={submit}>
                <label>
                  {t('login.username')}
                  <input
                    name="username"
                    value={username}
                    onChange={(event) => setUsername(event.target.value)}
                    required
                    maxLength={32}
                    autoComplete="username"
                    autoCapitalize="none"
                    autoCorrect="off"
                    spellCheck={false}
                    placeholder={t('login.usernamePlaceholder')}
                    autoFocus
                  />
                </label>
                <label>
                  {t('login.password')}
                  <input
                    name="password"
                    type="password"
                    required
                    maxLength={128}
                    autoComplete="current-password"
                    placeholder={t('login.passwordPlaceholder')}
                    value={password}
                    onChange={(event) => setPassword(event.target.value)}
                  />
                </label>
                {error && (
                  <p role="alert" className="error">
                    {error}
                  </p>
                )}
                <button className="primary" disabled={busy}>
                  {busy ? t('login.submitting') : t('login.submit')}
                </button>
              </form>
            ) : (
              <>
                <p className="muted">{t('login.setupHint')}</p>
                <code>make docker-admin</code>
                <p className="muted">
                  {t('login.setupLocalBefore')}
                  <code>make admin</code>
                  {t('login.setupLocalAfter')}
                </p>
                <button onClick={() => location.reload()}>{t('login.setupDone')}</button>
              </>
            )}
          </section>
        </div>
      </div>
    </main>
  );
}

function App() {
  const logoutPending = useRef(false);
  const [notice, setNotice] = useState('');
  const [auth, setAuth] = useState<AuthStatus | null>(null);
  const [error, setError] = useState('');
  const [revision, setRevision] = useState(0);
  const { t } = useTranslation();
  // The account setting wins once signed in; before that the browser language applies.
  useEffect(() => {
    applyLanguagePreference(auth?.authenticated ? auth.user?.language : 'auto');
  }, [auth?.authenticated, auth?.user?.language]);
  useEffect(() => {
    const controller = new AbortController();
    const useOffline = () => {
      const user = !localStorage.getItem('wildstring:offline-signed-out') ? offlineUser() : null;
      if (!user) return false;
      setOfflineAccount(user, false);
      setAuth({ configured: true, authenticated: true, user });
      setError('');
      return true;
    };
    const timer = setTimeout(() => {
      controller.abort();
      if (!useOffline()) setError(i18n.t('connection.timeout'));
    }, 8000);
    setError('');
    api<AuthStatus>('/auth/status', { signal: controller.signal })
      .then(async (status) => {
        if (controller.signal.aborted) return;
        if (localStorage.getItem('wildstring:offline-signed-out')) {
          if (status.authenticated)
            await api('/auth/logout', { method: 'POST', signal: controller.signal });
          if (!controller.signal.aborted)
            setAuth({ configured: status.configured, authenticated: false });
          return;
        }
        if (status.authenticated && status.user) {
          if (offlineUser() && offlineUser()?.id !== status.user.id) await clearOfflineAccount();
          setOfflineAccount(status.user);
        } else await clearOfflineAccount();
        if (!controller.signal.aborted) setAuth(status);
      })
      .catch((reason) => {
        if (!controller.signal.aborted && !(reason instanceof TypeError && useOffline()))
          setError(i18n.t('connection.unreachable'));
      })
      .finally(() => clearTimeout(timer));
    return () => {
      clearTimeout(timer);
      controller.abort();
    };
  }, [revision]);
  useEffect(() => {
    const expired = (event: Event) => {
      resetMusicUploadManager();
      setNotice(
        event instanceof CustomEvent && typeof event.detail === 'string'
          ? event.detail
          : i18n.t('session.expired'),
      );
      setAuth((value) => value && { ...value, authenticated: false });
      void clearOfflineAccount().catch(() => setNotice(i18n.t('session.cleanupFailed')));
    };
    window.addEventListener('wildstring:unauthorized', expired);
    return () => window.removeEventListener('wildstring:unauthorized', expired);
  }, []);
  useEffect(() => {
    if (!auth?.authenticated) return;
    const changed = (event: StorageEvent) => {
      if (event.key !== 'wildstring:offline-account') return;
      if (offlineUser()?.id !== auth.user?.id)
        window.dispatchEvent(
          new CustomEvent('wildstring:unauthorized', {
            detail: i18n.t('session.changedElsewhere'),
          }),
        );
    };
    window.addEventListener('storage', changed);
    return () => window.removeEventListener('storage', changed);
  }, [auth?.authenticated, auth?.user?.id]);
  useEffect(() => {
    if (!auth?.authenticated) return;
    const verify = async () => {
      if (!navigator.onLine) return;
      try {
        const status = await api<AuthStatus>('/auth/status');
        if (!status.authenticated || status.user?.id !== auth.user?.id) {
          resetMusicUploadManager();
          await clearOfflineAccount();
          setNotice(i18n.t('session.statusChanged'));
          setAuth({ ...status, authenticated: false });
        } else {
          applyLanguagePreference(status.user?.language);
          setAuth((value) =>
            value?.authenticated && value.user?.id === status.user?.id
              ? { ...value, capabilities: status.capabilities }
              : value,
          );
        }
      } catch {
        /* network outages do not revoke offline access */
      }
    };
    window.addEventListener('online', verify);
    const timer = setInterval(verify, 60000);
    return () => {
      clearInterval(timer);
      window.removeEventListener('online', verify);
    };
  }, [auth?.authenticated, auth?.user?.id]);
  if (error)
    return (
      <main className="connection-page">
        <Brand />
        <h1>{t('connection.title')}</h1>
        <p role="alert">{error}</p>
        {desktopEnabled && <DesktopButton />}
        <button onClick={() => setRevision((value) => value + 1)}>{t('connection.retry')}</button>
      </main>
    );
  if (!auth)
    return (
      <main className="connection-page">
        <Brand />
        <p role="status">{t('connection.connecting')}</p>
        {desktopEnabled && <DesktopButton />}
      </main>
    );
  const isOAuthAuthorize = window.location.pathname.replace(/\/+$/, '') === '/oauth/authorize';
  async function handleLogout() {
    if (logoutPending.current) return;
    logoutPending.current = true;
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), 2000);
    let revoked = false;
    try {
      if (desktopEnabled || navigator.onLine) {
        await api('/auth/logout', { method: 'POST', signal: controller.signal });
        revoked = true;
      }
    } catch {
      /* Local sign-out must remain available when the server is unreachable. */
    } finally {
      clearTimeout(timer);
    }
    localStorage.setItem('wildstring:offline-signed-out', '1');
    setAuth((value) => (value ? { ...value, authenticated: false } : value));
    try {
      await clearOfflineAccount();
      setNotice(revoked ? '' : i18n.t('session.localSignedOut'));
    } catch {
      setNotice(i18n.t('session.localSignedOutCleanupFailed'));
    } finally {
      logoutPending.current = false;
    }
  }
  if (!auth.authenticated)
    return (
      <Login
        configured={auth.configured}
        notice={notice || (isOAuthAuthorize ? t('oauth.signInToContinue') : '')}
        onLogin={async (signedInUser) => {
          const status = await api<AuthStatus>('/auth/status', { timeoutMs: 8000 }).catch(
            () => null,
          );
          const user = signedInUser ?? (status?.authenticated ? status.user : undefined);
          if (!user) throw new Error(t('login.failed'));
          setNotice('');
          if (offlineUser() && offlineUser()?.id !== user.id) await clearOfflineAccount();
          localStorage.removeItem('wildstring:offline-signed-out');
          setOfflineAccount(user);
          setAuth({
            configured: true,
            authenticated: true,
            user,
            capabilities: status?.capabilities,
          });
        }}
      />
    );
  if (isOAuthAuthorize) return <OAuthAuthorize user={auth.user!} onSwitchAccount={handleLogout} />;
  return (
    <ServerOwner.Provider value={auth.user!.profile === 'owner'}>
      <ModelConnectionsProvider key={auth.user!.id}>
        <Library
          user={auth.user!}
          richMetadataFilters={auth.capabilities?.includes('rich_metadata_filters') ?? false}
          onLogout={handleLogout}
        />
      </ModelConnectionsProvider>
    </ServerOwner.Provider>
  );
}

const Desktop = desktopEnabled ? lazy(() => import('./desktop-bridge')) : null;
const Gallery =
  (import.meta.env.DEV || import.meta.env.MODE === 'test') &&
  /^\/__ui-kit\/?$/.test(location.pathname)
    ? lazy(() => import('./ui/gallery'))
    : null;
createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <MotionConfig reducedMotion="user">
      <TooltipProvider>
        <ConfirmationDialog />
        {Gallery ? (
          <Suspense fallback={null}>
            <Gallery />
          </Suspense>
        ) : (
          <DesktopHelpProvider>
            {Desktop ? (
              <Suspense fallback={null}>
                <Desktop>
                  <App />
                </Desktop>
              </Suspense>
            ) : (
              <App />
            )}
          </DesktopHelpProvider>
        )}
      </TooltipProvider>
    </MotionConfig>
  </StrictMode>,
);
