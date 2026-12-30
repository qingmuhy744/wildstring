import { Artwork } from './ui/artwork';

export function PodcastCover({
  src,
  entityId,
  onError,
  onLoad,
}: {
  src?: string;
  entityId: string;
  onError?: () => void;
  onLoad?: () => void;
}) {
  return (
    <Artwork
      key={src}
      kind="podcast"
      entityId={entityId}
      src={src?.startsWith('/api/v1/podcasts/') ? src : undefined}
      onImage={onLoad}
      onError={onError}
    />
  );
}
