import { useEffect, useLayoutEffect, useRef, useState } from 'react';
import { createPortal } from 'react-dom';
import { useTranslation } from 'react-i18next';
import { api, ApiError, time } from './api';
import { DialogTitleBar } from './dialog-title-bar';
import { openModalDialog } from './modal-dialog';
import {
  PODCAST_TRANSCRIPTION_EVENT,
  type TranscriptionEventPayload,
} from './podcast-transcription';
import './podcast-people.css';

type Clip = { start: number; end: number };
type Candidate = { person_id: string; name: string; episode_title: string; score: number };
type Speaker = {
  speaker_id: string;
  name: string;
  duration: number;
  clip: Clip;
  person_id: string | null;
  auto_score?: number | null;
  remembered: boolean;
  can_remember: boolean;
  has_voice: boolean;
  reason: string;
  candidates: Candidate[];
  segments: (Clip & { index: number; text: string; override: string | null })[];
};
type Speakers = {
  transcript_version: number;
  speakers: Speaker[];
  people: { id: string; name: string }[];
};
type Episode = { episode_id: string; episode_title: string; podcast_title: string };
type Profile = {
  id: string;
  name: string;
  appearances: Episode[];
  batches: { id: string; created_at: string; hit_count: number }[];
};
type Preview = {
  preview_digest: string;
  matches: (Episode & {
    name: string;
    speaker_id: string;
    transcript_version: number;
    clip: Clip;
    score: number;
  })[];
};
type Change = {
  action: string;
  name?: string;
  person_id?: string;
  target_speaker_id?: string;
  segment_indices?: number[];
  remember?: boolean;
};
type Props = {
  episodeId: string;
  canExtract: boolean;
  initialSpeaker?: string;
  initialProfile?: string;
  createPerson?: boolean;
  onChange?: () => void;
  onClose: () => void;
};
const personPath = (id: string) => '/podcasts/people/' + encodeURIComponent(id);
const episodePath = (id: string) => '/podcasts/episodes/' + encodeURIComponent(id);
const post = (body: unknown) => ({ method: 'POST', body: JSON.stringify(body) });
function refreshTranscripts(episode_ids: string[], status: 'ready' | 'queued' = 'ready') {
  window.dispatchEvent(
    new CustomEvent<TranscriptionEventPayload>(PODCAST_TRANSCRIPTION_EVENT, {
      detail: { episode_ids, status },
    }),
  );
}

