import { useEffect, useRef, useState } from 'react';
import { musicCoverUrl } from './api';
import { offlineCover, usingOfflineAccess } from './offline';
import { Artwork, type ArtworkKind } from './ui/artwork';

const podcastCovers = new Map<string, string>();

export const rememberPodcastCover = (trackId: string, url: string) => {
  if (url) podcastCovers.set(trackId, url);
};

export const coverUrl = (trackId: string, size = 320, source = '', coverId?: string | null) => {
  if (source) return source;
  const custom = podcastCovers.get(trackId);
  if (custom) return custom;
  if (trackId.startsWith('podcast_ep_')) return '';
  return musicCoverUrl(trackId, coverId, size);
};

// Paint once when the visible artwork loads. The tiny canvas is scaled by CSS,
// so scrolling and playback never run a live blur or fetch a second image.
export function useArtworkBackdrop(source?: string) {
  const canvas = useRef<HTMLCanvasElement>(null);
  function paint(image: HTMLImageElement | null) {
    const context = canvas.current?.getContext('2d');
    if (!context) return;
    context.clearRect(0, 0, 48, 48);
    if (!image) return;
    context.filter = 'blur(6px)';
    context.drawImage(image, -12, -12, 72, 72);
  }
  return {
    backdrop: (
      <canvas
        key={source ? 'cover' : 'empty'}
        ref={canvas}
        width={48}
        height={48}
        className="artwork-backdrop"
        aria-hidden="true"
      />
    ),
    paint,
  };
}

// Native lazy loading can fetch a whole page of compact rows. Observe the
// fixed-size placeholder before assigning an image URL or reading offline data.
const visibility = new WeakMap<Element, (near: boolean) => void>();
let observer: IntersectionObserver | undefined;

export function Cover({
  trackId,
  coverId,
  entityId = trackId,
  kind = trackId.startsWith('podcast_ep_') ? 'podcast' : 'music',
  size = 96,
  className = '',
  source = '',
  crossfade,
  onImage,
}: {
  trackId: string;
  coverId?: string | null;
  entityId?: string;
  kind?: ArtworkKind;
  size?: number;
  className?: string;
  source?: string;
  crossfade?: boolean;
  onImage?: (image: HTMLImageElement | null) => void;
}) {
  const placeholder = useRef<HTMLSpanElement>(null);
  const [visible, setVisible] = useState(false);
  const eager = crossfade || size >= 768;
  const near = eager || visible;
  useEffect(() => {
    if (eager) return;
    const node = placeholder.current!;
    observer ??= new IntersectionObserver(
      (entries) => {
        for (const entry of entries) {
          visibility.get(entry.target)?.(entry.isIntersecting);
        }
      },
      { rootMargin: '120px 0px' },
    );
    visibility.set(node, setVisible);
    observer.observe(node);
    return () => {
      visibility.delete(node);
      observer!.unobserve(node);
    };
  }, [eager]);
  const url = coverUrl(trackId, size, source, coverId);
  const [local, setLocal] = useState('');
  const [failed, setFailed] = useState<string>();
  const offline = !source && (!navigator.onLine || usingOfflineAccess() || failed === url);
  useEffect(() => {
    setLocal('');
    if (!near || !offline) return;
    let live = true;
    let blobUrl = '';
    void offlineCover(trackId).then((blob) => {
      if (blob && live) {
        blobUrl = URL.createObjectURL(blob);
        setLocal(blobUrl);
      }
    });
    return () => {
      live = false;
      if (blobUrl) URL.revokeObjectURL(blobUrl);
    };
  }, [near, trackId, offline, url]);
  const src = near ? local || url : '';
  return (
    <span ref={placeholder} className={`cover ${className}`} aria-hidden="true">
      <Artwork
        entityId={entityId}
        kind={kind}
        src={src}
        loading="eager"
        crossfade={crossfade}
        onImage={onImage}
        onError={() => {
          setFailed(url);
          onImage?.(null);
        }}
      />
    </span>
  );
}
