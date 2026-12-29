import { createContext } from 'react';

export const ServerOwner = createContext(false);
let owner = '';
let selected = '';
let managed: string | undefined;

// An explicit empty string means the combined management view. Never use
// a browsing filter to narrow it or notify the player of an admin-only change.
export function managementLibrary() {
  return managed ?? selected;
}
export function bindManagementLibrary(id: string) {
  managed = id;
  return () => {
    managed = undefined;
  };
}

export function bindLibraryUser(userId: string) {
  if (owner === userId) return;
  owner = userId;
  managed = undefined;
  selected = '';
}

export function selectedLibrary() {
  return selected;
}
export function libraryUser() {
  return owner;
}

export function selectLibrary(id: string) {
  if (id === selected) return;
  selected = id;
  window.dispatchEvent(new Event('wildstring:library-changed'));
}
