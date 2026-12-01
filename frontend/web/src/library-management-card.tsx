import { useId, type ComponentProps } from 'react';
import { RowMenu } from './row-menu';

export function LibraryManagementCard({
  name,
  summary,
  onOpen,
  actions,
  disabled,
}: {
  name: string;
  summary: string[];
  onOpen: () => void;
  actions: ComponentProps<typeof RowMenu>['actions'];
  disabled: boolean;
}) {
  const id = useId();
  return (
    <RowMenu label={name} actions={actions} className="library-management-card" disabled={disabled}>
      <button
        type="button"
        className="library-card-open"
        aria-labelledby={id}
        aria-describedby={`${id}-summary`}
        disabled={disabled}
        onClick={onOpen}
        onContextMenu={(event) => event.currentTarget.focus({ preventScroll: true })}
      >
        <strong id={id}>{name}</strong>
        <span id={`${id}-summary`} className="library-card-summary tnum">
          {summary.map((label, index) => (
            <span key={`${index}:${label}`}>{label}</span>
          ))}
        </span>
      </button>
    </RowMenu>
  );
}
