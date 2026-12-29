import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { api } from './api';
import i18n from './i18n';
import { useSharingResource, type Role, type Space } from './sharing';

export type PodcastLibrary = Pick<Space, 'id' | 'name'> & { role: Role | '' };

export function libraryQuery(id: string) {
  return '?library_id=' + encodeURIComponent(id);
}

export async function syncPodcastLibrary(id: string) {
  const result = await api<{ refreshed_count: number; failed_count: number }>(
    '/podcasts/refresh-all' + libraryQuery(id),
    { method: 'POST' },
  );
  return {
    failed: result.failed_count > 0,
    message: i18n.t(
      result.failed_count
        ? 'podcastProgrammesAdmin.refreshPartial'
        : 'podcastProgrammesAdmin.refreshAllNotice',
      { count: result.refreshed_count, failed: result.failed_count },
    ),
  };
}

export function PodcastLibraryPicker({
  libraries,
  selected,
  change,
  all,
  label,
}: {
  libraries: Pick<Space, 'id' | 'name'>[];
  selected: string;
  change: (value: string) => void;
  all?: string;
  label: string;
}) {
  return (
    <label className="podcast-library-picker">
      {label}
      {!all && libraries.length === 1 ? (
        <strong title={libraries[0].name}>{libraries[0].name}</strong>
      ) : (
        <select value={selected} onChange={(event) => change(event.target.value)}>
          {all && <option value="">{all}</option>}
          {libraries.map((item) => (
            <option value={item.id} key={item.id}>
              {item.name}
            </option>
          ))}
        </select>
      )}
    </label>
  );
}

export function PodcastAdminScope({
  owner,
  children,
}: {
  owner: boolean;
  children: (library?: PodcastLibrary) => ReactNode;
}) {
  const { t } = useTranslation();
  const { data, feedback } = useSharingResource<{
    spaces: (PodcastLibrary & { kind: Space['kind'] })[];
  }>(owner ? '/sharing/storage' : '/sharing');
  const [chosen, choose] = useState('');
  const libraries =
    data?.spaces.filter((item) => item.kind === 'podcast' && (owner || item.role === 'manager')) ??
    [];
  const selected =
    libraries.find((item) => item.id === chosen) ?? (owner ? undefined : libraries[0]);
  return (
    <>
      {feedback}
      {libraries.length > 0 && (
        <PodcastLibraryPicker
          label={t('podcasts.library')}
          libraries={libraries}
          all={owner ? t('podcasts.allLibraries') : undefined}
          selected={selected?.id ?? ''}
          change={choose}
        />
      )}
      {selected || owner
        ? children(selected)
        : data && <p role="alert">{t('podcasts.accessDenied')}</p>}
    </>
  );
}

export function editableLibrary(libraries: PodcastLibrary[], managerOnly = false) {
  return (
    libraries.find((library) => library.role === 'manager') ??
    (managerOnly ? undefined : libraries.find((library) => library.role === 'editor'))
  );
}
