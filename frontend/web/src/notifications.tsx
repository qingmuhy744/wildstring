import { visibleInterval } from './visible-interval';
import { LoadingPlaceholder } from './ui/feedback';
import { Button, ControlRow } from './ui/controls';
import { useCallback, useEffect, useRef, useState } from 'react';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import { api, ApiError } from './api';
import type {
  AgentDraft,
  OpenDrafts,
  AgentNotification,
  NotificationAction,
  NotificationPage,
} from './agent-api';
import { Icon } from './icons';
import {
  DiagnosticId,
  errorFeedback,
  batchRevertMessage,
  formatRevertError,
  localDate,
  RefreshWorkspace,
  WorkspaceNotice,
} from './workspace-ui';

const notificationTitleKeys: Record<string, string> = {
  投稿已发布: 'sharing.resultPublished',
  投稿已退回: 'sharing.resultReturned',
  有待整理的投稿: 'sharing.newConflict',
  有新的投稿待审核: 'sharing.newReview',
  整理方式已更新: 'notificationsPage.eventTitlePolicyChanged',
  曲库巡检完成: 'notificationsPage.eventTitleInspectionCompleted',
  曲库巡检需要处理: 'notificationsPage.eventTitleInspectionAttention',
  草案待确认: 'notificationsPage.eventTitleDraftPending',
  草案已应用: 'notificationsPage.eventTitleDraftApplied',
  草案已撤销: 'notificationsPage.eventTitleDraftReverted',
  歌词补全与洗版扫描结束: 'notificationsPage.eventTitleLyricScanCompleted',
  导入任务结束: 'notificationsPage.eventTitleImportCompleted',
  文件重排任务结束: 'notificationsPage.eventTitleReorganizeCompleted',
  扫描任务结束: 'notificationsPage.eventTitleScanCompleted',
  元数据查询结束: 'notificationsPage.eventTitleMetadataCompleted',
};

const notificationSummaryKeys: Record<string, string> = {
  查看投稿详情: 'sharing.resultHint',
  请先查看原件和本版资料: 'sharing.reviewHint',
  自动应用: 'notificationsPage.eventSummaryAutoApply',
  审核后应用: 'notificationsPage.eventSummaryManualReview',
  '任务已完成，请到曲库管理查看逐项结果。': 'notificationsPage.eventSummaryLibrarySuccess',
  '任务已结束，存在需要处理的项目，请到曲库管理查看结果。':
    'notificationsPage.eventSummaryLibraryWarning',
};

const notificationActionKeys: Record<string, string> = {
  查看扫描结果: 'notificationsPage.actionViewScanResults',
  查看投稿: 'sharing.details',
  查看候选: 'notificationsPage.actionViewCandidates',
};

const draftStatusKeys: Record<string, string> = {
  pending: 'notificationsPage.draftStatusPending',
  approved: 'notificationsPage.draftStatusApproved',
  applied: 'notificationsPage.draftStatusApplied',
  rejected: 'notificationsPage.draftStatusRejected',
  reverted: 'notificationsPage.draftStatusReverted',
};

export function notifyInboxChanged(): void {
  window.dispatchEvent(new CustomEvent('wildstring:notifications-changed'));
}

function localizeDraftStatus(t: (key: string) => string, status?: string | null): string {
  return status && draftStatusKeys[status] ? t(draftStatusKeys[status]) : '';
}

function localizeNotificationTitle(t: (key: string) => string, title: string): string {
  return notificationTitleKeys[title] ? t(notificationTitleKeys[title]) : title;
}

