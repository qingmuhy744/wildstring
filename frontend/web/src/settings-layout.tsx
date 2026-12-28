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
  direct = false,
  onSelect,
  onBack,
  children,
}: {
  title: string;
  categories: SettingsCategory[];
  selected: string | null;
  direct?: boolean;
  onSelect: (id: string | null) => void;
  onBack: () => void;
  children: ReactNode;
}) {
  const { t } = useTranslation();
  const heading = useRef<HTMLHeadingElement>(null);
  const category = categories.find((item) => item.id === selected);
  const backToDirectory = !direct && category;
  useEffect(() => {
    heading.current?.focus();
  }, [direct ? null : selected]);
  useEffect(() => {
    window.scrollTo(0, 0);
  }, [selected]);
  return (
    <section className={`settings-center${category ? ' has-category' : ''}`} aria-label={title}>
      <header className="settings-page-header">
        <button
          className="text-button settings-back"
          onClick={() => (backToDirectory ? onSelect(null) : onBack())}
        >
          <span aria-hidden="true">←</span>{' '}
          {backToDirectory ? t('settings.backCategories') : t('settings.backWorkspace')}
        </button>
        <div className="settings-page-heading">
          <h1 ref={heading} tabIndex={-1}>
            {title}
          </h1>
          {direct && category && (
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
          )}
        </div>
      </header>
      {!category ? (
        <nav className="settings-directory" aria-label={t('settings.categories')}>
          {categories.map((item) => (
            <button key={item.id} onClick={() => onSelect(item.id)}>
              <span className="settings-category-icon">
                <Icon name={item.icon} />
              </span>
              <span>
                <strong>{item.label}</strong>
                <small>{item.description}</small>
              </span>
              <Icon name="chevron" />
            </button>
          ))}
        </nav>
      ) : (
        <div className="settings-columns">
          <nav className="settings-category-nav" aria-label={t('settings.categories')}>
            {categories.map((item) => (
              <button
                key={item.id}
                title={direct ? item.description : undefined}
                aria-current={selected === item.id ? 'page' : undefined}
                onClick={() => onSelect(item.id)}
              >
                <Icon name={item.icon} />
                <span>{item.label}</span>
              </button>
            ))}
          </nav>
          <section className="settings-content" aria-label={category.label}>
            {!direct && (
              <header className="settings-content-heading">
                <h2>{category.label}</h2>
              </header>
            )}
            {children}
          </section>
        </div>
      )}
    </section>
  );
}
