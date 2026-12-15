export type SyncMode = 'off' | 'ask' | 'auto';
export const modeKey = (id: string) => `wildstring:playback-sync:${id}`;
export function playbackSyncMode(id: string): SyncMode {
  const mode = localStorage.getItem(modeKey(id));
  return mode === 'off' || mode === 'auto' ? mode : 'ask';
}