function localizeNotificationSummary(t: TFunction, summary: string): string {
  if (notificationSummaryKeys[summary]) return t(notificationSummaryKeys[summary]);
  const insp = summary.match(/^已检查 (\d+) 首，发现 (\d+) 项，失败 (\d+) 首。(?: 错误：(.+))?$/);
  if (insp) {
    const base = t('notificationsPage.eventSummaryInspectionCounts', {
      processed: insp[1],
      issues: insp[2],
      failed: insp[3],
    });
    return insp[4]
      ? `${base}${t('notificationsPage.eventSummaryInspectionErrorSuffix', { error: insp[4] })}`
      : base;
  }
  const lyric = summary.match(
    /^可升级 (\d+) 首，待核对 (\d+) 首，未匹配 (\d+) 首，失败 (\d+) 首。请到歌词补全查看并确认。$/,
  );
  if (lyric) {
    return t('notificationsPage.eventSummaryLyricCounts', {
      ready: lyric[1],
      review: lyric[2],
      noMatch: lyric[3],
      failed: lyric[4],
    });
  }
  const meta = summary.match(
    /^查询结束：建议已生成 (\d+) 首，未匹配 (\d+) 首，失败 (\d+) 首，已变化 (\d+) 首。建议需要确认后应用。(?:其中 (\d+) 首有来源警告。)?$/,
  );
  if (meta) {
    const base = t('notificationsPage.eventSummaryMetadataCounts', {
      completed: meta[1],
      noMatch: meta[2],
      failed: meta[3],
      stale: meta[4],
    });
    return meta[5]
      ? `${base}${t('notificationsPage.eventSummaryMetadataWarningsSuffix', { warnings: meta[5] })}`
      : base;
  }
  return summary;
}

function localizeNotificationAction(t: (key: string) => string, label: string): string {
  return notificationActionKeys[label] ? t(notificationActionKeys[label]) : label;
}

