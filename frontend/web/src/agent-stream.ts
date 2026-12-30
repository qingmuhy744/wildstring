import { api } from './api';
import type { ApiOptions } from './api';
import type { AgentStep, Conversation } from './agent-api';

type EventData = { seq: number; run_id: string };
type RunEvents = {
  'run.started': EventData & {
    message_id: string;
    conversation_id: string;
    connection_id?: string | null;
    trace_id?: string;
    max_calls: number;
    started_at: string;
  };
  step: EventData & { step: AgentStep };
  thought: EventData & { step_id: string; text: string };
  delta: EventData & { message_id: string; text: string };
  'run.finished': EventData & { status: string; conversation: Conversation };
};
export type RunEvent = {
  [Kind in keyof RunEvents]: { kind: Kind } & RunEvents[Kind];
}[keyof RunEvents];

export function runRequest(
  path: string,
  options: ApiOptions,
  onEvent: (event: RunEvent) => void,
  afterSeq = 0,
) {
  return api<Conversation>(
    path,
    { ...options, timeoutMs: 0, headers: { Accept: 'text/event-stream' } },
    async (body, checkAccount) => {
      const reader = body.getReader();
      const decoder = new TextDecoder();
      let pending = '';
      let lastSeq = afterSeq;
      try {
        for (;;) {
          const { done, value } = await reader.read();
          checkAccount();
          if (done) throw new Error('Assistant event stream closed');
          pending += decoder.decode(value, { stream: true });
          let delimiter = /\r?\n\r?\n/.exec(pending);
          while (delimiter) {
            const lines = pending.slice(0, delimiter.index).split(/\r?\n/);
            pending = pending.slice(delimiter.index + delimiter[0].length);
            const kind = lines
              .find((line) => line.startsWith('event:'))
              ?.slice(6)
              .trim();
            const data = lines
              .filter((line) => line.startsWith('data:'))
              .map((line) => line.slice(5).trimStart())
              .join('\n');
            if (kind && data) {
              const event = { ...JSON.parse(data), kind } as RunEvent;
              if (event.seq > lastSeq) {
                lastSeq = event.seq;
                onEvent(event);
                if (event.kind === 'run.finished') return event.conversation;
              }
            }
            delimiter = /\r?\n\r?\n/.exec(pending);
          }
        }
      } finally {
        void reader.cancel().catch(() => {});
      }
    },
  );
}

export function subscribeRunEvents(
  conversationId: string,
  runId: string,
  afterSeq: number,
  onEvent: (event: RunEvent) => void,
  signal: AbortSignal,
) {
  return runRequest(
    `/agent/conversations/${conversationId}/runs/${runId}/events?after_seq=${afterSeq}`,
    { signal },
    onEvent,
    afterSeq,
  );
}
