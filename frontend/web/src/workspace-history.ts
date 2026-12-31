import { useLayoutEffect, type RefObject } from 'react';
import type { TFunction } from 'i18next';

// History entries contain the route. Store just the offset when leaving by reload or Back.
export const scrollPrefix = 'wildstring:catalog-scroll:';
export function clearCatalogScroll() {
  for (const key of Object.keys(sessionStorage)) {
    if (key.startsWith(scrollPrefix)) sessionStorage.removeItem(key);
  }
}

export function useRestoreScroll(top: RefObject<number | null>, ready: boolean) {
  useLayoutEffect(() => {
    if (!ready || top.current === null) return;
    window.scrollTo({ top: top.current, behavior: 'instant' });
    top.current = null;
  }, [ready, top]);
}

export const workspaceLocationChanged = 'wildstring:workspace-location';

export function pushWorkspaceDetail(parameters: Record<string, string>, pathname = '/') {
  const url = new URL(window.location.href);
  if (pathname !== '/') url.search = '';
  url.pathname = pathname;
  for (const [name, value] of Object.entries(parameters)) {
    if (value) url.searchParams.set(name, value);
    else url.searchParams.delete(name);
  }
  const target = url.pathname + url.search + url.hash;
  if (target !== location.pathname + location.search + location.hash)
    window.history.pushState({ ...window.history.state, workspaceDetail: true }, '', target);
}

export function resetWorkspaceDetail(view: 'books' | 'podcasts') {
  const url = new URL(location.href);
  const fields = view === 'books' ? ['book'] : ['show', 'publisher'];
  if (url.pathname === '/' && !fields.some((field) => url.searchParams.has(field))) return;
  for (const field of fields) url.searchParams.delete(field);
  url.pathname = '/';
  url.searchParams.set('view', view);
  window.history.pushState({ ...window.history.state, workspaceDetail: false }, '', url);
  window.dispatchEvent(new Event(workspaceLocationChanged));
}

export function bookBackLabel(t: TFunction, fallback = 'bookshelf.backToBook') {
  const from = window.history.state?.workspaceDetail;
  return from === 'discover' || from === 'assistant'
    ? t('library.backToName', {
        name: t(from === 'assistant' ? 'nav.assistant' : 'views.discover'),
      })
    : t(fallback);
}
