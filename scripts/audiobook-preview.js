// Injected only in the isolated preview. The server provides the trial configuration.
const prefix = trial.selector + '=';
const savedRole = document.cookie
  .split('; ')
  .find((v) => v.startsWith(prefix))
  ?.slice(prefix.length);
const role = Object.hasOwn(trial.users, savedRole) ? savedRole : 'listener';
const key = 'wildstring:playback:' + trial.users[role];
if (!localStorage.getItem(key) || new URLSearchParams(location.search).get('trial') === 'book') {
  localStorage.setItem(key, JSON.stringify(trial.seed));
  if (location.pathname === '/' && !location.search)
    history.replaceState(null, '', '/?view=books&book=' + trial.seed.bookId);
}

const picker = document.createElement('label');
picker.textContent = '试用身份';
picker.style.cssText =
  'margin:0 0 10px;display:flex;gap:6px;align-items:center;flex-shrink:0;font-size:12px;color:var(--muted)';
const select = document.createElement('select');
select.style.cssText = 'min-width:0;flex:1;font:inherit;padding:6px 8px;min-height:36px';
for (const [value, title] of Object.entries(trial.roles)) select.add(new Option(title, value));
select.value = role;
select.onchange = () => {
  document.cookie = prefix + select.value + '; Path=/; SameSite=Strict';
  location.reload();
};
picker.append(select);

const watch = new MutationObserver(() => {
  const search = document.querySelector('.sidebar .command-trigger');
  if (search) {
    search.before(picker);
    watch.disconnect();
  }
});
watch.observe(document.documentElement, { childList: true, subtree: true });
