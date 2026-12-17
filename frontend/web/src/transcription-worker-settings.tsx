import { useCallback, useEffect, useState, useRef, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { ApiError } from './api';
import { Icon } from './icons';
import { visibleInterval } from './visible-interval';
import { WorkerOverview, WorkerRow } from './worker-load';
import { copyTextToClipboard } from './clipboard';
import {
  authorizeWorker,
  type WorkerLibrary,
  type WorkerQueue,
  createTranscriptionWorker,
  listTranscriptionWorkers,
  revokeTranscriptionWorker,
  type TranscriptionWorker,
  type TranscriptionWorkerCreated,
} from './podcast-transcription';

export function TranscriptionWorkerSettings() {
  const { t } = useTranslation();
  const [workers, setWorkers] = useState<TranscriptionWorker[]>([]);
  const [libraries, setLibraries] = useState<WorkerLibrary[]>([]);
  const [queue, setQueue] = useState<WorkerQueue>();
  const [updated, setUpdated] = useState<Date>();
  const [refreshError, setRefreshError] = useState('');
  const request = useRef<AbortController | null>(null);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [name, setName] = useState('');
  const [creating, setCreating] = useState(false);
  const [revealed, setRevealed] = useState<TranscriptionWorkerCreated | null>(null);
  const [confirmRevokeId, setConfirmRevokeId] = useState<string | null>(null);
  const [revokingId, setRevokingId] = useState<string | null>(null);
  const [copyStatus, setCopyStatus] = useState('');

  const loadWorkers = useCallback(async (silent = false) => {
    if (silent && request.current) return;
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    if (!silent) setLoading(true);
    try {
      const data = await listTranscriptionWorkers(controller.signal);
      if (controller.signal.aborted) return;
      setWorkers(data.workers);
      setLibraries(data.libraries);
      setQueue(data.queue);
      setUpdated(new Date());
      setRefreshError('');
    } catch (reason) {
      if (controller.signal.aborted) return;
      if (reason instanceof ApiError && [401, 403].includes(reason.status)) {
        setWorkers([]);
        setQueue(undefined);
        setUpdated(undefined);
        setRevealed(null);
        setRefreshError('workerLoad.denied');
      } else setRefreshError('workerLoad.unavailable');
    } finally {
      if (!controller.signal.aborted) {
        request.current = null;
        setLoading(false);
      }
    }
  }, []);

  useEffect(() => {
    void loadWorkers();
    const stop = visibleInterval(() => void loadWorkers(true), 15000);
    return () => {
      stop();
      request.current?.abort();
    };
  }, [loadWorkers]);

  async function handleCreate(event: FormEvent) {
    event.preventDefault();
    setCreating(true);
    setError('');
    setCopyStatus('');
    try {
      const created = await createTranscriptionWorker(name.trim());
      setRevealed(created);
      setName('');
      await loadWorkers();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('transcriptionWorkers.createFailed'));
    } finally {
      setCreating(false);
    }
  }

  async function handleRevoke(workerId: string) {
    setRevokingId(workerId);
    setError('');
    try {
      await revokeTranscriptionWorker(workerId);
      setConfirmRevokeId(null);
      if (revealed?.worker.id === workerId) setRevealed(null);
      await loadWorkers();
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('transcriptionWorkers.revokeFailed'));
    } finally {
      setRevokingId(null);
    }
  }

  async function copyValue(value: string, labelKey: string) {
    const ok = await copyTextToClipboard(value);
    setCopyStatus(t(ok ? labelKey : 'settings.buildCopyFailed'));
  }

  const origin = typeof window !== 'undefined' ? window.location.origin : 'https://your-server';
  const quote = (value: string) => "'" + value.replaceAll("'", "'\\''") + "'";
  const enableLyrics = workers.some((w) => w.id === revealed?.worker.id && w.library_ids.length);
  const startCommand = revealed
    ? `WILDSTRING_WORKER_TOKEN=${quote(revealed.token)} wildstring-transcribe worker --server ${quote(origin)} --worker-name ${quote(revealed.worker.name)}${enableLyrics ? ' --job-types transcribe,voiceprint_only,lyrics_align' : ''}`
    : '';

  return (
    <section
      className="management-card cast-settings-card worker-monitor"
      aria-label={t('transcriptionWorkers.heading')}
      data-testid="transcription-workers-settings"
    >
      <header className="worker-monitor-heading">
        <h2>{t('transcriptionWorkers.heading')}</h2>
        {workers.length > 0 && (
          <span className="worker-online">
            {t('workerLoad.online', {
              online: workers.filter((w) => w.online).length,
              total: workers.length,
            })}
          </span>
        )}
        <div>
          {updated && (
            <small>{t('workerLoad.updated', { time: updated.toLocaleTimeString() })}</small>
          )}
          <button
            type="button"
            className="text-button"
            disabled={loading}
            aria-label={t('workerLoad.refresh')}
            title={t('workerLoad.refresh')}
            onClick={() => void loadWorkers()}
          >
            <Icon name="refresh" />
          </button>
        </div>
      </header>
      {refreshError && (
        <div role="alert" className="cast-error-banner">
          <span>{t(refreshError)}</span>
          <button type="button" className="text-button" onClick={() => void loadWorkers()}>
            {t('transcriptionWorkers.retry')}
          </button>
        </div>
      )}
      {queue && (workers.length > 0 || Object.values(queue).some(Boolean)) && (
        <WorkerOverview queue={queue} />
      )}
      {error && (
        <div className="cast-error-banner" role="alert">
          <span>{error}</span>
          <button
            type="button"
            className="text-button"
            onClick={() => {
              setError('');
              void loadWorkers();
            }}
          >
            {t('transcriptionWorkers.retry')}
          </button>
        </div>
      )}

      {loading && workers.length === 0 && (
        <div role="status" className="cast-node-row cast-node-skeleton">
          <span className="sr-only">{t('transcriptionWorkers.loading')}</span>
          <span className="cast-node-meta" aria-hidden="true">
            <span className="cast-status-pill" />
            <span className="cast-node-details" />
          </span>
          <span className="cast-node-actions" aria-hidden="true" />
        </div>
      )}

      {workers.length > 0 && (
        <div className="worker-table">
          <div aria-hidden="true" className="worker-columns worker-labels">
            <span>{t('workerLoad.node')}</span>
            <span>{t('workerLoad.work')}</span>
            <span>{t('workerLoad.gpu')}</span>
            <span>{t('workerLoad.speed')}</span>
          </div>
          {workers.map((worker) => (
            <WorkerRow key={worker.id} worker={worker}>
              <div className="worker-admin">
                {worker.protocol_version !== 1 ? (
                  <p className="muted">{t('compute.upgrade')}</p>
                ) : (
                  <WorkerGrants
                    worker={worker}
                    libraries={libraries}
                    saved={(ids) => {
                      setWorkers((list) =>
                        list.map((w) => (w.id === worker.id ? { ...w, library_ids: ids } : w)),
                      );
                      void loadWorkers();
                    }}
                  />
                )}
                <div className="cast-node-actions">
                  {confirmRevokeId === worker.id ? (
                    <>
                      <button
                        type="button"
                        className="cast-danger-button"
                        disabled={revokingId === worker.id}
                        onClick={() => void handleRevoke(worker.id)}
                      >
                        {t('transcriptionWorkers.confirmRevoke')}
                      </button>
                      <button
                        type="button"
                        onClick={() => setConfirmRevokeId(null)}
                        disabled={revokingId === worker.id}
                      >
                        {t('transcriptionWorkers.cancel')}
                      </button>
                    </>
                  ) : (
                    <button
                      type="button"
                      className="cast-danger-button"
                      onClick={() => setConfirmRevokeId(worker.id)}
                    >
                      {t('transcriptionWorkers.revoke')}
                    </button>
                  )}
                </div>
              </div>
            </WorkerRow>
          ))}
        </div>
      )}
      {refreshError !== 'workerLoad.denied' && (
        <>
          <form
            className="cast-settings-form"
            aria-label={t('transcriptionWorkers.create')}
            onSubmit={handleCreate}
          >
            <input
              type="text"
              value={name}
              required
              pattern=".*\S.*"
              maxLength={64}
              onChange={(event) => setName(event.target.value)}
              placeholder={t('transcriptionWorkers.namePlaceholder')}
              aria-label={t('transcriptionWorkers.nameLabel')}
            />
            <button type="submit" className="primary" disabled={creating}>
              {creating ? t('transcriptionWorkers.creating') : t('transcriptionWorkers.create')}
            </button>
            {!loading && !error && !refreshError && !revealed && workers.length === 0 && (
              <p className="muted">{t('transcriptionWorkers.empty')}</p>
            )}
          </form>

          {revealed && (
            <div className="cast-token-reveal" data-testid="transcription-token-reveal">
              <header>
                <strong>
                  {t('transcriptionWorkers.tokenRevealTitle', { name: revealed.worker.name })}
                </strong>
                <button
                  type="button"
                  className="text-button"
                  onClick={() => {
                    setRevealed(null);
                    setCopyStatus('');
                  }}
                >
                  {t('transcriptionWorkers.acknowledgeToken')}
                </button>
              </header>
              <code data-testid="transcription-created-token">{revealed.token}</code>
              <code data-testid="transcription-start-command">{startCommand}</code>
              <div className="cast-token-actions">
                <button
                  type="button"
                  onClick={() => void copyValue(revealed.token, 'transcriptionWorkers.copiedToken')}
                >
                  {t('transcriptionWorkers.copyToken')}
                </button>
                <button
                  type="button"
                  onClick={() => void copyValue(startCommand, 'transcriptionWorkers.copiedCommand')}
                >
                  {t('transcriptionWorkers.copyCommand')}
                </button>
              </div>
              {copyStatus && <p className="about-status">{copyStatus}</p>}
            </div>
          )}
        </>
      )}
    </section>
  );
}

