import { useCallback, useEffect, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { copyTextToClipboard } from './clipboard';
import {
  createTranscriptionWorker,
  listTranscriptionWorkers,
  revokeTranscriptionWorker,
  type TranscriptionWorker,
  type TranscriptionWorkerCreated,
} from './podcast-transcription';

export function TranscriptionWorkerSettings() {
  const { t } = useTranslation();
  const [workers, setWorkers] = useState<TranscriptionWorker[]>([]);
  const [loading, setLoading] = useState(true);
  const [error, setError] = useState('');
  const [name, setName] = useState('');
  const [creating, setCreating] = useState(false);
  const [revealed, setRevealed] = useState<TranscriptionWorkerCreated | null>(null);
  const [confirmRevokeId, setConfirmRevokeId] = useState<string | null>(null);
  const [revokingId, setRevokingId] = useState<string | null>(null);
  const [copyStatus, setCopyStatus] = useState('');

  const loadWorkers = useCallback(async () => {
    setLoading(true);
    setError('');
    try {
      setWorkers(await listTranscriptionWorkers());
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('transcriptionWorkers.loadFailed'));
    } finally {
      setLoading(false);
    }
  }, [t]);

  useEffect(() => {
    void loadWorkers();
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
  const startCommand = revealed
    ? `WILDSTRING_WORKER_TOKEN=${quote(revealed.token)} wildstring-transcribe worker --server ${quote(origin)} --worker-name ${quote(revealed.worker.name)}`
    : '';

  return (
    <section
      className="management-card cast-settings-card"
      aria-label={t('transcriptionWorkers.heading')}
      data-testid="transcription-workers-settings"
    >
      <h2>{t('transcriptionWorkers.heading')}</h2>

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
        {!loading && !error && !revealed && workers.length === 0 && (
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

      {error && (
        <div className="cast-error-banner" role="alert">
          <span>{error}</span>
          <button type="button" className="text-button" onClick={() => void loadWorkers()}>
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
        <div className="cast-node-list">
          {workers.map((worker) => {
            const caps = worker.capabilities ?? {};
            const engines = Array.isArray(caps.engines) ? caps.engines : [];
            const vps = Array.isArray(caps.voiceprint_backends) ? caps.voiceprint_backends : [];
            const details = [
              `${worker.token_prefix}…`,
              typeof caps.device === 'string' && caps.device ? caps.device : '',
              engines.length ? engines.join('/') : '',
              vps.length ? vps.join('/') : '',
            ]
              .filter(Boolean)
              .join(' · ');
            return (
              <div
                key={worker.id}
                className="cast-node-row"
                data-testid={`transcription-worker-row-${worker.name}`}
              >
                <div className="cast-node-meta">
                  <div className="cast-node-meta-top">
                    <strong>{worker.name}</strong>
                    <span className={`cast-status-pill ${worker.online ? 'online' : ''}`}>
                      {worker.online
                        ? t('transcriptionWorkers.online')
                        : t('transcriptionWorkers.offline')}
                    </span>
                  </div>
                  <span className="cast-node-details">{details}</span>
                </div>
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
            );
          })}
        </div>
      )}
    </section>
  );
}