function SpeakerEditor({
  data,
  speaker,
  createPerson,
  save,
  openProfile,
  canExtract,
  extract,
  listen,
}: {
  data: Speakers;
  speaker: Speaker;
  createPerson: boolean;
  save: (change: Change) => void;
  openProfile: (id: string) => void;
  canExtract: boolean;
  extract: () => void;
  listen: (clip: Clip) => React.ReactNode;
}) {
  const { t } = useTranslation();
  const others = data.speakers.filter((s) => s !== speaker);
  const [action, setAction] = useState(
    speaker.person_id ? 'bind' : createPerson ? 'create' : 'rename',
  );
  const [name, setName] = useState(createPerson ? '' : speaker.name);
  const [person, setPerson] = useState(speaker.person_id || data.people[0]?.id);
  const [remember, setRemember] = useState(speaker.remembered);
  const [target, setTarget] = useState(others[0]?.speaker_id);
  const [selected, setSelected] = useState<number[]>([]);
  const split = action === 'split';
  const needsName = action === 'rename' || action === 'create' || split;
  const valid =
    (!needsName || !!name.trim()) &&
    (!split || (selected.length > 0 && selected.length < speaker.segments.length));
  function submit() {
    if (action === 'merge') save({ action, target_speaker_id: target });
    else if (split) save({ action, name, segment_indices: selected });
    else if (action === 'bind') save({ action, person_id: person, remember });
    else if (action === 'create') save({ action, name, remember });
    else save({ action, name });
  }
  return (
    <>
      <div className="people-summary">
        <div className="people-row">
          {listen(speaker.clip)}
          <span>
            {t('podcastPeople.duration', {
              time: time(speaker.duration),
              n: speaker.segments.length,
            })}
          </span>
        </div>
        <p>{speaker.segments.find((s) => s.start === speaker.clip.start)?.text}</p>
        {speaker.auto_score != null && speaker.person_id && (
          <div className="people-row">
            <strong>
              {t('podcastPeople.autoScore', { score: speaker.auto_score.toFixed(2) })}
            </strong>
            <button
              type="button"
              onClick={() => save({ action: 'reject', person_id: speaker.person_id! })}
            >
              {t('podcastPeople.undoAuto')}
            </button>
          </div>
        )}
        {speaker.reason !== 'confirmed' && (
          <p className="muted">{t('podcastPeople.reason.' + speaker.reason)}</p>
        )}
        {speaker.candidates.map((candidate) => (
          <div key={candidate.person_id} className="people-row">
            <div className="people-evidence">
              <strong>{candidate.name}</strong>
              <p className="muted">
                {t('podcastPeople.source', { episode: candidate.episode_title })}
              </p>
            </div>
            <span>{t('podcastPeople.similarity', { score: candidate.score.toFixed(2) })}</span>
            <button
              type="button"
              onClick={() => {
                setAction('bind');
                setPerson(candidate.person_id);
                setRemember(false);
              }}
            >
              {t('podcastPeople.choose')}
            </button>
            <button
              type="button"
              onClick={() => save({ action: 'reject', person_id: candidate.person_id })}
            >
              {t('podcastPeople.reject')}
            </button>
          </div>
        ))}
        {(!speaker.has_voice || speaker.reason === 'incompatible_model') &&
          (canExtract ? (
            <button type="button" onClick={extract}>
              {t('podcastPeople.extract')}
            </button>
          ) : (
            <p className="muted">{t('podcastPeople.unavailable')}</p>
          ))}
      </div>
      <label>
        {t('podcastPeople.edit')}
        <select
          value={action}
          onChange={(event) => {
            const mode = event.target.value;
            setAction(mode);
            setRemember(mode === 'bind' && person === speaker.person_id && speaker.remembered);
            setName(mode === 'rename' ? speaker.name : '');
          }}
        >
          <option value="rename">{t('podcastPeople.rename')}</option>
          <option value="create">{t('podcastPeople.create')}</option>
          {data.people.length > 0 && <option value="bind">{t('podcastPeople.bind')}</option>}
          {speaker.segments.length > 1 && <option value="split">{t('podcastPeople.split')}</option>}
          {others.length > 0 && <option value="merge">{t('podcastPeople.merge')}</option>}
        </select>
      </label>
      {action === 'bind' && (
        <div className="people-row">
          <label>
            {t('podcastPeople.person')}
            <select
              value={person}
              onChange={(event) => {
                setPerson(event.target.value);
                setRemember(speaker.remembered && event.target.value === speaker.person_id);
              }}
            >
              {data.people.map((p) => (
                <option key={p.id} value={p.id}>
                  {p.name}
                </option>
              ))}
            </select>
          </label>
          <button type="button" onClick={() => openProfile(person)}>
            {t('podcastPeople.profile')}
          </button>
        </div>
      )}
      {action === 'merge' && (
        <label>
          {t('podcastPeople.mergeInto')}
          <select value={target} onChange={(event) => setTarget(event.target.value)}>
            {others.map((s) => (
              <option key={s.speaker_id} value={s.speaker_id}>
                {s.name} · {time(s.clip.start)}
              </option>
            ))}
          </select>
        </label>
      )}
      {needsName && (
        <label>
          {t('podcastPeople.name')}
          <input
            type="text"
            maxLength={80}
            value={name}
            onChange={(event) => setName(event.target.value)}
          />
        </label>
      )}
      {(action === 'bind' || action === 'create') && (
        <label className="people-choice">
          <input
            type="checkbox"
            checked={remember}
            disabled={!speaker.can_remember && !remember}
            onChange={(event) => setRemember(event.target.checked)}
          />
          {t('podcastPeople.remember')}
        </label>
      )}
      {(split || action === 'merge') && <p className="muted">{t('podcastPeople.regroup')}</p>}
      {speaker.remembered && !remember && !split && action !== 'merge' && (
        <p className="muted">{t('podcastPeople.forget')}</p>
      )}
      {split &&
        speaker.segments.map((line) => (
          <div className="people-row" key={line.index}>
            <label className="people-choice">
              <input
                type="checkbox"
                checked={selected.includes(line.index)}
                onChange={(e) =>
                  setSelected(
                    e.target.checked
                      ? [...selected, line.index]
                      : selected.filter((i) => i !== line.index),
                  )
                }
              />
              {line.override && <strong>{line.override}</strong>}
              {line.text}
            </label>
            {listen(line)}
          </div>
        ))}
      <div className="people-actions">
        <button className="primary" disabled={!valid} type="button" onClick={submit}>
          {t('podcastPeople.save')}
        </button>
      </div>
    </>
  );
}

