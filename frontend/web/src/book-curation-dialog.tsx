import { useEffect, useId, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { AgentConnection, AgentDraft, BookCurationRun } from './agent-api';
import { api, ApiError, eventId } from './api';
import { openModalDialog } from './modal-dialog';
import { BookCurationDraftPreview } from './book-curation-draft';
import { connectionLabel, useModelConnections } from './model-connection';
import { notifyInboxChanged } from './notifications';
import { errorText } from './workspace-ui';
import './book-chapters-editor.css';

export function BookCurationAction({
  bookId,
  onApplied,
  onConnections,
}: {
  bookId: string;
  onApplied: () => void;
  onConnections: () => void;
}) {
  const { t } = useTranslation();
  const { items, loading, error, unsupported } = useModelConnections();
  const [open, setOpen] = useState(false);
  const trigger = useRef<HTMLButtonElement>(null);
  const enabled = items.filter((item) => item.enabled);
  if (loading || error || unsupported || !enabled.length) return null;

  return (
    <>
      <button ref={trigger} type="button" onClick={() => setOpen(true)}>
        {t('bookCuration.open')}
      </button>
      {open && (
        <BookCurationDialog
          bookId={bookId}
          connections={enabled}
          onClose={() => {
            setOpen(false);
            requestAnimationFrame(() => trigger.current?.focus());
          }}
          onApplied={onApplied}
          onConnections={onConnections}
        />
      )}
    </>
  );
}

function BookCurationDialog({
  bookId,
  connections,
  onClose,
  onApplied,
  onConnections,
}: {
  bookId: string;
  connections: AgentConnection[];
  onClose: () => void;
  onApplied: () => void;
  onConnections: () => void;
}) {
  const { t, i18n } = useTranslation();
  const titleId = useId();
  const dialog = useRef<HTMLDialogElement>(null);
  const previewHeading = useRef<HTMLHeadingElement>(null);
  const request = useRef<AbortController | null>(null);
  const key = useRef(eventId());
  const [connection, setConnection] = useState(connections[0].id);
  const [instructions, setInstructions] = useState('');
  const [run, setRun] = useState<BookCurationRun | null>(null);
  const [busy, setBusy] = useState<'generate' | 'accept' | 'reject' | null>(null);
  const [error, setError] = useState('');
  const [denied, setDenied] = useState(false);
  const draft = run?.draft;

  useEffect(() => {
    const closeDialog = openModalDialog(dialog.current, { restoreFocus: false });
    return () => {
      request.current?.abort();
      closeDialog();
    };
  }, []);
  useEffect(() => {
    if (draft) previewHeading.current?.focus();
  }, [draft?.id]);

  async function generate() {
    setBusy('generate');
    setError('');
    setDenied(false);
    setRun(null);
    const controller = new AbortController();
    request.current = controller;
    try {
      const result = await api<BookCurationRun>(
        `/agent/books/${encodeURIComponent(bookId)}/curation-draft`,
        {
          method: 'POST',
          signal: controller.signal,
          timeoutMs: 155000,
          body: JSON.stringify({
            connection_id: connection,
            instructions: instructions.trim(),
            locale: i18n.language.startsWith('zh') ? 'zh' : 'en',
          }),
        },
      );
      if (!controller.signal.aborted) {
        key.current = eventId();
        setRun(result);
        if (result.draft) notifyInboxChanged();
      }
    } catch (reason) {
      if (!controller.signal.aborted) {
        setDenied(
          reason instanceof ApiError &&
            reason.status === 403 &&
            reason.code === 'permission_required',
        );
        setError(errorText(reason));
      }
    } finally {
      if (!controller.signal.aborted) setBusy(null);
    }
  }

  async function decide(action: 'accept' | 'reject', regenerate = false) {
    if (!draft) return;
    setBusy(action);
    setError('');
    setDenied(false);
    try {
      await api<AgentDraft>(`/agent/drafts/${encodeURIComponent(draft.id)}/${action}`, {
        method: 'POST',
        body: JSON.stringify({
          version: draft.version,
          ...(action === 'accept'
            ? {
                preview_digest: draft.preview_digest,
                idempotency_key: key.current,
              }
            : {}),
        }),
      });
      if (action === 'accept') onApplied();
      notifyInboxChanged();
      if (regenerate) setRun(null);
      else onClose();
    } catch (reason) {
      setDenied(
        reason instanceof ApiError &&
          reason.status === 403 &&
          reason.code === 'permission_required',
      );
      setError(errorText(reason));
    } finally {
      setBusy(null);
    }
  }

  const saving = busy === 'accept' || busy === 'reject';
  return (
    <dialog
      ref={dialog}
      className="book-chapter-dialog book-curation-dialog"
      aria-labelledby={titleId}
      onCancel={(event) => {
        event.preventDefault();
        if (!saving) onClose();
      }}
    >
      <header className="book-chapter-dialog-header">
        <h2 id={titleId} tabIndex={-1} ref={previewHeading}>
          {t('bookCuration.open')}
        </h2>
        <button type="button" disabled={saving} onClick={onClose}>
          {t('common.close')}
        </button>
      </header>
      <form
        onSubmit={(event) => {
          event.preventDefault();
          if (!busy && !denied && !draft) void generate();
        }}
      >
        <div className="book-curation-body" aria-busy={saving}>
          {draft ? (
            <BookCurationDraftPreview draft={draft} />
          ) : (
            <>
              <label>
                {t('modelConnection.defaultLabel')}
                <select
                  value={connection}
                  disabled={Boolean(busy)}
                  onChange={(event) => setConnection(event.target.value)}
                >
                  {connections.map((item) => (
                    <option key={item.id} value={item.id}>
                      {connectionLabel(item, t)}
                    </option>
                  ))}
                </select>
              </label>
              <label>
                {t('bookCuration.instructions')}
                <textarea
                  maxLength={1000}
                  rows={3}
                  value={instructions}
                  disabled={Boolean(busy)}
                  onChange={(event) => setInstructions(event.target.value)}
                />
              </label>
              {run && (
                <div role="status">
                  <strong>{t('bookCuration.noDraft')}</strong>
                  <p>{run.summary}</p>
                </div>
              )}
            </>
          )}
          {busy === 'generate' && (
            <p role="status" className="muted">
              {t('bookCuration.generating')}
            </p>
          )}
          {error && (
            <div role="alert" className="book-curation-error">
              <p>{denied ? t('bookCuration.permission') : error}</p>
              {!denied && !draft && (
                <button type="button" className="text-button" onClick={onConnections}>
                  {t('modelConnection.manage')}
                </button>
              )}
            </div>
          )}
        </div>
        <footer className="book-curation-actions">
          {draft ? (
            <>
              <button
                type="button"
                className="primary"
                disabled={Boolean(busy) || denied}
                onClick={() => void decide('accept')}
              >
                {t(busy === 'accept' ? 'agentWorkbench.applying' : 'agentWorkbench.acceptAndApply')}
              </button>
              <button
                type="button"
                disabled={Boolean(busy) || denied}
                onClick={() => void decide('reject', true)}
              >
                {t('bookCuration.regenerate')}
              </button>
              <button
                type="button"
                disabled={Boolean(busy) || denied}
                onClick={() => void decide('reject')}
              >
                {t('agentWorkbench.rejectDraft')}
              </button>
            </>
          ) : (
            <button type="submit" className="primary" disabled={Boolean(busy) || denied}>
              {t('bookCuration.generate')}
            </button>
          )}
        </footer>
      </form>
    </dialog>
  );
}
