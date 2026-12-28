import { useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from './api';
import { useSharingResource, type Sharing, type SharingMode, type Space } from './sharing';

type Member = {
  id: string;
  username: string;
  member: boolean;
  can_add: boolean;
  can_edit: boolean;
  can_manage: boolean;
  can_review: boolean;
};

export function SharingAccess() {
  const { data, feedback, refresh } = useSharingResource<Sharing>('/sharing');
  return (
    <>
      {feedback}
      {data && (
        <SpaceAccess
          spaces={data.spaces.filter((space) => space.can_configure)}
          onChanged={refresh}
        />
      )}
    </>
  );
}

export function SpaceAccess({ spaces, onChanged }: { spaces: Space[]; onChanged: () => void }) {
  const { t } = useTranslation();
  const [scope, setScope] = useState('');
  const [busy, setBusy] = useState(false);
  const selected = spaces.find((item) => item.kind + '/' + item.id === scope) ?? spaces[0];
  return (
    <section className="management-card sharing-stack" aria-label={t('sharing.access')}>
      <h2>{t('sharing.access')}</h2>
      {selected ? (
        <>
          <label className="sharing-line">
            {t('sharing.scope')}
            <select
              value={selected.kind + '/' + selected.id}
              disabled={busy}
              onChange={(event) => setScope(event.target.value)}
            >
              {spaces.map(({ kind, id, name }) => (
                <option key={kind + '/' + id} value={kind + '/' + id}>
                  {t('sharing.' + kind)} · {name}
                </option>
              ))}
            </select>
          </label>
          <SpaceMembers
            key={selected.kind + '/' + selected.id}
            space={selected}
            busy={busy}
            setBusy={setBusy}
            onChanged={onChanged}
          />
        </>
      ) : (
        <p className="muted">{t('sharing.noSpaces')}</p>
      )}
    </section>
  );
}

function SpaceMembers({
  space,
  busy,
  setBusy,
  onChanged,
}: {
  space: Space;
  busy: boolean;
  setBusy: (busy: boolean) => void;
  onChanged: () => void;
}) {
  const { t } = useTranslation();
  const endpoint = '/sharing/' + space.kind + '/' + encodeURIComponent(space.id);
  const { data, feedback, refresh, loading } = useSharingResource<{ members: Member[] }>(
    endpoint + '/members',
  );
  const [error, setError] = useState('');
  const [saved, setSaved] = useState('');
  const configure = space.can_configure;
  const members = data?.members.filter((user) => configure || user.member);
  async function update(path: string, body: object) {
    setError('');
    setSaved('');
    setBusy(true);
    try {
      await api(endpoint + path, { method: 'PUT', body: JSON.stringify(body) });
      if (path === '/mode') onChanged();
      else refresh();
      setSaved(t('sharing.updated', { name: space.name }));
      window.dispatchEvent(new Event('wildstring:libraries-updated'));
    } catch (cause) {
      setError((cause as Error).message);
    } finally {
      setBusy(false);
    }
  }
  return (
    <>
      {configure && (
        <div>
          <label className="sharing-line">
            {t('sharing.mode')}
            <select
              disabled={busy}
              value={space.mode}
              onChange={(event) => {
                const mode = event.target.value as SharingMode;
                if (
                  window.confirm(
                    t('sharing.changeMode', { name: space.name, mode: t('sharing.' + mode) }),
                  )
                )
                  void update('/mode', { mode });
              }}
            >
              <option value="family">{t('sharing.family')}</option>
              <option value="collaboration">{t('sharing.collaboration')}</option>
            </select>
          </label>
          <p className="muted">{t('sharing.' + space.mode + 'Hint')}</p>
        </div>
      )}
      {feedback}
      {members?.length === 0 && <p className="muted">{t('bookshelf.noMembers')}</p>}
      {members?.map(({ id, username, ...grants }) => (
        <div key={id} className="sharing-line sharing-row" role="group" aria-label={username}>
          <strong>{username}</strong>
          <div className="sharing-line">
            {(['member', 'can_add', 'can_edit', 'can_manage', 'can_review'] as const).map((key) => {
              if (
                (!configure && key !== 'can_add') ||
                (space.kind === 'podcast' && key === 'can_add')
              )
                return null;
              const implied = grants.can_manage && (key === 'can_edit' || key === 'can_add');
              return (
                <label key={key}>
                  <input
                    type="checkbox"
                    checked={implied || grants[key]}
                    disabled={loading || busy || implied || (!grants.member && key !== 'member')}
                    onChange={(event) => {
                      const checked = event.target.checked;
                      if (
                        key === 'member' &&
                        !checked &&
                        !window.confirm(t('sharing.confirmRevoke', { username, name: space.name }))
                      )
                        return;
                      const next = !configure
                        ? { can_add: checked }
                        : key === 'member' && !checked
                          ? {
                              member: false,
                              can_add: false,
                              can_edit: false,
                              can_manage: false,
                              can_review: false,
                            }
                          : {
                              ...grants,
                              ...(space.kind === 'podcast' ? { can_add: true } : {}),
                              [key]: checked,
                            };
                      void update('/members/' + encodeURIComponent(id), next);
                    }}
                  />
                  {t('sharing.' + key)}
                </label>
              );
            })}
          </div>
        </div>
      ))}
      {error ? <p role="alert">{error}</p> : saved && <p role="status">{saved}</p>}
    </>
  );
}
