// The hidden alternative reserves its natural width in the current language.
export function ActionLabel({
  active,
  label,
  alternate,
}: {
  active: boolean;
  label: string;
  alternate: string;
}) {
  return (
    <span className="action-label">
      <span>{active ? alternate : label}</span>
      <span aria-hidden="true" data-reserve={active ? label : alternate} />
    </span>
  );
}
