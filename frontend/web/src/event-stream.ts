import type { CastPlaybackState, CastSnapshot } from './cast';

export type AccountEventStatus = 'connecting' | 'open' | 'reconnecting';

export interface AccountEventHandlers {
  onCastDevices?: (snapshot: CastSnapshot) => void;
  onCastState?: (state: CastPlaybackState) => void;
  onStatusChange?: (status: AccountEventStatus) => void;
  onReconnect?: () => void;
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

  let openedOnce = false;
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

  source.addEventListener('cast.devices', onDevices);
  source.addEventListener('cast.state', onState);

  source.onopen = () => {
    handlers.onStatusChange?.('open');
    if (openedOnce) {
      handlers.onReconnect?.();
    }
    openedOnce = true;
  };

  source.onerror = () => {
    handlers.onStatusChange?.('reconnecting');
  };

  return () => {
    source.removeEventListener('cast.devices', onDevices);
    source.removeEventListener('cast.state', onState);
    source.close();
  };
}
