import type { CastPlaybackState, CastSnapshot } from './cast';
import {
  PODCAST_TRANSCRIPTION_EVENT,
  type TranscriptionEventPayload,
} from './podcast-transcription';

export const PLAYBACK_CHANGED = 'wildstring:playback-changed';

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

  // The event is an invalidation only. Never play or seek from the stream.
  const onPlayback = () =>
    window.dispatchEvent(new CustomEvent(PLAYBACK_CHANGED, { detail: userId }));
  source.addEventListener('playback.changed', onPlayback);
  source.addEventListener('cast.devices', onDevices);
  source.addEventListener('cast.state', onState);
  source.addEventListener('podcast.transcription', onTranscription);

  let reconnecting = false;
  source.onopen = () => {
    if (reconnecting) onPlayback();
    reconnecting = false;
    handlers.onStatusChange?.('open');
    handlers.onOpen?.();
  };

  source.onerror = () => {
    reconnecting = true;
    handlers.onStatusChange?.('reconnecting');
  };

  return () => {
    source.removeEventListener('playback.changed', onPlayback);
    source.removeEventListener('cast.devices', onDevices);
    source.removeEventListener('cast.state', onState);
    source.removeEventListener('podcast.transcription', onTranscription);
    source.close();
  };
}
