import { confirmAction } from './ui/confirmation';
import { LoadingPlaceholder } from './ui/feedback';
import { TwoPaneSplitShell } from './ui/presentation';
import { ControlRow, Select } from './ui/controls';
import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { Icon } from './icons';
import { ArchiveCard } from './assistant-archive';
import { BookNotes } from './assistant-book-notes';
import { ReplyDraft, type DraftActions } from './assistant-playlist';
import { api, ApiError } from './api';
import { ModalShell } from './ui/overlays';
import type {
  ArchiveHit,
  AssistantContext,
  ReaderAskResponse,
  ReaderChat,
  ReaderMode,
  ReaderPosition,
  ReaderScope,
  OpenDrafts,
  AgentPage,
  AgentRun,
  Conversation,
  ConversationMessage,
} from './agent-api';
import { ModelConnectionChoice, activeModelChoice, useModelConnections } from './model-connection';
import { RowMenu } from './row-menu';
import { useAssistantSendMode } from './assistant-send-mode';
import { AssistantMarkdown } from './assistant-markdown';
import { AssistantSteps } from './assistant-steps';
import { runRequest, subscribeRunEvents } from './agent-stream';
import type { RunEvent } from './agent-stream';
import {
  AssistantLoading,
  DiagnosticId,
  errorFeedback,
  localDate,
  RefreshWorkspace,
  StateBadge,
  type useWorkspaceResource,
  WorkspaceNotice,
} from './workspace-ui';

function after(a: ReaderPosition, b: ReaderPosition) {
  return (
    (a.spine_index - b.spine_index ||
      a.block_index - b.block_index ||
      a.char_offset - b.char_offset) > 0
  );
}

const messageLimit = 8000;

