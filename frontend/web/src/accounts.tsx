import { confirmAction } from './ui/confirmation';
import { ControlRow, Select } from './ui/controls';
import { useEffect, useRef, useState, type FormEvent } from 'react';
import { useTranslation } from 'react-i18next';
import { api, type User } from './api';
import { applyLanguagePreference, languagePreferences, type LanguagePreference } from './i18n';
import { LastfmAccount } from './providers';
import { AvatarEditor } from './avatar';
import { LoginDevices } from './login-devices';
import type { AiAccess } from './agent-api';
import { useModelConnections } from './model-connection';
import { useWorkspaceResource, WorkspaceNotice, errorFeedback } from './workspace-ui';
import { LoadingPlaceholder, toast } from './ui/feedback';
import { RowMenu } from './row-menu';
import { DesktopDialog } from './shortcuts';
import { libraryUser } from './library-context';
import type { MusicLibrary } from './music-libraries';

type Profile = User['profile'];
/** Account-wide language; saved on the server so every device follows it. */
export function LanguageControl({
  user,
  disabled,
  onUserChange,
}: {
  user: User;
  disabled?: boolean;
  onUserChange?: (user: User) => void;
}) {
  const { t } = useTranslation();
  const [value, setValue] = useState<LanguagePreference>(user.language || 'auto');
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  async function choose(next: LanguagePreference) {
    const previous = value;
    setValue(next);
    setError('');
    setSaving(true);
    applyLanguagePreference(next);
    try {
      const updated = await api<User>('/auth/preferences', {
        method: 'PUT',
        body: JSON.stringify({ language: next }),
      });
      onUserChange?.(updated);
    } catch (reason) {
      setValue(previous);
      applyLanguagePreference(previous);
      setError(reason instanceof Error ? reason.message : t('language.saveFailed'));
    } finally {
      setSaving(false);
    }
  }
  return (
    <>
      <label className="theme-control language-control">
        <span>{t('language.label')}</span>
        <Select
          aria-label={t('language.aria')}
          value={value}
          disabled={disabled || saving}
          onValueChange={(selectedValue) => void choose(selectedValue as LanguagePreference)}
          items={languagePreferences.map((option) => ({
            value: option,
            label: t(`language.${option}`),
            lang: option === 'auto' ? undefined : option,
          }))}
        />
      </label>
      {error && (
        <p className="error" role="alert">
          {error}
        </p>
      )}
    </>
  );
}

