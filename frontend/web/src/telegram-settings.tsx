import { useId, useState, type FormEvent, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from './api';
import type {
  AgentPage,
  Delivery,
  NotificationKind,
  NotificationPreferences,
  NotificationTarget,
} from './agent-api';
import { HelpLabel } from './desktop-help';
import {
  Button,
  confirmAction,
  ControlRow,
  EmptyState,
  HoldButton,
  Input,
  ModalShell,
  Select,
  Switch,
  Tabs,
  toast,
} from './ui';
import {
  DiagnosticId,
  errorFeedback,
  localDate,
  StateBadge,
  useWorkspaceResource,
  WorkspaceNotice,
} from './workspace-ui';
import { WorkspacePagination } from './agent-workbench';
import './notification-settings.css';

const targetsPath = '/agent/notification-targets';
const preferencesPath = '/agent/notification-preferences';
const kinds = ['zhi', 'webhook', 'telegram'] as const;

function usePushAction() {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<ReactNode>();
  async function run(action: () => Promise<void>, message: string) {
    if (busy) return;
    setBusy(true);
    setError(undefined);
    try {
      await action();
      toast.success(message);
    } catch (reason) {
      setError(errorFeedback(reason));
    } finally {
      setBusy(false);
    }
  }
  return { busy, error, run, setError };
}

function AddTarget({ onSaved }: { onSaved: () => void }) {
  const { t } = useTranslation();
  const formId = useId();
  const [open, setOpen] = useState(false);
  const [kind, setKind] = useState<NotificationKind>('zhi');
  const [proxy, setProxy] = useState('inherit');
  const [dirty, setDirty] = useState(false);
  const { busy, error, run, setError } = usePushAction();
  async function close() {
    if (!dirty || (await confirmAction(t('common.discardUnsavedChanges')))) setOpen(false);
  }
  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const fields = Object.fromEntries(new FormData(event.currentTarget));
    void run(
      async () => {
        await api(targetsPath, {
          method: 'POST',
          body: JSON.stringify({
            ...fields,
            kind,
            proxy_mode: proxy,
            ...(kind === 'telegram'
              ? { enabled: false, topic_id: fields.topic_id ? Number(fields.topic_id) : null }
              : {}),
          }),
        });
        setOpen(false);
        onSaved();
      },
      kind === 'telegram' ? t('push.pendingSaved') : t('push.saved'),
    );
  }
  return (
    <>
      <Button
        variant="primary"
        onClick={() => {
          setKind('zhi');
          setDirty(false);
          setProxy('inherit');
          setError(undefined);
          setOpen(true);
        }}
      >
        {t('push.add')}
      </Button>
      <ModalShell
        open={open}
        title={t('push.add')}
        onClose={close}
        closeDisabled={busy}
        footer={
          <>
            <Button disabled={busy} onClick={close}>
              {t('common.cancel')}
            </Button>
            <Button type="submit" form={formId} variant="primary" loading={busy}>
              {kind === 'telegram' ? t('push.savePending') : t('push.save')}
            </Button>
          </>
        }
      >
        <Tabs<NotificationKind>
          label={t('push.kind')}
          items={kinds.map((value) => ({
            value,
            label: t(`push.${value}`),
            disabled: busy,
            controls: formId,
          }))}
          value={kind}
          onValueChange={(next) => {
            setKind(next);
            setError(undefined);
          }}
        />
        <form
          id={formId}
          className="push-fields"
          onSubmit={submit}
          onChange={() => setDirty(true)}
          autoComplete="off"
        >
          <label>
            {t('push.name')}
            <Input data-initial-focus name="name" required maxLength={100} />
          </label>
          <fieldset disabled={kind !== 'zhi'} hidden={kind !== 'zhi'}>
            <label>
              {t('push.server')}
              <Input name="server_url" type="url" defaultValue="https://push.qingmuhy.com" />
            </label>
            <label>
              {t('push.key')}
              <Input
                name="target_key"
                type="password"
                autoComplete="new-password"
                required
                maxLength={160}
              />
            </label>
            <label>
              {t('push.aesKey')}
              <Input name="aes_key" type="password" autoComplete="new-password" maxLength={200} />
            </label>
            <label>
              {t('push.group')}
              <Input name="group" placeholder={t('push.defaultGroup')} />
            </label>
          </fieldset>
          <fieldset disabled={kind !== 'webhook'} hidden={kind !== 'webhook'}>
            <label>
              {t('push.webhookUrl')}
              <Input name="webhook_url" type="url" required />
            </label>
            <label>
              {t('push.secret')}
              <Input name="secret" type="password" autoComplete="new-password" maxLength={256} />
            </label>
            <label>
              {t('push.bearerToken')}
              <Input
                name="bearer_token"
                type="password"
                autoComplete="new-password"
                maxLength={512}
              />
            </label>
          </fieldset>
          <fieldset disabled={kind !== 'telegram'} hidden={kind !== 'telegram'}>
            <label>
              {t('push.botToken')}
              <Input
                name="bot_token"
                type="password"
                autoComplete="new-password"
                required
                maxLength={256}
              />
            </label>
            <label>
              <HelpLabel hint="telegramTarget">{t('push.chatId')}</HelpLabel>
              <Input name="chat_id" required maxLength={80} />
            </label>
            <label>
              <HelpLabel hint="telegramTarget">{t('push.topicId')}</HelpLabel>
              <Input name="topic_id" type="number" min={1} />
            </label>
            <p className="muted">{t('push.verifyHint')}</p>
          </fieldset>
          <label>
            {t('push.proxy')}
            <Select
              aria-label={t('push.proxy')}
              value={proxy}
              onValueChange={(value) => {
                setDirty(true);
                setProxy(value);
              }}
              items={[
                { value: 'inherit', label: t('push.inherit') },
                { value: 'direct', label: t('push.direct') },
              ]}
            />
          </label>
          <WorkspaceNotice error={error} />
        </form>
      </ModalShell>
    </>
  );
}

