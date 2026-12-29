import { createContext } from 'react';

export const ServerOwner = createContext(false);
let owner = '';
let selected = '';

export function bindLibraryUser(userId: string) {
  if (owner === userId) return;
  owner = userId;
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