export function AccountSettings({
  user,
  onUserChange,
}: {
  user: User;
  onUserChange?: (user: User) => void;
}) {
  const { t } = useTranslation();
  const [tab, setTab] = useState('profile');
  const [current, setCurrent] = useState(''),
    [password, setPassword] = useState(''),
    [confirm, setConfirm] = useState('');
  const [busy, setBusy] = useState(false),
    [error, setError] = useState('');
  const [username, setUsername] = useState(user.username);
  const [displayName, setDisplayName] = useState(user.display_name || '');
  const [email, setEmail] = useState(user.email || '');
  const [profileError, setProfileError] = useState('');
  const [profileSuccess, setProfileSuccess] = useState('');
  async function submit(event: FormEvent) {
    event.preventDefault();
    setError('');
    if (password !== confirm) {
      setError(t('account.passwordMismatch'));
      return;
    }
    setBusy(true);
    try {
      await api('/auth/password', {
        method: 'POST',
        body: JSON.stringify({ current_password: current, new_password: password }),
      });
      setCurrent('');
      setPassword('');
      setConfirm('');
      window.dispatchEvent(
        new CustomEvent('wildstring:unauthorized', { detail: t('session.passwordChanged') }),
      );
    } catch (reason) {
      setError(reason instanceof Error ? reason.message : t('account.passwordFailed'));
    } finally {
      setBusy(false);
    }
  }
  async function saveProfile(event: FormEvent) {
    event.preventDefault();
    setProfileError('');
    setProfileSuccess('');
    setBusy(true);
    try {
      const updated = await api<User>('/auth/profile', {
        method: 'PUT',
        body: JSON.stringify({
          version: user.version,
          username,
          display_name: displayName,
          email,
        }),
      });
      setUsername(updated.username);
      setDisplayName(updated.display_name || '');
      setEmail(updated.email || '');
      setProfileSuccess(t('account.profileSaved'));
      onUserChange?.(updated);
    } catch (reason) {
      setProfileError(reason instanceof Error ? reason.message : t('account.profileFailed'));
    } finally {
      setBusy(false);
    }
  }
  return (
    <div className="account-settings">
      <nav className="settings-tabs" aria-label={t('settings.account')}>
        {(['profile', 'security', 'loginDevices', 'lastfm'] as const).map((key) => (
          <button key={key} aria-pressed={tab === key} disabled={busy} onClick={() => setTab(key)}>
            {key === 'lastfm' ? 'Last.fm' : t(`settings.${key}`)}
          </button>
        ))}
      </nav>
      {tab === 'profile' && (
        <>
          <AvatarEditor user={user} disabled={busy} onBusy={setBusy} />
          <form className="account-form" onSubmit={saveProfile} aria-label={t('account.profile')}>
            <h3>{t('account.profile')}</h3>
            <label>
              {t('account.loginId')}
              <input
                value={username}
                onChange={(event) => setUsername(event.target.value)}
                pattern="[A-Za-z0-9][A-Za-z0-9_.-]{0,31}"
                maxLength={32}
                required
                autoComplete="username"
              />
            </label>
            <label>
              {t('account.displayName')}
              <input
                value={displayName}
                onChange={(event) => setDisplayName(event.target.value)}
                maxLength={80}
                placeholder={t('account.displayNamePlaceholder')}
              />
            </label>
            <label>
              {t('account.email')}
              <input
                type="email"
                value={email}
                onChange={(event) => setEmail(event.target.value)}
                maxLength={254}
                placeholder={t('account.emailPlaceholder')}
                autoComplete="email"
              />
            </label>
            <p className="muted">{t('account.emailNote')}</p>
            {profileError && (
              <p className="error" role="alert">
                {profileError}
              </p>
            )}
            {profileSuccess && (
              <p className="notice" role="status">
                {profileSuccess}
              </p>
            )}
            <div className="editor-footer">
              <span />
              <button className="primary" disabled={busy}>
                {busy ? t('account.saving') : t('account.saveProfile')}
              </button>
            </div>
          </form>
        </>
      )}
      {tab === 'security' && (
        <>
          <form className="account-form" onSubmit={submit}>
            <label>
              {t('account.currentPassword')}
              <input
                type="password"
                autoComplete="current-password"
                required
                maxLength={128}
                value={current}
                onChange={(e) => setCurrent(e.target.value)}
              />
            </label>
            <label>
              {t('account.newPassword')}
              <input
                type="password"
                autoComplete="new-password"
                required
                minLength={12}
                maxLength={128}
                value={password}
                onChange={(e) => setPassword(e.target.value)}
              />
            </label>
            <label>
              {t('account.confirmPassword')}
              <input
                type="password"
                autoComplete="new-password"
                required
                minLength={12}
                maxLength={128}
                value={confirm}
                onChange={(e) => setConfirm(e.target.value)}
              />
            </label>
            <p className="muted">{t('account.passwordNote')}</p>
            {error && (
              <p className="error" role="alert">
                {error}
              </p>
            )}
            <div className="editor-footer">
              <button className="primary" disabled={busy}>
                {busy ? t('account.changing') : t('account.changePassword')}
              </button>
            </div>
          </form>
        </>
      )}
      {tab === 'loginDevices' && <LoginDevices />}
      {tab === 'lastfm' && <LastfmAccount />}
    </div>
  );
}

type ManagedUser = User & {
  ai: Pick<AiAccess, 'enabled' | 'daily_limit' | 'background_allowed' | 'used_today' | 'timezone'>;
};
type UserAction =
  { kind: 'create' } | { kind: 'edit' | 'ai' | 'reset' | 'toggle'; user: ManagedUser };

