import { Button, PageHeader, Select, TwoPaneSplitShell } from './ui';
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
      <PageHeader className="settings-page-heading">
        <Button variant="ghost" className="settings-back" onClick={onBack}>
          <span aria-hidden="true">
            <Icon name="back" />
          </span>{' '}
          {t('settings.backWorkspace')}
        </Button>
        <h1 ref={heading} tabIndex={-1}>
          {title}
        </h1>
        <div className="settings-category-picker">
          <Select
            aria-label={t('settings.categories')}
            value={category.id}
            onValueChange={onSelect}
            items={categories.map((item) => ({ value: item.id, label: item.label }))}
          />
        </div>
      </PageHeader>
      <TwoPaneSplitShell
        className="settings-columns"
        sidebar={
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
        }
      >
        <section className="settings-content" aria-label={category.label}>
          {children}
        </section>
      </TwoPaneSplitShell>
    </section>
  );
}