export function useNotifications(userId: string) {
  const { t } = useTranslation();
  const [items, setItems] = useState<AgentNotification[]>([]),
    [unread, setUnread] = useState(0),
    [busy, setBusy] = useState(false),
    [error, setError] = useState<React.ReactNode>(''),
    [unsupported, setUnsupported] = useState(false),
    [watermark, setWatermark] = useState(0);
  const cursor = useRef<string | null>(null),
    request = useRef<AbortController | null>(null),
    mounted = useRef(true),
    account = useRef(userId),
    unsupportedRef = useRef(false),
    queued = useRef<boolean | null>(null);
  const refresh = useCallback(
    async function pull(full = false): Promise<void> {
      if (document.hidden || !navigator.onLine || (unsupportedRef.current && !full)) return;
      if (request.current) {
        // A reconnect/read can happen after the in-flight snapshot was taken.
        // Coalesce it into one follow-up instead of losing the newer signal.
        queued.current = full || queued.current === true;
        return;
      }
      const controller = new AbortController();
      request.current = controller;
      const owner = account.current;
      setBusy(true);
      setError('');
      try {
        let next = full ? null : cursor.current,
          reset = full || !cursor.current,
          remaining = true;
        const incoming = new Map<string, AgentNotification>();
        let latestUnread = 0,
          latestWatermark = 0,
          pages = 0;
        const absorb = (response: NotificationPage) => {
          for (const item of response.items) {
            const prior = incoming.get(item.id);
            if (!prior || item.version >= prior.version) incoming.set(item.id, item);
          }
          latestUnread = response.unread_count;
          latestWatermark = response.high_watermark;
        };
        if (reset) {
          let offset = 0,
            initialCursor: string | null = null;
          while (!controller.signal.aborted) {
            if (++pages > 1000) throw new Error(t('notificationsPage.tooManyNotifications'));
            const response = await api<NotificationPage>(
              `/agent/notifications?limit=100&offset=${offset}`,
              { signal: controller.signal },
            );
            absorb(response);
            if (offset === 0) initialCursor = response.next_cursor;
            offset += response.items.length;
            if (offset >= response.total || response.items.length < 100) break;
          }
          next = initialCursor;
        }
        while (remaining && next && !controller.signal.aborted) {
          if (++pages > 1000) throw new Error(t('notificationsPage.tooManyNotifications'));
          let response: NotificationPage;
          try {
            response = await api<NotificationPage>(
              `/agent/notifications?limit=100&cursor=${encodeURIComponent(next)}`,
              { signal: controller.signal },
            );
          } catch (reason) {
            throw reason;
          }
          absorb(response);
          const previous = next;
          next = response.next_cursor;
          remaining = response.items.length === 100 && !!next && next !== previous;
        }
        if (controller.signal.aborted || !mounted.current || owner !== account.current) return;
        cursor.current = next;
        setItems((old) => {
          const merged = reset
            ? new Map<string, AgentNotification>()
            : new Map(old.map((n) => [n.id, n]));
          for (const item of incoming.values()) {
            const prior = merged.get(item.id);
            if (!prior || item.version >= prior.version) merged.set(item.id, item);
          }
          return [...merged.values()].sort(
            (a, b) => b.created_at.localeCompare(a.created_at) || b.id.localeCompare(a.id),
          );
        });
        setUnread(latestUnread);
        setWatermark(latestWatermark);
        unsupportedRef.current = false;
        setUnsupported(false);
      } catch (reason) {
        if (controller.signal.aborted || !mounted.current || owner !== account.current) return;
        if (reason instanceof ApiError && reason.status === 410 && !full) {
          cursor.current = null;
          if (request.current === controller) request.current = null;
          await pull(true);
          return;
        }
        if (reason instanceof ApiError && [404, 405, 501].includes(reason.status)) {
          unsupportedRef.current = true;
          setUnsupported(true);
          setItems([]);
          setUnread(0);
        } else setError(errorFeedback(reason));
      } finally {
        if (request.current === controller) {
          request.current = null;
          const followUp = queued.current;
          queued.current = null;
          if (mounted.current) {
            setBusy(false);
            if (followUp !== null && owner === account.current) void pull(followUp);
          }
        }
      }
    },
    [t],
  );
  useEffect(() => {
    mounted.current = true;
    account.current = userId;
    cursor.current = null;
    queued.current = null;
    unsupportedRef.current = false;
    setItems([]);
    setUnread(0);
    setWatermark(0);
    setUnsupported(false);
    void refresh(true);
    const foreground = () => {
      if (document.hidden) {
        queued.current = null;
        request.current?.abort();
      } else void refresh();
    };
    const inboxChanged = () => void refresh();
    document.addEventListener('visibilitychange', foreground);
    window.addEventListener('online', foreground);
    window.addEventListener('wildstring:notifications-changed', inboxChanged);
    const stop = visibleInterval(inboxChanged, 300000, {
      topic: 'notification.created',
      refreshOnResume: false,
    });
    return () => {
      mounted.current = false;
      queued.current = null;
      request.current?.abort();
      request.current = null;
      stop();
      document.removeEventListener('visibilitychange', foreground);
      window.removeEventListener('online', foreground);
      window.removeEventListener('wildstring:notifications-changed', inboxChanged);
    };
  }, [userId, refresh]);
  async function read(ids?: string[]) {
    setError('');
    try {
      await api(`/agent/notifications/${ids ? 'read' : 'read-all'}`, {
        method: 'POST',
        body: JSON.stringify(ids ? { ids } : { high_watermark: watermark }),
      });
      await refresh();
    } catch (reason) {
      setError(errorFeedback(reason));
    }
  }
  return { items, unread, busy, error, unsupported, refresh, read, watermark };
}
export type NotificationInbox = ReturnType<typeof useNotifications>;
const MAX_REVERT_BATCH = 50;

type NotificationEntry =
  | { kind: 'single'; key: string; item: AgentNotification }
  | {
      kind: 'group';
      key: string;
      traceId: string;
      items: AgentNotification[];
      draftIds: string[];
    };

function isRevertibleAppliedNotice(item: AgentNotification): boolean {
  return (
    item.event_type === 'draft.applied' &&
    item.draft_status === 'applied' &&
    item.draft_revertible === true &&
    Boolean(item.draft_id)
  );
}