export function UsersPanel() {
  const { t } = useTranslation();
  const { value, error, loading, unsupported, reload } = useWorkspaceResource<{
    items: ManagedUser[];
  }>('/manage/users');
  const [action, setAction] = useState<UserAction>();
  useEffect(() => {
    window.addEventListener('wildstring:libraries-updated', reload);
    return () => window.removeEventListener('wildstring:libraries-updated', reload);
  }, [reload]);
  return (
    <section aria-label={t('accountsAdmin.title')} className="management-card management-users">
      <div className="management-section-heading">
        <h2>{t('accountsAdmin.title')}</h2>
        <button className="primary" onClick={() => setAction({ kind: 'create' })}>
          {t('accountsAdmin.createAccount')}
        </button>
      </div>
      <WorkspaceNotice error={error} unavailable={unsupported} />
      {error && <button onClick={reload}>{t('accountsAdmin.reloadAccounts')}</button>}
      {loading && !value && (
        <LoadingPlaceholder as="p" role="status">
          {t('common.loading')}
        </LoadingPlaceholder>
      )}
      {value && (
        <div className="account-table">
          <div className="account-list-heading" aria-hidden="true">
            <span>{t('accountsAdmin.colAccount')}</span>
            <span>{t('accountsAdmin.colRole')}</span>
            <span>{t('aiAccess.usage')}</span>
            <span>{t('accountsAdmin.colActions')}</span>
          </div>
          <ul className="account-list" aria-label={t('accountsAdmin.accountList')}>
            {value.items.map((user) => (
              <AccountRow key={user.id} user={user} open={setAction} />
            ))}
          </ul>
        </div>
      )}
      {action && (
        <AccountDialog
          action={action}
          close={() => setAction(undefined)}
          saved={() => {
            void reload();
            window.dispatchEvent(new Event('wildstring:users-updated'));
          }}
        />
      )}
    </section>
  );
}

function AccountRow({ user, open }: { user: ManagedUser; open: (action: UserAction) => void }) {
  const { t } = useTranslation();
  const row = useRef<HTMLLIElement>(null);
  const self = libraryUser() === user.id;
  const ai = user.ai;
  function choose(kind: Exclude<UserAction['kind'], 'create'>) {
    // The menu item disappears when selected. Return focus to the persistent trigger on close.
    row.current
      ?.querySelector<HTMLButtonElement>('.row-menu-trigger')
      ?.focus({ preventScroll: true });
    open({ kind, user });
  }
  return (
    <li ref={row}>
      <RowMenu
        label={user.username}
        className="account-row"
        actions={[
          {
            label: t('accountsAdmin.edit'),
            icon: 'edit',
            run: () => choose('edit'),
            disabled: self,
          },
          { label: t('aiAccess.title'), icon: 'assistant', run: () => choose('ai') },
          {
            label: t('accountsAdmin.resetPassword'),
            icon: 'refresh',
            run: () => choose('reset'),
            disabled: self,
          },
          {
            label: t(user.enabled ? 'accountsAdmin.disable' : 'accountsAdmin.enable'),
            icon: user.enabled ? 'remove' : 'select',
            danger: user.enabled,
            run: () => choose('toggle'),
            disabled: self,
          },
        ]}
      >
        <div className="account-row-identity">
          <strong>{user.username}</strong>
          <small>
            {t(user.enabled ? 'accountsAdmin.statusEnabled' : 'accountsAdmin.statusDisabled')}
            {self ? t('accountsAdmin.currentAccount') : ''}
          </small>
        </div>
        <span>
          {t(user.profile === 'owner' ? 'accountsAdmin.roleOwner' : 'accountsAdmin.roleUser')}
        </span>
        <span className="account-usage tnum">
          <span className="account-usage-label">AI </span>
          {ai.enabled
            ? t('accountsAdmin.usage', {
                used: ai.used_today,
                limit: ai.daily_limit ?? t('aiAccess.unlimited'),
              })
            : t('accountsAdmin.aiOff')}
        </span>
      </RowMenu>
    </li>
  );
}

