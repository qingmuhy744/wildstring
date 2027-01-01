import { createContext, useContext, useEffect, type RefObject } from 'react';
import { useTranslation } from 'react-i18next';
import type { BookAudioSession } from './book-session';
import type { Player } from './player';
import { Button } from './ui';

declare global {
  interface Window {
    __WILDSTRING_DESKTOP__?: string;
  }
}

const token = window.__WILDSTRING_DESKTOP__;
export const desktopEnabled = typeof token === 'string' && token.length > 0;
export const desktopPrefix = '/__wildstring_desktop/';
export async function desktopRequest(action: string, body?: object): Promise<Response> {
  const response = await fetch(desktopPrefix + action, {
    method: body ? 'POST' : 'GET',
    headers: {
      'X-WildString-Desktop': token!,
      'Content-Type': 'application/json',
    },
    body: JSON.stringify(body),
  });
  if (!response.ok) throw new Error(action);
  return response;
}

export type DesktopSession = { player: Player; books: BookAudioSession };
export const DesktopContext = createContext<{
  offline: RefObject<HTMLAudioElement | null> | null;
  open: () => void;
  setSession: (session: DesktopSession | null) => void;
} | null>(null);

export function DesktopButton() {
  const desktop = useContext(DesktopContext);
  const { t } = useTranslation();
  return desktop && <Button onClick={desktop.open}>{t('desktop.title')}</Button>;
}

export function useDesktopSession(player: Player, books: BookAudioSession) {
  const { setSession } = useContext(DesktopContext)!;
  useEffect(() => setSession({ player, books }), [player, books, setSession]);
  useEffect(() => () => setSession(null), [setSession]);
}