function groupNotificationEntries(items: AgentNotification[]): NotificationEntry[] {
  const byTrace = new Map<string, AgentNotification[]>();
  for (const item of items) {
    if (!isRevertibleAppliedNotice(item) || !item.trace_id) continue;
    const list = byTrace.get(item.trace_id) || [];
    if (!list.some((existing) => existing.draft_id === item.draft_id)) {
      list.push(item);
      byTrace.set(item.trace_id, list);
    }
  }
  const chunkByFirstId = new Map<string, AgentNotification[]>();
  const groupedIds = new Set<string>();
  for (const [, list] of byTrace) {
    if (list.length < 2) continue;
    for (let i = 0; i < list.length; i += MAX_REVERT_BATCH) {
      const slice = list.slice(i, i + MAX_REVERT_BATCH);
      if (slice.length < 2) continue;
      chunkByFirstId.set(slice[0].id, slice);
      for (const member of slice) groupedIds.add(member.id);
    }
  }
  const entries: NotificationEntry[] = [];
  for (const item of items) {
    const chunk = chunkByFirstId.get(item.id);
    if (chunk) {
      entries.push({
        kind: 'group',
        key: `group:${item.trace_id}:${chunk.map((n) => n.draft_id).join(',')}`,
        traceId: item.trace_id!,
        items: chunk,
        draftIds: chunk.map((member) => member.draft_id!),
      });
    } else if (!groupedIds.has(item.id)) {
      entries.push({ kind: 'single', key: item.id, item });
    }
  }
  return entries;
}

