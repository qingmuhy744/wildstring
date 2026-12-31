import { Button, ControlRow } from './ui/controls';
import { LoadingPlaceholder } from './ui/feedback';
import { copyTextToClipboard } from './clipboard';
import { HelpText } from './desktop-help';
import { useTranslation } from 'react-i18next';
import type { TFunction } from 'i18next';
import i18n from './i18n';
import { hints, stateHelp } from './help-content';
import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react';
import { ApiError, api, diagnosticId, isExpectedFailure } from './api';
import { Icon } from './icons';
import type { AccountUpdate } from './event-stream';
import { visibleInterval } from './visible-interval';

export const localDate = (value: string | number | null | undefined) => {
  if (!value) return '—';
  const date = new Date(typeof value === 'number' && value < 1e12 ? value * 1000 : value);
  return Number.isNaN(date.valueOf()) ? '—' : date.toLocaleString();
};
export const errorText = (reason: unknown) =>
  reason instanceof Error ? reason.message : i18n.t('common.actionError');
export function errorFeedback(reason: unknown, message = errorText(reason)): ReactNode {
  if (
    !(reason instanceof ApiError) ||
    !reason.traceId ||
    (reason.status < 500 && reason.status !== 408) ||
    isExpectedFailure(reason.code)
  )
    return message;
  return (
    <>
      {message} <DiagnosticCopy id={reason.traceId} />
    </>
  );
}

export function batchRevertMessage(kind: string | undefined | null, t: TFunction) {
  if (kind === 'lyrics_revision') return t('lyricsRevision.revert');
  if (kind === 'book_transcript_review' || kind === 'podcast_transcript_review')
    return t('transcriptReview.revert');
  if (kind === 'lyrics_batch') return t('agentWorkbench.revertConfirmLyricsBatch');
  if (kind === 'metadata_batch') return t('agentWorkbench.revertConfirmBatch');
  return '';
}
export const formatRevertError = (reason: unknown, t: TFunction): ReactNode => {
  if (
    reason instanceof ApiError &&
    reason.code === 'draft_revert_conflict' &&
    reason.detail &&
    typeof reason.detail === 'object'
  ) {
    const conflicts = (reason.detail as { conflicts?: unknown }).conflicts;
    if (Array.isArray(conflicts) && conflicts.length > 0) {
      return `${t('errors.draft_revert_conflict')} ${t('agentWorkbench.conflictAffectedCount', { count: conflicts.length })}`;
    }
  }
  return errorFeedback(reason);
};

export function useWorkspaceResource<T>(path: string | null, pollMs = 0, topic?: AccountUpdate) {
  const [value, setValue] = useState<T | null>(null);
  const [error, setError] = useState<ReactNode>('');
  const [unsupported, setUnsupported] = useState(false);
  const [loading, setLoading] = useState(!!path);
  const sequence = useRef(0);
  const unsupportedRef = useRef(false);
  const request = useRef<AbortController | null>(null);
  const reload = useCallback(async () => {
    if (!path || document.hidden || !navigator.onLine) {
      request.current?.abort();
      ++sequence.current;
      setLoading(false);
      if (path && !navigator.onLine) setError(i18n.t('connection.unreachable'));
      return;
    }
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    const epoch = ++sequence.current;
    setLoading(true);
    setError('');
    try {
      const result = await api<T>(path, { signal: controller.signal });
      if (epoch === sequence.current && !controller.signal.aborted) {
        setValue(result);
        setUnsupported(false);
        unsupportedRef.current = false;
      }
    } catch (reason) {
      if (controller.signal.aborted || epoch !== sequence.current) return;
      if (reason instanceof ApiError && [403, 404].includes(reason.status)) setValue(null);
      if (reason instanceof ApiError && [404, 405, 501].includes(reason.status)) {
        setUnsupported(true);
        unsupportedRef.current = true;
      } else setError(errorFeedback(reason));
    } finally {
      if (epoch === sequence.current && !controller.signal.aborted) setLoading(false);
    }
  }, [path]);
  useEffect(() => {
    setValue(null);
    setUnsupported(false);
    unsupportedRef.current = false;
    setError('');
    void reload();
    const foreground = () => void reload();
    window.addEventListener('online', foreground);
    window.addEventListener('offline', foreground);
    document.addEventListener('visibilitychange', foreground);
    return () => {
      ++sequence.current;
      request.current?.abort();
      window.removeEventListener('online', foreground);
      window.removeEventListener('offline', foreground);
      document.removeEventListener('visibilitychange', foreground);
    };
  }, [reload]);
  useEffect(() => {
    if (!path || !pollMs) return;
    return visibleInterval(
      () => {
        if (!unsupportedRef.current) void reload();
      },
      pollMs,
      { topic, refreshOnResume: false },
    );
  }, [path, reload, pollMs, topic]);
  return { value, setValue, error, unsupported, loading, reload };
}

