import { useSyncExternalStore } from 'react';
import { preferencesChanged, readPreference, writePreference } from './user-preferences';

type SendMode = 'enter' | 'mod_enter';

const key = 'wildstring:assistant-send-mode';

function subscribe(update: () => void) {
  window.addEventListener(preferencesChanged, update);
  return () => window.removeEventListener(preferencesChanged, update);
}

function readSendMode(): SendMode {
  return readPreference(key) === 'mod_enter' ? 'mod_enter' : 'enter';
}

export function useAssistantSendMode() {
  return useSyncExternalStore(subscribe, readSendMode);
}

export function setAssistantSendMode(mode: string) {
  writePreference(key, mode === 'mod_enter' ? 'mod_enter' : 'enter');
  window.dispatchEvent(new Event(preferencesChanged));
}
