import { useState } from 'react';
import { ArtworkPlaceholder } from './ui/presentation';

export function PodcastCover({
  src,
  title,
  name,
  onError,
  onLoad,
}: {
  src?: string;
  title?: string;
  name?: string;
  onError?: () => void;
  onLoad?: () => void;
}) {
  const [image, setImage] = useState<{ src: string; loaded: boolean }>();
  const loaded = image?.src === src ? image?.loaded : undefined;
  const placeholder = <ArtworkPlaceholder kind="podcast" title={title || name} />;
  if (!src?.startsWith('/api/v1/podcasts/') || loaded === false) {
    return title ? <span className="podcast-search-artwork">{placeholder}</span> : placeholder;
  }
  return (
    <>
      {onError && !loaded && placeholder}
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
