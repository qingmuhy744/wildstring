import { Progress } from './ui/feedback';
import { ControlRow, Select } from './ui/controls';
import { useTranslation } from 'react-i18next';
import { hints } from './help-content';
import { useEffect, useRef, useState } from 'react';
import { api } from './api';
import { JobDiagnostics, jobStatus, type ProviderJob } from './provider-diagnostics';
import { ModalShell } from './ui/overlays';

export type RefreshTarget = {
  libraryId?: string;
  scope: 'track' | 'album' | 'library';
  id?: string;
  label: string;
};
interface RefreshBatch {
  total: number;
  queued: number;
  running: number;
  completed: number;
  failed: number;
  no_match: number;
  stale: number;
  items: ProviderJob[];
  truncated: boolean;
}
export function useRefreshProgress(batchId?: string, libraryId?: string) {
  const { t } = useTranslation();
  const [batch, setBatch] = useState<RefreshBatch | null>(null);
  const [statusError, setStatusError] = useState('');
  const [retry, setRetry] = useState(0);
  useEffect(() => {
    if (!batchId) {
      setBatch(null);
      setStatusError('');
      return;
    }
    const controller = new AbortController();
    const path = `/manage/providers/refresh/${encodeURIComponent(batchId)}`;
    let timer: ReturnType<typeof setTimeout> | undefined;
    const delays = [300, 600, 1200, 2000];
    let attempt = 0;
    setStatusError('');
    async function load() {
      try {
        const response = await api<RefreshBatch>(path, { libraryId, signal: controller.signal });
        if (controller.signal.aborted) return;
        setBatch(response);
        setStatusError('');
        if (response.queued + response.running > 0) {
          const delay = delays[Math.min(attempt, delays.length - 1)];
          attempt += 1;
          timer = setTimeout(() => void load(), delay);
        }
      } catch {
        if (!controller.signal.aborted) setStatusError(t('metadataRefresh.statusReadError'));
      }
    }
    void load();
    return () => {
      controller.abort();
      clearTimeout(timer);
    };
  }, [batchId, retry, libraryId]);
  return { batch, statusError, retryProgress: () => setRetry((value) => value + 1) };
}