function WorkerGrants({
  worker,
  libraries,
  saved,
}: {
  worker: TranscriptionWorker;
  libraries: WorkerLibrary[];
  saved: (ids: string[]) => void;
}) {
  const { t } = useTranslation();
  const [changes, edit] = useState<string[]>();
  const draft = changes ?? worker.library_ids;
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState(false);
  const dirty =
    draft.length !== worker.library_ids.length ||
    draft.some((id) => !worker.library_ids.includes(id));
  async function save() {
    setError(false);
    setSaving(true);
    try {
      const { library_ids } = await authorizeWorker(worker.id, draft);
      saved(library_ids);
      edit(undefined);
    } catch {
      setError(true);
    } finally {
      setSaving(false);
    }
  }
  return (
    <details className="worker-grants">
      <summary>{t('compute.grants', { total: worker.library_ids.length })}</summary>
      {libraries.length === 0 ? (
        <p className="muted">{t('compute.noLibrary')}</p>
      ) : (
        <>
          <p className="muted">{t('compute.grantHelp')}</p>
          <div className="worker-grant-options">
            {libraries.map((lib) => (
              <label key={lib.id}>
                <input
                  type="checkbox"
                  checked={draft.includes(lib.id)}
                  disabled={saving}
                  onChange={(e) =>
                    edit(
                      e.target.checked ? [...draft, lib.id] : draft.filter((id) => id !== lib.id),
                    )
                  }
                />
                {lib.name}
              </label>
            ))}
            <button type="button" disabled={!dirty || saving} onClick={() => void save()}>
              {t('compute.save')}
            </button>
          </div>
          {worker.library_ids.length > 0 &&
            !worker.capabilities.job_types?.includes('lyrics_align') && (
              <p className="muted">
                {t('compute.start')}{' '}
                <code>--job-types transcribe,voiceprint_only,lyrics_align</code>
              </p>
            )}
          {error && <p role="alert">{t('compute.saveError')}</p>}
        </>
      )}
    </details>
  );
}