function Channels({ refreshHistory }: { refreshHistory: () => void }) {
  const { t } = useTranslation();
  const [offset, setOffset] = useState(0);
  const targets = useWorkspaceResource<AgentPage<NotificationTarget>>(
    `${targetsPath}?limit=20&offset=${offset}`,
  );
  const [verify, setVerify] = useState<NotificationTarget>();
  const [code, setCode] = useState('');
  const { busy, error, run, setError } = usePushAction();
  const unavailable = busy || targets.loading;
  const formId = useId();

  function sendCode(target: NotificationTarget) {
    void run(async () => {
      await api(`${targetsPath}/${target.id}/verify-send`, { method: 'POST', body: '{}' });
      setCode('');
      setVerify(target);
    }, t('push.codeSent'));
  }
  function submitCode(event: FormEvent) {
    event.preventDefault();
    if (!verify) return;
    void run(async () => {
      await api(`${targetsPath}/${verify.id}/verify`, {
        method: 'POST',
        body: JSON.stringify({ code: code.trim() }),
      });
      setVerify(undefined);
      await targets.reload();
    }, t('push.verified'));
  }
  return (
    <section className="management-card push-card" aria-label={t('push.channels')}>
      <header>
        <h2>{t('push.channels')}</h2>
        <ControlRow>
          <Button
            disabled={unavailable}
            onClick={() => {
              setError(undefined);
              void targets.reload();
            }}
          >
            {t('common.refresh')}
          </Button>
          {!targets.unsupported && (
            <AddTarget onSaved={() => (offset ? setOffset(0) : void targets.reload())} />
          )}
        </ControlRow>
      </header>
      <WorkspaceNotice
        error={targets.error || (!verify && error)}
        unavailable={targets.unsupported}
      />
      {targets.loading && !targets.value && (
        <EmptyState state="loading" title={t('common.loading')} />
      )}
      {targets.value?.total === 0 && (
        <EmptyState title={t('push.noChannels')} detail={t('push.description')} />
      )}
      {targets.value?.items.map((target) => {
        const path = `${targetsPath}/${target.id}`;
        return (
          <article className="workspace-row" key={target.id} aria-label={target.name}>
            <div className="workspace-row-main">
              <div className="push-identity">
                <strong>{target.name}</strong>
                <span className="workspace-badge">{t(`push.${target.kind}`)}</span>
              </div>
              <small>
                {target.summary && `${target.summary} · `}
                {t(target.proxy_mode === 'direct' ? 'push.direct' : 'push.inherit')}
              </small>
            </div>
            <ControlRow size="sm">
              {target.verified ? (
                <>
                  <label className="push-switch">
                    <span
                      className={`workspace-badge ${target.enabled ? 'state-ok' : 'state-reverted'}`}
                    >
                      {t(target.enabled ? 'push.enabled' : 'push.disabled')}
                    </span>
                    <Switch
                      checked={target.enabled}
                      disabled={unavailable}
                      aria-label={t('push.enableChannel', { name: target.name })}
                      onCheckedChange={(enabled) =>
                        void run(
                          async () => {
                            await api(path, {
                              method: 'PATCH',
                              body: JSON.stringify({ version: target.version, enabled }),
                            });
                            await targets.reload();
                            if (!enabled) refreshHistory();
                          },
                          t(enabled ? 'push.enabled' : 'push.disabled'),
                        )
                      }
                    />
                  </label>
                  <Button
                    disabled={unavailable || !target.enabled}
                    onClick={() =>
                      void run(async () => {
                        await api(`${path}/test`, { method: 'POST', body: '{}' });
                      }, t('push.testSent'))
                    }
                  >
                    {t('push.test')}
                  </Button>
                </>
              ) : (
                <>
                  <span className="workspace-badge push-pending">{t('push.pending')}</span>
                  <Button disabled={unavailable} onClick={() => sendCode(target)}>
                    {t('push.sendCode')}
                  </Button>
                </>
              )}
              <HoldButton
                disabled={unavailable}
                onConfirm={() =>
                  void run(async () => {
                    await api(path, { method: 'DELETE' });
                    if (offset && targets.value?.items.length === 1) setOffset(offset - 20);
                    else await targets.reload();
                    refreshHistory();
                  }, t('push.deleted'))
                }
              >
                {t('push.delete')}
              </HoldButton>
            </ControlRow>
          </article>
        );
      })}
      <WorkspacePagination offset={offset} total={targets.value?.total || 0} onOffset={setOffset} />
      <ModalShell
        open={!!verify}
        title={t('push.verify')}
        closeDisabled={busy}
        onClose={() => {
          setVerify(undefined);
          setError(undefined);
        }}
        footer={
          <>
            <Button disabled={busy} onClick={() => verify && sendCode(verify)}>
              {t('push.resend')}
            </Button>
            <Button variant="primary" form={formId} type="submit" disabled={!code.trim() || busy}>
              {t('push.confirmCode')}
            </Button>
          </>
        }
      >
        <p>{t('push.checkChat', { name: verify?.name })}</p>
        <form id={formId} onSubmit={submitCode} className="push-fields">
          <label>
            {t('push.code')}
            <Input
              data-initial-focus
              inputMode="numeric"
              autoComplete="one-time-code"
              maxLength={16}
              required
              value={code}
              onChange={(e) => setCode(e.target.value)}
            />
          </label>
          <WorkspaceNotice error={error} />
        </form>
      </ModalShell>
    </section>
  );
}

