import { Select } from './ui/controls';
import { HelpLabel } from './desktop-help';
import { useTranslation } from 'react-i18next';
import { createContext, useContext, useCallback, useEffect, useRef, useState } from 'react';
import { api } from './api';
import type { AgentConnection, AgentPage, ManagedConnection, AiAccess } from './agent-api';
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

type ListedConnection = ManagedConnection | (AgentConnection & { read_only: true });

function useAccountConnections() {
  const [items, setItems] = useState<ListedConnection[]>([]),
    [access, setAccess] = useState<AiAccess | null>(null),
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
    async function connections() {
      const values: ListedConnection[] = [];
      let offset = 0;
      while (!controller.signal.aborted) {
        const page = await api<AgentPage<ListedConnection>>(
          `/agent/connections?limit=100&offset=${offset}`,
          { signal: controller.signal },
        );
        values.push(...page.items);
        offset += page.items.length;
        if (offset >= page.total) break;
        if (!page.items.length || offset >= 10000)
          throw new Error(i18n.t('modelConnection.loadError'));
      }
      return values;
    }
    void Promise.all([api<AiAccess>('/agent/access', { signal: controller.signal }), connections()])
      .then(([permission, values]) => {
        if (controller.signal.aborted || sequence !== epoch.current) return;
        setAccess(permission);
        setItems(values);
      })
      .catch((reason) => {
        if (controller.signal.aborted || sequence !== epoch.current) return;
        setItems([]);
        setAccess(null);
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
  const models = access?.enabled ? items.filter((item) => item.enabled) : [];
  const backgroundModels = access?.background_allowed
    ? models.filter((item) => item.background_allowed)
    : [];
  return { items, models, backgroundModels, access, setAccess, loading, error, reload };
}
export function activeModelChoice(models: AgentConnection[], selected: string) {
  if (!models.length) return '';
  return models.some((item) => item.id === selected) ? selected : 'auto';
}

export function connectionLabel(item: AgentConnection) {
  return `${item.name} · ${item.model}`;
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
  const { access } = useModelConnections();
  if (!access?.enabled) return null;
  const budgetHint =
    value === 'local'
      ? t('modelConnection.localHint')
      : selected || value === 'auto'
        ? [
            t('modelConnection.used', { count: access.used_today }),
            access.remaining == null
              ? t('aiAccess.unlimited')
              : t('modelConnection.remaining', { count: access.remaining }),
            t('aiAccess.reset', { timezone: access.timezone }),
          ].join(' ')
        : t('modelConnection.selectHint');
  return (
    <div className={compact ? 'model-connection-choice compact' : 'model-connection-choice'}>
      <div className="model-connection-label">
        <label>
          {!compact && <HelpLabel text={t('modelConnection.help')}>{text}</HelpLabel>}
          <Select
            aria-label={text}
            value={value}
            disabled={disabled}
            onValueChange={onChange}
            items={[
              modelsOnly
                ? { value: 'auto', label: t('modelRoles.auto') }
                : { value: 'local', label: t('modelConnection.local') },
              ...items
                .filter((item) => item.enabled || item.id === value)
                .map((item) => ({
                  value: item.id,
                  label: `${connectionLabel(item)}${item.enabled ? '' : t('modelConnection.disabled')}`,
                  disabled: !item.enabled,
                })),
              ...(value !== 'local' && value !== 'auto' && !selected
                ? [{ value: value, label: t('modelConnection.unavailable'), disabled: true }]
                : []),
            ]}
          />
        </label>
        {compact && (selected || value === 'auto') && access.remaining != null && (
          <span
            className="model-budget-chip"
            title={budgetHint}
            aria-label={budgetHint}
            role="group"
          >
            {t('modelConnection.budgetCompact', {
              remaining: access.remaining,
              budget: access.daily_limit,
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
