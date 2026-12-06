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
