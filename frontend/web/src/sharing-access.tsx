import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, type User } from './api';
import {
  roles,
  spacePath,
  useSharingResource,
  useSpaces,
  SpaceArtwork,
  type Space,
  type Role,
} from './sharing';
import { libraryUser } from './library-context';
import { RowMenu } from './row-menu';
import { formatBytes } from './music-uploader';

type ManagedSpace = Omit<Space, 'role'> & { role: Role | '' };
type Storage = ManagedSpace & { member_count: number; size_bytes: number };
type Member = { id: string; username: string; role: Role | '' };

export function InitialMember({
  value,
  onChange,
  disabled,
}: {
  value: string;
  onChange: (id: string) => void;
  disabled: boolean;
}) {
  const { t } = useTranslation();
  const { data, feedback } = useSharingResource<{ items: User[] }>('/manage/users');
  return (
    <>
      {feedback}
      <label>
        {t('sharing.initialMember')}
        <select
          value={value}
          disabled={!data || disabled}
          onChange={(event) => onChange(event.target.value)}
        >
          <option value="">{t('sharing.myself')}</option>
          {data?.items
            .filter((user) => user.enabled && user.id !== libraryUser())
            .map((user) => (
              <option key={user.id} value={user.id}>
                {user.username}
              </option>
            ))}
        </select>
      </label>
    </>
  );
}

export function ContentDisplay() {
  const { t } = useTranslation();
  const spaces = useSpaces();
  const [saving, setSaving] = useState(false);
  const [error, setError] = useState('');
  async function update(space: Space) {
    setSaving(true);
    setError('');
    try {
      await api(spacePath(space) + '/display', {
        method: 'PUT',
        body: JSON.stringify({ displayed: !space.displayed }),
      });
      window.dispatchEvent(new Event('wildstring:libraries-updated'));
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setSaving(false);
    }
  }
  return (
    <section className="management-card sharing-stack">
      {error && <p role="alert">{error}</p>}
      {!spaces.length && <p className="muted">{t('sharing.noSpaces')}</p>}
      {(['music', 'book', 'podcast'] as const).map((kind) => {
        const items = spaces.filter((space) => space.kind === kind);
        return (
          items.length > 0 && (
            <section key={kind} className="sharing-stack">
              <h3>{t('sharing.' + kind)}</h3>
              {items.map((space) => (
                <label className="sharing-line sharing-row space-switch" key={space.id}>
                  <SpaceArtwork space={space} />
                  <strong>{space.name}</strong>
                  {!space.displayed && <small className="muted">{t('sharing.hiddenHere')}</small>}
                  {space.require_confirmation && (
                    <small className="muted">{t('sharing.approvalRequired')}</small>
                  )}
                  <input
                    aria-label={space.name}
                    type="checkbox"
                    role="switch"
                    checked={space.displayed}
                    disabled={saving}
                    onChange={() => void update(space)}
                  />
                </label>
              ))}
            </section>
          )
        );
      })}
    </section>
  );
}

