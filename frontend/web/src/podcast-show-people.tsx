import { useEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { useTranslation } from 'react-i18next';
import { api, ApiError, time, type Track } from './api';
import { readPodcastTrack } from './podcast-remote';
import { Icon } from './icons';
import { Button, ControlRow, Input } from './ui/controls';
import { LoadingPlaceholder, EmptyState } from './ui/feedback';
import { ModalShell } from './ui/overlays';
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
type Person = { name: string; person_id?: string };
const searchByName: Person = { name: '' };
type Speech = {
  episode_id: string;
  podcast_title: string;
  episode_title: string;
  index: number;
  start: number;
  text: string;
};
type Playback = {
  onPlaySegment?: (track: Track, start: number) => void;
  onClose: () => void;
};

function SpeechSearch({ person, onPlaySegment, onClose }: Playback & { person: Person }) {
  const { t } = useTranslation();
  const [name, setName] = useState(person.name);
  const [keyword, setKeyword] = useState('');
  const [offset, setOffset] = useState(0);
  const [page, setPage] = useState<{ items: Speech[]; has_more: boolean }>();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const request = useRef<AbortController | null>(null);

  async function run(start: number, hit?: Speech) {
    request.current?.abort();
    const controller = new AbortController();
    request.current = controller;
    const { signal } = controller;
    setError('');
    setBusy(true);
    try {
      if (hit) {
        const track = await readPodcastTrack(hit.episode_id, signal);
        if (!signal.aborted) {
          onPlaySegment?.(track, hit.start);
          onClose();
        }
        return;
      }
      const params = new URLSearchParams({ q: keyword.trim(), limit: '20', offset: String(start) });
      if (person.person_id && name.trim() === person.name)
        params.set('person_id', person.person_id);
      else params.set('name', name.trim());
      const result = await api<{ items: Speech[]; has_more: boolean }>(
        '/podcasts/people/search?' + params,
        { signal },
      );
      if (!signal.aborted) {
        setOffset(start);
        setPage(result);
      }
    } catch (reason) {
      if (signal.aborted) return;
      const denied = reason instanceof ApiError && [403, 404].includes(reason.status);
      if (denied) setPage(undefined);
      setError(
        denied
          ? 'podcastGlossary.unavailable'
          : hit
            ? 'podcastPeople.playFailed'
            : 'podcastPeople.failed',
      );
    } finally {
      if (!signal.aborted) setBusy(false);
    }
  }
  useEffect(() => {
    if (person.person_id) void run(0);
    return () => request.current?.abort();
  }, []);

  return (
    <>
      <ControlRow
        as="form"
        className="speech-search"
        onSubmit={(event) => {
          event.preventDefault();
          if (name.trim() && !busy) void run(0);
        }}
      >
        <Input
          type="search"
          maxLength={80}
          required
          value={name}
          disabled={busy}
          aria-label={t('podcastPeople.name')}
          placeholder={t('podcastPeople.name')}
          onChange={(event) => {
            setName(event.target.value);
            setPage(undefined);
            setError('');
          }}
        />
        <Input
          type="search"
          maxLength={200}
          value={keyword}
          disabled={busy}
          aria-label={t('podcastGlossary.keyword')}
          placeholder={t('podcastGlossary.keyword')}
          onChange={(event) => {
            setKeyword(event.target.value);
            setPage(undefined);
            setError('');
          }}
        />
        <Button type="submit" disabled={!name.trim()} loading={busy}>
          {t('podcastStage.search')}
        </Button>
      </ControlRow>
      {error && <p role="alert">{t(error)}</p>}
      {busy && !page && <EmptyState state="loading" title={t('podcastPeople.loading')} />}
      {!busy && !error && page?.items.length === 0 && (
        <EmptyState title={t('podcastGlossary.empty')} />
      )}
      {!onPlaySegment && <p className="muted">{t('podcastGlossary.noSeek')}</p>}
      {page?.items.map((hit) => (
        <div key={hit.episode_id + ':' + hit.index} className="show-people-item">
          <div>
            <span className="muted">
              {hit.podcast_title} · {hit.episode_title}
            </span>
            <p>{hit.text}</p>
          </div>
          <Button
            disabled={busy || !onPlaySegment}
            onClick={() => void run(offset, hit)}
            aria-label={t('podcastGlossary.play', {
              episode: hit.episode_title,
              time: time(hit.start),
            })}
          >
            <Icon name="play" /> {time(hit.start)}
          </Button>
        </div>
      ))}
      {page && (offset > 0 || page.has_more) && (
        <ControlRow className="people-actions">
          <Button disabled={busy || !offset} onClick={() => void run(offset - 20)}>
            {t('podcastGlossary.previous')}
          </Button>
          <Button disabled={busy || !page.has_more} onClick={() => void run(offset + 20)}>
            {t('podcastGlossary.next')}
          </Button>
        </ControlRow>
      )}
    </>
  );
}

export function ShowPeople({
  podcastId,
  title,
  canEdit,
  onPlaySegment,
  onClose,
}: Playback & {
  podcastId: string;
  title: string;
  canEdit: boolean;
}) {
  const { t } = useTranslation();
  const body = useRef<HTMLDivElement>(null);
  const [directory, setDirectory] = useState<Directory>();
  const [discovery, setDiscovery] = useState<Discovery>();
  const [section, setSection] = useState<Section>('people');
  const [error, setError] = useState('');
  const [limit, setLimit] = useState(30);
  const [target, setTarget] = useState<Point & { person_id?: string }>();
  const [selected, setSpeech] = useState<Person>();
  const speech = canEdit ? selected : searchByName;
  const dirty = useRef(false);
  const endpoint = '/podcasts/' + encodeURIComponent(podcastId) + '/people';
  const discover = section === 'pending' || section === 'recurring';
  const rows = discover ? discovery?.[section] : directory?.[section];

  useEffect(() => {
    window.addEventListener('wildstring:library-access-changed', onClose);
    return () => window.removeEventListener('wildstring:library-access-changed', onClose);
  }, [onClose]);

  useEffect(() => {
    if (rows || error || speech) return;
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
  }, [endpoint, discover, rows, error, speech]);

  return createPortal(
    <ModalShell
      layout="custom"
      className="modal-dialog scroll-dialog people-dialog show-people"
      aria-labelledby="show-people-title"
      title={t(canEdit ? 'podcastPeople.directory' : 'podcastGlossary.search')}
      titleId="show-people-title"
      onClose={onClose}
    >
      {canEdit && (
        <div className="scroll-dialog-header">
          <p className="muted">{title}</p>
          <div
            className="show-people-filters"
            role="group"
            aria-label={t('podcastPeople.directory')}
          >
            {(['people', 'pending', 'recurring', 'automatic'] as const).map((key) => {
              const count =
                key === 'people' || key === 'automatic'
                  ? directory?.[key].length
                  : discovery?.[key].length;
              return (
                <Button
                  key={key}
                  aria-pressed={!speech && key === section}
                  onClick={() => {
                    if (!speech && section === key) return;
                    setSpeech(undefined);
                    setSection(key);
                    setLimit(30);
                    setError('');
                    body.current?.scrollTo(0, 0);
                  }}
                >
                  {t('podcastPeople.' + key)}
                  {count != null && <span>{count}</span>}
                </Button>
              );
            })}
            <Button
              aria-pressed={!!speech}
              onClick={() => {
                if (!speech) setSpeech(searchByName);
                body.current?.scrollTo(0, 0);
              }}
            >
              {t('podcastGlossary.search')}
            </Button>
          </div>
        </div>
      )}
      <div ref={body} className="scroll-dialog-body">
        {speech ? (
          <SpeechSearch person={speech} onPlaySegment={onPlaySegment} onClose={onClose} />
        ) : error ? (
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
          <LoadingPlaceholder as="p" role="status" className="muted">
            {t(discover ? 'podcastPeople.scanning' : 'podcastPeople.loading')}
          </LoadingPlaceholder>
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
                      {person && (
                        <Button
                          variant="ghost"
                          onClick={() => {
                            setSpeech(row);
                            body.current?.scrollTo(0, 0);
                          }}
                        >
                          {t('podcastGlossary.speech')}
                        </Button>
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
      {canEdit && target && (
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
    </ModalShell>,
    document.body,
  );
}
