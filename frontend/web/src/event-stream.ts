import type { CastPlaybackState, CastSnapshot } from './cast';
import {
  PODCAST_TRANSCRIPTION_EVENT,
  type TranscriptionEventPayload,
} from './podcast-transcription';

// Account signals invalidate REST snapshots. They never carry UI or playback commands.
export type AccountUpdate =
  | 'job.music'
  | 'job.agent'
  | 'podcast_download.updated'
  | 'notification.created'
  | 'handoff.updated';

export const accountUpdates = new EventTarget();
export let accountStreamOpen = false;

function setOpen(open: boolean) {
  if (accountStreamOpen === open) return;
  accountStreamOpen = open;
  accountUpdates.dispatchEvent(new Event('connection'));
}

export type AccountEventStatus = 'connecting' | 'open' | 'reconnecting';

export interface AccountEventHandlers {
  onCastDevices?: (snapshot: CastSnapshot) => void;
  onCastState?: (state: CastPlaybackState) => void;
  onStatusChange?: (status: AccountEventStatus) => void;
  onOpen?: () => void;
}

function safeParseJson<T>(raw: string): T | null {
  try {
    return JSON.parse(raw) as T;
  } catch {
    return null;
  }
}

export function subscribeAccountEvents(userId: string, handlers: AccountEventHandlers): () => void {
  if (!userId || typeof EventSource === 'undefined') {
    return () => {};
  }

  handlers.onStatusChange?.('connecting');
  const source = new EventSource('/api/v1/events', { withCredentials: true });

  const onDevices = (event: MessageEvent<string>) => {
    const parsed = safeParseJson<CastSnapshot>(event.data);
    if (parsed) {
      handlers.onCastDevices?.(parsed);
    }
  };

  const onState = (event: MessageEvent<string>) => {
    const parsed = safeParseJson<CastPlaybackState>(event.data);
    if (parsed) {
      handlers.onCastState?.(parsed);
    }
  };

  const onTranscription = (event: MessageEvent<string>) => {
    const parsed = safeParseJson<TranscriptionEventPayload>(event.data);
    if (parsed && typeof window !== 'undefined') {
      window.dispatchEvent(new CustomEvent(PODCAST_TRANSCRIPTION_EVENT, { detail: parsed }));
    }
  };

  const listeners = new AbortController();
  const options = { signal: listeners.signal };
  source.addEventListener(
    'job.updated',
    (event: MessageEvent<string>) => {
      const kind = safeParseJson<{ kind: string }>(event.data)?.kind;
      if (kind === 'music' || kind === 'agent')
        accountUpdates.dispatchEvent(new Event('job.' + kind));
    },
    options,
  );
  for (const name of ['podcast_download.updated', 'notification.created', 'handoff.updated']) {
    source.addEventListener(name, () => accountUpdates.dispatchEvent(new Event(name)), options);
  }
  source.addEventListener('cast.devices', onDevices, options);
  source.addEventListener('cast.state', onState, options);
  source.addEventListener('podcast.transcription', onTranscription, options);

  let reconnecting = false;
  source.onopen = () => {
    setOpen(true);
    if (reconnecting) accountUpdates.dispatchEvent(new Event('reconnected'));
    reconnecting = false;
    handlers.onStatusChange?.('open');
    handlers.onOpen?.();
  };

  source.onerror = () => {
    setOpen(false);
    reconnecting = true;
    handlers.onStatusChange?.('reconnecting');
  };

  return () => {
    source.onopen = source.onerror = null;
    listeners.abort();
    source.close();
    setOpen(false);
  };
}
