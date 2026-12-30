import { useEffect, useRef, useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { api, errorCodeMessage } from './api';
import type { Conversation } from './agent-api';
import { runRequest } from './agent-stream';
import { AssistantMarkdown } from './assistant-markdown';
import { ReplyDraft, type DraftActions } from './assistant-playlist';
import { useModelConnections } from './model-connection';
import { Button, ControlRow } from './ui/controls';
import { errorFeedback, WorkspaceNotice } from './workspace-ui';

type QuickTarget = {
  kind: 'album' | 'book';
  id: string;
  title: string;
  by: string;
  library?: string;
  canEdit?: boolean;
};

export function QuickAssistant({
  target,
  actions,
  onContinue,
}: {
  target: QuickTarget;
  actions: DraftActions;
  onContinue: (id: string) => void;
}) {
  const { t, i18n } = useTranslation();
  const connections = useModelConnections();
  const [session, setSession] = useState<Conversation>();
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<ReactNode>();
  const [text, setText] = useState('');
  const request = useRef<AbortController | null>(null);
  useEffect(() => () => request.current?.abort(), []);
  const choices =
    target.kind === 'book'
      ? ['guide', 'plan']
      : target.canEdit
        ? ['similar', 'album']
        : ['similar'];
  const run = session?.runs?.[0];
  const model = connections.models.find((item) => item.id === run?.connection_id);
  const exhausted = connections.access?.remaining === 0;
  async function start(task: string) {
    const controller = new AbortController();
    request.current = controller;
    const { signal } = controller;
    const model_role = task === 'similar' ? 'chat' : 'deep';
    const content = t('quickAI.' + task + 'Prompt', target);
    setBusy(true);
    setError(null);
    setText('');
    setSession(undefined);
    try {
      const conversation = await api<Conversation>('/agent/conversations', {
        method: 'POST',
        signal,
        body: JSON.stringify({
          title: (t('quickAI.' + task) + ' · ' + target.title).slice(0, 80),
          model_role,
        }),
      });
      if (signal.aborted) return;
      setSession(conversation);
      const result = await runRequest(
        '/agent/conversations/' + encodeURIComponent(conversation.id) + '/messages',
        {
          method: 'POST',
          signal,
          body: JSON.stringify({
            content,
            model_role,
            locale: i18n.language.startsWith('zh') ? 'zh' : 'en',
          }),
        },
        (event) => {
          if (event.kind === 'delta') setText(event.text);
        },
      );
      if (signal.aborted) return;
      setSession(result);
      setText(result.messages?.find((message) => message.role === 'assistant')?.content ?? '');
    } catch (reason) {
      if (!signal.aborted) setError(errorFeedback(reason));
    } finally {
      if (!signal.aborted) {
        setBusy(false);
        connections.reload();
      }
    }
  }
  return (
    <section className="assistant-quick" aria-label={t('quickAI.title')}>
      <ControlRow size="sm" className="companion-actions">
        <strong>{t('quickAI.title')}</strong>
        {choices.map((task) => (
          <Button key={task} disabled={busy || exhausted} onClick={() => void start(task)}>
            {t('quickAI.' + task)}
          </Button>
        ))}
        {exhausted && <span className="muted">{t('errors.ai_daily_limit_exhausted')}</span>}
      </ControlRow>
      {(busy || session || error) && (
        <div className="reply-draft">
          {busy && <span role="status">{t('assistant.generating')}</span>}
          {text && <AssistantMarkdown content={text} />}
          <WorkspaceNotice error={error || (run?.error_code && errorCodeMessage(run.error_code))} />
          {run?.draft_ids.map((id) => (
            <ReplyDraft key={id} id={id} actions={actions} />
          ))}
          <ControlRow size="sm" className="companion-actions">
            {model && <small className="muted">{model.name}</small>}
            {session && (
              <Button onClick={() => onContinue(session.id)}>{t('quickAI.resume')}</Button>
            )}
            {!busy && (
              <Button
                variant="ghost"
                onClick={() => {
                  setSession(undefined);
                  setError(null);
                }}
              >
                {t('common.close')}
              </Button>
            )}
          </ControlRow>
        </div>
      )}
    </section>
  );
}
