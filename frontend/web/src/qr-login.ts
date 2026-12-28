import { useEffect, useEffectEvent, useState } from 'react';
import { api, ApiError } from './api';

type Challenge = {
  request_id: string;
  poll_token: string;
  qr_png: string;
  code: string;
  expires_in: number;
  interval: number;
};

type Status = 'pending' | 'approved' | 'denied' | 'expired';
type Display =
  | Pick<Challenge, 'qr_png' | 'code'>
  | 'loading'
  | 'approved'
  | 'denied'
  | 'expired'
  | 'failed'
  | 'limited';

export function useQrLogin(onApproved: () => Promise<void>) {
  const [attempt, setAttempt] = useState(0);
  const [display, setDisplay] = useState<Display>('loading');
  const finish = useEffectEvent(onApproved);

  useEffect(() => {
    if (!attempt) return;
    const controller = new AbortController();
    const { signal } = controller;
    let pollTimer: number;
    let expiryTimer: number;
    let body: string | undefined;

    function stop() {
      controller.abort();
      clearTimeout(pollTimer);
      clearTimeout(expiryTimer);
      if (body) {
        // If the server is unreachable the pending request expires on its own.
        void api('/auth/qr/cancel', { method: 'POST', body, keepalive: true }).catch(() => {});
        body = undefined;
      }
    }

    async function start() {
      try {
        const { request_id, poll_token, code, qr_png, interval, expires_in } = await api<Challenge>(
          '/auth/qr/start',
          { method: 'POST', body: '{}', signal },
        );
        if (signal.aborted) return;
        body = JSON.stringify({ request_id, poll_token });
        setDisplay({ code, qr_png });
        expiryTimer = window.setTimeout(() => {
          body = undefined;
          stop();
          setDisplay('expired');
        }, expires_in * 1000);

        async function poll() {
          try {
            const { status } = await api<{ status: Status }>('/auth/qr/poll', {
              method: 'POST',
              body,
              signal,
            });
            if (signal.aborted) return;
            if (status === 'pending') {
              pollTimer = window.setTimeout(poll, interval * 1000);
              return;
            }
            clearTimeout(expiryTimer);
            body = undefined;
            setDisplay(status);
            if (status === 'approved') await finish();
          } catch {
            if (!signal.aborted) {
              stop();
              setDisplay('failed');
            }
          }
        }
        pollTimer = window.setTimeout(poll, interval * 1000);
      } catch (reason) {
        if (!signal.aborted)
          setDisplay(reason instanceof ApiError && reason.status === 429 ? 'limited' : 'failed');
      }
    }

    function dismiss() {
      stop();
      setAttempt(0);
    }
    window.addEventListener('pagehide', dismiss);
    void start();
    return () => {
      window.removeEventListener('pagehide', dismiss);
      stop();
    };
  }, [attempt]);

  return {
    active: attempt > 0,
    display,
    start() {
      setDisplay('loading');
      setAttempt((value) => value + 1);
    },
    close: () => setAttempt(0),
  };
}