export function WorkspaceHeader({
  title,
  description,
  children,
}: {
  title: string;
  description?: string;
  children?: ReactNode;
}) {
  return (
    <header className="workspace-heading">
      <div>
        <h1>{title}</h1>
        {description && <p className="muted">{description}</p>}
      </div>
      <ControlRow className="workspace-actions">{children}</ControlRow>
    </header>
  );
}

// The outer frame is identical for empty and populated history. Wait for the
// first response before placing controls that depend on the number of columns.
export function AssistantLoading() {
  const { t } = useTranslation();
  return (
    <section
      className="workspace-page assistant-page"
      aria-label={t('assistant.aria')}
      aria-busy="true"
    >
      <h1 className="sr-only">{t('assistant.aria')}</h1>
      <div className="workspace-two-column assistant-workspace no-sessions">
        <LoadingPlaceholder className="workspace-empty-guide muted" role="status">
          {t('common.loading')}
        </LoadingPlaceholder>
      </div>
    </section>
  );
}

export function WorkspaceNotice({
  error,
  notice,
  unavailable,
}: {
  error?: ReactNode;
  notice?: string;
  unavailable?: boolean;
}) {
  const { t } = useTranslation();
  return (
    <>
      {unavailable && (
        <p className="workspace-empty" role="status">
          {t('common.unsupportedServer')}
        </p>
      )}
      {error && (
        <p role="alert" className="error workspace-error">
          {error}
        </p>
      )}
      {notice && (
        <p role="status" className="workspace-notice">
          {notice}
        </p>
      )}
    </>
  );
}
export function DiagnosticId({
  id,
  code,
  expanded = false,
}: {
  id?: string | null;
  code?: string | null;
  expanded?: boolean;
}) {
  const ref = diagnosticId(id);
  if (!ref || (!expanded && isExpectedFailure(code))) return null;
  return <DiagnosticCopy id={ref} expanded={expanded} />;
}