export function PodcastPeople(props: Props) {
  return createPortal(<PeopleDialog {...props} />, document.body);
}

function PeopleDialog({
  episodeId,
  canExtract,
  initialSpeaker,
  initialProfile,
  createPerson,
  onChange,
  onClose,
}: Props) {
  const { t } = useTranslation();
  const dialog = useRef<HTMLDialogElement>(null);
  const audio = useRef<HTMLAudioElement>(null);
  const [playing, setPlaying] = useState('');
  const [data, setData] = useState<Speakers | null>(null);
  const [selected, setSelected] = useState(initialSpeaker ?? '');
  const [cross, setCross] = useState(false);
  const [profile, setProfile] = useState<Profile | null>(null);
  const [preview, setPreview] = useState<Preview | null>(null);
  const [checked, setChecked] = useState<number[]>([]);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  const [denied, setDenied] = useState(false);
  const [notice, setNotice] = useState('');
  const speaker = data?.speakers.find((s) => s.speaker_id === selected) ?? data?.speakers[0];
  const endpoint = episodePath(episodeId) + '/speakers';
  const scope = { episode_id: episodeId, cross_podcast: cross };

  useLayoutEffect(() => openModalDialog(dialog.current), []);
  useEffect(() => {
    const player = audio.current;
    void load(false, initialProfile);
    return () => player?.pause();
  }, []);

  async function perform(work: () => Promise<void>) {
    audio.current?.pause();
    setPending(true);
    setError('');
    setNotice('');
    try {
      await work();
    } catch (reason) {
      const status = reason instanceof ApiError ? reason.status : 0;
      setDenied(status === 403);
      setError(
        t(
          status === 403
            ? 'podcastPeople.denied'
            : status === 409
              ? 'podcastPeople.stale'
              : 'podcastPeople.failed',
        ),
      );
    } finally {
      setPending(false);
    }
  }
  function load(all: boolean, person?: string) {
    return perform(async () => {
      const fresh = await api<Speakers>(endpoint + '?cross_podcast=' + all);
      if (initialSpeaker && !fresh.speakers.some((s) => s.speaker_id === initialSpeaker) && !data) {
        setError(t('podcastPeople.stale'));
        onChange?.();
        return;
      }
      setData(fresh);
      setCross(all);
      setProfile(person ? await api<Profile>(personPath(person)) : null);
      setPreview(null);
    });
  }
  function listen(id: string, clip: Clip) {
    const key = id + '#' + clip.start;
    return (
      <button
        type="button"
        aria-pressed={playing === key}
        onClick={async () => {
          const player = audio.current!;
          player.pause();
          if (playing === key) return;
          setError('');
          player.src =
            '/api/v1' + episodePath(id) + '/stream?proxy=1#t=' + clip.start + ',' + clip.end;
          player.ontimeupdate = () => {
            if (player.currentTime >= clip.end) player.pause();
          };
          try {
            await player.play();
            setPlaying(key);
          } catch (error) {
            if (!(error instanceof DOMException && error.name === 'AbortError'))
              setError(t('podcastPeople.playFailed'));
          }
        }}
      >
        {t(playing === key ? 'podcastPeople.stop' : 'podcastPeople.listen')} · {time(clip.start)}
      </button>
    );
  }
  function save(change: Change) {
    void perform(async () => {
      const result = await api<Speakers>(endpoint, {
        method: 'PATCH',
        body: JSON.stringify({
          transcript_version: data!.transcript_version,
          cross_podcast: cross,
          changes: [{ speaker_id: speaker!.speaker_id, ...change }],
        }),
      });
      setData(result);
      if (change.target_speaker_id) setSelected(change.target_speaker_id);
      setNotice(t('podcastPeople.saved'));
      refreshTranscripts([episodeId]);
      onChange?.();
    });
  }
  function openProfile(id: string) {
    void perform(async () => {
      setProfile(await api<Profile>(personPath(id)));
      setPreview(null);
    });
  }
  async function updateBatch(url: string, body: unknown) {
    await perform(async () => {
      const result = await api<{
        episode_ids: string[];
        applied?: number;
        restored?: number;
        skipped?: number;
      }>(url, post(body));
      refreshTranscripts(result.episode_ids);
      onChange?.();
      if (result.episode_ids.includes(episodeId))
        setData(await api<Speakers>(endpoint + '?cross_podcast=' + cross));
      setPreview(null);
      setNotice(
        result.applied
          ? t('podcastPeople.applied', { n: result.applied })
          : t('podcastPeople.restored', { n: result.restored, skipped: result.skipped }),
      );
      setProfile(await api<Profile>(personPath(profile!.id)));
    });
  }
  return (
    <dialog
      ref={dialog}
      className="modal-dialog scroll-dialog people-dialog"
      aria-labelledby={profile ? 'person-name' : 'people-title'}
      onCancel={(e) => {
        e.preventDefault();
        e.stopPropagation();
        if (!pending) onClose();
      }}
    >
      <DialogTitleBar
        title={t(profile ? 'podcastPeople.profile' : 'podcastPeople.title')}
        titleId="people-title"
        onClose={onClose}
        disabled={pending}
      />

      <div className="scroll-dialog-body">
        {profile && <h3 id="person-name">{profile.name}</h3>}
        <audio ref={audio} preload="none" onPause={() => setPlaying('')} />
        <fieldset disabled={pending || denied} aria-busy={pending}>
          {!data && !error && <p role="status">{t('podcastPeople.loading')}</p>}
          {data && !profile && (
            <>
              <label className="people-choice">
                <input
                  type="checkbox"
                  checked={cross}
                  onChange={(e) => void load(e.target.checked)}
                />
                {t('podcastPeople.cross')}
              </label>
              {speaker ? (
                <>
                  <label>
                    {t('podcastPeople.speaker')}
                    <select
                      value={speaker.speaker_id}
                      onChange={(e) => {
                        audio.current?.pause();
                        setSelected(e.target.value);
                        setNotice('');
                      }}
                    >
                      {data.speakers.map((s) => (
                        <option key={s.speaker_id} value={s.speaker_id}>
                          {s.name} · {time(s.clip.start)}
                          {s.auto_score != null ? ' · ' + t('podcastPeople.automatic') : ''}
                        </option>
                      ))}
                    </select>
                  </label>
                  <SpeakerEditor
                    key={speaker.speaker_id + ':' + data.transcript_version + ':' + cross}
                    data={data}
                    speaker={speaker}
                    createPerson={
                      !!createPerson && speaker.speaker_id === initialSpeaker && !speaker.person_id
                    }
                    save={save}
                    openProfile={openProfile}
                    canExtract={canExtract}
                    extract={() =>
                      void perform(async () => {
                        await api(
                          episodePath(episodeId) + '/transcribe',
                          post({ job_type: 'voiceprint_only', force: true }),
                        );
                        refreshTranscripts([episodeId], 'queued');
                        onClose();
                      })
                    }
                    listen={(clip) => listen(episodeId, clip)}
                  />
                </>
              ) : (
                <p role="status">{t('podcastPeople.empty')}</p>
              )}
            </>
          )}
          {profile && (
            <>
              <div className="people-row">
                <button
                  type="button"
                  onClick={() => {
                    audio.current?.pause();
                    setProfile(null);
                    setPreview(null);
                    setNotice('');
                  }}
                >
                  {t('podcastPeople.back')}
                </button>
                <button
                  type="button"
                  onClick={() =>
                    void perform(async () => {
                      setPreview(
                        await api<Preview>(
                          personPath(profile.id) + '/matches/preview',
                          post(scope),
                        ),
                      );
                      setChecked([]);
                    })
                  }
                >
                  {t(cross ? 'podcastPeople.previewAll' : 'podcastPeople.preview')}
                </button>
              </div>
              {preview &&
                (!preview.matches.length ? (
                  <p role="status">{t('podcastPeople.none')}</p>
                ) : (
                  <>
                    {preview.matches.length > 1 && (
                      <label className="people-choice">
                        <input
                          type="checkbox"
                          checked={checked.length === preview.matches.length}
                          onChange={(e) =>
                            setChecked(e.target.checked ? preview.matches.map((_, i) => i) : [])
                          }
                        />
                        {t('podcastPeople.selectAll', { n: preview.matches.length })}
                      </label>
                    )}
                    {preview.matches.map((hit, index) => (
                      <div className="people-row" key={index}>
                        <label className="people-choice">
                          <input
                            type="checkbox"
                            checked={checked.includes(index)}
                            onChange={(e) =>
                              setChecked(
                                e.target.checked
                                  ? [...checked, index]
                                  : checked.filter((i) => i !== index),
                              )
                            }
                          />
                          <span>
                            {hit.podcast_title} · {hit.episode_title}
                            <br />
                            {hit.name} ·{' '}
                            {t('podcastPeople.similarity', { score: hit.score.toFixed(2) })}
                          </span>
                        </label>
                        {listen(hit.episode_id, hit.clip)}
                      </div>
                    ))}
                    <div className="people-actions">
                      <button
                        type="button"
                        className="primary"
                        disabled={!checked.length}
                        onClick={() =>
                          void updateBatch(personPath(profile.id) + '/matches/apply', {
                            ...scope,
                            preview_digest: preview.preview_digest,
                            matches: checked.map((i) => {
                              const { episode_id, speaker_id, transcript_version } =
                                preview.matches[i];
                              return { episode_id, speaker_id, transcript_version };
                            }),
                          })
                        }
                      >
                        {t('podcastPeople.apply', { n: checked.length })}
                      </button>
                    </div>
                  </>
                ))}
              {profile.batches.map((batch) => (
                <div className="people-row" key={batch.id}>
                  <span>
                    {new Date(batch.created_at).toLocaleString()} ·{' '}
                    {t('podcastPeople.applied', { n: batch.hit_count })}
                  </span>
                  <button
                    type="button"
                    onClick={() =>
                      void updateBatch(
                        personPath(profile.id) + '/matches/' + batch.id + '/undo',
                        {},
                      )
                    }
                  >
                    {t('podcastPeople.undo')}
                  </button>
                </div>
              ))}
              <strong>{t('podcastPeople.appearances', { n: profile.appearances.length })}</strong>
              {profile.appearances.map((episode) => (
                <p key={episode.episode_id}>
                  {episode.podcast_title} · {episode.episode_title}
                </p>
              ))}
            </>
          )}
        </fieldset>
      </div>
      {(error || notice) && (
        <footer className="scroll-dialog-footer">
          {error ? (
            <div role="alert">
              {error}{' '}
              {!denied && (
                <button type="button" disabled={pending} onClick={() => void load(cross)}>
                  {t('podcastPeople.reload')}
                </button>
              )}
            </div>
          ) : (
            <span role="status">{notice}</span>
          )}
        </footer>
      )}
    </dialog>
  );
}