function Members({
  space,
  owner,
  onChanged,
}: {
  space: ManagedSpace;
  owner: boolean;
  onChanged: () => void;
}) {
  const { t } = useTranslation();
  const path = spacePath(space);
  const { data, refresh, feedback, loading } = useSharingResource<{ members: Member[] }>(
    path + '/members',
  );
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  async function update(member: Member, role: string) {
    if (
      !role &&
      !window.confirm(t('sharing.confirmRevoke', { username: member.username, name: space.name }))
    )
      return;
    setBusy(true);
    setError('');
    try {
      const endpoint = '/members/' + encodeURIComponent(member.id);
      await api(
        path + endpoint,
        !role
          ? { method: 'DELETE' }
          : {
              method: 'PUT',
              body: JSON.stringify({ role }),
            },
      );
      refresh();
      onChanged();
      window.dispatchEvent(new Event('wildstring:libraries-updated'));
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <section className="sharing-stack">
      {error && <p role="alert">{error}</p>}
      {feedback}
      {data?.members.map((member) => {
        const editable = owner || member.role === 'viewer' || member.role === 'contributor';
        return (
          <div className="sharing-line sharing-row" key={member.id}>
            <strong>{member.username}</strong>
            {!editable ? (
              <span>{t('sharing.' + member.role)}</span>
            ) : !member.role ? (
              <button disabled={busy || loading} onClick={() => void update(member, 'viewer')}>
                {t('sharing.addMember')}
              </button>
            ) : (
              <div className="sharing-line">
                <select
                  disabled={busy || loading}
                  aria-label={t('sharing.memberRole', { name: member.username })}
                  value={member.role}
                  onChange={(event) => void update(member, event.target.value)}
                >
                  {(owner ? roles : roles.slice(0, 2)).map((role) => (
                    <option key={role} value={role}>
                      {t('sharing.' + role)}
                    </option>
                  ))}
                </select>
                {owner && (
                  <button disabled={busy || loading} onClick={() => void update(member, '')}>
                    {t('sharing.revoke')}
                  </button>
                )}
              </div>
            )}
          </div>
        );
      })}
    </section>
  );
}

export function SpaceAccess({ spaces, onChanged }: { spaces: Space[]; onChanged: () => void }) {
  const { t } = useTranslation();
  return (
    <section className="management-card sharing-stack">
      <h3>{t('sharing.member')}</h3>
      {spaces.map((space) => (
        <SpaceRow key={spacePath(space)} space={space} onChanged={onChanged} />
      ))}
    </section>
  );
}

function SpaceRow({
  space,
  storage,
  onChanged,
}: {
  space: ManagedSpace;
  storage?: Storage;
  onChanged: () => void;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const drive = space.storage_backend === 'gdrive';
  const hardlink = space.storage_mode === 'hardlink';
  const supported = space.kind === 'podcast' || (!drive && !hardlink);
  async function setConfirmation() {
    setBusy(true);
    setError('');
    try {
      await api(spacePath(space) + '/settings', {
        method: 'PUT',
        body: JSON.stringify({ require_confirmation: !space.require_confirmation }),
      });
      onChanged();
      window.dispatchEvent(new Event('wildstring:libraries-updated'));
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }
  async function remove() {
    if (
      !window.confirm(
        t(
          space.kind === 'music'
            ? 'musicLibraries.confirmDeleteLibrary'
            : space.kind === 'podcast'
              ? 'sharing.confirmDeletePodcast'
              : 'bookshelf.confirmDeleteLibrary',
          { name: space.name },
        ),
      )
    )
      return;
    setError('');
    setBusy(true);
    try {
      await api(
        (space.kind === 'music'
          ? '/libraries/'
          : space.kind === 'podcast'
            ? '/podcast-libraries/'
            : '/book-libraries/') + encodeURIComponent(space.id),
        { method: 'DELETE' },
      );
      window.dispatchEvent(new Event('wildstring:libraries-updated'));
      onChanged();
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }
  const toggle = (
    <button type="button" aria-expanded={open} onClick={() => setOpen(!open)}>
      {t('sharing.member')}
    </button>
  );
  return (
    <section className="sharing-stack storage-space" aria-label={space.name}>
      <div className="sharing-line sharing-row">
        <div>
          <strong>{space.name}</strong>
          <p className="muted tnum">
            {t('sharing.' + space.kind)} ·{' '}
            {t(drive ? 'sharing.drive' : hardlink ? 'sharing.hardlink' : 'sharing.local')}
            {space.role && !space.displayed && ' · ' + t('sharing.hiddenHere')}
            {!storage && space.require_confirmation && ' · ' + t('sharing.approvalRequired')}
            {storage &&
              ' · ' +
                t('sharing.memberCount', { count: storage.member_count }) +
                ' · ' +
                formatBytes(storage.size_bytes)}
          </p>
        </div>
        {storage ? (
          <RowMenu
            className="sharing-line"
            label={space.name}
            disabled={busy}
            actions={[
              {
                icon: 'remove',
                danger: true,
                label: t(
                  space.kind === 'music'
                    ? 'musicLibraries.deleteLibrary'
                    : space.kind === 'book'
                      ? 'bookshelf.deleteLibrary'
                      : 'sharing.deletePodcast',
                ),
                run: () => void remove(),
              },
            ]}
          >
            {toggle}
          </RowMenu>
        ) : (
          toggle
        )}
      </div>
      {storage && (
        <div className="storage-confirm">
          <label className="sharing-line">
            <input
              type="checkbox"
              disabled={busy || !supported}
              checked={supported && space.require_confirmation}
              onChange={() => void setConfirmation()}
            />
            {t('sharing.confirmation')}
          </label>
          {!supported && (
            <p className="muted">{t(drive ? 'sharing.driveReason' : 'sharing.linkReason')}</p>
          )}
        </div>
      )}
      {error && <p role="alert">{error}</p>}
      {open && <Members space={space} owner={!!storage} onChanged={onChanged} />}
    </section>
  );
}

function CreatePodcastLibrary({ onChanged }: { onChanged: () => void }) {
  const { t } = useTranslation();
  const [name, setName] = useState('');
  const [manager, setManager] = useState('');
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  async function create() {
    setBusy(true);
    setError('');
    try {
      await api('/podcast-libraries', {
        method: 'POST',
        body: JSON.stringify({ name: name.trim(), initial_member_id: manager }),
      });
      onChanged();
      window.dispatchEvent(new Event('wildstring:libraries-updated'));
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <form
      className="sharing-line podcast-library-create"
      onSubmit={(e) => {
        e.preventDefault();
        void create();
      }}
    >
      <label>
        {t('sharing.podcastName')}
        <input
          required
          maxLength={200}
          disabled={busy}
          value={name}
          onChange={(event) => setName(event.target.value)}
        />
      </label>
      <InitialMember value={manager} onChange={setManager} disabled={busy} />
      <button className="primary" disabled={busy || !name.trim()}>
        {t('sharing.createPodcast')}
      </button>
      {error && <p role="alert">{error}</p>}
    </form>
  );
}

export function SharingAccess() {
  const { t } = useTranslation();
  const [creating, setCreating] = useState(false);
  const { data, refresh, feedback } = useSharingResource<{ spaces: Storage[] }>('/sharing/storage');
  return (
    <section className="management-card sharing-stack">
      <div className="sharing-line sharing-row">
        <h2>{t('sharing.access')}</h2>
        <button aria-expanded={creating} onClick={() => setCreating(!creating)}>
          {t(creating ? 'common.cancel' : 'sharing.createPodcast')}
        </button>
      </div>
      {creating && (
        <CreatePodcastLibrary
          onChanged={() => {
            setCreating(false);
            refresh();
          }}
        />
      )}
      {feedback}
      {data?.spaces.length === 0 && <p className="muted">{t('sharing.noSpaces')}</p>}
      {data?.spaces.map((space) => (
        <SpaceRow key={spacePath(space)} space={space} storage={space} onChanged={refresh} />
      ))}
    </section>
  );
}
