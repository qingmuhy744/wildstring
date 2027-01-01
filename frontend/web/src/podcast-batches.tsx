import { Progress } from './ui/feedback';
import { ControlRow } from './ui/controls';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, time } from './api';
import { visibleInterval } from './visible-interval';

type Batch = {
  id: string;
  paused: boolean;
  created_at: string;
  total: number;
  queued: number;
  running: number;
  completed: number;
  skipped: number;
  failed: number;
  cancelled: number;
  remaining_seconds: number;
  unknown: number;
  eta_seconds: number | null;
  compute_seconds: number;
};
type Action = 'pause' | 'resume' | 'cancel_waiting' | 'retry_failed';

export function BatchMonitor({ podcastId }: { podcastId: string }) {
  const { t } = useTranslation();
  const [items, setItems] = useState<Batch[]>();
  const [confirm, setConfirm] = useState<string>();
  const [pending, setPending] = useState(false);
  const [attempt, reload] = useState(0);
  const [error, setError] = useState('');
  const active = items?.some((b) => b.running || (!b.paused && b.queued));
  useEffect(() => {
    if (pending) return;
    const controller = new AbortController();
    const refresh = async () => {
      try {
        const { batches } = await api<{ batches: Batch[] }>(
          '/compute/batches?podcast_id=' + encodeURIComponent(podcastId),
          { signal: controller.signal },
        );
        if (!controller.signal.aborted) setItems(batches);
      } catch (reason) {
        if (!controller.signal.aborted)
          setError(
            reason instanceof ApiError && reason.status === 403
              ? 'podcasts.accessDenied'
              : 'compute.loadError',
          );
      }
    };
    if (!items && !error) void refresh();
    const stop = active && !error ? visibleInterval(() => void refresh(), 10000) : undefined;
    return () => {
      controller.abort();
      stop?.();
    };
  }, [podcastId, pending, active, attempt, !!items, error]);

  async function act(id: string, action: Action) {
    setPending(true);
    setError('');
    try {
      const batch = await api<Batch>('/compute/batches/' + id + '/actions', {
        method: 'POST',
        body: JSON.stringify({ action }),
      });
      setItems((list) => list?.map((item) => (item.id === id ? batch : item)));
      setConfirm(undefined);
    } catch (reason) {
      setError(
        reason instanceof ApiError && reason.status === 403
          ? 'podcasts.accessDenied'
          : 'compute.actionError',
      );
    } finally {
      setPending(false);
    }
  }
  return (
    <section className="batch-monitor" aria-label={t('compute.batches')}>
      {error && (
        <div role="alert">
          {t(error)}{' '}
          <button
            type="button"
            onClick={() => {
              setError('');
              setItems(undefined);
              reload(attempt + 1);
            }}
          >
            {t('transcriptionWorkers.retry')}
          </button>
        </div>
      )}
      {!items && !error && <span role="status">{t('compute.loading')}</span>}
      {items?.length === 0 && <span>{t('compute.empty')}</span>}
      {items?.map((b) => {
        const finished = b.completed + b.failed + b.cancelled + b.skipped;
        return (
          <article key={b.id}>
            <div className="batch-overview">
              <strong>
                {t(b.paused && b.queued ? 'compute.paused' : 'compute.done', {
                  completed: b.completed,
                  total: b.total,
                })}
              </strong>
              <time dateTime={b.created_at}>{new Date(b.created_at).toLocaleString()}</time>
              <Progress label={t('compute.progress')} value={finished} max={b.total} />
              <div className="muted">
                {(['running', 'queued', 'skipped', 'failed', 'cancelled'] as const)
                  .filter((key) => b[key])
                  .map((key) => t('compute.' + key, { total: b[key] }))
                  .join(' · ')}
              </div>
              <div className="muted">
                {[
                  b.remaining_seconds > 0 &&
                    t('compute.remaining', { duration: time(b.remaining_seconds) }),
                  b.unknown > 0 && t('episodeBatch.unknown', { total: b.unknown }),
                  b.compute_seconds > 0 &&
                    t('compute.elapsed', { duration: time(b.compute_seconds) }),
                  b.eta_seconds != null && t('compute.eta', { duration: time(b.eta_seconds) }),
                ]
                  .filter(Boolean)
                  .join(' · ')}
              </div>
            </div>
            <ControlRow className="batch-controls">
              {confirm === b.id && b.queued > 0 ? (
                <>
                  <span>{t('compute.sure', { total: b.queued })}</span>
                  <button type="button" disabled={pending} onClick={() => setConfirm(undefined)}>
                    {t('common.cancel')}
                  </button>
                  <button
                    type="button"
                    disabled={pending}
                    onClick={() => void act(b.id, 'cancel_waiting')}
                  >
                    {t('compute.confirm')}
                  </button>
                </>
              ) : (
                <>
                  {b.queued > 0 && (
                    <button
                      type="button"
                      disabled={pending}
                      onClick={() => void act(b.id, b.paused ? 'resume' : 'pause')}
                    >
                      {t(b.paused ? 'compute.resume' : 'compute.pause')}
                    </button>
                  )}
                  {b.failed > 0 && (
                    <button
                      type="button"
                      disabled={pending}
                      onClick={() => void act(b.id, 'retry_failed')}
                    >
                      {t('compute.retry')}
                    </button>
                  )}
                  {b.queued > 0 && (
                    <button
                      type="button"
                      className="text-button"
                      disabled={pending}
                      onClick={() => setConfirm(b.id)}
                    >
                      {t('compute.cancel')}
                    </button>
                  )}
                </>
              )}
            </ControlRow>
          </article>
        );
      })}
    </section>
  );
}
