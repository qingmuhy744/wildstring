import { HoldButton } from './ui/confirmation';
import { LoadingPlaceholder } from './ui/feedback';
import { ControlRow, Select, Switch } from './ui/controls';
import { HelpLabel } from './desktop-help';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from './api';
import { useModelConnections } from './model-connection';
import type { AgentPage } from './agent-api';
import { errorFeedback, useWorkspaceResource, WorkspaceNotice } from './workspace-ui';

interface SearchSettings {
  provider: 'deepseek' | 'tavily';
  enabled: boolean;
  daily_budget: number;
  version: number;
  has_api_key: boolean;
  requests_today: number;
  timezone: string;
}
interface Memory {
  id: string;
  content: string;
  version: number;
}
interface Preferences {
  retention_days: number;
  context_summary: boolean;
  long_term_memory: boolean;
}

function useSettingAction() {
  const [busy, setBusy] = useState(false),
    [error, setError] = useState<React.ReactNode>(''),
    [notice, setNotice] = useState('');
  async function act(work: () => Promise<unknown>, message: string) {
    setBusy(true);
    setError('');
    setNotice('');
    try {
      await work();
      setNotice(message);
    } catch (reason) {
      setError(errorFeedback(reason));
    } finally {
      setBusy(false);
    }
  }
  return { busy, error, notice, act };
}

export function SearchService() {
  const { t } = useTranslation();
  const { busy, error, notice, act } = useSettingAction();
  const { reload } = useModelConnections();
  const search = useWorkspaceResource<SearchSettings>('/agent/search-settings');
  const [provider, setProvider] = useState('deepseek'),
    [enabled, setEnabled] = useState(false);
  const [budget, setBudget] = useState(100),
    [key, setKey] = useState(''),
    [clearKey, setClearKey] = useState(false);
  useEffect(() => {
    if (search.value) {
      setProvider(search.value.provider);
      setEnabled(search.value.enabled);
      setBudget(search.value.daily_budget);
    }
  }, [search.value]);
  async function saveSearch() {
    await api('/agent/search-settings', {
      method: 'PUT',
      body: JSON.stringify({
        provider,
        enabled,
        daily_budget: budget,
        api_key: key || undefined,
        clear_api_key: clearKey,
        version: search.value?.version ?? 0,
      }),
    });
    setKey('');
    setClearKey(false);
    reload();
    await search.reload();
  }
  return (
    <section
      className="workspace-card assistant-research ai-service"
      aria-label={t('assistantResearch.searchTitle')}
    >
      <h2>{t('assistantResearch.searchTitle')}</h2>
      <p className="muted">{t('assistantResearch.searchDescription')}</p>
      <WorkspaceNotice
        error={error || search.error}
        notice={notice}
        unavailable={search.unsupported}
      />
      {search.error && <button onClick={search.reload}>{t('common.refresh')}</button>}
      {search.loading && !search.value && (
        <LoadingPlaceholder as="p" role="status">
          {t('common.loading')}
        </LoadingPlaceholder>
      )}
      {search.value && (
        <form
          onSubmit={(e) => {
            e.preventDefault();
            void act(saveSearch, t('assistantResearch.searchSavedNotice'));
          }}
        >
          <fieldset className="workspace-form settings-group">
            <legend>{t('assistantResearch.connection')}</legend>
            <label>
              <HelpLabel hint="searchService">{t('assistantResearch.searchService')}</HelpLabel>
              <Select
                aria-label={t('assistantResearch.searchServiceAriaLabel')}
                value={provider}
                onValueChange={(selectedValue) => {
                  setProvider(selectedValue);
                  setKey('');
                }}
                items={[
                  { value: 'deepseek', label: t('assistantResearch.serviceDeepseek') },
                  { value: 'tavily', label: t('assistantResearch.serviceTavily') },
                ]}
              />
            </label>
            <label>
              <HelpLabel hint="savedSecret">{t('assistantResearch.searchApiKey')}</HelpLabel>
              <input
                aria-label={t('assistantResearch.searchApiKeyAriaLabel')}
                type="password"
                autoComplete="new-password"
                value={key}
                placeholder={
                  search.value?.provider === provider && search.value.has_api_key
                    ? t('assistantResearch.placeholderSaved')
                    : t('assistantResearch.placeholderEmpty')
                }
                onChange={(e) => {
                  setKey(e.target.value);
                  setClearKey(false);
                }}
              />
            </label>
            <label className="workspace-check">
              <Switch
                aria-label={t('assistantResearch.enableSearch')}
                checked={enabled}
                onCheckedChange={setEnabled}
              />
              {t('assistantResearch.enableSearch')}
            </label>
            <label className="workspace-check">
              <input
                type="checkbox"
                checked={clearKey}
                onChange={(e) => {
                  setClearKey(e.target.checked);
                  setKey('');
                }}
              />
              {t('assistantResearch.clearApiKey')}
            </label>
          </fieldset>
          <fieldset className="workspace-form settings-group">
            <legend>{t('assistantResearch.budget')}</legend>{' '}
            <label>
              <HelpLabel hint="searchBudget">{t('assistantResearch.dailyBudget')}</HelpLabel>
              <input
                aria-label={t('assistantResearch.dailyBudgetAriaLabel')}
                type="number"
                min="0"
                max="10000"
                value={budget}
                onChange={(e) => setBudget(Number(e.target.value))}
              />
            </label>
            <p className="muted tnum">
              {t('assistantResearch.requestsTodayInfo', {
                count: search.value.requests_today,
                timezone: search.value.timezone,
              })}
            </p>
          </fieldset>{' '}
          <ControlRow className="workspace-actions">
            <button className="primary" disabled={busy || !search.value}>
              {t('assistantResearch.saveSearchSettings')}
            </button>
            <button
              type="button"
              disabled={
                busy ||
                !search.value.has_api_key ||
                clearKey ||
                !!key ||
                search.value.provider !== provider
              }
              onClick={() =>
                void act(async () => {
                  const result = await api<{ sources: unknown[] }>('/agent/search-settings/test', {
                    method: 'POST',
                    body: '{}',
                  });
                  await search.reload();
                  if (!result.sources.length) throw new Error(t('assistantResearch.testNoSources'));
                }, t('assistantResearch.testSearchSuccess'))
              }
            >
              {t('assistantResearch.testSearchButton')}
            </button>
          </ControlRow>
        </form>
      )}
    </section>
  );
}

