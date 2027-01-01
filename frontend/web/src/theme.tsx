import { desktopEnabled, desktopRequest } from './desktop';
import { Select } from './ui/controls';
import { Icon } from './icons';
import {
  preferencesChanged,
  preferenceKey,
  readPreference,
  writePreference,
} from './user-preferences';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';

type Theme = 'system' | 'light' | 'dark';
const KEY = 'wildstring-theme';
function savedTheme(): Theme {
  try {
    const value = readPreference(KEY);
    return value === 'light' || value === 'dark' ? value : 'system';
  } catch {
    return 'system';
  }
}
let desktopTheme: Theme | undefined;
function apply(theme: Theme) {
  if (desktopEnabled && desktopTheme !== theme) {
    desktopTheme = theme;
    // Older desktop builds have no theme endpoint. Web appearance still applies.
    void desktopRequest('theme', { theme }).catch(() => {});
  }
  const dark =
    theme === 'dark' || (theme === 'system' && matchMedia('(prefers-color-scheme: dark)').matches);
  document.documentElement.dataset.theme = dark ? 'dark' : 'light';
  const themeColor = getComputedStyle(document.documentElement).getPropertyValue('--bg').trim();
  document.querySelectorAll('meta[name="theme-color"]').forEach((meta) => {
    meta.setAttribute('content', themeColor);
  });
}
// Apply before React mounts; the small bootstrap in index.html also prevents a first-paint flash.
apply(savedTheme());
if (typeof window !== 'undefined') {
  window.addEventListener(preferencesChanged, () => apply(savedTheme()));
  const systemMedia = window.matchMedia('(prefers-color-scheme: dark)');
  systemMedia.addEventListener('change', () => {
    if (savedTheme() === 'system') apply('system');
  });
  window.addEventListener('wildstring:theme-changed', (event: Event) => {
    if (event instanceof CustomEvent && ['system', 'light', 'dark'].includes(event.detail)) {
      writePreference(KEY, event.detail);
      apply(event.detail);
    }
  });
}
export function ThemeControl({ preview = false }: { preview?: boolean }) {
  const { t } = useTranslation();
  const [theme, setTheme] = useState<Theme>(savedTheme);
  useEffect(() => {
    const system = matchMedia('(prefers-color-scheme: dark)');
    const update = () => apply(theme);
    const sync = (event: StorageEvent) => {
      if (event.key === preferenceKey(KEY) || event.key === null) setTheme(savedTheme());
    };
    const changed = (event: Event) => {
      if (event instanceof CustomEvent && ['system', 'light', 'dark'].includes(event.detail))
        setTheme(event.detail);
    };
    const accountChanged = () => setTheme(savedTheme());
    window.addEventListener(preferencesChanged, accountChanged);
    update();
    window.addEventListener('wildstring:theme-changed', changed);
    system.addEventListener('change', update);
    window.addEventListener('storage', sync);
    return () => {
      window.removeEventListener(preferencesChanged, accountChanged);
      system.removeEventListener('change', update);
      window.removeEventListener('storage', sync);
      window.removeEventListener('wildstring:theme-changed', changed);
    };
  }, [theme]);
  function choose(value: Theme) {
    setTheme(value);
    apply(value);
    try {
      writePreference(KEY, value);
    } catch {
      /* Device storage may be disabled. */
    }
    window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value }));
  }
  if (preview)
    return (
      <fieldset className="theme-previews">
        <legend>{t('theme.aria')}</legend>
        <div>
          {(['system', 'light', 'dark'] as const).map((mode) => (
            <label key={mode}>
              <span className={`theme-sample sample-${mode}`} aria-hidden="true">
                <span />
              </span>
              <span>
                <input
                  type="radio"
                  name="theme"
                  value={mode}
                  checked={theme === mode}
                  onChange={() => choose(mode)}
                />
                {t(`theme.${mode}`)}
              </span>
            </label>
          ))}
        </div>
      </fieldset>
    );
  return (
    <label className="theme-control">
      <span>{t('theme.label')}</span>
      <Select
        aria-label={t('theme.aria')}
        value={theme}
        onValueChange={(selectedValue) => choose(selectedValue as Theme)}
        items={[
          { value: 'system', label: t('theme.system') },
          { value: 'light', label: t('theme.light') },
          { value: 'dark', label: t('theme.dark') },
        ]}
      />
    </label>
  );
}

export function ThemeToggleCompact() {
  const { t } = useTranslation();
  const [theme, setTheme] = useState<Theme>(savedTheme);
  useEffect(() => {
    const sync = () => setTheme(savedTheme());
    window.addEventListener(preferencesChanged, sync);
    window.addEventListener('wildstring:theme-changed', sync);
    window.addEventListener('storage', sync);
    return () => {
      window.removeEventListener(preferencesChanged, sync);
      window.removeEventListener('wildstring:theme-changed', sync);
      window.removeEventListener('storage', sync);
    };
  }, []);

  const next = () => {
    const cycle: Record<Theme, Theme> = { system: 'dark', dark: 'light', light: 'system' };
    const target = cycle[theme] || 'dark';
    setTheme(target);
    apply(target);
    try {
      writePreference(KEY, target);
    } catch {
      /* Device storage may be disabled. */
    }
    window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: target }));
  };

  const label = t(`theme.${theme}`);
  return (
    <button
      type="button"
      className="theme-toggle-compact"
      onClick={next}
      title={t('theme.compactTitle', { label })}
      aria-label={t('theme.compactAria', { label })}
    >
      <Icon name={theme} />
    </button>
  );
}
