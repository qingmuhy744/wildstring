// Single audio focus arbitrator shared by music/podcasts, audiobooks, and ebook AI narration.
// Starting playback in any owner pauses the previous owner synchronously.

export type AudioFocusOwner = 'player' | 'audiobook' | 'ebook-narration';

let currentOwner: AudioFocusOwner | null = null;
let currentYield: (() => void) | null = null;

export function claimAudioFocus(owner: AudioFocusOwner, onYield: () => void): void {
  if (currentOwner && currentOwner !== owner) {
    const previous = currentYield;
    currentOwner = owner;
    currentYield = onYield;
    previous?.();
    return;
  }
  currentOwner = owner;
  currentYield = onYield;
}

export function releaseAudioFocus(owner: AudioFocusOwner): void {
  if (currentOwner === owner) {
    currentOwner = null;
    currentYield = null;
  }
}

export function activeAudioFocusOwner(): AudioFocusOwner | null {
  return currentOwner;
}
