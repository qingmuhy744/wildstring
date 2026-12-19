import { useState } from 'react';

export interface SourceOption {
  id: string;
  name: string;
  kind?: string;
}

export function useSingleTrackSources(
  sources: SourceOption[],
  options: { disabled?: boolean; className: string; label: string; allLabel: string },
) {
  const [selected, setSelected] = useState<string[] | null>(null);
  const valid = selected?.filter((id) => sources.some((source) => source.id === id));
  const activeSelection = valid?.length && valid.length < sources.length ? valid : null;

  function toggle(id: string) {
    const current = activeSelection ?? [];
    const next = current.includes(id) ? current.filter((item) => item !== id) : [...current, id];
    setSelected(next.length && next.length < sources.length ? next : null);
  }

  const sourceSelector =
    sources.length < 2 ? null : (
      <div className={options.className} role="group" aria-label={options.label}>
        <button
          type="button"
          disabled={options.disabled}
          aria-pressed={activeSelection === null}
          onClick={() => setSelected(null)}
        >
          {options.allLabel}
        </button>
        {sources.map((source) => (
          <button
            key={source.id}
            type="button"
            disabled={options.disabled}
            aria-pressed={activeSelection?.includes(source.id) ?? false}
            onClick={() => toggle(source.id)}
          >
            {source.name}
          </button>
        ))}
      </div>
    );
  return { activeSelection, sourceSelector };
}
