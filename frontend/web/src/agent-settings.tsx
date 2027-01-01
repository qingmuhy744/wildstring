import { confirmAction, HoldButton } from './ui/confirmation';
import { LoadingPlaceholder } from './ui/feedback';
import { Button, ControlRow, Input, Select, Switch } from './ui/controls';
import { Icon } from './icons';
import { useSpaces, hasRole } from './sharing';
import { copyTextToClipboard } from './clipboard';
import { setAssistantSendMode, useAssistantSendMode } from './assistant-send-mode';
import { McpOnboarding } from './mcp-onboarding';
import { HelpLabel, HelpText } from './desktop-help';
import { useEffect, useRef, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { api, type User } from './api';
import { connectionLabel, useModelConnections } from './model-connection';
import type {
  ManagedConnection,
  ModelRole,
  ModelRoles,
  AgentPage,
  OAuthClient,
  OAuthGrant,
  ToolCredential,
} from './agent-api';
import {
  DiagnosticId,
  errorFeedback,
  localDate,
  StateBadge,
  useWorkspaceResource,
  WorkspaceNotice,
} from './workspace-ui';

const empty = {
  name: '',
  base_url: '',
  model: '',
  api_key: '',
  clear_api_key: false,
  timeout: '90',
  shared: false,
  background_allowed: false,
  daily_call_budget: '100',
  enabled: true,
  protocol: 'chat_completions',
  provider: 'generic',
  reasoning_effort: 'auto',
  max_output_tokens: '8192',
  native_search: false,
  stream_output: true,
  direct_connection: false,
};
const providerByHost = new Map([
  ['generativelanguage.googleapis.com', 'gemini'],
  ['api.deepseek.com', 'deepseek'],
  ['dashscope.aliyuncs.com', 'qwen'],
  ['api.openai.com', 'openai'],
]);

function reasoningOptions(provider: string) {
  return ['auto', 'none', 'low', 'medium', 'high', 'max', 'xhigh'].filter((effort) => {
    if (provider === 'gemini') return effort !== 'max';
    if (provider === 'deepseek') return effort !== 'medium' && effort !== 'xhigh';
    return true;
  });
}
const isOwner = (user: User) => user.profile === 'owner';
function ModelRoleSettings() {
  const { t } = useTranslation();
  const { items, loading } = useModelConnections();
  const roles = useWorkspaceResource<ModelRoles>('/agent/model-roles');
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState<React.ReactNode>();
  const [saved, setSaved] = useState(false);
  const options = [
    { value: 'auto', label: t('modelRoles.auto') },
    ...items
      .filter((item) => item.enabled)
      .map((item) => ({ value: item.id, label: connectionLabel(item) })),
  ];
  const defaults = { ...roles.value };
  const keys = ['chat', 'deep', 'vision'] as const;
  for (const key of keys) {
    if (!options.some((item) => item.value === defaults[key])) defaults[key] = null;
  }
  async function assign(key: ModelRole, value: string) {
    setSaving(true);
    setError(null);
    setSaved(false);
    try {
      roles.setValue(
        await api<ModelRoles>('/agent/model-roles', {
          method: 'PUT',
          body: JSON.stringify({ ...defaults, [key]: value === 'auto' ? null : value }),
        }),
      );
      setSaved(true);
    } catch (reason) {
      setError(errorFeedback(reason));
    } finally {
      setSaving(false);
    }
  }
  return (
    <section className="model-roles" aria-label={t('modelRoles.title')}>
      <h3>{t('modelRoles.title')}</h3>
      <div className="workspace-form">
        {keys.map((key) => (
          <label key={key}>
            {t('modelRoles.' + key)}
            <Select
              aria-label={t('modelRoles.' + key)}
              value={defaults[key] || 'auto'}
              items={options}
              disabled={
                loading || !roles.value || roles.loading || saving || !!error || !!roles.error
              }
              onValueChange={(value) => void assign(key, value)}
            />
          </label>
        ))}
      </div>
      <p role="status" className="muted">
        {saved ? t('modelRoles.saved') : t('modelRoles.fallback')}
      </p>
      <WorkspaceNotice error={roles.error || error} />
      {(error || roles.error) && (
        <button
          onClick={() => {
            setError(null);
            void roles.reload();
          }}
        >
          {t('common.refresh')}
        </button>
      )}
    </section>
  );
}

export function AgentConnections() {
  const { t } = useTranslation();
  const list = useModelConnections();
  const [advanced, setAdvanced] = useState(false);
  const [manualAdapter, setManualAdapter] = useState(false);
  const [form, setForm] = useState(empty),
    [editing, setEditing] = useState<ManagedConnection | null>(null),
    [busy, setBusy] = useState(false),
    [error, setError] = useState<React.ReactNode>(''),
    [notice, setNotice] = useState(''),
    [test, setTest] = useState<{ id: string; value: Record<string, unknown> } | null>(null);
  const providers = [
    { value: 'generic', label: t('agentSettings.providerGeneric') },
    { value: 'openai', label: t('agentSettings.providerOpenai') },
    { value: 'deepseek', label: t('agentSettings.providerDeepseek') },
    { value: 'qwen', label: t('agentSettings.providerQwen') },
    { value: 'gemini', label: t('agentSettings.providerGemini') },
  ];
  const efforts = reasoningOptions(form.provider).map((value) => ({
    value,
    label: value === 'auto' ? t('agentSettings.reasoningAuto') : value,
  }));
  function edit(item: ManagedConnection | null) {
    setEditing(item);
    setAdvanced(false);
    setManualAdapter(false);
    setForm(
      item
        ? {
            ...empty,
            name: item.name,
            base_url: item.base_url,
            model: item.model,
            timeout: String(item.timeout),
            shared: item.shared,
            background_allowed: item.background_allowed,
            daily_call_budget: String(item.daily_call_budget),
            enabled: item.enabled,
            protocol: item.protocol || empty.protocol,
            provider: item.provider || empty.provider,
            reasoning_effort: item.reasoning_effort || empty.reasoning_effort,
            max_output_tokens: String(item.max_output_tokens || empty.max_output_tokens),
            native_search: item.native_search || false,
            stream_output: item.stream_output !== false,
            direct_connection: item.direct_connection,
          }
        : empty,
    );
    setError('');
    setNotice('');
  }
  function changeAdapter(protocol: string, provider: string, base_url?: string) {
    if (base_url === undefined) setManualAdapter(true);
    setForm({
      ...form,
      base_url: base_url ?? form.base_url,
      protocol,
      provider,
      reasoning_effort: reasoningOptions(provider).includes(form.reasoning_effort)
        ? form.reasoning_effort
        : 'auto',
      native_search: form.native_search && form.protocol === protocol && form.provider === provider,
    });
  }
  function changeEffort(reasoning_effort: string) {
    const high = ['high', 'max', 'xhigh'].includes(reasoning_effort);
    const minimum = high ? 32768 : reasoning_effort === 'medium' ? 16384 : 0;
    setForm({
      ...form,
      reasoning_effort,
      max_output_tokens:
        minimum && Number(form.max_output_tokens) < minimum
          ? String(minimum)
          : form.max_output_tokens,
      timeout: high && Number(form.timeout) < 120 ? '120' : form.timeout,
    });
  }
  async function save(e: FormEvent) {
    e.preventDefault();
    if (busy) return;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      await api(`/agent/connections${editing ? `/${editing.id}` : ''}`, {
        method: editing ? 'PATCH' : 'POST',
        body: JSON.stringify({
          ...form,
          max_output_tokens: Number(form.max_output_tokens),
          timeout: Number(form.timeout),
          daily_call_budget: Number(form.daily_call_budget),
          api_key: form.api_key || undefined,
          ...(editing ? { version: editing.version } : {}),
        }),
      });
      edit(null);
      setNotice(t('agentSettings.saveSuccessNotice'));
      await list.reload();
    } catch (reason) {
      setError(errorFeedback(reason));
    } finally {
      setBusy(false);
    }
  }
  async function action(item: ManagedConnection, kind: 'test' | 'delete') {
    if (busy) return;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      const value = await api<Record<string, unknown>>(
        `/agent/connections/${item.id}${kind === 'test' ? '/test' : ''}`,
        { method: kind === 'test' ? 'POST' : 'DELETE', ...(kind === 'test' ? { body: '{}' } : {}) },
      );
      if (kind === 'test') setTest({ id: item.id, value });
      else {
        if (editing?.id === item.id) edit(null);
        setNotice(t('agentSettings.deleteSuccessNotice'));
      }
      await list.reload();
    } catch (reason) {
      setError(errorFeedback(reason));
    } finally {
      setBusy(false);
    }
  }
  return (
    <section className="workspace-card ai-service" aria-label={t('agentSettings.ariaLabel')}>
      <div className="workspace-card-head">
        <div>
          <h2>{t('agentSettings.title')}</h2>
          <p className="muted">{t('agentSettings.subtitle')}</p>
        </div>
        <button disabled={busy || list.loading} onClick={() => void list.reload()}>
          {t('agentSettings.refresh')}
        </button>
      </div>
      <WorkspaceNotice error={error || list.error} notice={notice} />
      {list.loading && !list.items.length && (
        <LoadingPlaceholder as="p" role="status">
          {t('settings.loadingAssistant')}
        </LoadingPlaceholder>
      )}
      {!list.error && (
        <>
          <div>
            {list.items
              .filter((item) => !item.read_only)
              .map((item) => (
                <article className="workspace-row" key={item.id}>
                  <div className="workspace-row-main">
                    <strong>{item.name}</strong>
                    <small className="tnum">
                      {item.model} ·{' '}
                      {item.shared ? t('agentSettings.shared') : t('agentSettings.ownerOnly')}
                      <br />
                      {item.background_allowed
                        ? t('agentSettings.backgroundAllowed')
                        : t('agentSettings.manualAllowed')}{' '}
                      · {t('agentSettings.dailyBudget', { count: item.daily_call_budget })}
                      {item.daily_calls_remaining != null
                        ? t('agentSettings.dailyRemaining', { count: item.daily_calls_remaining })
                        : ''}
                    </small>
                  </div>
                  <StateBadge state={item.enabled ? 'ready' : 'disabled'} />
                  <ControlRow className="workspace-actions">
                    <button disabled={busy} onClick={() => edit(item)}>
                      {t('agentSettings.editConnection')}
                    </button>
                    <button
                      disabled={busy || !item.enabled}
                      onClick={() => void action(item, 'test')}
                    >
                      {t('agentSettings.testCapabilities')}
                    </button>
                    <HoldButton disabled={busy} onConfirm={() => void action(item, 'delete')}>
                      {t('agentSettings.revokeConnection')}
                    </HoldButton>
                  </ControlRow>
                  {(item.capabilities || test?.id === item.id) && (
                    <Capabilities value={test?.id === item.id ? test.value : item.capabilities!} />
                  )}
                </article>
              ))}
          </div>
          <ModelRoleSettings />
          <form onSubmit={(e) => void save(e)}>
            <h3>{editing ? t('agentSettings.editTitle') : t('agentSettings.addTitle')}</h3>
            <div className="workspace-form">
              <label>
                {t('agentSettings.nameLabel')}
                <Input
                  required
                  maxLength={100}
                  value={form.name}
                  onChange={(e) => setForm({ ...form, name: e.target.value })}
                />
              </label>
              <label>
                {t('agentSettings.baseUrlLabel')}
                <Input
                  type="url"
                  required
                  maxLength={2048}
                  placeholder="https://api.example/v1"
                  value={form.base_url}
                  onChange={(e) => {
                    const base_url = e.target.value;
                    if (editing || manualAdapter) {
                      setForm({ ...form, base_url });
                      return;
                    }
                    const url = URL.parse(
                      base_url.includes('://') ? base_url : 'https://' + base_url,
                    );
                    const provider = providerByHost.get(url?.hostname ?? '') ?? 'generic';
                    changeAdapter(
                      provider === 'gemini' ? 'gemini' : 'chat_completions',
                      provider,
                      base_url,
                    );
                  }}
                />
              </label>
              <label>
                {t('agentSettings.modelLabel')}
                <Input
                  required
                  maxLength={200}
                  value={form.model}
                  onChange={(e) => setForm({ ...form, model: e.target.value })}
                />
              </label>
              <label>
                {t('agentSettings.keyLabel')}
                <Input
                  disabled={form.clear_api_key}
                  type="password"
                  autoComplete="new-password"
                  maxLength={4096}
                  placeholder={
                    form.clear_api_key
                      ? t('agentSettings.clearKey')
                      : editing?.has_api_key
                        ? t('agentSettings.keyPlaceholderSaved')
                        : t('agentSettings.keyPlaceholderEmpty')
                  }
                  value={form.api_key}
                  onChange={(e) => setForm({ ...form, api_key: e.target.value })}
                />
              </label>
              <ControlRow className="span-all">
                <Button
                  aria-expanded={advanced}
                  aria-controls="model-advanced-settings"
                  onClick={() => setAdvanced(!advanced)}
                >
                  <Icon name={advanced ? 'down' : 'chevron'} />
                  {t('agentSettings.advanced')}
                </Button>
                {!advanced && (
                  <small className="muted tnum">
                    {providers.find(({ value }) => value === form.provider)?.label} ·{' '}
                    {efforts.find(({ value }) => value === form.reasoning_effort)?.label} ·{' '}
                    {t('agentSettings.limitSummary', {
                      tokens: form.max_output_tokens || '—',
                      timeout: form.timeout || '—',
                    })}
                  </small>
                )}
              </ControlRow>
              <fieldset
                id="model-advanced-settings"
                className="span-all"
                aria-label={t('agentSettings.advanced')}
                hidden={!advanced}
                onInvalid={() => setAdvanced(true)}
              >
                <div className="workspace-form">
                  <label>
                    <HelpLabel hint="aiProtocol">{t('agentSettings.apiProtocol')}</HelpLabel>
                    <Select
                      aria-label={t('agentSettings.apiProtocol')}
                      value={form.protocol}
                      onValueChange={(protocol) =>
                        changeAdapter(protocol, protocol === 'gemini' ? 'gemini' : form.provider)
                      }
                      items={[
                        {
                          value: 'chat_completions',
                          label: t('agentSettings.protocolChatCompletions'),
                        },
                        { value: 'responses', label: t('agentSettings.protocolResponses') },
                        { value: 'gemini', label: t('agentSettings.protocolGemini') },
                      ]}
                    />
                  </label>
                  <label>
                    <HelpLabel hint="aiProvider">{t('agentSettings.providerAdapter')}</HelpLabel>
                    <Select
                      aria-label={t('agentSettings.providerAdapter')}
                      value={form.provider}
                      onValueChange={(provider) =>
                        changeAdapter(
                          form.protocol === 'gemini' && provider !== 'gemini'
                            ? 'chat_completions'
                            : form.protocol,
                          provider,
                        )
                      }
                      items={providers}
                    />
                  </label>
                  <label>
                    <HelpLabel hint="reasoning">{t('agentSettings.reasoningEffort')}</HelpLabel>
                    <Select
                      aria-label={t('agentSettings.reasoningEffort')}
                      value={form.reasoning_effort}
                      onValueChange={changeEffort}
                      items={efforts}
                    />
                  </label>
                  <label>
                    <HelpLabel hint="outputTokens">{t('agentSettings.outputTokens')}</HelpLabel>
                    <Input
                      aria-label={t('agentSettings.outputTokens')}
                      type="number"
                      required
                      min={
                        editing?.max_output_tokens === Number(form.max_output_tokens)
                          ? Math.min(1024, editing.max_output_tokens)
                          : 1024
                      }
                      max={65536}
                      value={form.max_output_tokens}
                      onChange={(e) => setForm({ ...form, max_output_tokens: e.target.value })}
                    />
                    {form.reasoning_effort !== 'none' &&
                      form.max_output_tokens &&
                      Number(form.max_output_tokens) < 4096 && (
                        <small role="status" className="muted">
                          {t('agentSettings.tokenWarning')}
                        </small>
                      )}
                  </label>
                  <label>
                    <HelpLabel hint="aiTimeout">{t('agentSettings.timeoutLabel')}</HelpLabel>
                    <Input
                      type="number"
                      min={1}
                      max={120}
                      required
                      value={form.timeout}
                      onChange={(e) => setForm({ ...form, timeout: e.target.value })}
                    />
                  </label>
                  <label>
                    <HelpLabel hint="aiBudget">{t('agentSettings.dailyBudgetLabel')}</HelpLabel>
                    <Input
                      type="number"
                      min={0}
                      max={10000}
                      required
                      value={form.daily_call_budget}
                      onChange={(e) => setForm({ ...form, daily_call_budget: e.target.value })}
                    />
                  </label>
                  <div className="span-all workspace-check-grid">
                    <label className="workspace-check">
                      <Switch
                        checked={form.stream_output}
                        onCheckedChange={(stream_output) => setForm({ ...form, stream_output })}
                      />
                      <HelpLabel hint="aiStream">{t('agentSettings.streamOutput')}</HelpLabel>
                    </label>
                    <label className="workspace-check">
                      <Switch
                        checked={form.direct_connection}
                        onCheckedChange={(direct_connection) =>
                          setForm({ ...form, direct_connection })
                        }
                      />
                      <HelpLabel text={t('agentSettings.directHint')}>
                        {t('agentSettings.direct')}
                      </HelpLabel>
                    </label>
                    {((form.protocol === 'responses' &&
                      ['openai', 'deepseek', 'qwen'].includes(form.provider)) ||
                      (form.protocol === 'gemini' && form.provider === 'gemini')) && (
                      <label className="workspace-check">
                        <Switch
                          checked={form.native_search}
                          onCheckedChange={(native_search) => setForm({ ...form, native_search })}
                        />
                        <HelpLabel hint="nativeSearch">{t('agentSettings.nativeSearch')}</HelpLabel>
                      </label>
                    )}
                    {editing?.has_api_key && (
                      <label className="workspace-check">
                        <Switch
                          checked={form.clear_api_key}
                          onCheckedChange={(clear_api_key) =>
                            setForm({ ...form, clear_api_key, api_key: '' })
                          }
                        />
                        {t('agentSettings.clearKey')}
                      </label>
                    )}
                  </div>
                </div>
              </fieldset>
              <div className="span-all workspace-check-grid">
                <label className="workspace-check">
                  <Switch
                    checked={form.enabled}
                    onCheckedChange={(enabled) => setForm({ ...form, enabled })}
                  />
                  {t('agentSettings.enableConnection')}
                </label>
                <label className="workspace-check">
                  <Switch
                    checked={form.shared}
                    onCheckedChange={(shared) => setForm({ ...form, shared })}
                  />
                  {t('agentSettings.shareWithOthers')}
                </label>
                <label className="workspace-check">
                  <Switch
                    checked={form.background_allowed}
                    onCheckedChange={(background_allowed) =>
                      setForm({ ...form, background_allowed })
                    }
                  />
                  <HelpLabel hint="backgroundAI">{t('agentSettings.allowBackground')}</HelpLabel>
                </label>
              </div>
              <ControlRow className="span-all workspace-actions">
                <Button variant="primary" type="submit" disabled={busy}>
                  {busy
                    ? t('agentSettings.saving')
                    : editing
                      ? t('agentSettings.saveChanges')
                      : t('agentSettings.addConnection')}
                </Button>
                {editing && (
                  <Button disabled={busy} onClick={() => edit(null)}>
                    {t('agentSettings.cancelEdit')}
                  </Button>
                )}
                <small className="muted">{t('agentSettings.capabilitiesNotice')}</small>
              </ControlRow>
            </div>
          </form>
        </>
      )}
    </section>
  );
}
function Capabilities({ value }: { value: Record<string, unknown> }) {
  const { t } = useTranslation();
  const capKeyMap: Record<string, string> = {
    text: 'agentSettings.capText',
    structured: 'agentSettings.capStructured',
    tools_roundtrip: 'agentSettings.capToolsRoundtrip',
    native_search: 'agentSettings.capNativeSearch',
    tools: 'agentSettings.capTools',
    tool_calling: 'agentSettings.capTools',
    checked_at: 'agentSettings.capCheckedAt',
    tested_at: 'agentSettings.capCheckedAt',
    trace_id: 'agentSettings.capTraceId',
  };
  return (
    <div className="connection-capabilities">
      <h4>{t('agentSettings.capabilitiesHeading')}</h4>
      {Object.entries(value).map(([key, item]) => (
        <div key={key}>
          <span>{capKeyMap[key] ? t(capKeyMap[key]) : key}</span>
          {typeof item === 'boolean' ? (
            <StateBadge state={item ? 'ok' : 'error'} />
          ) : typeof item === 'object' && item ? (
            <span>
              {Object.entries(item)
                .map(([k, v]) => `${k}: ${typeof v === 'object' ? JSON.stringify(v) : String(v)}`)
                .join(' · ')}
            </span>
          ) : key.includes('_at') ? (
            <span>{localDate(String(item))}</span>
          ) : key === 'trace_id' ? (
            <DiagnosticId expanded id={String(item)} />
          ) : (
            <span>{String(item)}</span>
          )}
        </div>
      ))}
    </div>
  );
}
export const scopeKeys: Record<string, string> = {
  'library:read': 'agentSettings.scopeLibraryRead',
  'lyrics:review': 'lyricsRevision.scope',
  'books:review': 'bookStage.scope',
  'books:text': 'bookStage.textScope',
  'notes:read': 'agentSettings.scopeNotesRead',
  'media:upload': 'agentSettings.scopeMediaUpload',
  'library:manage': 'agentSettings.scopeLibraryManage',
  'personal:write': 'agentSettings.scopePersonalWrite',
  'web:search': 'agentSettings.scopeWebSearch',
  'personal:read': 'agentSettings.scopePersonalRead',
  'drafts:write': 'agentSettings.scopeDraftsWrite',
  'drafts:apply': 'agentSettings.scopeDraftsApply',
  'tasks:write': 'agentSettings.scopeTasksWrite',
  'diagnostics:read': 'agentSettings.scopeDiagnosticsRead',
  'notifications:read': 'agentSettings.scopeNotificationsRead',
};
function OAuthConnections() {
  const { t } = useTranslation();
  const grants = useWorkspaceResource<AgentPage<OAuthGrant>>('/oauth/grants');
  const clients = useWorkspaceResource<AgentPage<OAuthClient>>('/oauth/clients');
  const [name, setName] = useState('');
  const [redirectText, setRedirectText] = useState('');
  const [authMethod, setAuthMethod] = useState<
    'client_secret_post' | 'client_secret_basic' | 'none'
  >('client_secret_post');
  const [created, setCreated] = useState<OAuthClient | null>(null);
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<React.ReactNode>('');
  const [notice, setNotice] = useState('');
  const mcpUrl = new URL('mcp', document.baseURI).href;

  if (grants.unsupported && clients.unsupported) return null;

  async function copyText(value: string, label: string) {
    if (await copyTextToClipboard(value)) {
      setNotice(t('oauth.copied', { label }));
    } else {
      setError(t('oauth.copyFailed'));
    }
  }

  async function revokeGrant(grant: OAuthGrant) {
    if (!(await confirmAction(t('oauth.revokeGrantConfirm', { name: grant.client_name })))) return;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      await api(`/oauth/grants/${encodeURIComponent(grant.id)}`, { method: 'DELETE' });
      setNotice(t('oauth.grantRevokedNotice'));
      await grants.reload();
    } catch (reason) {
      setError(errorFeedback(reason));
    } finally {
      setBusy(false);
    }
  }

  async function createClient(event: FormEvent) {
    event.preventDefault();
    if (busy) return;
    const redirectUris = redirectText
      .split(/\r?\n/)
      .map((line) => line.trim())
      .filter(Boolean);
    if (!redirectUris.length) {
      setError(t('oauth.redirectRequired'));
      return;
    }
    setBusy(true);
    setError('');
    setNotice('');
    setCreated(null);
    try {
      const result = await api<OAuthClient>('/oauth/clients', {
        method: 'POST',
        body: JSON.stringify({
          name,
          redirect_uris: redirectUris,
          token_endpoint_auth_method: authMethod,
        }),
      });
      setCreated(result);
      setName('');
      setRedirectText('');
      await clients.reload();
    } catch (reason) {
      setError(errorFeedback(reason));
    } finally {
      setBusy(false);
    }
  }

  async function deleteClient(item: OAuthClient) {
    if (!(await confirmAction(t('oauth.deleteClientConfirm', { name: item.name })))) return;
    setBusy(true);
    setError('');
    setNotice('');
    try {
      await api(`/oauth/clients/${encodeURIComponent(item.client_id)}`, { method: 'DELETE' });
      if (created?.client_id === item.client_id) setCreated(null);
      setNotice(t('oauth.clientDeletedNotice'));
      await Promise.all([clients.reload(), grants.reload()]);
    } catch (reason) {
      setError(errorFeedback(reason));
    } finally {
      setBusy(false);
    }
  }

  return (
    <section className="workspace-card oauth-section" aria-label={t('oauth.sectionAria')}>
      <h3>{t('oauth.sectionTitle')}</h3>
      <p className="muted">{t('oauth.sectionSubtitle')}</p>
      <div className="oauth-endpoint-row">
        <code>{mcpUrl}</code>
        <button type="button" onClick={() => void copyText(mcpUrl, t('oauth.mcpUrlLabel'))}>
          {t('common.copy')}
        </button>
      </div>
      <WorkspaceNotice error={error || grants.error || clients.error} notice={notice} />

      <div className="oauth-grants-list">
        <h4>{t('oauth.authorizedAppsTitle')}</h4>
        {grants.value?.items.length ? (
          grants.value.items.map((grant) => (
            <div className="workspace-row" key={grant.id}>
              <div className="workspace-row-main">
                <div className="oauth-grant-title">
                  <strong>{grant.client_name}</strong>
                  <span className="oauth-source-tag">
                    {grant.registration_source === 'dynamic'
                      ? t('oauth.sourceDynamic')
                      : t('oauth.sourceManual')}
                  </span>
                </div>
                <small>
                  {grant.scopes.map((s) => (scopeKeys[s] ? t(scopeKeys[s]) : s)).join(' · ')}
                  <br />
                  {t('oauth.authorizedAt', { date: localDate(grant.created_at) })}
                  {grant.last_used_at
                    ? ` · ${t('oauth.lastRefreshedAt', { date: localDate(grant.last_used_at) })}`
                    : ''}
                </small>
              </div>
              {grant.revoked_at ? (
                <StateBadge state="revoked" />
              ) : (
                <button type="button" disabled={busy} onClick={() => void revokeGrant(grant)}>
                  {t('oauth.revokeGrant')}
                </button>
              )}
            </div>
          ))
        ) : (
          <p className="muted">{t('oauth.emptyGrants')}</p>
        )}
      </div>

      <details className="oauth-manual-clients">
        <summary>{t('oauth.manualClientsSummary')}</summary>
        <p className="muted">{t('oauth.manualClientsHint')}</p>
        {created && (
          <div className="workspace-secret" role="status">
            <strong>{t('oauth.clientSecretOnce')}</strong>
            <div className="oauth-secret-grid">
              <div>
                <small>{t('oauth.clientIdLabel')}</small>
                <code>{created.client_id}</code>
              </div>
              {created.client_secret && (
                <div>
                  <small>{t('oauth.clientSecretLabel')}</small>
                  <code>{created.client_secret}</code>
                </div>
              )}
            </div>
            <ControlRow className="workspace-actions">
              <button
                type="button"
                onClick={() => void copyText(created.client_id, t('oauth.clientIdLabel'))}
              >
                {t('oauth.copyClientId')}
              </button>
              {created.client_secret && (
                <button
                  type="button"
                  onClick={() =>
                    void copyText(created.client_secret!, t('oauth.clientSecretLabel'))
                  }
                >
                  {t('oauth.copyClientSecret')}
                </button>
              )}
              <button type="button" onClick={() => setCreated(null)}>
                {t('agentSettings.hideToken')}
              </button>
            </ControlRow>
          </div>
        )}
        <form onSubmit={(e) => void createClient(e)}>
          <div className="workspace-form">
            <label>
              {t('oauth.clientNameLabel')}
              <input
                aria-label={t('oauth.clientNameLabel')}
                required
                maxLength={100}
                value={name}
                onChange={(e) => setName(e.target.value)}
              />
            </label>
            <label>
              {t('oauth.authMethodLabel')}
              <Select
                aria-label={t('oauth.authMethodLabel')}
                value={authMethod}
                onValueChange={(selectedValue) =>
                  setAuthMethod(
                    selectedValue as 'client_secret_post' | 'client_secret_basic' | 'none',
                  )
                }
                items={[
                  { value: 'client_secret_post', label: t('oauth.authMethodPost') },
                  { value: 'client_secret_basic', label: t('oauth.authMethodBasic') },
                  { value: 'none', label: t('oauth.authMethodNone') },
                ]}
              />
            </label>
            <label className="span-all">
              {t('oauth.redirectUrisLabel')}
              <textarea
                aria-label={t('oauth.redirectUrisLabel')}
                rows={3}
                required
                placeholder="https://oauth-redirect.googleusercontent.com/r/your-app"
                value={redirectText}
                onChange={(e) => setRedirectText(e.target.value)}
              />
            </label>
            <div className="span-all">
              <button className="primary" type="submit" disabled={busy}>
                {t('oauth.createClient')}
              </button>
            </div>
          </div>
        </form>
        {clients.value?.items.length ? (
          <div>
            {clients.value.items.map((item) => (
              <div className="workspace-row" key={item.client_id}>
                <div className="workspace-row-main">
                  <strong>{item.name}</strong>
                  <small>
                    <code>{item.client_id}</code> · {item.redirect_uris.join(', ')}
                  </small>
                </div>
                <button type="button" disabled={busy} onClick={() => void deleteClient(item)}>
                  {t('oauth.deleteClient')}
                </button>
              </div>
            ))}
          </div>
        ) : null}
      </details>
    </section>
  );
}

