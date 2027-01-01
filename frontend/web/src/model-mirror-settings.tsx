import { useId, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, localizedErrorCodeMessage } from './api';
import { Button, ControlRow, EmptyState, LoadingPlaceholder, Progress, confirmAction } from './ui';
import { useVisiblePoll } from './visible-interval';
import { errorFeedback, useWorkspaceResource } from './workspace-ui';
import './model-mirror-settings.css';

type ModelPack = {
  pack_id: 'zonos3-mini' | 'hy-mt3-1.8b-q4_k_m';
  source: string;
  license: string;
};

type ModelCatalog = {
  packs: ModelPack[];
  attribution: { project: string; license: string };
};

type PackProgress = {
  status: 'idle' | 'partial' | 'downloading' | 'verifying' | 'ready' | 'failed';
  downloaded_bytes: number;
  expected_size_bytes: number;
  error?: string;
};

function modelSize(bytes: number) {
  if (bytes >= 1e9) return `${(bytes / 1e9).toFixed(2)} GB`;
  if (bytes >= 1e6) return `${(bytes / 1e6).toFixed(1)} MB`;
  if (bytes >= 1e3) return `${(bytes / 1e3).toFixed(1)} KB`;
  return `${bytes} B`;
}

export function ModelMirrorSettings() {
  const { t } = useTranslation();
  const [denied, setDenied] = useState(false);
  const { value, error, unsupported, reload, loading } = useWorkspaceResource<ModelCatalog>(
    denied ? null : '/models/on-device',
  );

  if (denied) return <EmptyState state="denied" title={t('errors.permission_required')} />;
  return (
    <section className="management-card model-mirror" aria-label={t('modelMirror.heading')}>
      <h2>{t('modelMirror.heading')}</h2>
      {(error || unsupported || value?.packs.length === 0) && (
        <EmptyState
          state={value?.packs.length === 0 ? 'empty' : 'error'}
          title={t(value?.packs.length === 0 ? 'modelMirror.empty' : 'modelMirror.listFailed')}
          detail={unsupported ? t('common.unsupportedServer') : error}
          action={
            <Button onClick={reload} loading={loading}>
              {t('transcriptionWorkers.retry')}
            </Button>
          }
        />
      )}
      {!value && loading && (
        <LoadingPlaceholder role="status" className="model-mirror-loading">
          {t('common.loading')}
        </LoadingPlaceholder>
      )}
      {value && (
        <>
          <div className="model-mirror-list">
            {value.packs.map((pack) => (
              <ModelPackRow key={pack.pack_id} pack={pack} onDenied={() => setDenied(true)} />
            ))}
          </div>
          <footer className="muted">
            <div>{t('modelMirror.storage')}</div>
            <div>{t('modelMirror.credit', value.attribution)}</div>
          </footer>
        </>
      )}
    </section>
  );
}

function ModelPackRow({ pack, onDenied }: { pack: ModelPack; onDenied: () => void }) {
  const { t } = useTranslation();
  const name = t(
    pack.pack_id === 'zonos3-mini' ? 'modelMirror.narration' : 'modelMirror.translation',
  );
  const path = `/manage/on-device-models/${encodeURIComponent(pack.pack_id)}`;
  const hintId = useId();
  const [progress, setProgress] = useState<PackProgress>();
  const [readError, setReadError] = useState<ReactNode>();
  const [actionError, setActionError] = useState<ReactNode>();
  const [pending, setPending] = useState<'prefetch' | 'clear'>();
  const status = progress?.status;
  const active = status === 'downloading' || status === 'verifying';

  const refresh = useVisiblePoll(path, active ? 2000 : null, async (signal) => {
    try {
      const result = await api<PackProgress>(path, { signal });
      if (signal.aborted) return;
      setProgress(result);
      setReadError(undefined);
      if (result.status !== status) setActionError(undefined);
    } catch (reason) {
      if (signal.aborted) return;
      if (reason instanceof ApiError && [401, 403].includes(reason.status)) return onDenied();
      setReadError(errorFeedback(reason, t('modelMirror.statusFailed')));
    }
  });

  async function change(action: 'prefetch' | 'clear') {
    if (action === 'clear' && !(await confirmAction(t('modelMirror.confirmClear', { name }))))
      return;
    setPending(action);
    setActionError(undefined);
    try {
      if (action === 'clear') {
        await api(path, { method: 'DELETE' });
        setProgress(undefined);
      } else {
        const result = await api<Pick<PackProgress, 'status'>>(`${path}/prefetch`, {
          method: 'POST',
        });
        setProgress(
          (current) => current && { ...current, status: result.status, error: undefined },
        );
      }
      refresh();
    } catch (reason) {
      if (reason instanceof ApiError && [401, 403].includes(reason.status)) return onDenied();
      const message = reason instanceof ApiError && localizedErrorCodeMessage(reason.code);
      setActionError(errorFeedback(reason, message || t('common.actionError')));
      if (reason instanceof ApiError && [409, 507].includes(reason.status)) refresh();
    } finally {
      setPending(undefined);
    }
  }

  const amount =
    progress &&
    `${modelSize(progress.downloaded_bytes)} / ${modelSize(progress.expected_size_bytes)} · ${Math.floor((100 * progress.downloaded_bytes) / progress.expected_size_bytes)}%`;
  const failure =
    actionError ||
    (status === 'failed' &&
      (localizedErrorCodeMessage(progress?.error) || t('modelMirror.failed')));

  return (
    <article aria-label={name}>
      <div>
        <header>
          <strong>{name}</strong>
          {status && (
            <span className="workspace-badge" data-status={status} role="status">
              {t(`modelMirror.status.${status}`)}
            </span>
          )}
        </header>
        <small className="model-mirror-source">
          <span>{t('modelMirror.source', pack)}</span>
          <span className="workspace-badge" title={t('modelMirror.license', pack)}>
            {pack.license}
          </span>
        </small>
      </div>
      {progress ? (
        <div className="model-mirror-progress tnum">
          {amount}
          <Progress
            label={name}
            value={progress.downloaded_bytes}
            max={progress.expected_size_bytes}
            aria-valuetext={amount}
          />
        </div>
      ) : (
        !readError && <LoadingPlaceholder role="status">{t('common.loading')}</LoadingPlaceholder>
      )}
      {readError ? (
        <EmptyState
          state="error"
          title={readError}
          action={<Button onClick={refresh}>{t('transcriptionWorkers.retry')}</Button>}
        />
      ) : (
        progress && (
          <ControlRow>
            {!active && status !== 'ready' && (
              <Button
                variant="tonal"
                loading={pending === 'prefetch'}
                disabled={!!pending}
                onClick={() => change('prefetch')}
              >
                {t(
                  status === 'partial'
                    ? 'modelMirror.resume'
                    : status === 'failed'
                      ? 'transcriptionWorkers.retry'
                      : 'modelMirror.prefetch',
                )}
              </Button>
            )}
            {(active || progress.downloaded_bytes > 0) && (
              <Button
                variant="danger"
                loading={pending === 'clear'}
                disabled={active || !!pending}
                aria-describedby={active ? hintId : undefined}
                onClick={() => change('clear')}
              >
                {t('modelMirror.clear')}
              </Button>
            )}
          </ControlRow>
        )
      )}
      {active && <small id={hintId}>{t('modelMirror.busy')}</small>}
      {failure && (
        <div role="alert" className="error">
          {failure}
        </div>
      )}
    </article>
  );
}