const events = [
  'task.completed',
  'task.failed',
  'task.partial',
  'task.paused',
  'draft.pending',
  'draft.applied',
  'draft.reverted',
  'dependency.changed',
  'plugin.auth.expired',
];

function Preferences({ refreshHistory }: { refreshHistory: () => void }) {
  const { t } = useTranslation();
  const prefs = useWorkspaceResource<NotificationPreferences>(preferencesPath);
  const [subscription, setSubscription] = useState<Partial<NotificationPreferences>>({});
  const [hours, setHours] = useState<Partial<NotificationPreferences>>({});
  const [savingHours, setSavingHours] = useState(false);
  const { busy, error, run } = usePushAction();
  if (!prefs.value)
    return prefs.loading ? (
      <EmptyState state="loading" title={t('common.loading')} />
    ) : (
      <EmptyState
        state="error"
        title={prefs.error || t('common.unsupportedServer')}
        action={<Button onClick={prefs.reload}>{t('common.refresh')}</Button>}
      />
    );
  const { telegram_enabled, ...stored } = prefs.value;
  stored.outbound_enabled ??= telegram_enabled ?? false;
  const draft = { ...stored, ...subscription, ...hours };
  const disabled = busy || prefs.loading;
  function save(quiet: boolean) {
    setSavingHours(quiet);
    void run(
      async () => {
        const updated = await api<NotificationPreferences>(preferencesPath, {
          method: 'PUT',
          body: JSON.stringify({ ...stored, ...(quiet ? hours : subscription) }),
        });
        prefs.setValue(updated);
        if (quiet) setHours({});
        else setSubscription({});
        refreshHistory();
      },
      t(quiet ? 'push.quietSaved' : 'push.preferencesSaved'),
    );
  }
  return (
    <>
      <section className="management-card push-card" aria-label={t('push.subscription')}>
        <header>
          <h2>{t('push.subscription')}</h2>
          <label className="push-switch">
            {t('push.enable')}
            <Switch
              aria-label={t('push.enable')}
              disabled={disabled}
              checked={!!draft.outbound_enabled}
              onCheckedChange={(outbound_enabled) =>
                setSubscription({ ...subscription, outbound_enabled })
              }
            />
          </label>
        </header>
        <ControlRow>
          <span>{t('push.level')}</span>
          <Select
            aria-label={t('push.level')}
            disabled={disabled}
            value={draft.min_severity}
            onValueChange={(min_severity) => setSubscription({ ...subscription, min_severity })}
            items={[
              { value: 'info', label: t('push.info') },
              { value: 'warning', label: t('push.warning') },
              { value: 'error', label: t('push.error') },
            ]}
          />
        </ControlRow>
        <fieldset className="push-events">
          <legend>{t('push.events')}</legend>
          {events.map((key) => (
            <label className="push-switch" key={key}>
              <Switch
                size="sm"
                disabled={disabled}
                checked={draft.event_types.includes(key)}
                aria-label={t(`push.eventsList.${key}`)}
                onCheckedChange={(checked) =>
                  setSubscription({
                    ...subscription,
                    event_types: checked
                      ? [...draft.event_types, key]
                      : draft.event_types.filter((type) => type !== key),
                  })
                }
              />
              {t(`push.eventsList.${key}`)}
            </label>
          ))}
        </fieldset>
        <WorkspaceNotice error={!savingHours && error} />
        <Button disabled={disabled} onClick={() => save(false)}>
          {t('push.savePreferences')}
        </Button>
      </section>
      <section className="management-card push-card" aria-label={t('push.quiet')}>
        <h2>{t('push.quiet')}</h2>
        <form
          onSubmit={(e) => {
            e.preventDefault();
            save(true);
          }}
        >
          <div className="push-fields push-hours">
            <label>
              <HelpLabel hint="pushQuiet">{t('push.timezone')}</HelpLabel>
              <Input
                required
                disabled={disabled}
                value={draft.timezone}
                onChange={(e) => setHours({ ...hours, timezone: e.target.value })}
              />
            </label>
            <label>
              {t('push.start')}
              <Input
                type="time"
                disabled={disabled}
                required={!!draft.quiet_end}
                value={draft.quiet_start || ''}
                onChange={(e) => setHours({ ...hours, quiet_start: e.target.value || null })}
              />
            </label>
            <label>
              {t('push.end')}
              <Input
                type="time"
                disabled={disabled}
                required={!!draft.quiet_start}
                value={draft.quiet_end || ''}
                onChange={(e) => setHours({ ...hours, quiet_end: e.target.value || null })}
              />
            </label>
          </div>
          <WorkspaceNotice error={savingHours && error} />
          <ControlRow>
            <Button type="submit" disabled={disabled}>
              {t('push.saveQuiet')}
            </Button>
            <Button
              variant="ghost"
              disabled={disabled || (!draft.quiet_start && !draft.quiet_end)}
              onClick={() => setHours({ ...hours, quiet_start: null, quiet_end: null })}
            >
              {t('push.clearQuiet')}
            </Button>
          </ControlRow>
        </form>
      </section>
    </>
  );
}