export function ToolCredentials({ user }: { user: User }) {
  const spaces = useSpaces();
  const { access } = useModelConnections();
  function permitted(scope: string) {
    if (scope === 'web:search') return access?.enabled && access.search_available;
    if (scope === 'diagnostics:read') return isOwner(user);
    if (scope === 'media:upload')
      return isOwner(user) || spaces.some((space) => hasRole(space.role, 'editor'));
    if (scope === 'library:manage') return spaces.some((space) => hasRole(space.role, 'editor'));
    if (scope === 'lyrics:review' || scope === 'tasks:write')
      return spaces.some((space) => space.kind === 'music' && hasRole(space.role, 'editor'));
    if (scope === 'books:review')
      return spaces.some((space) => space.kind === 'book' && hasRole(space.role, 'editor'));
    return true;
  }
  const { t } = useTranslation();
  const list = useWorkspaceResource<AgentPage<ToolCredential>>('/agent/credentials?limit=100');
  const [name, setName] = useState(''),
    [days, setDays] = useState(30),
    [selected, setSelected] = useState<string[]>(['library:read']),
    [token, setToken] = useState(''),
    [busy, setBusy] = useState(false),
    [error, setError] = useState<React.ReactNode>(''),
    [notice, setNotice] = useState('');
  async function copyToken() {
    if (await copyTextToClipboard(token)) {
      setNotice(t('agentSettings.tokenCopied'));
    } else {
      setError(t('agentSettings.tokenCopyFailed'));
    }
  }
  async function create(e: FormEvent) {
    e.preventDefault();
    if (busy) return;
    setBusy(true);
    setError('');
    setToken('');
    setNotice('');
    try {
      const result = await api<ToolCredential>('/agent/credentials', {
        method: 'POST',
        body: JSON.stringify({ name, scopes: selected.filter(permitted), expires_in_days: days }),
      });
      setToken(result.token || '');
      setSelected(['library:read']);
      setName('');
      await list.reload();
    } catch (reason) {
      setError(errorFeedback(reason));
    } finally {
      setBusy(false);
    }
  }
  async function revoke(item: ToolCredential) {
    if (!(await confirmAction(t('agentSettings.tokenRevokeConfirm', { name: item.name })))) return;
    setBusy(true);
    setError('');
    try {
      await api(`/agent/credentials/${item.id}`, { method: 'DELETE' });
      setToken('');
      setNotice(t('agentSettings.tokenRevokedNotice'));
      await list.reload();
    } catch (reason) {
      setError(errorFeedback(reason));
    } finally {
      setBusy(false);
    }
  }
  return (
    <section className="credential-settings" aria-label={t('agentSettings.credentialsAriaLabel')}>
      <h2>{t('agentSettings.credentialsTitle')}</h2>
      <p className="muted">{t('agentSettings.credentialsSubtitle')}</p>
      <WorkspaceNotice error={error || list.error} notice={notice} unavailable={list.unsupported} />
      {!list.unsupported && (
        <>
          <OAuthConnections />
          <McpOnboarding />
          <section className="workspace-card">
            <h3>{t('agentSettings.newCredential')}</h3>
            {token && (
              <div className="workspace-secret" role="status">
                <strong>{t('agentSettings.tokenSecretNotice')}</strong>
                <code>{token}</code>
                <ControlRow className="workspace-actions">
                  <button onClick={() => void copyToken()}>{t('agentSettings.copyToken')}</button>
                  <button onClick={() => setToken('')}>{t('agentSettings.hideToken')}</button>
                </ControlRow>
              </div>
            )}
            <form onSubmit={(e) => void create(e)}>
              <div className="workspace-form">
                <label>
                  {t('agentSettings.credNameLabel')}
                  <input
                    aria-label={t('agentSettings.credNameAriaLabel')}
                    required
                    maxLength={100}
                    value={name}
                    onChange={(e) => setName(e.target.value)}
                  />
                </label>
                <label>
                  {t('agentSettings.credExpiryLabel')}
                  <input
                    type="number"
                    required
                    min={1}
                    max={365}
                    value={days}
                    onChange={(e) => setDays(Number(e.target.value))}
                  />
                </label>
                <fieldset className="span-all">
                  <legend>
                    <HelpText hint="mcpScopes">{t('agentSettings.allowedScopesLegend')}</HelpText>
                  </legend>
                  <div className="workspace-check-grid">
                    {Object.keys(scopeKeys)
                      .filter(permitted)
                      .map((key) => (
                        <label className="workspace-check" key={key}>
                          <input
                            type="checkbox"
                            checked={selected.includes(key)}
                            onChange={(e) =>
                              setSelected((old) =>
                                e.target.checked ? [...old, key] : old.filter((s) => s !== key),
                              )
                            }
                          />
                          {t(scopeKeys[key])}
                        </label>
                      ))}
                  </div>
                  {selected.includes('notes:read') && (
                    <p className="muted">{t('agentSettings.notesDisclosure')}</p>
                  )}
                  {selected.includes('books:text') && (
                    <p className="muted">{t('bookStage.textDisclosure')}</p>
                  )}
                  {selected.includes('books:review') && (
                    <p className="muted">{t('bookStage.disclosure')}</p>
                  )}
                  {selected.includes('lyrics:review') && (
                    <p className="muted">{t('lyricsRevision.disclosure')}</p>
                  )}
                  {selected.includes('media:upload') && (
                    <p className="muted">{t('agentSettings.mediaDisclosure')}</p>
                  )}
                  {selected.includes('library:manage') && (
                    <p className="muted">{t('transcriptReview.disclosure')}</p>
                  )}
                </fieldset>
                <div className="span-all">
                  <button className="primary" disabled={busy || !selected.length}>
                    {t('agentSettings.generateCred')}
                  </button>
                </div>
              </div>
            </form>
          </section>
          {!!list.value?.items.length && (
            <section className="workspace-card">
              <h3>{t('agentSettings.existingCredentials')}</h3>
              {list.value.items.map((item) => (
                <div className="workspace-row" key={item.id}>
                  <div className="workspace-row-main">
                    <strong>{item.name}</strong>
                    <small>
                      {item.scopes.map((s) => (scopeKeys[s] ? t(scopeKeys[s]) : s)).join(' · ')}
                      <br />
                      {t('agentSettings.expiresAt', { date: localDate(item.expires_at) })}
                    </small>
                  </div>
                  {item.revoked_at ? (
                    <StateBadge state="revoked" />
                  ) : (
                    <button disabled={busy} onClick={() => void revoke(item)}>
                      {t('agentSettings.revokeCred')}
                    </button>
                  )}
                </div>
              ))}
            </section>
          )}
        </>
      )}
    </section>
  );
}
export function AssistantPreferences() {
  const { t } = useTranslation();
  const sendMode = useAssistantSendMode();
  const prefs = useWorkspaceResource<{ retention_days: number; chat_max_calls?: number }>(
    '/agent/assistant-preferences',
  );
  const edited = useRef(false);
  const [days, setDays] = useState(30),
    [chatMaxCalls, setChatMaxCalls] = useState(12),
    [busy, setBusy] = useState(false),
    [error, setError] = useState<React.ReactNode>(''),
    [notice, setNotice] = useState('');
  useEffect(() => {
    if (prefs.value && !edited.current) {
      setDays(prefs.value.retention_days);
      setChatMaxCalls(prefs.value.chat_max_calls ?? 12);
    }
  }, [prefs.value]);
  async function act(clear = false) {
    if (clear && !(await confirmAction(t('agentSettings.clearHistoryConfirm')))) return;
    setBusy(true);
    setError('');
    try {
      await api(clear ? '/agent/conversations' : '/agent/assistant-preferences', {
        method: clear ? 'DELETE' : 'PUT',
        ...(clear
          ? {}
          : { body: JSON.stringify({ retention_days: days, chat_max_calls: chatMaxCalls }) }),
      });
      if (!clear) {
        edited.current = false;
        void prefs.reload();
      }
      setNotice(
        clear ? t('agentSettings.clearHistoryNotice') : t('agentSettings.saveHistoryNotice'),
      );
    } catch (reason) {
      setError(errorFeedback(reason));
    } finally {
      setBusy(false);
    }
  }
  return prefs.unsupported ? null : (
    <section className="workspace-card" aria-label={t('agentSettings.historyAriaLabel')}>
      <h2>{t('agentSettings.historyTitle')}</h2>
      <p className="muted">{t('agentSettings.historySubtitle')}</p>
      <label className="assistant-send-mode">
        <span>{t('agentSettings.sendShortcut')}</span>
        <Select
          aria-label={t('agentSettings.sendShortcut')}
          value={sendMode}
          onValueChange={setAssistantSendMode}
          items={[
            { value: 'enter', label: t('agentSettings.sendShortcutEnter') },
            { value: 'mod_enter', label: t('agentSettings.sendShortcutModified') },
          ]}
        />
      </label>
      <WorkspaceNotice error={error || prefs.error} notice={notice} />
      <div className="workspace-inline">
        <label>
          <HelpLabel hint="history">{t('agentSettings.retentionDaysLabel')}</HelpLabel>
          <input
            aria-label={t('agentSettings.retentionDaysAriaLabel')}
            type="number"
            min={1}
            max={365}
            value={days}
            disabled={busy}
            onChange={(e) => {
              edited.current = true;
              setDays(Number(e.target.value));
            }}
          />
        </label>
        <label>
          <span>{t('agentSettings.chatMaxCallsLabel')}</span>
          <input
            aria-label={t('agentSettings.chatMaxCallsAriaLabel')}
            type="number"
            min={1}
            max={24}
            value={chatMaxCalls}
            disabled={busy}
            onChange={(e) => {
              edited.current = true;
              setChatMaxCalls(Number(e.target.value));
            }}
          />
        </label>
        <button
          disabled={
            busy || !prefs.value || days < 1 || days > 365 || chatMaxCalls < 1 || chatMaxCalls > 24
          }
          onClick={() => void act()}
        >
          {t('agentSettings.saveRetention')}
        </button>
      </div>
      <div className="settings-danger">
        <Button variant="danger" disabled={busy} onClick={() => void act(true)}>
          {t('agentSettings.clearAllHistory')}
        </Button>
      </div>
    </section>
  );
}
