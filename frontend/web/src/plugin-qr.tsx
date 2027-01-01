import { QRCodeSVG } from 'qrcode.react';
import { LoadingPlaceholder } from './ui/feedback';
import { useEffect, useEffectEvent, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, NetworkError } from './api';
import { Button, ModalShell } from './ui';
import { errorFeedback } from './workspace-ui';

type Challenge = {
  login_id: string;
  qr_url: string;
  qr_image_data_url: string;
  expires_in: number;
  hint: string;
};
type Status = 'waiting' | 'scanned' | 'authorized' | 'expired';

export function PluginQrLogin({
  id,
  name,
  disabled,
  onAuthorized,
}: {
  id: string;
  name: string;
  disabled: boolean;
  onAuthorized: () => void;
}) {
  const { t } = useTranslation();
  const [attempt, setAttempt] = useState(0);
  const [challenge, setChallenge] = useState<Challenge>();
  const [status, setStatus] = useState<Status>();
  const [error, setError] = useState<ReactNode>();
  const finish = useEffectEvent(onAuthorized);
  const invalidCode = t('errors.source_plugin_invalid_response');
  function start() {
    setChallenge(undefined);
    setStatus(undefined);
    setError(undefined);
    setAttempt((n) => n + 1);
  }
  useEffect(() => {
    if (!attempt) return;
    const controller = new AbortController();
    const { signal } = controller;
    const path = `/manage/source-plugins/${id}/qr-login`;
    let pollTimer: number;
    let expiryTimer: number;
    function stop() {
      clearTimeout(pollTimer);
      clearTimeout(expiryTimer);
      controller.abort();
    }
    function fail(reason: unknown) {
      if (signal.aborted) return;
      stop();
      setError(errorFeedback(reason));
    }
    async function begin() {
      const session = await api<Challenge>(`${path}/start`, { method: 'POST', body: '{}', signal });
      if (signal.aborted) return;
      // Version 40-L has room for at most 2953 bytes of URL data.
      if (!session.qr_image_data_url && new TextEncoder().encode(session.qr_url).length > 2953) {
        setError(invalidCode);
        return;
      }
      setChallenge(session);
      setStatus('waiting');
      expiryTimer = window.setTimeout(() => {
        stop();
        setStatus('expired');
      }, session.expires_in * 1000);
      let retries = 0;
      async function poll() {
        const { status } = await api<{ status: Status }>(`${path}/poll`, {
          method: 'POST',
          body: JSON.stringify({ login_id: session.login_id }),
          signal,
        });
        if (signal.aborted) return;
        retries = 0;
        setStatus(status);
        if (status === 'waiting' || status === 'scanned') {
          schedule();
          return;
        }
        stop();
        if (status === 'authorized') {
          finish();
          setAttempt(0);
        }
      }
      function schedule() {
        pollTimer = window.setTimeout(() => {
          void poll().catch((reason) => {
            if (signal.aborted) return;
            const transient =
              reason instanceof NetworkError ||
              (reason instanceof ApiError &&
                !reason.code &&
                [502, 503, 504].includes(reason.status));
            if (transient && retries < 2) {
              retries++;
              schedule();
            } else fail(reason);
          });
        }, 2000);
      }
      schedule();
    }
    void begin().catch(fail);
    return stop;
  }, [id, attempt]);

  return (
    <>
      <Button disabled={disabled} onClick={start}>
        {t('sourcePlugins.qrLogin')}
      </Button>
      <ModalShell
        className="plugin-qr"
        title={t('sourcePlugins.qrLogin')}
        open={!!attempt}
        onClose={() => setAttempt(0)}
      >
        <strong>{name}</strong>
        {error || status === 'expired' ? (
          <>
            {error ? (
              <p role="alert" className="error">
                {error}
              </p>
            ) : (
              <p role="status">{t('sourcePlugins.qrExpired')}</p>
            )}
            <Button variant="primary" onClick={start}>
              {t('sourcePlugins.qrRestart')}
            </Button>
          </>
        ) : challenge ? (
          <>
            {challenge.qr_image_data_url ? (
              <img src={challenge.qr_image_data_url} alt={t('sourcePlugins.qrImage')} />
            ) : (
              <QRCodeSVG
                value={challenge.qr_url}
                role="img"
                aria-label={t('sourcePlugins.qrImage')}
                size={224}
                marginSize={4}
              />
            )}
            <p role="status">
              {status === 'scanned'
                ? t('sourcePlugins.qrScanned')
                : status === 'authorized'
                  ? t('sourcePlugins.qrSuccess')
                  : t('sourcePlugins.qrWaiting')}
            </p>
            {challenge.hint && (
              <p className="muted" aria-hidden={status !== 'waiting'}>
                {challenge.hint}
              </p>
            )}
          </>
        ) : (
          <LoadingPlaceholder as="p" role="status">
            {t('common.loading')}
          </LoadingPlaceholder>
        )}
      </ModalShell>
    </>
  );
}
