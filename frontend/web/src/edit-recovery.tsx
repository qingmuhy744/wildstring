import { ControlRow } from './ui/controls';
import { useEffect, useRef, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { api, ApiError, NetworkError } from './api';
import './edit-recovery.css';

export type Recovery<T> = { kind: 'unchecked' } | { kind: 'conflict'; latest: T };
export type Values = Record<string, unknown>;
export type Choices = Record<string, 'mine' | 'server'>;

export function needsRecovery(error: unknown, ...codes: string[]) {
  return (
    error instanceof NetworkError ||
    (error instanceof ApiError && !!error.code && codes.includes(error.code))
  );
}

export function sameValue(left: unknown, right: unknown): boolean {
  if (Array.isArray(left) && Array.isArray(right))
    return left.length === right.length && left.every((value, i) => sameValue(value, right[i]));
  return left === right;
}

export function matchesOverrides(current: Values, desired: Values) {
  return Object.entries(desired).every(
    ([key, value]) => Object.hasOwn(current, key) && sameValue(current[key], value),
  );
}

export async function readTrackOverrides(id: string) {
  try {
    return await api<{ album_id: string; overrides: Values }>(
      `/manage/tracks/${encodeURIComponent(id)}/metadata`,
    );
  } catch (error) {
    if (error instanceof ApiError && error.code === 'track_not_found') return null;
    throw error;
  }
}

export function sameField(base: Values, draft: Values, key: string) {
  return Object.hasOwn(base, key) === Object.hasOwn(draft, key) && sameValue(base[key], draft[key]);
}

export function changedFields(base: Values, draft: Values) {
  return [...new Set([...Object.keys(base), ...Object.keys(draft)])].filter(
    (key) => !sameField(base, draft, key),
  );
}

export function conflictGroups(
  local: string[],
  remote: string[],
  linked: string[][],
  satisfied?: (key: string) => boolean,
) {
  const disputed = remote.filter((key) => !local.includes(key) || !satisfied?.(key));
  const groups = local.map((key) => linked.find((group) => group.includes(key)) ?? [key]);
  return groups.filter(
    (group, index) =>
      group.some((key) => disputed.includes(key)) &&
      groups.findIndex((candidate) => candidate[0] === group[0]) === index,
  );
}

export function trackChanges<
  T extends { track_id: string; title: string; metadata_version: number },
>(base: T[], latest: T[]) {
  const before = new Map(base.map((track) => [track.track_id, track]));
  const after = new Map(latest.map((track) => [track.track_id, track]));
  return {
    retained: latest.filter((track) => before.has(track.track_id)),
    changed: latest.filter((track) => {
      const original = before.get(track.track_id);
      return original && original.metadata_version !== track.metadata_version;
    }),
    added: latest.filter((track) => !before.has(track.track_id)),
    removed: base.filter((track) => !after.has(track.track_id)),
  };
}

export function TrackChanges({ changes }: { changes: ReturnType<typeof trackChanges> }) {
  const { t } = useTranslation();
  return (
    <ul className="edit-recovery-tracks">
      {(['changed', 'removed', 'added'] as const).flatMap((kind) =>
        changes[kind].map((track) => (
          <li key={track.track_id}>
            <strong>{t(`editRecovery.track.${kind}`)}</strong> {track.title}
          </li>
        )),
      )}
    </ul>
  );
}

export function RecoveryPanel({
  message,
  busy,
  onCheck,
  children,
}: {
  message?: string;
  busy: boolean;
  onCheck?: () => void;
  children?: ReactNode;
}) {
  const { t } = useTranslation();
  const panel = useRef<HTMLDivElement>(null);
  useEffect(() => {
    panel.current?.focus({ preventScroll: true });
    panel.current?.scrollIntoView({ block: 'nearest' });
  }, [message, onCheck]);
  return (
    <div className="edit-recovery" aria-busy={busy} ref={panel} tabIndex={-1}>
      <p role="alert">{message ?? t(onCheck ? 'editRecovery.unknown' : 'editRecovery.changed')}</p>
      {onCheck && (
        <button type="button" disabled={busy} onClick={onCheck}>
          {t('editRecovery.check')}
        </button>
      )}
      {children}
    </div>
  );
}

function valueText(value: unknown, empty: string): string {
  if (Array.isArray(value)) return value.map((item) => valueText(item, empty)).join('\n') || empty;
  return value == null || value === '' ? empty : String(value);
}

export function FieldComparison({
  label,
  mine,
  server,
  children,
}: {
  label: string;
  mine: unknown;
  server: unknown;
  children?: ReactNode;
}) {
  const { t } = useTranslation();
  return (
    <div className="edit-recovery-field">
      <strong>{label}</strong>
      <dl>
        <div>
          <dt>{t('editRecovery.mine')}</dt>
          <dd>{valueText(mine, t('editRecovery.empty'))}</dd>
        </div>
        <div>
          <dt>{t('editRecovery.server')}</dt>
          <dd>{valueText(server, t('editRecovery.empty'))}</dd>
        </div>
      </dl>
      {children}
    </div>
  );
}

export function FieldChoices({
  groups,
  label,
  mine,
  server,
  detail,
  busy,
  choices,
  onChoice,
}: {
  groups: string[][];
  label: (key: string) => string;
  mine: (key: string) => unknown;
  server: (key: string) => unknown;
  detail?: (key: string) => ReactNode;
  busy: boolean;
  choices: Choices;
  onChoice: (key: string, choice: Choices[string]) => void;
}) {
  const { t } = useTranslation();
  return groups.map((group) => (
    <div key={group[0]}>
      {group.map((key) => (
        <FieldComparison key={key} label={label(key)} mine={mine(key)} server={server(key)}>
          {detail?.(key)}
        </FieldComparison>
      ))}
      <ControlRow
        size="lg"
        className="edit-recovery-actions"
        role="group"
        aria-label={group.map(label).join(' / ')}
      >
        {(['mine', 'server'] as const).map((choice) => (
          <button
            key={choice}
            type="button"
            disabled={busy}
            aria-pressed={choices[group[0]] === choice}
            onClick={() => onChoice(group[0], choice)}
          >
            {t(`editRecovery.choose.${choice}`, { field: group.map(label).join(' / ') })}
          </button>
        ))}
      </ControlRow>
    </div>
  ));
}
