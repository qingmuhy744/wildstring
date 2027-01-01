import { useState } from 'react';
import { LoadingPlaceholder } from './ui/feedback';
import { useTranslation } from 'react-i18next';
import { ApplicationPolicySettings } from './application-policy';
import { api, type User } from './api';
import { useModelConnections } from './model-connection';
import type { AiAccess } from './agent-api';
import { AgentConnections, AssistantPreferences, ToolCredentials } from './agent-settings';
import { NotificationSettings } from './telegram-settings';
import { WorkspaceHeader, WorkspaceNotice, errorFeedback } from './workspace-ui';
import { ResearchSettings, SearchService } from './assistant-research';
export type AssistantSettingsTab =
  'usage' | 'application' | 'push' | 'credentials' | 'history' | 'research';
export function AssistantSettings({
  user,
  initialTab = 'usage',
  embedded = false,
}: {
  user: User;
  initialTab?: AssistantSettingsTab;
  embedded?: boolean;
}) {
  const { t } = useTranslation();
  const [tab, setTab] = useState(initialTab);
  return (
    <section className="workspace-page" aria-label={t('assistantSettings.ariaLabel')}>
      {!embedded && (
        <WorkspaceHeader
          title={t('assistantSettings.title')}
          description={t('assistantSettings.description')}
        />
      )}
      <nav className="settings-tabs" aria-label={t('assistantSettings.tabsAriaLabel')}>
        {[
          ['usage', t('aiAccess.usage')],
          ['application', t('assistantSettings.tabApplication')],
          ['push', t('assistantSettings.tabPush')],
          ['credentials', t('assistantSettings.tabCredentials')],
          ['history', t('assistantSettings.tabHistory')],
          ['research', t('assistantSettings.tabResearch')],
        ].map(([key, label]) => (
          <button
            key={key}
            aria-pressed={tab === key}
            onClick={() => setTab(key as AssistantSettingsTab)}
          >
            {label}
          </button>
        ))}
      </nav>
      {tab === 'usage' && <PersonalAiUsage />}
      {tab === 'push' && <NotificationSettings />}
      {tab === 'credentials' && <ToolCredentials user={user} />}
      {tab === 'history' && <AssistantPreferences />}
      {tab === 'application' && <ApplicationPolicySettings />}
      {tab === 'research' && <ResearchSettings />}
    </section>
  );
}

export function AiServices() {
  const { t } = useTranslation();
  const [search, setSearch] = useState(false);
  return (
    <>
      <nav className="settings-tabs" aria-label={t('management.tabModels')}>
        <button aria-pressed={!search} onClick={() => setSearch(false)}>
          {t('agentSettings.title')}
        </button>
        <button aria-pressed={search} onClick={() => setSearch(true)}>
          {t('assistantResearch.searchTitle')}
        </button>
      </nav>
      {search ? <SearchService /> : <AgentConnections />}
    </>
  );
}

function PersonalAiUsage() {
  const { t } = useTranslation();
  const { access, setAccess, loading, error, reload } = useModelConnections();
  const [saving, setSaving] = useState(false);
  const [saveError, setSaveError] = useState<React.ReactNode>();
  async function save(enabled: boolean) {
    if (!access) return;
    setSaving(true);
    setAccess({ ...access, search_enabled: enabled });
    setSaveError(null);
    try {
      setAccess(
        await api<AiAccess>('/agent/access', {
          method: 'PUT',
          body: JSON.stringify({ search_enabled: enabled }),
        }),
      );
    } catch (reason) {
      setAccess(access);
      setSaveError(errorFeedback(reason));
    } finally {
      setSaving(false);
    }
  }
  return (
    <section className="workspace-card" aria-label={t('aiAccess.usage')}>
      <div className="workspace-card-head">
        <h2>{t('aiAccess.usage')}</h2>
        <button disabled={loading || saving} onClick={reload}>
          {t('common.refresh')}
        </button>
      </div>
      <WorkspaceNotice error={error || saveError} />
      {loading && !access && (
        <LoadingPlaceholder as="p" role="status">
          {t('common.loading')}
        </LoadingPlaceholder>
      )}
      {access &&
        (access.enabled ? (
          <>
            <p className="tnum">
              {t('aiAccess.used', { count: access.used_today })} ·{' '}
              {access.daily_limit == null
                ? t('aiAccess.unlimited')
                : t('aiAccess.limitValue', { count: access.daily_limit })}
            </p>
            <p className="muted">
              {access.remaining === 0
                ? t('errors.ai_daily_limit_exhausted')
                : t('aiAccess.reset', { timezone: access.timezone })}
            </p>
            {access.search_available && (
              <label className="workspace-check">
                <input
                  type="checkbox"
                  checked={access.search_enabled}
                  disabled={loading || saving}
                  onChange={(event) => void save(event.target.checked)}
                />
                {t('aiAccess.allowSearch')}
              </label>
            )}
          </>
        ) : (
          <p role="status">{t('errors.ai_access_denied')}</p>
        ))}
    </section>
  );
}
