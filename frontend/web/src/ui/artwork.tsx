import { Progress } from './feedback';
import { useRef, useState, type ReactNode } from 'react';

const tones = ['clay', 'rose', 'moss', 'slate', 'sand', 'caramel'] as const;

// Match Kotlin String.hashCode().toUInt(), including UTF-16 surrogate pairs.
export function artworkTone(id: string) {
  let hash = 0;
  for (let i = 0; i < id.length; i++) hash = (hash * 31 + id.charCodeAt(i)) >>> 0;
  return tones[hash % tones.length];
}

const glyphs = {
  favorite: (
    <path d="M19 14c1.5-1.5 3-3.2 3-5.5A5.5 5.5 0 0 0 16.5 3c-1.8 0-3 .5-4.5 2-1.5-1.5-2.7-2-4.5-2A5.5 5.5 0 0 0 2 8.5c0 2.3 1.5 4 3 5.5l7 7Z" />
  ),
  music: (
    <>
      <circle cx="12" cy="12" r="9" />
      <circle cx="12" cy="12" r="2.6" />
    </>
  ),
  playlist: <path d="M4 7h16M4 12h11M4 17h7" />,
  podcast: (
    <>
      <circle cx="12" cy="11" r="2" />
      <path d="M7.5 16a7 7 0 0 1 0-10M16.5 6a7 7 0 0 1 0 10M12 13v7" />
    </>
  ),
  book: (
    <path d="M4 5a2 2 0 0 1 2-2h6v18H6a2 2 0 0 1-2-2ZM20 5a2 2 0 0 0-2-2h-6v18h6a2 2 0 0 0 2-2Z" />
  ),
  audiobook: (
    <>
      <path d="M4 14v-2a8 8 0 0 1 16 0v2" />
      <rect x="3" y="13" width="4" height="7" rx="2" />
      <rect x="17" y="13" width="4" height="7" rx="2" />
    </>
  ),
};

export type ArtworkKind = keyof typeof glyphs;

function ArtworkGlyph({ kind }: { kind: ArtworkKind }) {
  return (
    <svg
      viewBox="0 0 24 24"
      fill="none"
      stroke="currentColor"
      strokeWidth="1.7"
      strokeLinecap="round"
      strokeLinejoin="round"
    >
      {glyphs[kind]}
    </svg>
  );
}

type ArtworkProps = {
  entityId: string;
  kind?: ArtworkKind;
  src?: string | null;
  loading?: 'eager' | 'lazy';
  onImage?: (image: HTMLImageElement) => void;
  onError?: () => void;
  portrait?: boolean;
  crossfade?: boolean;
};

// By the load event every image is complete. Only uncached list items fade in.
function markUncached(image: HTMLImageElement | null) {
  if (image)
    queueMicrotask(() => {
      if (!image.complete) image.dataset.uncached = '';
    });
}

export function Artwork({
  kind = 'music',
  entityId,
  src,
  loading = 'lazy',
  onImage,
  onError,
  portrait,
  crossfade,
}: ArtworkProps) {
  const [image, setImage] = useState<{ src: string; layout: 'loaded' | 'square' | 'failed' }>();
  const layout = image?.src === src ? image?.layout : undefined;
  const previous =
    crossfade && src && image?.layout === 'loaded' && image.src !== src ? image.src : undefined;
  const placeholder = !previous && (!layout || layout === 'failed');
  const sources = src && layout !== 'failed' ? (previous ? [previous, src] : [src]) : [];
  const aura = useRef<HTMLCanvasElement>(null);
  function fail(url: string) {
    setImage({ src: url, layout: 'failed' });
    onError?.();
  }
  return (
    <span
      className={`ws-art ws-art-${placeholder ? kind : previous ? 'changing' : layout}`}
      aria-hidden="true"
      data-ink={placeholder ? (kind === 'favorite' ? 'clay' : artworkTone(entityId)) : undefined}
    >
      {placeholder && <ArtworkGlyph kind={kind} />}
      {portrait && kind === 'audiobook' && sources.length > 0 && (
        <canvas width="32" height="48" ref={aura} />
      )}
      {sources.map((url) => (
        <img
          key={url}
          src={url}
          ref={crossfade ? undefined : markUncached}
          alt=""
          loading={loading}
          decoding="async"
          onLoad={async ({ currentTarget: image }) => {
            if (crossfade) {
              try {
                await image.decode();
              } catch {
                if (image.isConnected) fail(url);
                return;
              }
              if (!image.isConnected) return;
              if (previous && !matchMedia('(prefers-reduced-motion: reduce)').matches) {
                image.dataset.reveal = '';
              } else {
                setImage({ src: url, layout: 'loaded' });
                onImage?.(image);
              }
              return;
            }
            const ratio = image.naturalWidth / image.naturalHeight;
            const square = !!aura.current && ratio >= 0.9 && ratio <= 1.1;
            if (square) {
              // Use the already-decoded image. No additional request or full-size blur.
              const context = aura.current?.getContext('2d');
              if (context) {
                context.filter = 'blur(5px)';
                context.drawImage(image, -16, -8, 64, 64);
              }
            }
            setImage({ src: url, layout: square ? 'square' : 'loaded' });
            onImage?.(image);
          }}
          onAnimationEnd={({ currentTarget }) => {
            setImage({ src: url, layout: 'loaded' });
            onImage?.(currentTarget);
          }}
          onError={() => fail(url)}
        />
      ))}
      {layout === 'square' && (
        <span className="ws-book-badge">
          <ArtworkGlyph kind="audiobook" />
        </span>
      )}
    </span>
  );
}

export function BookCoverCard({
  src,
  entityId,
  audiobook,
  progress,
  badge,
  className = '',
}: Pick<ArtworkProps, 'src' | 'entityId'> & {
  audiobook: boolean;
  progress?: number;
  badge?: ReactNode;
  className?: string;
}) {
  return (
    <span className={`ws-book-cover ${className}`} aria-hidden="true">
      <Artwork portrait src={src} entityId={entityId} kind={audiobook ? 'audiobook' : 'book'} />
      {badge && <span className="ws-book-badge">{badge}</span>}
      {progress != null && <Progress value={progress} max={1} />}
    </span>
  );
}