function AccountDialog({
  action,
  close,
  saved,
}: {
  action: UserAction;
  close: () => void;
  saved: () => void;
}) {
  const { t } = useTranslation();
  const { reload: refreshModels } = useModelConnections();
  const user = action.kind === 'create' ? undefined : action.user;
  const { kind } = action;
  const creating = kind === 'create';
  const initialRole = user?.profile ?? 'user';
  const [profile, setProfile] = useState<Profile>(initialRole);
  const [username, setUsername] = useState('');
  const [password, setPassword] = useState('');
  const [confirmation, setConfirmation] = useState('');
  const [libraryIds, setLibraryIds] = useState<string[]>([]);
  const libraries = useWorkspaceResource<MusicLibrary[]>(
    creating ? '/libraries?include_disabled=true' : null,
  );
  const available = libraries.value?.filter((l) => l.enabled);
  const [ai, setAi] = useState(
    user?.ai ?? {
      enabled: false,
      daily_limit: null,
      background_allowed: false,
      used_today: 0,
      timezone: '',
    },
  );
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState<React.ReactNode>();
  const dirty = !!(
    username ||
    password ||
    confirmation ||
    libraryIds.length ||
    profile !== initialRole ||
    (user &&
      (ai.enabled !== user.ai.enabled ||
        ai.background_allowed !== user.ai.background_allowed ||
        ai.daily_limit !== user.ai.daily_limit))
  );
  async function cancel() {
    if (!dirty || (await confirmAction(t('common.discardUnsavedChanges')))) close();
  }
  const title = !user
    ? t('accountsAdmin.createAccount')
    : kind === 'edit'
      ? t('accountsAdmin.editFor', { username: user.username })
      : kind === 'ai'
        ? t('aiAccess.forUser', { user: user.username })
        : kind === 'reset'
          ? t('accountsAdmin.resetPasswordFor', { username: user.username })
          : t(user.enabled ? 'accountsAdmin.disableUserAria' : 'accountsAdmin.enableUserAria', {
              username: user.username,
            });
  const submit = !user
    ? t('accountsAdmin.createAccount')
    : kind === 'edit'
      ? t('accountsAdmin.saveRole')
      : kind === 'ai'
        ? t('aiAccess.save')
        : kind === 'reset'
          ? t('accountsAdmin.confirmResetPassword')
          : t(user.enabled ? 'accountsAdmin.disable' : 'accountsAdmin.enable');
  async function save(event: FormEvent) {
    event.preventDefault();
    if (password !== confirmation) {
      setError(
        t(creating ? 'accountsAdmin.passwordMismatch' : 'accountsAdmin.resetPasswordMismatch'),
      );
      return;
    }
    setBusy(true);
    setError(null);
    try {
      let message: string;
      if (action.kind === 'create') {
        await api('/manage/users', {
          method: 'POST',
          body: JSON.stringify({ username, password, profile, library_ids: libraryIds }),
        });
        message = t('accountsAdmin.accountCreated');
      } else {
        const target = action.user;
        const path = `/manage/users/${target.id}`;
        if (action.kind === 'ai') {
          await api(path + '/ai-access', {
            method: 'PUT',
            body: JSON.stringify({
              enabled: ai.enabled,
              daily_limit: ai.daily_limit,
              background_allowed: ai.enabled && ai.background_allowed,
            }),
          });
          if (target.id === libraryUser()) refreshModels();
          message = t('aiAccess.saved');
        } else if (action.kind === 'reset') {
          await api(path + '/password', {
            method: 'POST',
            body: JSON.stringify({ version: target.version, new_password: password }),
          });
          message = t('accountsAdmin.passwordReset');
        } else {
          await api(path, {
            method: 'PUT',
            body: JSON.stringify({
              version: target.version,
              profile,
              enabled: action.kind === 'toggle' ? !target.enabled : target.enabled,
            }),
          });
          message = t('accountsAdmin.accountUpdated');
        }
      }
      close();
      saved();
      toast(<span role="status">{message}</span>);
    } catch (reason) {
      setError(errorFeedback(reason));
      setBusy(false);
    }
  }
  return (
    <DesktopDialog title={title} className="account-dialog" close={cancel} busy={busy}>
      <form onSubmit={save} aria-label={title} onChange={() => setError(null)}>
        <div className="account-form scroll-dialog-body">
          {creating && (
            <label>
              {t('accountsAdmin.username')}
              <input
                aria-label={t('accountsAdmin.username')}
                data-initial-focus=""
                required
                minLength={1}
                maxLength={32}
                pattern="[A-Za-z0-9][A-Za-z0-9_.\-]{0,31}"
                autoComplete="off"
                value={username}
                onChange={(e) => setUsername(e.target.value)}
              />
              <small className="muted">{t('accountsAdmin.usernameHint')}</small>
            </label>
          )}
          {(creating || kind === 'edit') && (
            <label>
              {t('accountsAdmin.role')}
              <Select
                aria-label={t('accountsAdmin.role')}
                data-initial-focus=""
                value={profile}
                onValueChange={(selectedValue) => setProfile(selectedValue as Profile)}
                items={[
                  { value: 'user', label: t('accountsAdmin.roleUser') },
                  { value: 'owner', label: t('accountsAdmin.roleOwner') },
                ]}
              />
            </label>
          )}
          {kind === 'edit' && <p className="muted">{t('accountsAdmin.roleHint')}</p>}
          {creating && (
            <>
              {profile === 'user' && <p className="muted">{t('aiAccess.newUser')}</p>}
              {libraries.loading && (
                <LoadingPlaceholder as="p" role="status">
                  {t('common.loading')}
                </LoadingPlaceholder>
              )}
              <WorkspaceNotice error={libraries.error} unavailable={libraries.unsupported} />
              {libraries.error && (
                <button type="button" onClick={libraries.reload}>
                  {t('common.refresh')}
                </button>
              )}
              {!!available?.length && (
                <fieldset className="music-library-options">
                  <legend>{t('accountsAdmin.accessibleLibraries')}</legend>
                  {available.map((library) => (
                    <label key={library.id} className="music-library-grant-option">
                      <input
                        type="checkbox"
                        checked={libraryIds.includes(library.id)}
                        onChange={(e) =>
                          setLibraryIds(
                            e.target.checked
                              ? [...libraryIds, library.id]
                              : libraryIds.filter((id) => id !== library.id),
                          )
                        }
                      />
                      <span>{library.name}</span>
                    </label>
                  ))}
                  <small>{t('accountsAdmin.noLibrariesHint')}</small>
                </fieldset>
              )}
            </>
          )}
          {(creating || kind === 'reset') && (
            <>
              <label>
                {t(creating ? 'accountsAdmin.initialPassword' : 'accountsAdmin.newPassword')}
                <input
                  type="password"
                  data-initial-focus=""
                  autoComplete="new-password"
                  required
                  minLength={12}
                  maxLength={128}
                  value={password}
                  onChange={(e) => setPassword(e.target.value)}
                />
              </label>
              <label>
                {t(
                  creating
                    ? 'accountsAdmin.confirmInitialPassword'
                    : 'accountsAdmin.confirmResetPassword',
                )}
                <input
                  type="password"
                  autoComplete="new-password"
                  required
                  minLength={12}
                  maxLength={128}
                  value={confirmation}
                  onChange={(e) => setConfirmation(e.target.value)}
                />
              </label>
              {kind === 'reset' && <p className="muted">{t('accountsAdmin.resetHint')}</p>}
            </>
          )}
          {kind === 'toggle' && user && (
            <p>
              {t(user.enabled ? 'accountsAdmin.disableHint' : 'accountsAdmin.enableHint', {
                username: user.username,
              })}
            </p>
          )}
          {kind === 'ai' && (
            <>
              <div className="account-grant-head">
                <label>
                  <input
                    type="checkbox"
                    data-initial-focus=""
                    checked={ai.enabled}
                    onChange={(e) => setAi({ ...ai, enabled: e.target.checked })}
                  />
                  {t('aiAccess.enable')}
                </label>
                <span className="tnum muted">{t('aiAccess.used', { count: ai.used_today })}</span>
              </div>
              <label>
                {t('aiAccess.dailyLimit')}
                <input
                  type="number"
                  min={1}
                  max={10000}
                  disabled={!ai.enabled}
                  value={ai.daily_limit ?? ''}
                  placeholder={t('aiAccess.unlimited')}
                  onChange={(e) =>
                    setAi({ ...ai, daily_limit: e.target.value ? Number(e.target.value) : null })
                  }
                />
              </label>
              <label className="check-label">
                <input
                  type="checkbox"
                  disabled={!ai.enabled}
                  checked={ai.enabled && ai.background_allowed}
                  onChange={(e) => setAi({ ...ai, background_allowed: e.target.checked })}
                />
                {t('aiAccess.background')}
              </label>
              <p className="muted">{t('aiAccess.reset', { timezone: ai.timezone })}</p>
            </>
          )}
        </div>
        <ControlRow as="footer" className="scroll-dialog-footer">
          {error && (
            <span role="alert" className="error">
              {error}
            </span>
          )}
          <button
            type="button"
            disabled={busy}
            onClick={cancel}
            data-initial-focus={kind === 'toggle' ? '' : undefined}
          >
            {t('common.cancel')}
          </button>
          <button
            type="submit"
            className={kind === 'toggle' && user?.enabled ? 'danger' : 'primary'}
            disabled={busy || (kind !== 'toggle' && !dirty)}
          >
            {busy ? t('accountsAdmin.processing') : submit}
          </button>
        </ControlRow>
      </form>
    </DesktopDialog>
  );
}
