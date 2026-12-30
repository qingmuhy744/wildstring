import type { ComponentProps, ReactNode } from 'react';
import { Select } from './controls';
import { artworkTone } from './artwork';
import { Tabs } from './feedback';
import './presentation.css';

export { Artwork, BookCoverCard } from './artwork';

export function AmbientGlow() {
  return <span className="ws-glow" aria-hidden="true" />;
}

type HeadingProps = Omit<ComponentProps<'header'>, 'title'> & {
  title?: ReactNode;
  action?: ReactNode;
};

export function PageHeader({
  title,
  action,
  search,
  className = '',
  children,
  ...rest
}: HeadingProps & { search?: ReactNode }) {
  return (
    <header {...rest} className={`ws-page-header ${className}`}>
      {title != null && <h1>{title}</h1>}
      {children}
      {(search || action) && (
        <div className="ws-page-tools">
          {search}
          {action}
        </div>
      )}
    </header>
  );
}

export function SectionHeader({
  title,
  count,
  action,
  className = '',
  children,
  ...rest
}: HeadingProps & { count?: ReactNode }) {
  return (
    <header {...rest} className={`ws-section-heading ${className}`}>
      <h2>{title}</h2>
      {count != null && <span className="ws-count">{count}</span>}
      {children}
      {action}
    </header>
  );
}

export function SegmentedControl<T extends string>({
  className = '',
  ...props
}: ComponentProps<typeof Tabs<T>>) {
  return <Tabs {...props} className={`ws-segmented ${className}`} />;
}

export function FilterPill({ className = '', ...props }: ComponentProps<typeof Select>) {
  return <Select {...props} className={`ws-filter-pill ${className}`} />;
}

export function ControlStrip({
  filters,
  children,
  className = '',
  ...props
}: ComponentProps<'div'> & { filters?: ReactNode }) {
  return (
    <div {...props} className={`ws-control-strip ${className}`}>
      {children}
      {filters && <div className="ws-filters">{filters}</div>}
    </div>
  );
}

export function BrowseShell({
  header,
  controls,
  className = '',
  children,
  ...props
}: ComponentProps<'section'> & { header?: ReactNode; controls?: ReactNode }) {
  return (
    <section {...props} className={`ws-browse ${className}`}>
      <AmbientGlow />
      {header}
      {controls}
      {children}
    </section>
  );
}

export function TwoPaneSplitShell({
  sidebar,
  compact = false,
  children,
  className = '',
  ...props
}: ComponentProps<'div'> & { sidebar: ReactNode; compact?: boolean }) {
  return (
    <div {...props} className={`ws-split ${className}`} data-compact={compact || undefined}>
      {sidebar && <div className="ws-split-side">{sidebar}</div>}
      <div className="ws-split-body">{children}</div>
    </div>
  );
}

// Only detail headers sample a small thumbnail. Quantize to three bits per
// channel, then mute the most frequent color before tinting the surface.
function heroColor(image: HTMLImageElement) {
  const canvas = document.createElement('canvas');
  canvas.width = canvas.height = 12;
  const context = canvas.getContext('2d');
  if (!context) return '';
  context.drawImage(image, 0, 0, 12, 12);
  const { data } = context.getImageData(0, 0, 12, 12);
  const counts = new Uint8Array(512);
  let most = 0,
    offset = -1;
  for (let i = 0; i < data.length; i += 4) {
    if (data[i + 3] < 128) continue;
    const key = (data[i] >> 5) * 64 + (data[i + 1] >> 5) * 8 + (data[i + 2] >> 5);
    if (++counts[key] > most) {
      most = counts[key];
      offset = i;
    }
  }
  if (offset < 0) return '';
  const [r, g, b] = data.slice(offset, offset + 3);
  const gray = Math.max(0.3 * 255, Math.min(0.7 * 255, 0.3 * r + 0.59 * g + 0.11 * b));
  return 'rgb(' + [r, g, b].map((c) => Math.round((c + gray) / 2)).join(' ') + ')';
}

export function DetailHeroShell({
  artworkId,
  cover,
  title,
  action,
  children,
  className = '',
  ...props
}: HeadingProps & { artworkId: string; cover?: ReactNode }) {
  return (
    <header
      {...props}
      className={`ws-detail-hero ${className}`}
      data-ink={artworkTone(artworkId)}
      onLoadCapture={({ target, currentTarget }) => {
        if (target instanceof HTMLImageElement && target.matches('.ws-art > img')) {
          currentTarget.style.setProperty('--hero-color', heroColor(target));
        }
      }}
    >
      <AmbientGlow />
      {cover}
      {title != null ? (
        <div className="ws-hero-copy">
          <h1>{title}</h1>
          {children}
          {action}
        </div>
      ) : (
        <>
          {children}
          {action}
        </>
      )}
    </header>
  );
}

export function MediaCard({
  artwork,
  children,
  className = '',
  ...props
}: ComponentProps<'article'> & { artwork?: ReactNode }) {
  return (
    <article {...props} className={`ws-media-card ${className}`}>
      {artwork && <div className="ws-media-art">{artwork}</div>}
      {children}
    </article>
  );
}

export function ProfileFootprintCard({
  avatar,
  name,
  items,
}: {
  avatar: ReactNode;
  name: ReactNode;
  items: readonly { label: string; value: ReactNode; onClick: () => void }[];
}) {
  return (
    <section className="ws-footprint">
      <div>
        {avatar}
        <strong>{name}</strong>
      </div>
      <div className="ws-footprint-items">
        {items.map(({ value, label, onClick }) => (
          <button key={label} type="button" onClick={onClick}>
            <strong>{value}</strong>
            <span>{label}</span>
          </button>
        ))}
      </div>
    </section>
  );
}
