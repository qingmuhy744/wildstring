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
import { formatBytes } from './music-uploader';

type ManagedSpace = Omit<Space, 'role'> & { role: Role | '' };
type Storage = ManagedSpace & { member_count: number; size_bytes: number; members: string[] };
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
                  <input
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
  async function update(member?: Member, role?: string) {
    if (
      member &&
      !role &&
      !window.confirm(t('sharing.confirmRevoke', { username: member.username, name: space.name }))
    )
      return;
    setBusy(true);
    setError('');
    try {
      const endpoint = member ? '/members/' + encodeURIComponent(member.id) : '/settings';
      await api(
        path + endpoint,
        member && !role
          ? { method: 'DELETE' }
          : {
              method: 'PUT',
              body: JSON.stringify(
                member ? { role } : { require_confirmation: !space.require_confirmation },
              ),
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
      {owner && space.storage_mode !== 'hardlink' && space.storage_backend !== 'gdrive' && (
        <label className="sharing-line">
          <input
            type="checkbox"
            disabled={busy || loading}
            checked={space.require_confirmation}
            onChange={() => void update()}
          />
          {t('sharing.confirmation')}
        </label>
      )}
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
  async function remove() {
    if (
      !window.confirm(
        t(
          space.kind === 'music'
            ? 'musicLibraries.confirmDeleteLibrary'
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
        (space.kind === 'music' ? '/libraries/' : '/book-libraries/') +
          encodeURIComponent(space.id),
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
  return (
    <section className="sharing-stack storage-space" aria-label={space.name}>
      <div className="sharing-line sharing-row">
        <div>
          <strong>{space.name}</strong>
          <p className="muted tnum">
            {t('sharing.' + space.kind)}
            {storage &&
              ' · ' +
                t('sharing.memberCount', { count: storage.member_count }) +
                ' · ' +
                formatBytes(storage.size_bytes)}
          </p>
          {!!storage?.members.length && <p className="muted">{storage.members.join(' · ')}</p>}
        </div>
        <button aria-expanded={open} onClick={() => setOpen(!open)}>
          {t('sharing.member')}
        </button>
      </div>
      {open && <Members space={space} owner={!!storage} onChanged={onChanged} />}
      {storage && space.kind !== 'podcast' && open && (
        <div className="sharing-line">
          <button className="danger" disabled={busy} onClick={() => void remove()}>
            {t(space.kind === 'music' ? 'musicLibraries.deleteLibrary' : 'bookshelf.deleteLibrary')}
          </button>
          {error && <p role="alert">{error}</p>}
        </div>
      )}
    </section>
  );
}

export function SharingAccess() {
  const { t } = useTranslation();
  const { data, refresh, feedback } = useSharingResource<{ spaces: Storage[] }>('/sharing/storage');
  return (
    <section className="management-card sharing-stack">
      <h2>{t('sharing.access')}</h2>
      {feedback}
      {data?.spaces.length === 0 && <p className="muted">{t('sharing.noSpaces')}</p>}
      {data?.spaces.map((space) => (
        <SpaceRow key={spacePath(space)} space={space} storage={space} onChanged={refresh} />
      ))}
    </section>
  );
}