export function NotificationSettings() {
  const { t } = useTranslation();
  const [offset, setOffset] = useState(0);
  const deliveries = useWorkspaceResource<AgentPage<Delivery>>(
    `/agent/deliveries?limit=20&offset=${offset}`,
  );
  const { busy, error, run, setError } = usePushAction();
  async function retry(item: Delivery) {
    const unknown = item.status === 'unknown';
    if (unknown && !(await confirmAction(t('push.confirmRetryUnknown')))) return;
    void run(async () => {
      await api(`/agent/deliveries/${item.id}/retry`, {
        method: 'POST',
        body: JSON.stringify(unknown ? { acknowledge_unknown: true } : {}),
      });
      await deliveries.reload();
    }, t('push.retrySubmitted'));
  }
  return (
    <>
      <Channels refreshHistory={deliveries.reload} />
      <Preferences refreshHistory={deliveries.reload} />
      <section className="management-card push-card" aria-label={t('push.history')}>
        <header>
          <h2>{t('push.history')}</h2>
          <Button
            disabled={busy || deliveries.loading}
            onClick={() => {
              setError(undefined);
              void deliveries.reload();
            }}
          >
            {t('common.refresh')}
          </Button>
        </header>
        <WorkspaceNotice error={error || deliveries.error} unavailable={deliveries.unsupported} />
        {deliveries.loading && !deliveries.value && (
          <EmptyState state="loading" title={t('common.loading')} />
        )}
        {deliveries.value?.total === 0 && <EmptyState title={t('push.noHistory')} />}
        {deliveries.value?.items.map((item) => (
          <div className="workspace-row" key={item.id}>
            <div className="workspace-row-main">
              <div className="push-identity">
                <strong>{item.target_name}</strong>
                <span className="workspace-badge">{t(`push.${item.target_kind}`)}</span>
              </div>
              <small>
                {t('push.attempts', { count: item.attempt })}
                {item.next_attempt_at
                  ? t(item.status === 'retry_wait' ? 'push.nextAttempt' : 'push.scheduled', {
                      date: localDate(item.next_attempt_at),
                    })
                  : ''}
                {item.error_code ? ` · ${item.error_code}` : ''}
              </small>
              {(item.error_code || ['failed', 'unknown'].includes(item.status)) && (
                <DiagnosticId id={item.trace_id} code={item.error_code} />
              )}
            </div>
            <ControlRow size="sm">
              <StateBadge state={item.status} />
              {['failed', 'unknown', 'retry_wait'].includes(item.status) && (
                <Button disabled={busy || deliveries.loading} onClick={() => void retry(item)}>
                  {t('push.retry')}
                </Button>
              )}
            </ControlRow>
          </div>
        ))}
        <WorkspacePagination
          offset={offset}
          total={deliveries.value?.total || 0}
          onOffset={setOffset}
        />
      </section>
    </>
  );
}
