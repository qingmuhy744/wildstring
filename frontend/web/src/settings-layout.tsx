import { useEffect, useRef, type ReactNode, type ComponentProps } from 'react';
import { useTranslation } from 'react-i18next';
import { Icon } from './icons';

export type SettingsCategory = {
  id: string;
  label: string;
  description: string;
  icon: ComponentProps<typeof Icon>['name'];
};

export function SettingsLayout({
  title,
  categories,
  selected,
  onSelect,
  onBack,
  children,
}: {
  title: string;
  categories: SettingsCategory[];
  selected: string;
  onSelect: (id: string) => void;
  onBack: () => void;
  children: ReactNode;
}) {
  const { t } = useTranslation();
  const heading = useRef<HTMLHeadingElement>(null);
  const category = categories.find((item) => item.id === selected)!;
  useEffect(() => {
    heading.current?.focus();
  }, []);
  useEffect(() => {
    window.scrollTo(0, 0);
  }, [selected]);
  return (
    <section className="settings-center" aria-label={title}>
      <header className="settings-page-header">
        <button className="text-button settings-back" onClick={onBack}>
          <span aria-hidden="true">←</span> {t('settings.backWorkspace')}
        </button>
        <div className="settings-page-heading">
          <h1 ref={heading} tabIndex={-1}>
            {title}
          </h1>
          <select
            className="settings-category-picker"
            aria-label={t('settings.categories')}
            value={category.id}
            onChange={(event) => onSelect(event.target.value)}
          >
            {categories.map((item) => (
              <option key={item.id} value={item.id}>
                {item.label}
              </option>
            ))}
          </select>
        </div>
      </header>
      <div className="settings-columns">
        <nav className="settings-category-nav" aria-label={t('settings.categories')}>
          {categories.map((item) => (
            <button
              key={item.id}
              title={item.description}
              aria-current={selected === item.id ? 'page' : undefined}
              onClick={() => onSelect(item.id)}
            >
              <Icon name={item.icon} />
              <span>{item.label}</span>
            </button>
          ))}
        </nav>
        <section className="settings-content" aria-label={category.label}>
          {children}
        </section>
      </div>
    </section>
  );
}
