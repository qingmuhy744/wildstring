import { type ReactNode, useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, time } from './api';
import type { BookAudioSession } from './book-session';
import { ModelConnectionChoice, useModelConnections } from './model-connection';
import { errorFeedback } from './workspace-ui';

type Recap = {
  summary: string | null;
  passages: { chapter_index: number; start_ms: number; text: string }[];
};

export function ListeningRecap({
  bookId,
  session,
  onJump,
  onTranscript,
}: {
  bookId: string;
  session: BookAudioSession;
  onJump: (index: number, ms: number) => void;
  onTranscript: () => void;
}) {
  const { t, i18n } = useTranslation();
  const connections = useModelConnections();
  const [model, setModel] = useState('local');
  const [snapshot, setSnapshot] = useState<{ ms: number; data?: Recap; error?: ReactNode }>();
  const request = useRef<AbortController | null>(null);
  const clock = session.positionMs;
  const cutoff = snapshot?.ms;
  const busy = !!snapshot && !snapshot.data && !snapshot.error;
  useEffect(() => () => request.current?.abort(), []);
  useEffect(() => {
    if (cutoff === undefined) return;
    const check = () => {
      if (clock.read() < cutoff) {
        request.current?.abort();
        setSnapshot(undefined);
      }
    };
    check();
    return clock.subscribe(check);
  }, [clock, cutoff]);
  async function load() {
    const ms = Math.floor(clock.read());
    const controller = new AbortController();
    request.current = controller;
    setSnapshot({ ms });
    try {
      const data = await api<Recap>('/books/' + encodeURIComponent(bookId) + '/audiobook/recap', {
        method: 'POST',
        signal: controller.signal,
        body: JSON.stringify({
          chapter_index: session.index,
          position_ms: ms,
          connection_id: model,
          locale: i18n.language.startsWith('zh') ? 'zh' : 'en',
        }),
      });
      if (!controller.signal.aborted) setSnapshot({ ms, data });
    } catch (e) {
      if (!controller.signal.aborted) setSnapshot({ ms, error: errorFeedback(e) });
    }
  }
  return (
    <div className="book-recap">
      <div className="book-stage-actions">
        <ModelConnectionChoice
          compact
          items={connections.items}
          value={model}
          disabled={busy}
          onChange={(value) => {
            setModel(value);
            setSnapshot(undefined);
          }}
        />
        <button type="button" className="primary" disabled={busy} onClick={() => void load()}>
          {t('bookStage.untilHere')}
        </button>
      </div>
      <small className="muted">
        {t(model === 'local' ? 'bookStage.localRecap' : 'bookStage.modelRecap')}
      </small>
      {connections.error && (
        <div role="alert">
          {connections.error}{' '}
          <button type="button" onClick={connections.reload}>
            {t('common.refresh')}
          </button>
        </div>
      )}
      {busy && <p role="status">{t('common.loading')}</p>}
      {snapshot?.error && <div role="alert">{snapshot.error}</div>}
      {snapshot?.data &&
        (snapshot.data.passages.length ? (
          <>
            <h3>
              {t('bookStage.recapTime', {
                number: session.index + 1,
                time: time(snapshot.ms / 1000),
              })}
            </h3>
            {snapshot.data.summary && <p>{snapshot.data.summary}</p>}
            {snapshot.data.passages.map(({ chapter_index, start_ms, text }, i) => (
              <button type="button" key={i} onClick={() => onJump(chapter_index, start_ms)}>
                <time>
                  [{i + 1}]{' '}
                  {t('bookStage.reviewSource', {
                    number: chapter_index + 1,
                    time: time(start_ms / 1000),
                  })}
                </time>
                <span>{text}</span>
              </button>
            ))}
          </>
        ) : (
          <div>
            <p role="status">{t('bookStage.recapEmpty')}</p>
            <button type="button" onClick={onTranscript}>
              {t('bookStage.viewTranscript')}
            </button>
          </div>
        ))}
    </div>
  );
}
