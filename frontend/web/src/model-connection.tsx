import { HelpLabel } from './desktop-help';
import type { TFunction } from 'i18next';
import { useTranslation } from 'react-i18next';
import { createContext, useContext, useCallback, useEffect, useRef, useState } from 'react';
import { api } from './api';
import type { AgentConnection, AgentPage } from './agent-api';
import { errorFeedback } from './workspace-ui';
import i18n from './i18n';

const ConnectionContext = createContext<ReturnType<typeof useAccountConnections> | null>(null);

export function ModelConnectionsProvider({ children }: { children: React.ReactNode }) {
  const list = useAccountConnections();
  return <ConnectionContext.Provider value={list}>{children}</ConnectionContext.Provider>;
}

export function useModelConnections() {
  const list = useContext(ConnectionContext);
  if (!list) throw new Error('Missing account connection provider');
  return list;
}

function useAccountConnections() {
  const [items, setItems] = useState<AgentConnection[]>([]),
    [loading, setLoading] = useState(true),
    [error, setError] = useState<React.ReactNode>(''),
    [revision, setRevision] = useState(0);
  const epoch = useRef(0);
  const reload = useCallback(() => setRevision((value) => value + 1), []);
  useEffect(() => {
    window.addEventListener('focus', reload);
    window.addEventListener('online', reload);
    return () => {
      window.removeEventListener('focus', reload);
      window.removeEventListener('online', reload);
    };
  }, [reload]);
  useEffect(() => {
    const controller = new AbortController(),
      sequence = ++epoch.current;
    setLoading(true);
    setError('');
    void (async () => {
      const values: AgentConnection[] = [];
      let offset = 0;
      while (!controller.signal.aborted) {
        const page = await api<AgentPage<AgentConnection>>(
          `/agent/connections?limit=100&offset=${offset}`,
          { signal: controller.signal },
        );
        values.push(...page.items);
        offset += page.items.length;
        if (offset >= page.total) break;
        if (!page.items.length || offset >= 10000)
          throw new Error(i18n.t('modelConnection.loadError'));
      }
      if (!controller.signal.aborted && sequence === epoch.current) {
        setItems(values);
      }
    })()
      .catch((reason) => {
        if (controller.signal.aborted || sequence !== epoch.current) return;
        setItems([]);
        setError(errorFeedback(reason));
      })
      .finally(() => {
        if (!controller.signal.aborted && sequence === epoch.current) setLoading(false);
      });
    return () => {
      controller.abort();
      ++epoch.current;
    };
  }, [revision]);
  const models = items.filter((item) => item.enabled);
  return { items, models, loading, error, reload };
}
export function connectionLabel(item: AgentConnection, t: TFunction) {
  const scope =
    item.scope === 'personal'
      ? t('modelConnection.personal')
      : item.shared
        ? t('modelConnection.shared')
        : t('modelConnection.instance');
  return `${item.name} · ${scope} · ${item.model}`;
}
export function ModelConnectionChoice({
  items,
  value,
  onChange,
  label,
  disabled = false,
  onManage,
  compact = false,
  modelsOnly = false,
}: {
  items: AgentConnection[];
  value: string;
  onChange: (value: string) => void;
  label?: string;
  disabled?: boolean;
  onManage?: () => void;
  compact?: boolean;
  modelsOnly?: boolean;
}) {
  const { t } = useTranslation();
  const text = label || t('modelConnection.defaultLabel');
  const selected = items.find((item) => item.id === value);
  const budgetHint =
    value === 'local'
      ? t('modelConnection.localHint')
      : selected
        ? [
            t('modelConnection.budget', {
              budget: selected.daily_call_budget ?? t('modelConnection.notProvided'),
            }),
            selected.daily_calls_remaining != null
              ? t('modelConnection.remaining', { count: selected.daily_calls_remaining })
              : '',
            selected.my_usage?.calls != null
              ? t('modelConnection.used', { count: selected.my_usage.calls })
              : '',
          ]
            .filter(Boolean)
            .join(' ')
        : t('modelConnection.selectHint');
  return (
    <div className={compact ? 'model-connection-choice compact' : 'model-connection-choice'}>
      <div className="model-connection-label">
        <label>
          {!compact && <HelpLabel text={t('modelConnection.help')}>{text}</HelpLabel>}
          <select
            aria-label={text}
            value={value}
            disabled={disabled}
            onChange={(event) => onChange(event.target.value)}
          >
            {!modelsOnly && <option value="local">{t('modelConnection.local')}</option>}
            {items
              .filter((item) => item.enabled || item.id === value)
              .map((item) => (
                <option key={item.id} value={item.id} disabled={!item.enabled}>
                  {connectionLabel(item, t)}
                  {item.enabled ? '' : t('modelConnection.disabled')}
                </option>
              ))}
            {value !== 'local' && !selected && (
              <option value={value} disabled>
                {t('modelConnection.unavailable')}
              </option>
            )}
          </select>
        </label>
        {compact &&
          selected?.daily_calls_remaining != null &&
          selected.daily_call_budget != null && (
            <span
              className="model-budget-chip"
              title={budgetHint}
              aria-label={budgetHint}
              role="group"
            >
              {t('modelConnection.budgetCompact', {
                remaining: selected.daily_calls_remaining,
                budget: selected.daily_call_budget,
              })}
            </span>
          )}
        {onManage && items.some((item) => item.enabled) && (
          <button type="button" className="text-button" onClick={onManage}>
            {t(compact ? 'modelConnection.manageCompact' : 'modelConnection.manage')}
          </button>
        )}
      </div>
      {!compact && <p className="muted model-budget">{budgetHint}</p>}
    </div>
  );
}
