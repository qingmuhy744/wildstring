import { useEffect, useRef, useState } from 'react';
import { offlineCover, usingOfflineAccess } from './offline';
import { ArtworkPlaceholder } from './ui/presentation';

const podcastCovers = new Map<string, string>();

export const rememberPodcastCover = (trackId: string, url: string) => {
  if (url) podcastCovers.set(trackId, url);
};

export const coverUrl = (trackId: string, size = 320, source = '') => {
  if (source) return source;
  const custom = podcastCovers.get(trackId);
  if (custom) return custom;
  if (trackId.startsWith('podcast_ep_')) return '';
  return `/api/v1/tracks/${encodeURIComponent(trackId)}/cover?size=${size}`;
};

// Paint once when the visible artwork loads. The tiny canvas is scaled by CSS,
// so scrolling and playback never run a live blur or fetch a second image.
export function useArtworkBackdrop(source?: string) {
  const canvas = useRef<HTMLCanvasElement>(null);
  function paint(image: HTMLImageElement) {
    const context = canvas.current?.getContext('2d');
    if (!context) return;
    context.filter = 'blur(6px)';
    context.drawImage(image, -12, -12, 72, 72);
  }
  return {
    backdrop: (
      <canvas
        key={source}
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

export function Cover({
  trackId,
  title = '',
  size = 96,
  className = '',
  source = '',
  onImage,
}: {
  trackId: string;
  title?: string;
  size?: number;
  className?: string;
  source?: string;
  onImage?: (image: HTMLImageElement) => void;
}) {
  const [revision, setRevision] = useState(0);
  useEffect(() => {
    const changed = () => setRevision((v) => v + 1);
    window.addEventListener('wildstring:artwork-updated', changed);
    return () => window.removeEventListener('wildstring:artwork-updated', changed);
  }, []);
  const [local, setLocal] = useState('');
  const [failed, setFailed] = useState('');
  useEffect(() => {
    if (source) {
      setLocal('');
      return;
    }
    if (failed.startsWith('blob:') || (navigator.onLine && !usingOfflineAccess() && !failed))
      return;
    let live = true;
    let url = '';
    void offlineCover(trackId).then((blob) => {
      if (blob && live) {
        url = URL.createObjectURL(blob);
        setLocal(url);
      }
    });
    return () => {
      live = false;
      if (url) URL.revokeObjectURL(url);
    };
  }, [trackId, failed, source]);
  const url = coverUrl(trackId, size, source);
  const src = source || local || (url && revision ? `${url}&revision=${revision}` : url);
  const hasFailed = !src || failed === src;
  return (
    <span className={`cover ${className}`} aria-hidden="true">
      {hasFailed ? (
        <ArtworkPlaceholder
          kind={trackId.startsWith('podcast_ep_') ? 'podcast' : 'music'}
          title={title}
        />
      ) : (
        <>
          <ArtworkPlaceholder
            kind={trackId.startsWith('podcast_ep_') ? 'podcast' : 'music'}
            title={title}
            style={{ position: 'absolute', inset: 0 }}
          />
          <img
            src={src}
            alt=""
            loading={size >= 768 ? 'eager' : 'lazy'}
            decoding="async"
            onLoad={onImage && ((event) => onImage(event.currentTarget))}
            onError={() => setFailed(src)}
          />
        </>
      )}
    </span>
  );
}
