import { useState, type ComponentProps, type ReactNode } from 'react';
import { Select } from './controls';
import { Tabs } from './feedback';
import './presentation.css';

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

export function DetailHeroShell({
  cover,
  title,
  action,
  children,
  className = '',
  ...props
}: HeadingProps & { cover?: ReactNode }) {
  return (
    <header {...props} className={`ws-detail-hero ${className}`}>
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

type ArtworkProps = ComponentProps<'span'> & {
  kind?: 'favorite' | 'music' | 'podcast' | 'book';
  author?: string;
};

const pigments = ['slate', 'forest', 'walnut', 'indigo', 'olive', 'oak'];
export function ArtworkPlaceholder({
  kind = 'music',
  title = '',
  author,
  className = '',
  children,
  ...rest
}: ArtworkProps) {
  let seed = 0;
  for (const c of title) seed = (seed * 31 + c.charCodeAt(0)) >>> 0;
  const wave = kind === 'podcast' || (kind === 'music' && seed % 3 === 1);
  return (
    <span
      {...rest}
      aria-hidden="true"
      className={`ws-art ws-art-${kind} ${className}`}
      data-ink={pigments[seed % pigments.length]}
    >
      {kind === 'book' ? (
        <>
          <span className="ws-book-title">{title}</span>
          <svg
            className="ws-book-etch"
            viewBox="0 0 100 46"
            fill="none"
            stroke="currentColor"
            strokeWidth=".5"
          >
            <circle cx={25 + (seed % 48)} cy="14" r="8" />
            {Array.from({ length: 9 }, (_, i) => (
              <path
                key={i}
                d={`M-4 ${24 + i * 2} Q25 ${6 + i * 4} 51 ${24 + i * 2} T104 ${24 + i * 2}`}
              />
            ))}
          </svg>
          <span className="ws-book-author">{author}</span>
        </>
      ) : (
        <svg viewBox="0 0 100 100" fill="none" stroke="currentColor">
          {kind === 'favorite' ? (
            <path
              d="M50 72 30 53C11 33 36 17 50 35 64 17 89 33 70 53Z"
              strokeWidth="4.2"
              strokeLinejoin="round"
            />
          ) : wave ? (
            <g strokeLinecap="round" strokeWidth="2.4">
              {Array.from({ length: 17 }, (_, i) => {
                const delta =
                  4 +
                  Math.sin((i * Math.PI) / 16) * (8 + Math.sin(1.15 * i + (seed % 12)) * 10 + 8);
                return <path key={i} d={`M${18 + i * 4} ${50 - delta}v${delta * 2}`} />;
              })}
            </g>
          ) : (
            <g transform={`rotate(${(seed % 44) - 22} 50 50)`}>
              <circle cx="56" cy="52" r="41" fill="var(--art-ink)" strokeOpacity=".15" />
              {[37, 34, 31, 28, 25, 22, 19].map((r) => (
                <circle key={r} cx="56" cy="52" r={r} strokeWidth=".45" strokeOpacity=".25" />
              ))}
              <circle cx="56" cy="52" r="14" fill="var(--dawn-horizon)" stroke="none" />
              <circle cx="56" cy="52" r="3" fill="var(--art-ink)" stroke="none" />
              <path d="M8 78V19H30M13 14H24" strokeWidth="1.35" strokeOpacity=".7" />
            </g>
          )}
        </svg>
      )}
      {children}
    </span>
  );
}

export function BookCoverCard({
  src,
  title,
  author,
  progress,
  badge,
  className = '',
}: {
  src?: string | null;
  title: string;
  author?: string;
  progress?: number;
  badge?: ReactNode;
  className?: string;
}) {
  const [failed, setFailed] = useState<string>();
  return (
    <span className={`ws-book-cover ${className}`} aria-hidden="true">
      {src && src !== failed ? (
        <img alt="" src={src} loading="lazy" onError={() => setFailed(src)} />
      ) : (
        <ArtworkPlaceholder kind="book" title={title} author={author} />
      )}
      {badge && <span className="ws-book-badge">{badge}</span>}
      {progress != null && (
        <span className="ws-book-progress">
          <span style={{ width: `${Math.max(0, Math.min(1, progress)) * 100}%` }} />
        </span>
      )}
    </span>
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