export function MetadataRefreshDialog({
  target,
  onClose,
  onQueued,
  onReviewBatch,
  forceOnline = false,
}: {
  target: RefreshTarget;
  onClose: () => void;
  onQueued?: () => void;
  onReviewBatch?: (batchId: string) => void;
  forceOnline?: boolean;
}) {
  const { t } = useTranslation();
  const { libraryId } = target;
  const pending = useRef(false);
  const progress = useRef<HTMLParagraphElement>(null);
  const [mode, setMode] = useState(forceOnline ? 'all' : 'missing'),
    [force, setForce] = useState(forceOnline);
  const [availableSources, setAvailableSources] = useState<{ id: string; name: string }[]>([]),
    [checkedSources, setCheckedSources] = useState<string[]>([]);
  const [busy, setBusy] = useState(false),
    [message, setMessage] = useState(''),
    [done, setDone] = useState(false);
  const [batchId, setBatchId] = useState('');
  const { batch, statusError, retryProgress } = useRefreshProgress(batchId, libraryId);
  useEffect(() => {
    const controller = new AbortController();
    void api<{ items: { id: string; name: string }[] }>('/manage/providers/sources', {
      libraryId,
      signal: controller.signal,
    })
      .then((response) => {
        if (controller.signal.aborted) return;
        const items = response.items || [];
        setAvailableSources(items);
        setCheckedSources(items.map((item) => item.id));
      })
      .catch(() => {});
    return () => controller.abort();
  }, [libraryId]);
  useEffect(() => {
    if (done) {
      progress.current?.focus({ preventScroll: true });
      progress.current?.closest('.scroll-dialog-body')?.scrollTo(0, 0);
    }
  }, [done]);
  const selectedInOrder = availableSources
    .filter((source) => checkedSources.includes(source.id))
    .map((source) => source.id);
  const sourcesMissingSelection = availableSources.length >= 2 && selectedInOrder.length === 0;
  async function submit() {
    if (pending.current || done || sourcesMissingSelection) return;
    pending.current = true;
    setBusy(true);
    setMessage(t('metadataRefresh.submitting'));
    const narrowedSources =
      availableSources.length >= 2 && selectedInOrder.length < availableSources.length
        ? selectedInOrder
        : null;
    try {
      const result = await api<{
        queued: number;
        already_active: number;
        total: number;
        batch_id: string;
      }>('/manage/providers/refresh', {
        libraryId,
        method: 'POST',
        body: JSON.stringify({
          scope: target.scope,
          ...(target.id ? { id: target.id } : {}),
          mode,
          force,
          ...(narrowedSources ? { sources: narrowedSources } : {}),
        }),
      });
      const upgraded = (result as { upgraded?: number }).upgraded || 0;
      const intents = (result as { refresh_intents?: number }).refresh_intents || 0;
      setMessage(
        result.total
          ? result.queued === 0 && result.already_active === result.total && !upgraded && !intents
            ? t('metadataRefresh.allAlreadyQueued', { total: result.total })
            : t('metadataRefresh.queuedNotice', {
                queued: result.queued,
                alreadyActive: result.already_active,
                intentSuffix:
                  upgraded || intents
                    ? t('metadataRefresh.refreshIntentUpdated', { count: upgraded + intents })
                    : '',
              })
          : t('metadataRefresh.noTracksToUpdate'),
      );
      setDone(true);
      setBatchId(result.batch_id || '');
      onQueued?.();
    } catch (error) {
      setMessage(error instanceof Error ? error.message : t('metadataRefresh.submitFailed'));
    } finally {
      pending.current = false;
      setBusy(false);
    }
  }
  const active = !!batchId && (!batch || batch.queued + batch.running > 0);
  const finished = batch ? batch.completed + batch.failed + batch.no_match + batch.stale : 0;
  return (
    <ModalShell
      layout="custom"
      className="metadata-refresh-dialog scroll-dialog"
      aria-label={t('metadataRefresh.dialogAria')}
      title={t('metadataRefresh.heading')}
      closeLabel={t('metadataRefresh.closeAria')}
      onClose={onClose}
      closeDisabled={busy}
    >
      <div className="scroll-dialog-body">
        <p>{target.label}</p>
        {!done ? (
          <fieldset className="settings-section-card" disabled={busy}>
            <label>
              {t('metadataRefresh.updateMode')}
              <Select
                aria-label={t('metadataRefresh.updateMode')}
                value={mode}
                onValueChange={setMode}
                items={[
                  { value: 'missing', label: t('metadataRefresh.modeMissing') },
                  { value: 'all', label: t('metadataRefresh.modeAll') },
                ]}
              />
            </label>
            <label className="check-label">
              <input
                type="checkbox"
                disabled={forceOnline}
                checked={force}
                onChange={(e) => setForce(e.target.checked)}
              />
              {t('metadataRefresh.forceRequery')}
            </label>
            {!forceOnline && <p className="muted">{t('metadataRefresh.forceRequeryHelp')}</p>}
            {availableSources.length >= 2 && (
              <div
                className="source-checkbox-group"
                role="group"
                aria-label={t('metadataRefresh.sourcesLabel')}
              >
                <span className="source-checkbox-title">{t('metadataRefresh.sourcesLabel')}</span>
                <div className="source-checkbox-list">
                  {availableSources.map((source) => (
                    <label className="check-label" key={source.id}>
                      <input
                        type="checkbox"
                        checked={checkedSources.includes(source.id)}
                        onChange={(e) =>
                          setCheckedSources((prev) =>
                            e.target.checked
                              ? [...prev, source.id]
                              : prev.filter((item) => item !== source.id),
                          )
                        }
                      />
                      {source.name}
                    </label>
                  ))}
                </div>
              </div>
            )}
          </fieldset>
        ) : (
          <p className="muted">
            {t('metadataRefresh.currentSettingsSummary', {
              mode:
                mode === 'all' ? t('metadataRefresh.modeAll') : t('metadataRefresh.modeMissing'),
              force: force
                ? t('metadataRefresh.forceOnlineLabel')
                : t('metadataRefresh.reuseRecentLabel'),
            })}
          </p>
        )}
        <p className="muted">{t('metadataRefresh.noticeSuggestionsFirst')}</p>
        <p ref={progress} tabIndex={-1} role="status" aria-live="polite">
          {batch ? t('metadataRefresh.batchSubmitted') : message}
          {batchId && (
            <>
              <br />
              {batch
                ? t('metadataRefresh.batchProgress', {
                    total: batch.total,
                    finished,
                    queued: batch.queued,
                    running: batch.running,
                  })
                : t('metadataRefresh.loadingProgress')}
              {batch && !active ? t('metadataRefresh.batchCompletedSuffix') : ''}
            </>
          )}
        </p>
        {batch && (
          <section
            className="metadata-batch-results"
            aria-label={t('metadataRefresh.batchResultsAria')}
          >
            <Progress
              label={t('metadataRefresh.batchProgressAria')}
              max={batch.total || 1}
              value={finished}
            />
            <p className="muted">
              {t('metadataRefresh.batchStats', {
                completed: batch.completed,
                failed: batch.failed,
                noMatch: batch.no_match,
                stale: batch.stale,
              })}
            </p>
            <ul className="metadata-batch-tracks">
              {batch.items.map((job) => (
                <li key={job.id}>
                  <strong>{job.title || t('metadataRefresh.defaultTrackTitle')}</strong>
                  <span>{t(jobStatus[job.status] || 'providerDiagnostics.statusUnknown')}</span>
                  <JobDiagnostics job={job} />
                </li>
              ))}
            </ul>
            {batch.truncated && (
              <p className="muted">
                {t('metadataRefresh.truncatedNotice', { count: batch.items.length })}
              </p>
            )}
          </section>
        )}
        {statusError && (
          <div className="error" role="alert">
            <p>{statusError}</p>
            <button onClick={retryProgress}>{t('metadataRefresh.retryProgress')}</button>
          </div>
        )}
        {done && active && (
          <p className="muted">{t('metadataRefresh.backgroundContinuationNotice')}</p>
        )}
      </div>
      <ControlRow as="footer" className="scroll-dialog-footer">
        <button onClick={onClose} disabled={busy}>
          {done
            ? active
              ? t('metadataRefresh.closeBackground')
              : t('metadataRefresh.doneButton')
            : t('metadataRefresh.cancelButton')}
        </button>
        {!done && (
          <button
            className="primary"
            disabled={busy || sourcesMissingSelection}
            onClick={() => void submit()}
          >
            {busy ? t('metadataRefresh.submittingButton') : t('metadataRefresh.startButton')}
          </button>
        )}
        {batchId && batch && batch.completed > 0 && onReviewBatch && (
          <button className="primary" onClick={() => onReviewBatch(batchId)}>
            {t('metadataRefresh.reviewBatch')}
          </button>
        )}
      </ControlRow>
    </ModalShell>
  );
}
const names: Record<string, string> = { musicbrainz: 'MusicBrainz', lastfm: 'Last.fm' };
export function ProviderPriority({
  value,
  onChange,
}: {
  value: string[];
  onChange: (value: string[]) => void;
}) {
  const { t } = useTranslation();
  const list = useRef<HTMLOListElement>(null);
  const drag = useRef<{ from: number; to: number; pointer: number; centers: number[] } | null>(
    null,
  );
  const [over, setOver] = useState<number | null>(null);
  function move(from: number, to: number) {
    if (from === to || to < 0 || to >= value.length) return;
    const next = [...value];
    next.splice(to, 0, next.splice(from, 1)[0]);
    onChange(next);
    requestAnimationFrame(() =>
      list.current?.querySelectorAll<HTMLButtonElement>('button')[to]?.focus(),
    );
  }
  return (
    <>
      <p id="provider-priority-help" className="muted">
        {t('metadataRefresh.providerPriorityHelp')}
      </p>
      <ol
        ref={list}
        className="provider-priority"
        aria-label={t('metadataRefresh.providerPriorityAria')}
        data-help={hints.providerPriority}
      >
        {value.map((source, index) => (
          <li key={source} className={over === index ? 'priority-target' : ''}>
            <button
              className="icon-button"
              aria-label={t('metadataRefresh.dragPriorityAria', {
                source: names[source] || source,
              })}
              aria-describedby="provider-priority-help"
              onPointerDown={(event) => {
                if (!event.isPrimary || event.button !== 0) return;
                event.preventDefault();
                event.currentTarget.setPointerCapture(event.pointerId);
                drag.current = {
                  from: index,
                  to: index,
                  pointer: event.pointerId,
                  centers: Array.from(list.current!.children, (node) => {
                    const b = node.getBoundingClientRect();
                    return (b.top + b.bottom) / 2;
                  }),
                };
                setOver(index);
              }}
              onPointerMove={(event) => {
                const current = drag.current;
                if (!current || event.pointerId !== current.pointer) return;
                current.to = current.centers.reduce(
                  (best, center, i) =>
                    Math.abs(center - event.clientY) <
                    Math.abs(current.centers[best] - event.clientY)
                      ? i
                      : best,
                  0,
                );
                setOver(current.to);
              }}
              onPointerUp={(event) => {
                const current = drag.current;
                if (!current || event.pointerId !== current.pointer) return;
                drag.current = null;
                setOver(null);
                move(current.from, current.to);
              }}
              onPointerCancel={() => {
                drag.current = null;
                setOver(null);
              }}
              onLostPointerCapture={() => {
                drag.current = null;
                setOver(null);
              }}
              onKeyDown={(event) => {
                if (event.key === 'Escape') {
                  drag.current = null;
                  setOver(null);
                  return;
                }
                const direction = event.key === 'ArrowUp' ? -1 : event.key === 'ArrowDown' ? 1 : 0;
                if (direction) {
                  event.preventDefault();
                  move(index, index + direction);
                }
              }}
            >
              <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" aria-hidden="true">
                <path d="M5 7h14M5 12h14M5 17h14" strokeWidth="1.6" strokeLinecap="round" />
              </svg>
            </button>
            <span>
              {index + 1}. {names[source]}
            </span>
          </li>
        ))}
      </ol>
    </>
  );
}