export function Notifications({
  onOpenDrafts,
  showPersonalDrafts,
  inbox,
  onOpen,
  onClose,
  onChanged,
}: {
  inbox: NotificationInbox;
  onOpenDrafts?: OpenDrafts;
  showPersonalDrafts: boolean;
  onOpen: (action: NotificationAction) => void;
  onClose?: () => void;
  onChanged?: () => void;
}) {
  const { t } = useTranslation();
  const [expanded, setExpanded] = useState<string[]>([]);
  const [filter, setFilter] = useState('unread');
  const [busyKey, setBusyKey] = useState<string | null>(null);
  const [confirmKey, setConfirmKey] = useState<string | null>(null);
  const [actionError, setActionError] = useState<React.ReactNode>('');
  const [actionNotice, setActionNotice] = useState('');
  const visible = inbox.items.filter((item) =>
    filter === 'unread' ? !item.read_at : filter === 'read' ? !!item.read_at : true,
  );
  const entries = groupNotificationEntries(visible);
  function selectFilter(next: string) {
    setFilter(next);
    setConfirmKey(null);
    setActionError('');
    setActionNotice('');
  }
  async function runSingleRevert(item: AgentNotification) {
    if (busyKey !== null || !item.draft_id || typeof item.draft_version !== 'number') return;
    setBusyKey(item.id);
    setActionError('');
    setActionNotice('');
    try {
      await api<AgentDraft>(`/agent/drafts/${encodeURIComponent(item.draft_id)}/revert`, {
        method: 'POST',
        body: JSON.stringify({ version: item.draft_version }),
      });
      setConfirmKey(null);
      setActionNotice(t('notificationsPage.revertedNotice'));
      await inbox.refresh(true);
      onChanged?.();
    } catch (reason) {
      setActionError(formatRevertError(reason, t));
    } finally {
      setBusyKey(null);
    }
  }
  async function runBatchRevert(group: Extract<NotificationEntry, { kind: 'group' }>) {
    if (busyKey !== null) return;
    setBusyKey(group.key);
    setActionError('');
    setActionNotice('');
    try {
      await api<{ reverted_ids: string[]; items: AgentDraft[] }>('/agent/drafts/revert-batch', {
        method: 'POST',
        body: JSON.stringify({ draft_ids: group.draftIds }),
      });
      setConfirmKey(null);
      setActionNotice(t('notificationsPage.revertedBatchNotice', { count: group.draftIds.length }));
      await inbox.refresh(true);
      onChanged?.();
    } catch (reason) {
      setActionError(formatRevertError(reason, t));
    } finally {
      setBusyKey(null);
    }
  }
  return (
    <section
      id="notification-popover"
      className="notification-popover"
      aria-label={t('notificationsPage.sectionAria')}
    >
      <header className="notification-popover-header">
        <h2>{t('notificationsPage.title')}</h2>
        <ControlRow className="notification-popover-header-actions">
          {showPersonalDrafts && onOpenDrafts && (
            <Button variant="ghost" onClick={() => onOpenDrafts()}>
              {t('nav.personalDrafts')}
            </Button>
          )}
          <RefreshWorkspace
            compact={showPersonalDrafts}
            busy={inbox.busy}
            onClick={() => void inbox.refresh(true)}
          />
          {onClose && (
            <button
              type="button"
              className="icon-button notification-popover-close"
              aria-label={t('common.close')}
              onClick={onClose}
            >
              <Icon name="close" />
            </button>
          )}
        </ControlRow>
      </header>
      <WorkspaceNotice
        error={actionError || inbox.error}
        notice={actionNotice}
        unavailable={inbox.unsupported}
      />
      {!inbox.unsupported && (
        <>
          <ControlRow className="notification-popover-toolbar">
            <div
              className="notification-popover-tabs"
              role="group"
              aria-label={t('notificationsPage.title')}
            >
              <button
                type="button"
                aria-pressed={filter === 'unread'}
                onClick={() => selectFilter('unread')}
              >
                {t('notificationsPage.tabUnread', { count: inbox.unread })}
              </button>
              <button
                type="button"
                aria-pressed={filter === 'read'}
                onClick={() => selectFilter('read')}
              >
                {t('notificationsPage.tabRead')}
              </button>
              <button
                type="button"
                aria-pressed={filter === 'all'}
                onClick={() => selectFilter('all')}
              >
                {t('notificationsPage.tabAll')}
              </button>
            </div>
            <button
              type="button"
              className="notification-mark-all"
              data-help={t('notificationsPage.markAllReadHelp')}
              disabled={!inbox.unread || inbox.busy}
              onClick={() => void inbox.read()}
            >
              {t('notificationsPage.markAllRead')}
            </button>
          </ControlRow>
          <div className="notification-popover-body">
            {!entries.length &&
              (inbox.busy ? (
                <LoadingPlaceholder as="p" className="workspace-empty" role="status">
                  {t('notificationsPage.loading')}
                </LoadingPlaceholder>
              ) : (
                <p className="workspace-empty" role="status">
                  {filter === 'unread'
                    ? t('notificationsPage.emptyUnread')
                    : filter === 'read'
                      ? t('notificationsPage.emptyRead')
                      : t('notificationsPage.emptyAll')}
                </p>
              ))}
            {entries.map((entry) => {
              if (entry.kind === 'group') {
                const first = entry.items[0];
                const showAll = expanded.includes(entry.key);
                const unreadIds = entry.items.filter((n) => !n.read_at).map((n) => n.id);
                const hasUnread = unreadIds.length > 0;
                const confirming = confirmKey === entry.key;
                const busy = busyKey === entry.key;
                const severity = entry.items.some((n) => n.severity === 'error')
                  ? 'error'
                  : entry.items.some((n) => n.severity === 'warning')
                    ? 'warning'
                    : 'info';
                return (
                  <article className="notification-row" key={entry.key}>
                    <span
                      className={`notification-dot ${hasUnread ? 'unread' : ''}`}
                      aria-label={
                        hasUnread
                          ? t('notificationsPage.dotUnread')
                          : t('notificationsPage.dotRead')
                      }
                    />
                    <div className="notification-row-content">
                      <div className="notification-row-head">
                        <h3>
                          {t('notificationsPage.batchAppliedTitle', {
                            count: entry.draftIds.length,
                          })}
                        </h3>
                        <span className="workspace-badge notification-status state-applied">
                          {t('notificationsPage.draftStatusApplied')}
                        </span>
                      </div>
                      <ul className="notification-group-list">
                        {entry.items.slice(0, showAll ? undefined : 3).map((member) => (
                          <li key={member.id}>
                            <button
                              className="text-button"
                              onClick={() =>
                                onOpen({
                                  id: 'draft',
                                  label: t('notificationsPage.viewDraft'),
                                  target: 'draft',
                                  params: { id: member.draft_id! },
                                })
                              }
                            >
                              {localizeNotificationSummary(t, member.summary)}
                            </button>
                          </li>
                        ))}
                      </ul>
                      <ControlRow className="workspace-actions notification-row-actions notification-group-actions">
                        {entry.items.length > 3 && (
                          <button
                            aria-expanded={showAll}
                            onClick={() =>
                              setExpanded(
                                showAll
                                  ? expanded.filter((k) => k !== entry.key)
                                  : [...expanded, entry.key],
                              )
                            }
                          >
                            {showAll
                              ? t('companion.less')
                              : t('notificationsPage.batchAppliedMore', {
                                  count: entry.items.length,
                                })}
                          </button>
                        )}
                        {onOpenDrafts && (
                          <button
                            onClick={() =>
                              onOpenDrafts({
                                draftIds: entry.draftIds,
                                traceId: entry.traceId,
                                title: t('review.group', { n: entry.draftIds.length }),
                              })
                            }
                          >
                            {t('review.open', { n: entry.draftIds.length })}
                          </button>
                        )}
                      </ControlRow>
                      <small>
                        {localDate(first.created_at)} ·{' '}
                        {severity === 'error'
                          ? t('notificationsPage.severityError')
                          : severity === 'warning'
                            ? t('notificationsPage.severityWarning')
                            : t('notificationsPage.severityInfo')}
                      </small>
                      {severity === 'error' && <DiagnosticId id={entry.traceId} />}
                      <ControlRow className="workspace-actions notification-row-actions">
                        {!confirming && (
                          <button
                            type="button"
                            disabled={busyKey !== null}
                            onClick={() => {
                              setActionError('');
                              setActionNotice('');
                              setConfirmKey(entry.key);
                            }}
                          >
                            {t('notificationsPage.revertAll', { count: entry.draftIds.length })}
                          </button>
                        )}
                        {hasUnread && (
                          <button
                            type="button"
                            disabled={busyKey !== null || inbox.busy}
                            onClick={() => void inbox.read(unreadIds)}
                          >
                            {t('notificationsPage.markRead')}
                          </button>
                        )}
                      </ControlRow>
                      {confirming && (
                        <div className="notification-confirm">
                          <p>
                            {t('notificationsPage.revertAllConfirm', {
                              count: entry.draftIds.length,
                            })}
                          </p>
                          <ControlRow className="workspace-actions notification-row-actions">
                            <button
                              type="button"
                              className="danger"
                              disabled={busyKey !== null}
                              onClick={() => void runBatchRevert(entry)}
                            >
                              {busy
                                ? t('agentWorkbench.reverting')
                                : t('agentWorkbench.revertConfirmAction')}
                            </button>
                            <button
                              type="button"
                              disabled={busyKey !== null}
                              onClick={() => setConfirmKey(null)}
                            >
                              {t('agentWorkbench.revertCancel')}
                            </button>
                          </ControlRow>
                        </div>
                      )}
                    </div>
                  </article>
                );
              }
              const item = entry.item;
              const draftStatus = item.draft_id ? localizeDraftStatus(t, item.draft_status) : '';
              const canRevertOne =
                isRevertibleAppliedNotice(item) && typeof item.draft_version === 'number';
              const confirmingOne = canRevertOne && confirmKey === item.id;
              const busyOne = busyKey === item.id;
              return (
                <article className="notification-row" key={item.id}>
                  <span
                    className={`notification-dot ${item.read_at ? '' : 'unread'}`}
                    aria-label={
                      item.read_at
                        ? t('notificationsPage.dotRead')
                        : t('notificationsPage.dotUnread')
                    }
                  />
                  <div className="notification-row-content">
                    <div className="notification-row-head">
                      <h3>{localizeNotificationTitle(t, item.title)}</h3>
                      {draftStatus && (
                        <span
                          className={`workspace-badge notification-status state-${item.draft_status}`}
                        >
                          {draftStatus}
                        </span>
                      )}
                    </div>
                    <p>{localizeNotificationSummary(t, item.summary)}</p>
                    <small>
                      {localDate(item.created_at)} ·{' '}
                      {item.severity === 'error'
                        ? t('notificationsPage.severityError')
                        : item.severity === 'warning'
                          ? t('notificationsPage.severityWarning')
                          : t('notificationsPage.severityInfo')}
                    </small>
                    {item.severity === 'error' && <DiagnosticId id={item.trace_id} />}
                    {(Boolean(item.actions?.length) ||
                      Boolean(item.draft_id) ||
                      Boolean(item.task_id) ||
                      canRevertOne ||
                      !item.read_at) && (
                      <ControlRow className="workspace-actions notification-row-actions">
                        {(item.actions || []).map((action) => (
                          <button
                            type="button"
                            key={action.id}
                            className={action.id === item.actions?.[0]?.id ? 'primary' : undefined}
                            onClick={() => onOpen(action)}
                          >
                            {localizeNotificationAction(t, action.label)}
                            {typeof action.count === 'number' && action.count > 0
                              ? ` · ${action.count}`
                              : ''}
                          </button>
                        ))}
                        {!item.actions?.length && item.draft_id && (
                          <button
                            type="button"
                            onClick={() =>
                              onOpen({
                                id: 'draft',
                                target: 'draft',
                                label: t('notificationsPage.viewDraft'),
                                params: { id: item.draft_id! },
                              })
                            }
                          >
                            {t('notificationsPage.viewDraft')}
                          </button>
                        )}
                        {!item.actions?.length && item.task_id && (
                          <button
                            type="button"
                            onClick={() =>
                              onOpen({
                                id: 'task',
                                target: 'task',
                                label: t('notificationsPage.viewTask'),
                                params: { id: item.task_id! },
                              })
                            }
                          >
                            {t('notificationsPage.viewTask')}
                          </button>
                        )}
                        {canRevertOne && !confirmingOne && (
                          <button
                            type="button"
                            disabled={busyKey !== null}
                            onClick={() => {
                              setActionError('');
                              setActionNotice('');
                              if (batchRevertMessage(item.draft_kind, t)) {
                                setConfirmKey(item.id);
                              } else {
                                void runSingleRevert(item);
                              }
                            }}
                          >
                            {busyOne
                              ? t('agentWorkbench.reverting')
                              : t('notificationsPage.revertOne')}
                          </button>
                        )}
                        {!item.read_at && (
                          <button
                            type="button"
                            aria-label={t('notificationsPage.markReadAria', {
                              title: localizeNotificationTitle(t, item.title),
                            })}
                            onClick={() => void inbox.read([item.id])}
                          >
                            {t('notificationsPage.markRead')}
                          </button>
                        )}
                      </ControlRow>
                    )}
                    {confirmingOne && (
                      <div className="notification-confirm">
                        <p>
                          {item.summary} · {batchRevertMessage(item.draft_kind, t)}
                        </p>
                        <ControlRow className="workspace-actions notification-row-actions">
                          <button
                            type="button"
                            className="danger"
                            disabled={busyKey !== null}
                            onClick={() => void runSingleRevert(item)}
                          >
                            {busyOne
                              ? t('agentWorkbench.reverting')
                              : t('agentWorkbench.revertConfirmAction')}
                          </button>
                          <button
                            type="button"
                            disabled={busyKey !== null}
                            onClick={() => setConfirmKey(null)}
                          >
                            {t('agentWorkbench.revertCancel')}
                          </button>
                        </ControlRow>
                      </div>
                    )}
                  </div>
                </article>
              );
            })}
          </div>
        </>
      )}
    </section>
  );
}
