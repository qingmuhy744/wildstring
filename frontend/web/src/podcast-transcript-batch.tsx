import { useLayoutEffect, useRef, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { time } from './api';
import { DialogCloseButton } from './dialog-close';
import { openModalDialog } from './modal-dialog';

export type TranscriptPreview = {
  episode_ids: string[];
  duration_seconds: number;
  unknown: number;
  ready: number;
  busy: number;
  configured_workers: number;
  online_workers: number;
};

export function TranscriptSummary({ preview }: { preview: TranscriptPreview }) {
  const { t } = useTranslation();
  return (
    <>
      <p>
        {t('episodeBatch.transcriptCount', { total: preview.episode_ids.length })}
        {preview.duration_seconds > 0 && ' · ' + time(preview.duration_seconds)}
        {preview.unknown > 0 && t('episodeBatch.unknown', { total: preview.unknown })}
      </p>
      {(preview.ready > 0 || preview.busy > 0) && (
        <p className="muted">
          {[
            preview.ready > 0 && t('episodeBatch.ready', { total: preview.ready }),
            preview.busy > 0 && t('episodeBatch.busy', { total: preview.busy }),
          ]
            .filter(Boolean)
            .join(' · ')}
        </p>
      )}
      {!preview.episode_ids.length ? (
        <p role="status">{t('episodeBatch.empty')}</p>
      ) : !preview.configured_workers ? (
        <p role="status">{t('podcastStage.transcriptNoWorkers')}</p>
      ) : (
        !preview.online_workers && <p className="muted">{t('episodeBatch.offline')}</p>
      )}
    </>
  );
}

export function BatchConfirmation({
  title,
  children,
  submit,
  pending,
  error,
  onClose,
  onSubmit,
}: {
  title: string;
  children: ReactNode;
  submit: string;
  pending: boolean;
  error: string;
  onClose: () => void;
  onSubmit: () => void;
}) {
  const { t } = useTranslation();
  const dialog = useRef<HTMLDialogElement>(null);
  useLayoutEffect(() => openModalDialog(dialog.current, { restoreFocus: false }), []);
  return (
    <dialog
      ref={dialog}
      className="modal-dialog scroll-dialog episode-confirm"
      aria-labelledby="episode-confirm-title"
      onCancel={(e) => {
        e.preventDefault();
        e.stopPropagation();
        if (!pending) onClose();
      }}
    >
      <header className="scroll-dialog-header editor-heading">
        <h2 id="episode-confirm-title">{title}</h2>
        <DialogCloseButton aria-label={t('common.close')} disabled={pending} onClick={onClose} />
      </header>
      <div className="scroll-dialog-body">
        {children}
        {error && <p role="alert">{error}</p>}
      </div>
      <footer className="scroll-dialog-footer">
        <button type="button" onClick={onClose} disabled={pending}>
          {t(submit ? 'common.cancel' : 'common.close')}
        </button>
        {submit && (
          <button type="button" className="primary" disabled={pending} onClick={onSubmit}>
            {pending ? t('episodeBatch.submitting') : submit}
          </button>
        )}
      </footer>
    </dialog>
  );
}
