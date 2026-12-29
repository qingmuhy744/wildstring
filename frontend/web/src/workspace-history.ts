import type { TFunction } from 'i18next';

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
  return window.history.state?.workspaceDetail === 'discover'
    ? t('library.backToName', { name: t('views.discover') })
    : t(fallback);
}