export function Assistant({
  initialContext,
  initialConversationId,
  reader,
  onOpenArchive,
  onOpenDrafts,
  sessions,
  ...actions
}: DraftActions & {
  initialContext?: AssistantContext;
  initialConversationId?: string;
  reader?: ReaderChat;
  onOpenArchive: (hit: ArchiveHit, conversationId: string, signal: AbortSignal) => Promise<void>;
  onOpenDrafts?: OpenDrafts;
  sessions: ReturnType<typeof useWorkspaceResource<AgentPage<Conversation>>>;
}) {
  const { t, i18n } = useTranslation();
  const { onDraft } = actions;
  const [context, setContext] = useState(initialContext);
  const topic = context
    ? [t('companion.' + context.kind) + '《' + context.title + '》', context.by]
        .filter(Boolean)
        .join(' · ')
    : '';
  const prompts = context?.notes?.length ? 'notes' : context?.kind;
  const [readerMode, setReaderMode] = useState<ReaderMode>('safe');
  const quote =
    reader?.quote &&
    reader.quote.end.spine_index === reader.spine &&
    (!reader.visibleEnd || !after(reader.quote.end, reader.visibleEnd))
      ? reader.quote
      : undefined;
  const name =
    quote?.text.match(/^[\p{L}·'’-]+(?: [\p{L}·'’-]+){0,3}$/u) && quote.text.length <= 24
      ? quote.text
      : '';
  const prefix = context
    ? [
        context.id ? topic + ' · ' + context.id : topic,
        ...(context.notes?.map((note) => note.text) ?? []),
      ].join('\n') + '\n\n'
    : '';
  const sendMode = useAssistantSendMode();
  const connections = useModelConnections();
  const [selected, setSelected] = useState<string | null>(initialConversationId ?? null),
    [conversation, setConversation] = useState<Conversation | null>(null),
    [historyOpen, setHistoryOpen] = useState(
      () => !reader && !matchMedia('(max-width: 640px)').matches,
    ),
    [ephemeral, setEphemeral] = useState(false),
    [ephemeralMessages, setEphemeralMessages] = useState<ConversationMessage[]>([]),
    [content, setContent] = useState(''),
    [selectedModel, setConnection] = useState('auto'),
    [busy, setBusy] = useState(false),
    [error, setError] = useState<React.ReactNode>(''),
    [readError, setReadError] = useState<React.ReactNode>(''),
    [notice, setNotice] = useState('');
  const resumedBook = useRef<string | null>(null),
    userCleared = useRef(false);
  const connection = activeModelChoice(connections.models, selectedModel);
  const text = prefix + content.trim();
  const overLimit =
    text.length + (quote?.text.length || 0) > messageLimit &&
    [...text].length + [...(quote?.text || '')].length > messageLimit;
  const [historyAction, setHistoryAction] = useState<{
    kind: 'rename' | 'delete';
    session: Conversation;
  } | null>(null);
  const composing = useRef(false),
    stickToBottom = useRef(true),
    textarea = useRef<HTMLTextAreaElement>(null),
    mutation = useRef<AbortController | null>(null),
    request = useRef<AbortController | null>(null),
    sequence = useRef(0),
    cursor = useRef<{ run: string; seq: number } | null>(null),
    messages = useRef<HTMLDivElement>(null);
  useEffect(() => {
    if (quote) textarea.current?.focus({ preventScroll: true });
  }, [quote]);
  useEffect(() => {
    if (!reader || reader.open !== false) return;
    setEphemeral(false);
    setEphemeralMessages([]);
  }, [reader?.open]);
  useEffect(() => {
    if (!reader || ephemeral || selected || conversation || userCleared.current) return;
    if (resumedBook.current === reader.book_id) return;
    if (!sessions.value) return;
    resumedBook.current = reader.book_id;
    const latest = sessions.value.items?.[0];
    if (!latest) return;
    setConnection(latest.model_role ? 'auto' : latest.connection_id || 'auto');
    setSelected(latest.id);
  }, [reader?.book_id, ephemeral, selected, conversation, sessions.value]);
  useEffect(() => {
    if (!reader || !conversation?.messages?.length) return;
    const lastScope = [...conversation.messages]
      .reverse()
      .find((item) => item.role === 'user' && item.reader)?.reader;
    if (lastScope?.mode) setReaderMode(lastScope.mode);
  }, [reader?.book_id, conversation?.id]);

  function loadConversation() {
    request.current?.abort();
    if (!selected) return;
    const controller = new AbortController();
    request.current = controller;
    void api<Conversation>(`/agent/conversations/${selected}`, { signal: controller.signal })
      .then((value) => {
        if (controller.signal.aborted) return;
        if (conversation?.id !== selected)
          setConnection(value.model_role ? 'auto' : value.connection_id || 'auto');
        setConversation(value);
        setReadError('');
      })
      .catch((reason) => {
        if (!controller.signal.aborted) setReadError(errorFeedback(reason));
      });
  }
  useEffect(() => {
    stickToBottom.current = true;
    setConversation((current) => (current?.id === selected ? current : null));
    setError('');
    setReadError('');
    if (conversation?.id !== selected) loadConversation();
    return () => request.current?.abort();
  }, [selected]);
  useEffect(() => {
    const sync = () => {
      if (!document.hidden && selected && !busy) loadConversation();
    };
    document.addEventListener('visibilitychange', sync);
    window.addEventListener('online', sync);
    return () => {
      document.removeEventListener('visibilitychange', sync);
      window.removeEventListener('online', sync);
    };
  }, [selected, busy, conversation?.id]);
  useEffect(
    () => () => {
      ++sequence.current;
      mutation.current?.abort();
    },
    [],
  );
  const runningId = conversation?.runs?.find((run) => run.status === 'running')?.id;
  const running = !!runningId;

  function applyRunEvent(event: RunEvent) {
    cursor.current = { run: event.run_id, seq: event.seq };
    if (event.kind === 'run.started' || event.kind === 'run.finished') return;
    setConversation((current) => {
      if (!current?.runs?.some((run) => run.id === event.run_id && run.status === 'running'))
        return current;
      if (event.kind === 'delta') {
        return {
          ...current,
          messages: current.messages?.map((message) =>
            message.id === event.message_id ? { ...message, content: event.text } : message,
          ),
          runs: current.runs.map((run) =>
            run.id === event.run_id ? { ...run, stage: event.text ? 'writing' : 'model' } : run,
          ),
        };
      }
      return {
        ...current,
        runs: current.runs.map((run) => {
          if (run.id !== event.run_id) return run;
          const steps = run.steps ?? [];
          if (event.kind === 'thought')
            return {
              ...run,
              steps: steps.map((step) =>
                step.id === event.step_id ? { ...step, summary: event.text } : step,
              ),
            };
          const next = steps.some((step) => step.id === event.step.id)
            ? steps.map((step) => (step.id === event.step.id ? event.step : step))
            : [...steps, event.step];
          let stage = run.stage;
          if (event.step.kind === 'tool')
            stage = ['search_web', 'read_webpage'].includes(event.step.tool_name ?? '')
              ? 'search'
              : 'tools';
          if (event.step.kind === 'model' && event.step.status === 'running') stage = 'model';
          return { ...run, steps: next.slice(-48), stage };
        }),
      };
    });
  }
  useEffect(() => {
    if (
      !selected ||
      (!busy && !runningId) ||
      (busy && runningId && cursor.current?.run === runningId)
    )
      return;
    let stopped = false;
    let timer: ReturnType<typeof setTimeout>;
    let active: AbortController | null = null;
    const refresh = async () => {
      if (!document.hidden) {
        active = new AbortController();
        try {
          const value = await api<Conversation>(`/agent/conversations/${selected}`, {
            signal: active.signal,
          });
          if (!stopped)
            setConversation((current) => {
              if (current?.id !== value.id) return current;
              if ((value.messages?.length || 0) < (current.messages?.length || 0)) return current;
              const stale = value.runs?.some(
                (run) =>
                  run.status === 'running' &&
                  current.runs?.some((saved) => saved.id === run.id && saved.status !== 'running'),
              );
              return stale ? current : value;
            });
        } catch {
          /* Sending keeps its own diagnostic and can recover saved progress. */
        }
      }
      if (!stopped) timer = setTimeout(refresh, 650);
    };
    if (!busy && runningId) {
      active = new AbortController();
      const afterSeq = cursor.current?.run === runningId ? cursor.current.seq : 0;
      void subscribeRunEvents(
        selected,
        runningId,
        afterSeq,
        (event) => {
          if (!stopped) applyRunEvent(event);
        },
        active.signal,
      )
        .then((value) => {
          if (stopped) return;
          if (value?.id === selected) setConversation(value);
          if (
            value?.id !== selected ||
            value.runs?.some((run) => run.id === runningId && run.status === 'running')
          )
            timer = setTimeout(refresh, 650);
        })
        .catch(() => {
          if (!stopped) timer = setTimeout(refresh, 650);
        });
    } else {
      timer = setTimeout(refresh, 300);
    }
    return () => {
      stopped = true;
      clearTimeout(timer);
      active?.abort();
    };
  }, [selected, busy, runningId]);
  // Keep a draft usable if history failed on entry and is being retried.
  const opening = !reader && sessions.loading && !sessions.value && !content && !selected && !busy;
  useLayoutEffect(() => {
    const node = textarea.current;
    if (!node || CSS.supports('field-sizing', 'content')) return;
    let width = node.clientWidth;
    const resize = () => {
      node.style.height = '0px';
      node.style.height = `${node.scrollHeight}px`;
    };
    resize();
    const observer = new ResizeObserver(() => {
      if (node.clientWidth === width) return;
      width = node.clientWidth;
      resize();
    });
    observer.observe(node);
    return () => observer.disconnect();
  }, [content, opening]);

  useLayoutEffect(() => {
    const node = messages.current;
    if (!node || !stickToBottom.current) return;
    if ((reader || conversation?.messages?.at(-1)?.archive_hits?.length) && !running) {
      const latest = node.lastElementChild;
      if (latest) {
        // For long replies the first citation should stay in view.
        node.scrollTop += latest.getBoundingClientRect().top - node.getBoundingClientRect().top;
      }
    } else if (reader || matchMedia('(min-width: 801px)').matches) {
      node.scrollTop = node.scrollHeight;
    }
  }, [conversation, content, running]);

  if (opening) return <AssistantLoading />;

  const exhausted = connections.access?.remaining === 0;
  async function send(retry?: AgentRun) {
    if (
      busy ||
      running ||
      exhausted ||
      (retry
        ? !conversation
        : overLimit || !content.trim() || (!ephemeral && !!selected && !conversation))
    )
      return;
    let scope: ReaderScope | undefined;
    if (reader) {
      const pick = retry ? undefined : quote;
      const end = pick?.end ?? reader.currentEnd();
      if (!reader.edition || !end) {
        setError(t('errors.reader_invalid_position'));
        return;
      }
      scope = {
        book_id: reader.book_id,
        ...reader.edition,
        mode: readerMode,
        end,
        start: pick?.start,
        card:
          !!pick &&
          !!name &&
          ['who', 'events', 'relations'].some((key) => content.trim() === t('companion.' + key)),
        subject: pick ? name : '',
      };
    }
    if (!connection) return;
    const model =
      connection === 'auto'
        ? { model_role: conversation?.model_role || 'auto' }
        : { connection_id: connection };
    const epoch = ++sequence.current;
    request.current?.abort();
    setBusy(true);
    if (!retry) stickToBottom.current = true;
    setError('');
    setNotice(reader ? '' : t('assistant.searchingNotice'));
    const controller = new AbortController();
    mutation.current = controller;
    if (reader && ephemeral && !retry && scope) {
      try {
        const turns = ephemeralMessages.slice(-6).map((item) => ({
          role: item.role,
          content: item.content.slice(0, 1200),
          end: item.reader?.end,
        }));
        const answer = await api<ReaderAskResponse>('/agent/reader/ask', {
          method: 'POST',
          body: JSON.stringify({
            content: text,
            reader: scope,
            ...model,
            locale: i18n.language.startsWith('zh') ? 'zh' : 'en',
            history: turns,
          }),
          signal: controller.signal,
        });
        if (epoch !== sequence.current) return;
        const stamp = new Date().toISOString();
        const key = `${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;
        setEphemeralMessages((current) => [
          ...current,
          {
            id: `eph-u-${key}`,
            role: 'user',
            content: text,
            reader: scope,
            created_at: stamp,
          },
          {
            id: `eph-a-${key}`,
            role: 'assistant',
            content: answer.content,
            passages: answer.passages,
            card: answer.card,
            reader: scope,
            created_at: stamp,
          },
        ]);
        setContent('');
        setContext(undefined);
        reader.clearQuote();
        setNotice('');
      } catch (reason) {
        if (epoch === sequence.current) {
          setError(errorFeedback(reason));
          setNotice('');
        }
      } finally {
        if (epoch === sequence.current) {
          setBusy(false);
          connections.reload();
        }
      }
      return;
    }
    let accepted = false;
    try {
      let session = conversation;
      if (!session) {
        session = await api<Conversation>('/agent/conversations', {
          method: 'POST',
          body: JSON.stringify({
            title: [name, content.trim()].filter(Boolean).join(' · ').slice(0, 80),
            ...model,
            ...(reader ? { scope: 'book', book_id: reader.book_id } : {}),
          }),
          signal: controller.signal,
        });
        if (epoch !== sequence.current) return;
        setSelected(session.id);
        setConversation(session);
      }
      const operation = retry ? `runs/${retry.id}/retry` : 'messages';
      const result = await runRequest(
        `/agent/conversations/${session.id}/${operation}`,
        {
          method: 'POST',
          body: JSON.stringify({
            ...(retry ? {} : { content: text }),
            reader: scope,
            ...model,
            locale: i18n.language.startsWith('zh') ? 'zh' : 'en',
          }),
          signal: controller.signal,
        },
        (event) => {
          if (epoch !== sequence.current) return;
          applyRunEvent(event);
          if (event.kind !== 'run.started') return;
          accepted = true;
          if (!reader && !retry) {
            setContent('');
            setContext(undefined);
          }
          setConversation((current) => {
            if (
              current?.id !== event.conversation_id ||
              current.runs?.some((run) => run.id === event.run_id)
            )
              return current;
            const reply = {
              id: event.message_id,
              role: 'assistant' as const,
              content: '',
              run_id: event.run_id,
              created_at: event.started_at,
              partial: true,
            };
            const previous = current.messages ?? [];
            const chat = retry
              ? previous.map((message) =>
                  message.run_id !== retry.id
                    ? message
                    : message.role === 'assistant'
                      ? reply
                      : { ...message, run_id: event.run_id },
                )
              : [
                  ...previous,
                  {
                    id: `prompt-${event.run_id}`,
                    role: 'user' as const,
                    content: text,
                    run_id: event.run_id,
                    created_at: event.started_at,
                  },
                  reply,
                ];
            return {
              ...current,
              messages: chat,
              runs: [
                {
                  id: event.run_id,
                  status: 'running',
                  connection_id: event.connection_id ?? model.connection_id ?? null,
                  created_at: event.started_at,
                  trace_id: event.trace_id,
                  error_code: null,
                  tool_calls: [],
                  draft_ids: retry?.draft_ids ?? [],
                },
                ...(current.runs ?? []).filter((run) => run.id !== retry?.id),
              ],
            };
          });
        },
      );
      if (epoch !== sequence.current) return;
      setConversation(result);
      const sentDraft =
        !retry ||
        chatMessages.some((m) => m.role === 'user' && m.run_id === retry.id && m.content === text);
      if (reader ? sentDraft && result.runs?.[0]?.status !== 'failed' : !accepted && !retry) {
        setContent('');
        setContext(undefined);
        reader?.clearQuote();
      }
      setNotice('');
      void sessions.reload();
    } catch (reason) {
      if (epoch === sequence.current && (!accepted || reader)) {
        setError(errorFeedback(reason));
        setNotice(reason instanceof ApiError ? '' : t('assistant.interruptedNotice'));
      }
    } finally {
      if (epoch === sequence.current) {
        setBusy(false);
        connections.reload();
      }
    }
  }
  async function changeHistory(title: string) {
    if (!historyAction || busy) return;
    const { session, kind } = historyAction;
    setBusy(true);
    setError('');
    try {
      if (kind === 'rename') {
        const changed = await api<Conversation>(`/agent/conversations/${session.id}`, {
          method: 'PATCH',
          body: JSON.stringify({ title: title.trim() }),
        });
        setConversation((current) =>
          current?.id === session.id ? { ...current, title: changed.title } : current,
        );
        setNotice(t('assistant.renamed'));
      } else {
        await api(`/agent/conversations/${session.id}`, { method: 'DELETE' });
        if (selected === session.id) {
          setContext(undefined);
          setSelected(null);
          setConversation(null);
        }
        setNotice(t('assistant.deleted'));
      }
      setHistoryAction(null);
      await sessions.reload();
    } finally {
      setBusy(false);
    }
  }
  const history = reader && ephemeral ? ephemeralMessages : (conversation?.messages ?? []);
  const boundary = quote?.end ?? reader?.visibleEnd;
  const hiddenRuns = new Set(
    reader && readerMode !== 'full' && !ephemeral
      ? history
          .filter((m) => m.reader && (!boundary || after(m.reader.end, boundary)))
          .map((m) => m.run_id)
      : [],
  );
  const chatMessages =
    reader && readerMode !== 'full' && ephemeral
      ? history.filter((m) => !m.reader || (boundary && !after(m.reader.end, boundary)))
      : hiddenRuns.size
        ? history.filter((m) => !hiddenRuns.has(m.run_id))
        : history;
  const priorScope = history.at(-2)?.reader ?? history.at(-1)?.reader;
  const archivedReading = !reader && !!priorScope;
  const cutoff =
    quote?.end.spine_index ?? Math.min(reader?.spine ?? 0, priorScope?.end.spine_index ?? Infinity);
  const runs = new Map(conversation?.runs?.map((run) => [run.id, run]));
  const matchedRuns = new Set(chatMessages.map((message) => message.run_id));
  const lastReply = chatMessages.filter((message) => message.role === 'assistant').at(-1);
  const legacyRun =
    lastReply && !lastReply.run_id
      ? conversation?.runs?.find((run) => !matchedRuns.has(run.id))
      : undefined;
  const loadingChat =
    !ephemeral &&
    ((!!selected && !conversation && !readError) || (sessions.loading && !sessions.value));

  const hasHistory = !!sessions.value?.items.length;
  const showHistory = hasHistory && historyOpen;
  const refresh = (
    <RefreshWorkspace
      compact
      busy={sessions.loading || busy}
      onClick={() => {
        void sessions.reload();
        loadConversation();
      }}
    />
  );
  const feedback = (
    <WorkspaceNotice
      error={error || readError || sessions.error || connections.error}
      notice={running ? '' : notice}
      unavailable={sessions.unsupported}
    />
  );
  const newChat = (
    <button
      type="button"
      disabled={busy}
      onClick={() => {
        userCleared.current = true;
        setConnection('auto');
        setEphemeral(false);
        setEphemeralMessages([]);
        setContext(undefined);
        setSelected(null);
        setConversation(null);
        if (reader) setHistoryOpen(false);
        setError('');
        setNotice('');
      }}
    >
      {t('assistant.newChat')}
    </button>
  );
  function sessionMenu(session: Conversation, row?: React.ReactNode) {
    return (
      <RowMenu
        className={row ? 'workspace-session-entry' : ''}
        key={session.id}
        label={row ? session.title : t('assistant.currentChat')}
        disabled={busy}
        actions={[
          {
            label: t('assistant.rename'),
            icon: 'edit',
            run: () => setHistoryAction({ kind: 'rename', session }),
          },
          {
            label: t('assistant.delete'),
            icon: 'remove',
            danger: true,
            run: () => setHistoryAction({ kind: 'delete', session }),
          },
        ]}
      >
        {row}
      </RowMenu>
    );
  }
  const sessionList = (
    <div className="workspace-session-list">
      {sessions.value?.items.map((session) =>
        sessionMenu(
          session,
          <button
            className="workspace-session"
            aria-pressed={!ephemeral && selected === session.id}
            disabled={busy}
            onClick={() => {
              setEphemeral(false);
              setEphemeralMessages([]);
              setContext(undefined);
              if (selected !== session.id && (session.model_role || session.connection_id))
                setConnection(session.model_role ? 'auto' : session.connection_id!);
              setSelected(session.id);
              if (reader || matchMedia('(max-width: 640px)').matches) setHistoryOpen(false);
            }}
          >
            {session.title}
          </button>,
        ),
      )}
    </div>
  );
  return (
    <section className="workspace-page assistant-page" aria-label={t('assistant.aria')}>
      {reader ? (
        <header className="reader-chat-head">
          <h2>{t('companion.askSelection')}</h2>
          <ControlRow className="reader-chat-head-actions">
            {hasHistory && (
              <button
                type="button"
                className="reader-chat-tool"
                aria-expanded={showHistory}
                onClick={() => setHistoryOpen(!historyOpen)}
              >
                {t('companion.history')}
              </button>
            )}
            {(conversation || ephemeral) && newChat}
            <button
              type="button"
              className="reader-chat-tool reader-chat-ephemeral"
              aria-pressed={ephemeral}
              title={t('companion.ephemeralHint')}
              disabled={busy}
              onClick={() => {
                const next = !ephemeral;
                setEphemeral(next);
                setEphemeralMessages([]);
                if (next) setHistoryOpen(false);
                setError('');
                setNotice('');
              }}
            >
              {t('companion.ephemeral')}
            </button>
            <button
              type="button"
              className="reader-chat-pin"
              aria-pressed={reader.pinned}
              aria-label={t('companion.pinChat')}
              title={t(reader.pinned ? 'companion.floatChat' : 'companion.pinChat')}
              onClick={reader.togglePin}
            >
              <Icon name="pin" />
              {t(reader.pinned ? 'companion.pinned' : 'companion.pin')}
            </button>
            <button
              type="button"
              className="panel-close"
              onClick={reader.close}
              aria-label={t('common.close')}
            >
              <Icon name="close" />
            </button>
          </ControlRow>
        </header>
      ) : (
        <h1 className="sr-only">{t('assistant.aria')}</h1>
      )}
      {(reader || sessions.unsupported) && feedback}
      {!reader && sessions.unsupported && (
        <ControlRow className="workspace-actions">{refresh}</ControlRow>
      )}
      {!sessions.unsupported && (
        <TwoPaneSplitShell
          className={`workspace-two-column ${reader ? '' : 'assistant-workspace'} ${showHistory && !reader ? '' : 'no-sessions'}`}
          sidebar={
            showHistory &&
            !reader && (
              <aside
                className="workspace-card"
                id="assistant-history"
                aria-label={t('assistant.recent')}
              >
                <div className="assistant-history-head">
                  <h2>{t('assistant.recent')}</h2>
                  {newChat}
                </div>
                {sessionList}
              </aside>
            )
          }
        >
          <div className="workspace-card">
            {reader && showHistory && (
              <section className="reader-history-drawer" aria-label={t('companion.history')}>
                {sessionList}
              </section>
            )}
            <div className="workspace-card-head">
              {!reader && hasHistory && (
                <button
                  type="button"
                  className="assistant-history-toggle"
                  aria-expanded={showHistory}
                  aria-label={t(showHistory ? 'assistant.hideHistory' : 'assistant.showHistory')}
                  title={t(showHistory ? 'assistant.hideHistory' : 'assistant.showHistory')}
                  aria-controls={showHistory ? 'assistant-history' : undefined}
                  onClick={() => setHistoryOpen(!historyOpen)}
                >
                  <Icon name="history" />
                </button>
              )}
              {reader && (
                <div className="reader-scope">
                  <Select
                    aria-label={t('companion.range')}
                    value={readerMode}
                    disabled={busy || running}
                    onValueChange={async (selectedValue) => {
                      const mode = selectedValue as ReaderMode;
                      if (mode === 'full' && !(await confirmAction(t('companion.fullWarning'))))
                        return;
                      userCleared.current = true;
                      setReaderMode(mode);
                      setEphemeralMessages([]);
                      setSelected(null);
                      setConversation(null);
                      setNotice('');
                      setError('');
                    }}
                    items={(['safe', 'full'] as const).map((mode) => ({
                      value: mode,
                      label: t('companion.' + mode),
                    }))}
                  />
                  <span className="muted tnum">
                    {readerMode === 'full'
                      ? t('companion.spoilers')
                      : t('companion.cutoff', { number: reader.chapterNumber(cutoff) })}
                  </span>
                </div>
              )}
              {connection && (
                <div className="workspace-connection-strip">
                  <ModelConnectionChoice
                    compact
                    modelsOnly
                    items={connections.models}
                    value={connection}
                    onChange={setConnection}
                    label={t('assistant.connection')}
                    disabled={busy || connections.loading || (!!selected && !conversation)}
                  />
                </div>
              )}
              {reader && (
                <small className="muted reader-disclosure">{t('companion.modelDisclosure')}</small>
              )}
              {!reader && (
                <ControlRow className="workspace-actions">
                  {!showHistory && newChat}
                  {conversation && sessionMenu(conversation)}
                  {refresh}
                </ControlRow>
              )}
            </div>
            {!reader && feedback}
            <div
              className="assistant-messages"
              ref={messages}
              aria-busy={running || loadingChat}
              onScroll={(event) => {
                const node = event.currentTarget;
                stickToBottom.current = node.scrollHeight - node.clientHeight - node.scrollTop <= 2;
              }}
            >
              {conversation?.context_summary && (
                <details className="workspace-notice">
                  <summary>{t('assistant.summaryOpen')}</summary>
                  <p>{conversation.context_summary.summary}</p>
                  <button
                    disabled={busy}
                    onClick={async () => {
                      if (await confirmAction(t('assistant.clearSummaryConfirm')))
                        void api(`/agent/conversations/${conversation.id}/summary`, {
                          method: 'DELETE',
                        })
                          .then(() => setConversation({ ...conversation, context_summary: null }))
                          .catch((reason) => setError(errorFeedback(reason)));
                    }}
                  >
                    {t('assistant.clearSummary')}
                  </button>
                </details>
              )}
              {loadingChat && (
                <LoadingPlaceholder as="p" role="status">
                  {t('common.loading')}
                </LoadingPlaceholder>
              )}
              {reader && ephemeral && !chatMessages.length && (
                <p className="muted reader-ephemeral-hint">{t('companion.ephemeralEmpty')}</p>
              )}
              {!reader &&
                !context &&
                !loadingChat &&
                (!selected || !!conversation) &&
                !chatMessages.length && (
                  <div className="workspace-empty-guide">
                    <h3>{t('assistant.emptyTitle')}</h3>
                    <div className="workspace-prompts">
                      {[
                        t('assistant.prompt1'),
                        t('assistant.prompt2'),
                        t('assistant.prompt3'),
                        t('assistant.prompt4'),
                      ].map((prompt) => (
                        <button
                          key={prompt}
                          type="button"
                          className="prompt-pill"
                          disabled={busy || running || Boolean(content.trim())}
                          onClick={() => {
                            setContent(prompt);
                            textarea.current?.focus();
                          }}
                        >
                          {prompt}
                        </button>
                      ))}
                    </div>
                  </div>
                )}
              {chatMessages.map((message) => {
                const run =
                  message.role === 'assistant'
                    ? message.run_id
                      ? runs.get(message.run_id)
                      : message === lastReply
                        ? legacyRun
                        : undefined
                    : undefined;
                const usedModel = connections.models.find(
                  (model) => model.id === run?.connection_id,
                );
                const failed = run?.status === 'failed' || run?.status === 'interrupted';
                return (
                  <article className={`workspace-message ${message.role}`} key={message.id}>
                    <small>
                      {message.role === 'user'
                        ? t('assistant.you')
                        : t(reader ? 'assistant.brand' : 'views.assistant')}{' '}
                      · {localDate(message.created_at)}
                      {usedModel && ' · ' + usedModel.name}
                    </small>
                    {message.partial && (
                      <small className="assistant-generating">{t('assistant.generating')}</small>
                    )}
                    {run && <AssistantSteps key={run.id} run={run} onDraft={onDraft} />}
                    {message.role === 'assistant' ? (
                      message.card && reader ? (
                        <div className="reader-facts">
                          {(['identity', 'relationships', 'events'] as const).map((key) => {
                            const facts = message.card?.[key];
                            return (
                              facts && (
                                <section key={key}>
                                  <strong>{t('companion.card.' + key)}</strong>
                                  {facts.map(({ text, source }, i) => {
                                    const point = message.passages![source - 1];
                                    return (
                                      <p key={i}>
                                        {text}{' '}
                                        <button
                                          type="button"
                                          aria-label={
                                            '[' +
                                            source +
                                            '] ' +
                                            t('bookshelf.chapterAt', {
                                              number: reader.chapterNumber(point.spine_index),
                                            })
                                          }
                                          onClick={() => reader.jump(point)}
                                        >
                                          [{source}]
                                        </button>
                                      </p>
                                    );
                                  })}
                                </section>
                              )
                            );
                          })}
                        </div>
                      ) : message.passages?.length && !run?.connection_id ? (
                        <p className="reader-verbatim">{message.content}</p>
                      ) : failed ? (
                        <div role="alert">
                          <AssistantMarkdown content={message.content} />
                        </div>
                      ) : (
                        <AssistantMarkdown content={message.content} />
                      )
                    ) : (
                      <p>
                        {message.reader?.subject && message.reader.subject !== message.content && (
                          <strong>{message.reader.subject} · </strong>
                        )}
                        {message.content}
                      </p>
                    )}
                    {message.role === 'assistant' &&
                      conversation &&
                      !!message.archive_hits?.length && (
                        <ul className="archive-hits" aria-label={t('assistant.archive.results')}>
                          {message.archive_hits.slice(0, 6).map((hit, index) => (
                            <ArchiveCard
                              key={index}
                              hit={hit}
                              onOpen={(signal) => onOpenArchive(hit, conversation.id, signal)}
                            />
                          ))}
                        </ul>
                      )}
                    {reader && !message.card && message.passages?.length ? (
                      <nav className="reader-sources" aria-label={t('companion.sources')}>
                        {message.passages.map((point, index) => (
                          <button type="button" key={index} onClick={() => reader.jump(point)}>
                            [{index + 1}]{' '}
                            {t('bookshelf.chapterAt', {
                              number: reader.chapterNumber(point.spine_index),
                            })}
                          </button>
                        ))}
                      </nav>
                    ) : null}
                    {run?.status === 'running' && !run.steps?.length && (
                      <p className="assistant-live-status" role="status">
                        {run.stage === 'search'
                          ? t('assistant.stageSearch')
                          : run.stage === 'tools'
                            ? t('assistant.stageTools')
                            : run.stage === 'writing'
                              ? t('assistant.stageWriting')
                              : t('assistant.stageModel')}
                      </p>
                    )}
                    {!!message.sources?.length && (
                      <ul aria-label={t('assistant.sourcesAria')}>
                        {message.sources.map((source) => (
                          <li key={source.id}>
                            <a href={source.url} target="_blank" rel="noopener noreferrer">
                              {source.title}
                            </a>
                            {source.published_at && (
                              <small>
                                {' '}
                                · {t('assistant.sourceDate', { date: source.published_at })}
                              </small>
                            )}
                          </li>
                        ))}
                      </ul>
                    )}
                    {run && (failed || !!run.draft_ids.length) && (
                      <div className="assistant-run">
                        {failed && (
                          <>
                            <StateBadge state={run.status} />
                            <DiagnosticId id={run.trace_id} code={run.error_code} />
                            {!archivedReading && (
                              <button
                                disabled={busy || running || exhausted}
                                onClick={() => void send(run)}
                              >
                                {t('assistant.retry')}
                              </button>
                            )}
                          </>
                        )}
                        {onOpenDrafts && run.draft_ids.length > 1 && (
                          <button
                            onClick={() =>
                              onOpenDrafts({
                                draftIds: run.draft_ids,
                                title: t('review.chat'),
                                traceId: run.trace_id ?? undefined,
                              })
                            }
                          >
                            {t('review.open', { n: run.draft_ids.length })}
                          </button>
                        )}
                        {run.draft_ids.map((id) => (
                          <ReplyDraft key={id} id={id} actions={actions} />
                        ))}
                      </div>
                    )}
                  </article>
                );
              })}
            </div>
            {reader && (quote || !chatMessages.length) && (
              <div className="reader-question">
                {quote && (
                  <div className="reader-quote">
                    <div>
                      <strong>{quote.chapter}</strong>
                      <button
                        type="button"
                        aria-label={t('companion.removeQuote')}
                        onClick={reader.clearQuote}
                        disabled={busy}
                      >
                        <Icon name="close" />
                      </button>
                    </div>
                    <blockquote>{quote.text}</blockquote>
                  </div>
                )}
                <ControlRow className="companion-actions">
                  {(quote
                    ? [
                        ...(name ? ['who', 'events', 'relations'] : []),
                        'explain',
                        'translate',
                        'summarize',
                      ]
                    : ['recap']
                  ).map((key) => (
                    <button
                      key={key}
                      type="button"
                      className="prompt-pill"
                      disabled={busy || running || !!content}
                      onClick={() => {
                        setContent(t('companion.' + key));
                        textarea.current?.focus();
                      }}
                    >
                      {t('companion.' + key)}
                    </button>
                  ))}
                </ControlRow>
              </div>
            )}
            {context && (
              <ControlRow className="companion-actions">
                <button
                  className="companion-chip"
                  aria-label={t('companion.remove')}
                  disabled={busy}
                  onClick={() => setContext(undefined)}
                >
                  <span>
                    {t('companion.talk')} {topic}
                  </span>
                  {!!context.notes?.length &&
                    ' · ' + t('companion.notes', { n: context.notes.length })}{' '}
                  <Icon name="close" />
                </button>
                {context.ebookId && (
                  <BookNotes
                    key={context.ebookId}
                    bookId={context.ebookId}
                    chapterTitles={context.chapterTitles}
                    selected={context.notes}
                    disabled={busy || running}
                    onChange={(notes) => setContext({ ...context, notes })}
                  />
                )}
                {[1, 2].map((i) => (
                  <button
                    key={i}
                    className="prompt-pill"
                    disabled={busy || running || !!content}
                    onClick={() => {
                      setContent(t('companion.' + prompts + i));
                      textarea.current?.focus();
                    }}
                  >
                    {t('companion.' + prompts + i)}
                  </button>
                ))}
              </ControlRow>
            )}
            <form
              hidden={archivedReading}
              className="assistant-composer"
              onSubmit={(e) => {
                e.preventDefault();
                void send();
              }}
            >
              <textarea
                ref={textarea}
                rows={1}
                aria-label={t('assistant.messageLabel')}
                placeholder={t(reader ? 'companion.readerPlaceholder' : 'assistant.placeholder')}
                required
                maxLength={messageLimit}
                value={content}
                disabled={busy || running || (!ephemeral && !!selected && !conversation)}
                onChange={(e) => setContent(e.target.value)}
                onCompositionStart={() => {
                  composing.current = true;
                }}
                onCompositionEnd={() => {
                  composing.current = false;
                }}
                onBlur={() => {
                  composing.current = false;
                }}
                onFocus={(event) => {
                  if (matchMedia('(max-width: 600px)').matches)
                    event.currentTarget.scrollIntoView({ block: 'center' });
                }}
                onKeyDown={(e) => {
                  if (
                    e.key === 'Enter' &&
                    !e.shiftKey &&
                    !e.altKey &&
                    (sendMode === 'enter' || e.ctrlKey || e.metaKey) &&
                    !composing.current &&
                    !e.nativeEvent.isComposing &&
                    e.keyCode !== 229
                  ) {
                    e.preventDefault();
                    void send();
                  }
                }}
              />
              <button
                className="primary"
                disabled={
                  busy ||
                  running ||
                  exhausted ||
                  (!ephemeral && !!selected && !conversation) ||
                  overLimit ||
                  !content.trim()
                }
              >
                {busy ? t('assistant.processing') : t('assistant.send')}
              </button>
            </form>
            {overLimit && (
              <p role="alert">
                {t(quote ? 'companion.quoteTooLong' : 'companion.tooLong', { limit: messageLimit })}
              </p>
            )}
            <p className="muted assistant-keyboard-hint">
              {exhausted
                ? t('errors.ai_daily_limit_exhausted')
                : archivedReading
                  ? t('companion.readerArchive')
                  : t(
                      sendMode === 'enter'
                        ? 'assistant.keyboardHint'
                        : 'assistant.keyboardHintModified',
                    )}
            </p>
          </div>
        </TwoPaneSplitShell>
      )}
      {historyAction && (
        <ConversationActionDialog
          action={historyAction}
          onClose={() => setHistoryAction(null)}
          onSubmit={changeHistory}
        />
      )}
    </section>
  );
}

function ConversationActionDialog({
  action,
  onClose,
  onSubmit,
}: {
  action: { kind: 'rename' | 'delete'; session: Conversation };
  onClose: () => void;
  onSubmit: (title: string) => Promise<void>;
}) {
  const { t } = useTranslation();
  const [title, setTitle] = useState(action.session.title);
  const [busy, setBusy] = useState(false),
    [error, setError] = useState<React.ReactNode>('');
  const rename = action.kind === 'rename';
  return (
    <ModalShell
      layout="custom"
      className="playlist-editor scroll-dialog"
      aria-label={rename ? t('assistant.dialogRename') : t('assistant.dialogDelete')}
      title={rename ? t('assistant.dialogRename') : t('assistant.dialogDeleteQuestion')}
      onClose={onClose}
      closeDisabled={busy}
    >
      <form
        className="scroll-dialog-frame"
        onSubmit={(event) => {
          event.preventDefault();
          if (busy || (rename && !title.trim())) return;
          setBusy(true);
          setError('');
          void onSubmit(title)
            .catch((reason) => setError(errorFeedback(reason)))
            .finally(() => setBusy(false));
        }}
      >
        <div className="account-form scroll-dialog-body">
          {rename ? (
            <label>
              {t('assistant.dialogName')}
              <input
                autoFocus
                data-initial-focus
                required
                maxLength={200}
                value={title}
                disabled={busy}
                onChange={(event) => setTitle(event.target.value)}
              />
            </label>
          ) : (
            <p>{t('assistant.dialogDeleteBody', { title: action.session.title })}</p>
          )}
          {error && <p role="alert">{error}</p>}
        </div>
        <ControlRow className="workspace-actions scroll-dialog-footer">
          <button type="button" disabled={busy} onClick={onClose}>
            {t('assistant.cancel')}
          </button>
          <button
            className={rename ? 'primary' : 'danger'}
            disabled={busy || (rename && !title.trim())}
          >
            {busy
              ? t('assistant.processing')
              : rename
                ? t('assistant.save')
                : t('assistant.delete')}
          </button>
        </ControlRow>
      </form>
    </ModalShell>
  );
}
