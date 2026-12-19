import { useModelConnections } from './model-connection';
import { useMemo, useSyncExternalStore } from 'react';
import { useTranslation } from 'react-i18next';
import { Icon } from './icons';
import { preferencesChanged, readPreference, writePreference } from './user-preferences';
import './sidebar-preferences.css';

const groups = [
  { name: 'discoverGroup', keys: ['discover', 'podcasts', 'books'] },
  { name: 'workspace', keys: ['assistant', 'organize'] },
  {
    name: 'library',
    keys: ['tracks', 'albums', 'artists', 'playlists', 'favorites', 'listening', 'offline'],
  },
] as const;
type Entry = (typeof groups)[number]['keys'][number];
const key = 'wildstring:sidebar';
const changed = 'wildstring:sidebar-changed';
function subscribe(update: () => void) {
  const events = [preferencesChanged, changed, 'storage'];
  for (const event of events) window.addEventListener(event, update);
  return () => {
    for (const event of events) window.removeEventListener(event, update);
  };
}
function save(value: string) {
  writePreference(key, value);
  window.dispatchEvent(new Event(changed));
}
export function useSidebarGroups() {
  const saved = useSyncExternalStore(subscribe, () => readPreference(key));
  return useMemo(() => {
    // Only group members can be restored. New destinations keep their default visibility.
    const order = (saved || '').split(',');
    return groups.map(({ name, keys }) => {
      const items: Entry[] = [...keys];
      const rank = (entry: Entry) => {
        const index = order.findIndex((item) => item === entry || item === '-' + entry);
        return index === -1 ? order.length : index;
      };
      return {
        name,
        items: items
          .sort((a, b) => rank(a) - rank(b))
          .map((id) => ({ id, visible: !order.includes('-' + id) })),
      };
    });
  }, [saved]);
}

export function SidebarPreferences() {
  const { t } = useTranslation();
  const sections = useSidebarGroups();
  const hasAI = useModelConnections().models.length > 0;
  function change(id: Entry, move: number) {
    const order = sections.flatMap(({ items }) => {
      const next = items.slice();
      const i = next.findIndex((entry) => entry.id === id);
      if (i < 0) return next;
      if (move === 0) next[i] = { id, visible: !next[i].visible };
      else [next[i], next[i + move]] = [next[i + move], next[i]];
      return next;
    });
    save(order.map((item) => (item.visible ? '' : '-') + item.id).join(','));
  }
  return (
    <section className="management-card sidebar-settings" aria-label={t('settings.sidebar')}>
      <header>
        <h2>{t('settings.sidebar')}</h2>
        <button type="button" onClick={() => save('')}>
          {t('settings.sidebarReset')}
        </button>
      </header>
      <p className="muted">{t('settings.localScope')}</p>
      <div className="sidebar-groups">
        {sections.map(({ name, items }) => (
          <fieldset key={name}>
            <legend>{t('nav.' + name)}</legend>
            {items.map(({ id, visible }, i) => {
              if (id === 'assistant' && !hasAI) return null;
              const onlyEntry = name === 'workspace' && !hasAI;
              const title = id === 'organize' ? t('nav.organize') : t('views.' + id);
              return (
                <div key={id}>
                  <label>
                    <input type="checkbox" checked={visible} onChange={() => change(id, 0)} />
                    {title}
                  </label>
                  <button
                    type="button"
                    className="icon-button"
                    disabled={onlyEntry || i === 0}
                    onClick={() => change(id, -1)}
                    aria-label={t('settings.sidebarUp', { title })}
                  >
                    <Icon name="up" />
                  </button>
                  <button
                    type="button"
                    className="icon-button"
                    disabled={onlyEntry || i === items.length - 1}
                    onClick={() => change(id, 1)}
                    aria-label={t('settings.sidebarDown', { title })}
                  >
                    <Icon name="down" />
                  </button>
                </div>
              );
            })}
          </fieldset>
        ))}
      </div>
    </section>
  );
}
