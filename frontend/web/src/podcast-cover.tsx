import { useState } from 'react';
import { Icon } from './icons';

export function PodcastCover({
  src,
  title,
  onError,
  onLoad,
}: {
  src?: string;
  title?: string;
  onError?: () => void;
  onLoad?: () => void;
}) {
  const [image, setImage] = useState<{ src: string; loaded: boolean }>();
  const loaded = image?.src === src ? image?.loaded : undefined;
  if (!src?.startsWith('/api/v1/podcasts/') || loaded === false) {
    return title ? (
      <span className="podcast-search-artwork placeholder" aria-hidden="true">
        {title.slice(0, 1)}
      </span>
    ) : (
      <Icon name="podcast" />
    );
  }
  return (
    <>
      {onError && !loaded && <Icon name="podcast" />}
      <img
        className={title ? 'podcast-search-artwork' : undefined}
        src={src}
        alt=""
        loading="lazy"
        decoding="async"
        onLoad={() => {
          setImage({ src, loaded: true });
          onLoad?.();
        }}
        onError={onError ?? (() => setImage({ src, loaded: false }))}
      />
    </>
  );
}
