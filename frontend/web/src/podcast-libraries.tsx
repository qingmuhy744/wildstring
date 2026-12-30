import { FilterPill } from './ui/presentation';
import { api } from './api';
import i18n from './i18n';
import type { Role, Space } from './sharing';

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
        <FilterPill
          aria-label={label}
          value={selected}
          onValueChange={change}
          items={[
            ...(all ? [{ value: '', label: all }] : []),
            ...libraries.map((item) => ({ value: item.id, label: item.name })),
          ]}
        />
      )}
    </label>
  );
}

export function editableLibrary(libraries: PodcastLibrary[], managerOnly = false) {
  return (
    libraries.find((library) => library.role === 'manager') ??
    (managerOnly ? undefined : libraries.find((library) => library.role === 'editor'))
  );
}
