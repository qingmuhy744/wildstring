import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { useTranslation } from 'react-i18next';
import { api, ApiError, time } from './api';
import { DialogCloseButton } from './dialog-close';
import { openModalDialog } from './modal-dialog';
import { PodcastPeople } from './podcast-people';

type Point = { episode_id: string; episode_title: string; speaker_id: string; name: string };
type Directory = {
  people: (Point & { person_id: string; episodes: number; samples: number })[];
  automatic: (Point & { score: number })[];
};
type Discovery = {
  pending: (Point & {
    clip: { start: number };
    candidate: string;
    score: number;
    ambiguous: boolean;
  })[];
  recurring: (Point & { clip: { start: number }; episodes: number })[];
};
type Section = keyof Directory | keyof Discovery;

export function ShowPeople({
  podcastId,
  title,
  onClose,
}: {
  podcastId: string;
  title: string;
  onClose: () => void;
}) {
  const { t } = useTranslation();
  const dialog = useRef<HTMLDialogElement>(null);
  const body = useRef<HTMLDivElement>(null);
  const [directory, setDirectory] = useState<Directory>();
  const [discovery, setDiscovery] = useState<Discovery>();
  const [section, setSection] = useState<Section>('people');
  const [error, setError] = useState('');
  const [limit, setLimit] = useState(30);
  const [target, setTarget] = useState<Point & { person_id?: string }>();
  const dirty = useRef(false);
  const endpoint = '/podcasts/' + encodeURIComponent(podcastId) + '/people';
  const discover = section === 'pending' || section === 'recurring';
  const rows = discover ? discovery?.[section] : directory?.[section];

  useLayoutEffect(() => openModalDialog(dialog.current), []);
  useEffect(() => {
    if (rows || error) return;
    const controller = new AbortController();
    const signal = controller.signal;
    const request = discover
      ? api<Discovery>(endpoint + '/discovery', { signal }).then(setDiscovery)
      : api<Directory>(endpoint, { signal }).then(setDirectory);
    request.catch((reason) => {
      if (signal.aborted) return;
      if (reason instanceof ApiError && reason.status === 403) {
        setDirectory(undefined);
        setDiscovery(undefined);
        setError('denied');
      } else setError('failed');
    });
    return () => controller.abort();
  }, [endpoint, discover, rows, error]);

  return createPortal(
    <dialog
      ref={dialog}
      className="modal-dialog scroll-dialog people-dialog show-people"
      aria-labelledby="show-people-title"
      onCancel={(e) => {
        e.preventDefault();
        e.stopPropagation();
        onClose();
      }}
    >
      <header className="scroll-dialog-header">
        <div className="editor-heading">
          <h2 id="show-people-title">{t('podcastPeople.directory')}</h2>
          <DialogCloseButton aria-label={t('common.close')} onClick={onClose} />
        </div>
        <p className="muted">{title}</p>
        <div className="show-people-filters" role="group" aria-label={t('podcastPeople.directory')}>
          {(['people', 'pending', 'recurring', 'automatic'] as const).map((key) => {
            const count =
              key === 'people' || key === 'automatic'
                ? directory?.[key].length
                : discovery?.[key].length;
            return (
              <button
                type="button"
                key={key}
                aria-pressed={key === section}
                onClick={() => {
                  if (section === key) return;
                  setSection(key);
                  setLimit(30);
                  setError('');
                  body.current?.scrollTo(0, 0);
                }}
              >
                {t('podcastPeople.' + key)}
                {count != null && <span>{count}</span>}
              </button>
            );
          })}
        </div>
      </header>
      <div ref={body} className="scroll-dialog-body">
        {error ? (
          <div role="alert">
            {t('podcastPeople.' + error)}
            {error !== 'denied' && (
              <button
                type="button"
                onClick={() => {
                  setError('');
                }}
              >
                {t('podcastPeople.reload')}
              </button>
            )}
          </div>
        ) : !rows ? (
          <p role="status" className="muted">
            {t(discover ? 'podcastPeople.scanning' : 'podcastPeople.loading')}
          </p>
        ) : rows.length === 0 ? (
          <p role="status" className="muted">
            {t('podcastPeople.emptySection.' + section)}
          </p>
        ) : (
          <>
            {rows
              .slice(0, limit)
              .map(
                (row: Directory[keyof Directory][number] | Discovery[keyof Discovery][number]) => {
                  const person = 'person_id' in row;
                  const recurring = !person && 'episodes' in row;
                  const candidate = 'candidate' in row;
                  return (
                    <div
                      className="show-people-item"
                      key={JSON.stringify([row.episode_id, row.speaker_id])}
                    >
                      <div>
                        <strong>
                          {recurring
                            ? t('podcastPeople.recurs', { n: row.episodes })
                            : candidate
                              ? t(
                                  row.ambiguous
                                    ? 'podcastPeople.closeMatch'
                                    : 'podcastPeople.maybe',
                                  {
                                    name: row.candidate,
                                  },
                                )
                              : row.name}
                        </strong>
                        <p className="muted">
                          {person
                            ? t('podcastPeople.counts', { n: row.episodes, samples: row.samples })
                            : row.episode_title}
                          {'clip' in row && ' · ' + time(row.clip.start)}
                        </p>
                      </div>
                      {'score' in row && (
                        <span>
                          {t('podcastPeople.similarity', { score: row.score.toFixed(2) })}
                        </span>
                      )}
                      <button type="button" onClick={() => setTarget(row)}>
                        {t(person ? 'podcastPeople.profile' : 'podcastPeople.inspect')}
                      </button>
                    </div>
                  );
                },
              )}
            {rows.length > limit && (
              <button type="button" onClick={() => setLimit(limit + 30)}>
                {t('podcastPeople.more')}
              </button>
            )}
          </>
        )}
      </div>
      {target && (
        <PodcastPeople
          episodeId={target.episode_id}
          initialSpeaker={target.speaker_id}
          initialProfile={target.person_id}
          createPerson={section === 'recurring'}
          canExtract={false}
          onChange={() => {
            dirty.current = true;
          }}
          onClose={() => {
            setTarget(undefined);
            if (dirty.current) {
              dirty.current = false;
              setDirectory(undefined);
              setDiscovery(undefined);
            }
          }}
        />
      )}
    </dialog>,
    document.body,
  );
}
