import { useState } from 'react';
import { Icon } from './icons';

export function PodcastCover({ src, title }: { src?: string; title?: string }) {
  const [failed, setFailed] = useState('');
  if (!src?.startsWith('/api/v1/podcasts/') || failed === src) {
    return title ? (
      <span className="podcast-search-artwork placeholder" aria-hidden="true">
        {title.slice(0, 1)}
      </span>
    ) : (
      <Icon name="podcast" />
    );
  }
  return (
    <img
      className={title ? 'podcast-search-artwork' : undefined}
      src={src}
      alt=""
      loading="lazy"
      decoding="async"
      onError={() => setFailed(src)}
    />
  );
}