export function ResearchSettings() {
  const { t } = useTranslation();
  const { busy, error, notice, act } = useSettingAction();
  const memories = useWorkspaceResource<AgentPage<Memory>>('/agent/memories');
  const prefs = useWorkspaceResource<Preferences>('/agent/assistant-preferences');
  const [content, setContent] = useState(''),
    [editing, setEditing] = useState<Memory | null>(null);
  async function saveMemory() {
    await api(`/agent/memories${editing ? `/${editing.id}` : ''}`, {
      method: editing ? 'PATCH' : 'POST',
      body: JSON.stringify({ content, ...(editing ? { version: editing.version } : {}) }),
    });
    setContent('');
    setEditing(null);
    await memories.reload();
  }
  async function preference(field: 'context_summary' | 'long_term_memory', value: boolean) {
    if (!prefs.value) return;
    const previous = prefs.value;
    const next = { ...previous, [field]: value };
    prefs.setValue(next);
    try {
      await api('/agent/assistant-preferences', { method: 'PUT', body: JSON.stringify(next) });
      await prefs.reload();
    } catch (reason) {
      prefs.setValue(previous);
      throw reason;
    }
  }
  return (
    <section
      className="workspace-card assistant-research"
      aria-label={t('assistantResearch.ariaLabel')}
    >
      <WorkspaceNotice error={error || memories.error || prefs.error} notice={notice} />
      <h2>{t('assistantResearch.memoryTitle')}</h2>
      <p className="muted">{t('assistantResearch.memoryDescription')}</p>
      <ControlRow className="workspace-actions">
        <label>
          <input
            type="checkbox"
            checked={prefs.value?.context_summary ?? true}
            disabled={busy || !prefs.value}
            onChange={(e) =>
              void act(
                () => preference('context_summary', e.target.checked),
                t('assistantResearch.contextSavedNotice'),
              )
            }
          />
          <HelpLabel hint="summary">{t('assistantResearch.enableSummary')}</HelpLabel>
        </label>
        <label>
          <input
            type="checkbox"
            checked={prefs.value?.long_term_memory ?? true}
            disabled={busy || !prefs.value}
            onChange={(e) =>
              void act(
                () => preference('long_term_memory', e.target.checked),
                t('assistantResearch.memorySavedNotice'),
              )
            }
          />
          <HelpLabel hint="memory">{t('assistantResearch.useSavedMemories')}</HelpLabel>
        </label>
      </ControlRow>
      <form
        onSubmit={(e) => {
          e.preventDefault();
          void act(saveMemory, t('assistantResearch.memorySavedSuccessNotice'));
        }}
      >
        <label>
          {editing ? t('assistantResearch.editingMemory') : t('assistantResearch.savedPreference')}
          <textarea
            aria-label={t('assistantResearch.memoryContentAriaLabel')}
            value={content}
            onChange={(e) => setContent(e.target.value)}
            maxLength={1000}
            required
            placeholder={t('assistantResearch.memoryPlaceholder')}
          />
        </label>
        <ControlRow className="workspace-actions">
          <button className="primary" disabled={busy || !content.trim()}>
            {editing ? t('assistantResearch.updateMemory') : t('assistantResearch.saveMemory')}
          </button>
          {editing && (
            <button
              type="button"
              onClick={() => {
                setEditing(null);
                setContent('');
              }}
            >
              {t('assistantResearch.cancelEdit')}
            </button>
          )}
        </ControlRow>
      </form>
      {memories.value?.items.map((memory) => (
        <article className="workspace-row" key={memory.id}>
          <p>{memory.content}</p>
          <ControlRow className="workspace-actions">
            <button
              disabled={busy}
              onClick={() => {
                setEditing(memory);
                setContent(memory.content);
              }}
            >
              {t('assistantResearch.editMemory')}
            </button>
            <HoldButton
              disabled={busy}
              onConfirm={() => {
                void act(async () => {
                  await api(`/agent/memories/${memory.id}`, { method: 'DELETE' });
                  if (editing?.id === memory.id) {
                    setEditing(null);
                    setContent('');
                  }
                  await memories.reload();
                }, t('assistantResearch.deleteSuccessNotice'));
              }}
            >
              {t('assistantResearch.deleteMemory')}
            </HoldButton>
          </ControlRow>
        </article>
      ))}
    </section>
  );
}
