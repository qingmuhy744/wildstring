import { confirmAction } from './ui/confirmation';
import { ControlRow } from './ui/controls';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError } from './api';
import { Icon } from './icons';

type LoginDevice = {
  id: string;
  device: string;
  current: boolean;
  transport: string;
  created_at: string;
  last_seen_at: string;
  expires_at: string;
};

export function LoginDevices() {
  const { t, i18n } = useTranslation();
  const [devices, setDevices] = useState<LoginDevice[]>([]);
  const [loading, setLoading] = useState(true);
  const [revoking, setRevoking] = useState(false);
  const [error, setError] = useState('');
  const dateTime = new Intl.DateTimeFormat(i18n.language, {
    month: 'short',
    day: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
  });

  async function load(signal?: AbortSignal) {
    setLoading(true);
    setError('');
    try {
      const { items } = await api<{ items: LoginDevice[] }>('/auth/devices', { signal });
      if (!signal?.aborted) setDevices(items);
    } catch (reason) {
      if (signal?.aborted) return;
      setDevices([]);
      setError(
        reason instanceof ApiError && reason.status === 403
          ? t('errors.permission_required')
          : t('loginDevices.loadFailed'),
      );
    } finally {
      if (!signal?.aborted) setLoading(false);
    }
  }

  useEffect(() => {
    const controller = new AbortController();
    void load(controller.signal);
    return () => controller.abort();
  }, []);

  async function revoke(target?: LoginDevice) {
    if (
      !(await confirmAction(
        target
          ? t('loginDevices.confirmOne', { device: target.device })
          : t('loginDevices.confirmOthers'),
      ))
    )
      return;
    setRevoking(true);
    setError('');
    try {
      await api(target ? `/auth/devices/${encodeURIComponent(target.id)}` : '/auth/devices', {
        method: 'DELETE',
      });
      setDevices(devices.filter((item) => (target ? item.id !== target.id : item.current)));
    } catch (reason) {
      if (reason instanceof ApiError && reason.status === 403) {
        setDevices([]);
        setError(t('errors.permission_required'));
      } else setError(t('loginDevices.revokeFailed'));
    } finally {
      setRevoking(false);
    }
  }

  return (
    <section className="login-devices" aria-label={t('settings.loginDevices')}>
      <ControlRow className="button-row">
        <button onClick={() => void load()} disabled={loading || revoking}>
          <Icon name="refresh" />
          {loading ? t('common.refreshing') : t('common.refresh')}
        </button>
        {devices.some((item) => !item.current) && (
          <button className="danger" disabled={loading || revoking} onClick={() => void revoke()}>
            {t('loginDevices.signOutOthers')}
          </button>
        )}
      </ControlRow>
      {error && (
        <p role="alert" className="error">
          {error}
        </p>
      )}
      {!error && !loading && !devices.length && (
        <p role="status" className="muted">
          {t('loginDevices.empty')}
        </p>
      )}
      <ul aria-busy={loading || revoking}>
        {devices.map((item) => (
          <li key={item.id}>
            <div>
              <div className="login-device-title">
                <strong>{item.device}</strong>
                {item.transport && <span>{item.transport.toUpperCase()}</span>}
              </div>
              <div className="login-device-times tnum">
                {(
                  [
                    ['lastSeen', item.last_seen_at],
                    ['signedIn', item.created_at],
                    ['expires', item.expires_at],
                  ] as const
                ).map(([label, value]) => (
                  <span key={label}>
                    {t(`loginDevices.${label}`)}{' '}
                    <time dateTime={value}>{dateTime.format(new Date(value))}</time>
                  </span>
                ))}
              </div>
            </div>
            {item.current ? (
              <span className="login-device-current">{t('loginDevices.current')}</span>
            ) : (
              <button
                disabled={loading || revoking}
                aria-label={t('loginDevices.signOutDevice', { device: item.device })}
                onClick={() => void revoke(item)}
              >
                {t('loginDevices.signOut')}
              </button>
            )}
          </li>
        ))}
      </ul>
    </section>
  );
}