function DiagnosticCopy({ id, expanded = false }: { id: string; expanded?: boolean }) {
  const { t } = useTranslation();
  const [feedback, setFeedback] = useState<{ id: string; status: 'copied' | 'copyFailed' }>();
  const resetCopy = useRef<ReturnType<typeof setTimeout>>(undefined);
  useEffect(() => () => clearTimeout(resetCopy.current), []);
  const status = feedback?.id === id ? feedback.status : undefined;
  return (
    <>
      <button
        type="button"
        className="trace-copy text-button"
        data-help={hints.diagnostic}
        aria-label={expanded ? undefined : t('common.copyDiagnostic')}
        onClick={async () => {
          const copied = await copyTextToClipboard(id);
          clearTimeout(resetCopy.current);
          setFeedback({ id, status: copied ? 'copied' : 'copyFailed' });
          if (copied) resetCopy.current = setTimeout(() => setFeedback(undefined), 2500);
        }}
      >
        {expanded && (
          <code>
            {t('common.diagnostic')} {id}
          </code>
        )}
        <span aria-live="polite">
          {status
            ? t('common.' + status)
            : expanded
              ? t('common.copy')
              : t('common.copyDiagnostic')}
        </span>
      </button>
      {!expanded && status === 'copyFailed' && <code className="trace-manual">{id}</code>}
    </>
  );
}
export function RefreshWorkspace({
  busy,
  onClick,
  compact = false,
}: {
  busy: boolean;
  onClick: () => void;
  compact?: boolean;
}) {
  const { t } = useTranslation();
  const label = busy ? t('common.refreshing') : t('common.refresh');
  return (
    <Button
      className={compact ? 'workspace-refresh icon-button' : 'workspace-refresh'}
      variant={compact ? 'ghost' : 'secondary'}
      iconOnly={compact}
      loading={busy}
      onClick={onClick}
      aria-label={label}
    >
      <Icon name="refresh" />
      {!compact && t('common.refresh')}
    </Button>
  );
}
export const stateNames: Record<string, string> = {
  get draft() {
    return i18n.t('workspaceUi.states.draft');
  },
  get approved() {
    return i18n.t('workspaceUi.states.approved');
  },
  get applied() {
    return i18n.t('workspaceUi.states.applied');
  },
  get reverted() {
    return i18n.t('workspaceUi.states.reverted');
  },
  get stale() {
    return i18n.t('workspaceUi.states.stale');
  },
  get rejected() {
    return i18n.t('workspaceUi.states.rejected');
  },
  get expired() {
    return i18n.t('workspaceUi.states.expired');
  },
  get queued() {
    return i18n.t('workspaceUi.states.queued');
  },
  get running() {
    return i18n.t('workspaceUi.states.running');
  },
  get retry_wait() {
    return i18n.t('workspaceUi.states.retry_wait');
  },
  get paused_budget() {
    return i18n.t('workspaceUi.states.paused_budget');
  },
  get paused_auth() {
    return i18n.t('workspaceUi.states.paused_auth');
  },
  get paused_authorization() {
    return i18n.t('workspaceUi.states.paused_authorization');
  },
  get disabled() {
    return i18n.t('workspaceUi.states.disabled');
  },
  get revoked() {
    return i18n.t('workspaceUi.states.revoked');
  },
  get cancel_requested() {
    return i18n.t('workspaceUi.states.cancel_requested');
  },
  get cancelled() {
    return i18n.t('workspaceUi.states.cancelled');
  },
  get succeeded() {
    return i18n.t('workspaceUi.states.succeeded');
  },
  get partial() {
    return i18n.t('workspaceUi.states.partial');
  },
  get partial_success() {
    return i18n.t('workspaceUi.states.partial_success');
  },
  get failed() {
    return i18n.t('workspaceUi.states.failed');
  },
  get interrupted() {
    return i18n.t('workspaceUi.states.interrupted');
  },
  get sent() {
    return i18n.t('workspaceUi.states.sent');
  },
  get unknown() {
    return i18n.t('workspaceUi.states.unknown');
  },
  get sending() {
    return i18n.t('workspaceUi.states.sending');
  },
  get pending() {
    return i18n.t('workspaceUi.states.pending');
  },
  get ready() {
    return i18n.t('workspaceUi.states.ready');
  },
  get ok() {
    return i18n.t('workspaceUi.states.ok');
  },
  get unconfigured() {
    return i18n.t('workspaceUi.states.unconfigured');
  },
  get not_configured() {
    return i18n.t('workspaceUi.states.not_configured');
  },
  get unverified() {
    return i18n.t('workspaceUi.states.unverified');
  },
  get unsupported() {
    return i18n.t('workspaceUi.states.unsupported');
  },
  get error() {
    return i18n.t('workspaceUi.states.error');
  },
};
export function StateBadge({ state }: { state: string }) {
  const { t } = useTranslation();
  return (
    <HelpText className={`workspace-badge state-${state}`} text={stateHelp[state]}>
      {t(`workspaceUi.states.${state}`, {
        defaultValue: t(`state.${state}`, { defaultValue: stateNames[state] || state }),
      })}
    </HelpText>
  );
}
