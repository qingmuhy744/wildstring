import { useEffect, useId, useRef, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import type { OpenDrafts, AgentConnection, BookCurationJob } from './agent-api';
import { api, errorCodeMessage } from './api';
import { openModalDialog } from './modal-dialog';
import { connectionLabel } from './model-connection';
import { notifyInboxChanged } from './notifications';
import { errorText } from './workspace-ui';
import './book-curation.css';

type BatchRequest =
  | { mode: 'scan'; seed_book_ids: string[] }
  | { mode: 'selection'; book_ids: string[]; instructions?: string };

export function useBookCurationBatch() {
  const { i18n } = useTranslation();
  const controller = useRef<AbortController | null>(null);
  const [running, setRunning] = useState(false);
  const [job, setJob] = useState<BookCurationJob | null>(null);
  const [error, setError] = useState('');

  useEffect(() => () => controller.current?.abort(), []);

  function clear() {
    setJob(null);
    setError('');
  }

  async function run(
    libraryId: string,
    request: BatchRequest,
    connectionId: string,
    maxCalls: number,
  ) {
    if (controller.current) return;
    const { signal } = (controller.current = new AbortController());
    clear();
    setRunning(true);
    try {
      let result = await api<BookCurationJob>(`/agent/book-libraries/${libraryId}/curate-batch`, {
        method: 'POST',
        body: JSON.stringify({
          ...request,
          connection_id: connectionId,
          max_calls: maxCalls,
          locale: i18n.language.startsWith('zh') ? 'zh-CN' : 'en',
        }),
        signal,
      });
      while (result.status === 'running') {
        await new Promise<void>((resolve) => window.setTimeout(resolve, 1000));
        if (signal.aborted) return;
        result = await api<BookCurationJob>(`/agent/book-curation-jobs/${result.job_id}`, {
          signal,
        });
      }
      setJob(result);
      if (result.status === 'completed') notifyInboxChanged();
      else if (result.status === 'failed') setError(errorCodeMessage(result.error_code ?? ''));
    } catch (cause) {
      if (!signal.aborted) setError(errorText(cause));
    } finally {
      controller.current = null;
      if (!signal.aborted) setRunning(false);
    }
  }

  return { clear, run, running, job, error };
}

export const MIN_BOOK_CURATION_MAX_CALLS = 1;
export const DEFAULT_BOOK_CURATION_MAX_CALLS = 8;
export const MAX_BOOK_CURATION_MAX_CALLS = 24;

export function parseBookCurationMaxCalls(raw: string): number | null {
  const trimmed = raw.trim();
  if (!/^\d+$/.test(trimmed)) return null;
  const value = Number(trimmed);
  return Number.isInteger(value) &&
    value >= MIN_BOOK_CURATION_MAX_CALLS &&
    value <= MAX_BOOK_CURATION_MAX_CALLS
    ? value
    : null;
}

export function BookCurationConnectionField({
  connections,
  connectionId,
  onConnection,
  disabled,
}: {
  connections: AgentConnection[];
  connectionId: string;
  onConnection: (id: string) => void;
  disabled: boolean;
}) {
  const { t } = useTranslation();
  return (
    <div className="book-curation-batch-fields">
      <label>
        {t('modelConnection.defaultLabel')}
        <select
          value={connectionId}
          disabled={disabled}
          onChange={(event) => onConnection(event.target.value)}
        >
          {connections.map((item) => (
            <option key={item.id} value={item.id}>
              {connectionLabel(item, t)}
            </option>
          ))}
        </select>
      </label>
    </div>
  );
}

export function BookCurationAdvancedFields({
  maxCalls,
  onMaxCalls,
  disabled,
}: {
  maxCalls: string;
  onMaxCalls: (count: string) => void;
  disabled: boolean;
}) {
  const { t } = useTranslation();
  const invalid = parseBookCurationMaxCalls(maxCalls) === null;
  return (
    <details className="book-curation-advanced">
      <summary>{t('bookCurationBatch.advanced')}</summary>
      <div className="book-curation-advanced-body">
        <label>
          {t('bookCurationBatch.maxCalls')}
          <input
            className="tnum"
            type="number"
            min={MIN_BOOK_CURATION_MAX_CALLS}
            max={MAX_BOOK_CURATION_MAX_CALLS}
            step={1}
            aria-invalid={invalid || undefined}
            value={maxCalls}
            disabled={disabled}
            onChange={(event) => onMaxCalls(event.target.value)}
          />
        </label>
        {invalid && (
          <p role="alert" className="book-curation-field-error">
            {t('bookCurationBatch.maxCallsInvalid')}
          </p>
        )}
      </div>
    </details>
  );
}

export function BookCurationBatchStatus({
  batch,
  scan,
  onOpenDrafts,
}: {
  batch: ReturnType<typeof useBookCurationBatch>;
  scan?: boolean;
  onOpenDrafts?: OpenDrafts;
}) {
  const { t } = useTranslation();
  const { running, job, error } = batch;
  if (running) return <p role="status">{t('bookCurationBatch.running')}</p>;
  if (error)
    return (
      <p role="alert">
        {t(scan ? 'bookCurationBatch.scanFailed' : 'bookCurationBatch.failed', { error })}
      </p>
    );
  if (!job) return null;
  if (job.status === 'skipped_clean') return <p role="status">{t('bookCurationBatch.clean')}</p>;
  if (!job.draft_ids.length)
    return <p role="status">{job.summary || t('bookCurationBatch.noChanges')}</p>;
  return (
    <div className="book-curation-batch-result">
      <p role="status" className="tnum">
        {t('bookCurationBatch.drafts', { count: job.draft_ids.length })}
      </p>
      {job.summary && <p>{job.summary}</p>}
      {onOpenDrafts && (
        <button
          type="button"
          onClick={() =>
            onOpenDrafts({
              draftIds: job.draft_ids,
              title: t(scan || job.mode === 'scan' ? 'review.scan' : 'review.batch'),
              summary: job.summary,
              traceId: job.trace_id ?? undefined,
            })
          }
        >
          {t('bookCurationBatch.openDrafts', { count: job.draft_ids.length })}
        </button>
      )}
    </div>
  );
}

export function BookCurationBatchDialog({
  books,
  connections,
  batch,
  onClose,
  onOpenDrafts,
}: {
  books: { id: string; library_id: string }[];
  connections: AgentConnection[];
  batch: ReturnType<typeof useBookCurationBatch>;
  onClose: () => void;
  onOpenDrafts?: OpenDrafts;
}) {
  const { t } = useTranslation();
  const titleId = useId();
  const dialog = useRef<HTMLDialogElement>(null);
  const [chosenId, setChosenId] = useState('');
  const [maxCalls, setMaxCalls] = useState(String(DEFAULT_BOOK_CURATION_MAX_CALLS));
  const [instructions, setInstructions] = useState('');
  const connectionId =
    connections.find((item) => item.id === chosenId)?.id ?? connections[0]?.id ?? '';
  const libraryId = books[0]?.library_id;
  const mixed = books.some((book) => book.library_id !== libraryId);
  const parsedMaxCalls = parseBookCurationMaxCalls(maxCalls);
  const blocked =
    mixed || !libraryId || books.length > 50 || !connectionId || parsedMaxCalls === null;
  const completed = batch.job?.status === 'completed';

  useEffect(() => openModalDialog(dialog.current), []);

  function submit(event: FormEvent) {
    event.preventDefault();
    if (blocked || parsedMaxCalls === null || batch.running || completed) return;
    void batch.run(
      libraryId,
      {
        mode: 'selection',
        book_ids: books.map((book) => book.id),
        instructions: instructions.trim() || undefined,
      },
      connectionId,
      parsedMaxCalls,
    );
  }

  return (
    <dialog
      ref={dialog}
      className="book-chapter-dialog book-curation-dialog book-curation-batch-dialog"
      aria-labelledby={titleId}
      onCancel={(event) => {
        event.preventDefault();
        onClose();
      }}
    >
      <header className="book-chapter-dialog-header">
        <h2 id={titleId}>{t('bookCurationBatch.title')}</h2>
        <button type="button" onClick={onClose}>
          {t('common.close')}
        </button>
      </header>
      <form className="book-curation-batch-form" noValidate onSubmit={submit}>
        <div className="book-curation-body" aria-busy={batch.running}>
          {mixed ? (
            <p role="status">{t('bookCurationBatch.mixed')}</p>
          ) : books.length > 50 ? (
            <p role="status">{t('bookCurationBatch.limit')}</p>
          ) : null}
          {!mixed && (
            <>
              <BookCurationConnectionField
                connections={connections}
                connectionId={connectionId}
                onConnection={setChosenId}
                disabled={batch.running || completed}
              />
              <label>
                {t('bookCurationBatch.instructions')}
                <textarea
                  rows={3}
                  maxLength={1000}
                  value={instructions}
                  disabled={batch.running || completed}
                  onChange={(event) => setInstructions(event.target.value)}
                />
              </label>
              <BookCurationAdvancedFields
                maxCalls={maxCalls}
                onMaxCalls={setMaxCalls}
                disabled={batch.running || completed}
              />
              <BookCurationBatchStatus batch={batch} onOpenDrafts={onOpenDrafts} />
              {(batch.running || completed) && (
                <small className="muted">{t('bookCurationBatch.refresh')}</small>
              )}
            </>
          )}
        </div>
        <footer className="book-curation-actions">
          <button
            type="submit"
            className="primary"
            disabled={blocked || batch.running || completed}
          >
            {t(batch.error ? 'bookshelf.retry' : 'bookCurationBatch.title')}
          </button>
        </footer>
      </form>
    </dialog>
  );
}
