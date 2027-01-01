import { ControlRow } from './ui/controls';
import { LoadingPlaceholder } from './ui/feedback';
import { type ReactNode, useEffect, useRef, useState } from 'react';
import { useTranslation } from 'react-i18next';
import { api, time } from './api';
import type { BookAudioSession } from './book-session';
import { ModelConnectionChoice, activeModelChoice, useModelConnections } from './model-connection';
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
  const exhausted = connections.access?.remaining === 0;
  const [chosen, setModel] = useState('auto');
  const model = activeModelChoice(connections.models, chosen);
  const [question, setQuestion] = useState('');
  const [snapshot, setSnapshot] = useState<{ ms: number; data?: Recap; error?: ReactNode }>();
  const request = useRef<AbortController | null>(null);
  const clock = session.positionMs;
  useEffect(() => {
    request.current?.abort();
    setSnapshot(undefined);
  }, [model]);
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
    if (!model || exhausted || busy) return;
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
          ...(model === 'auto' ? { model_role: 'chat' } : { connection_id: model }),
          question: question.trim(),
          locale: i18n.language.startsWith('zh') ? 'zh' : 'en',
        }),
      });
      if (!controller.signal.aborted) setSnapshot({ ms, data });
    } catch (e) {
      if (!controller.signal.aborted) setSnapshot({ ms, error: errorFeedback(e) });
    } finally {
      connections.reload();
    }
  }
  const sources = snapshot?.data?.passages.map(({ chapter_index, start_ms, text }, i) => (
    <button
      className="book-recap-source"
      type="button"
      key={i}
      disabled={!session.canSeek}
      onClick={() => onJump(chapter_index, start_ms)}
    >
      <time>
        {t('bookStage.reviewSource', { number: chapter_index + 1, time: time(start_ms / 1000) })}
      </time>
      <span>{text}</span>
    </button>
  ));
  return (
    <div className="book-recap">
      <ControlRow size="sm" className="book-stage-actions">
        <ModelConnectionChoice
          compact
          modelsOnly
          items={connections.models}
          value={model}
          disabled={busy}
          onChange={(value) => {
            setModel(value);
            setQuestion('');
            setSnapshot(undefined);
          }}
        />
        <input
          type="text"
          value={question}
          placeholder={t('bookStage.question')}
          aria-label={t('bookStage.question')}
          maxLength={500}
          disabled={busy}
          onChange={(event) => {
            setQuestion(event.target.value);
            setSnapshot(undefined);
          }}
          onKeyDown={(event) => {
            if (event.key === 'Enter' && !event.nativeEvent.isComposing) void load();
          }}
        />
        <button
          type="button"
          className="primary"
          disabled={busy || exhausted}
          onClick={() => void load()}
        >
          {t(question.trim() ? 'companion.askSelection' : 'bookStage.untilHere')}
        </button>
      </ControlRow>
      <small className="muted">
        {t(exhausted ? 'errors.ai_daily_limit_exhausted' : 'bookStage.modelRecap')}
      </small>
      {connections.error && (
        <div role="alert">
          {connections.error}{' '}
          <button type="button" onClick={connections.reload}>
            {t('common.refresh')}
          </button>
        </div>
      )}
      {busy && (
        <LoadingPlaceholder as="p" role="status">
          {t('common.loading')}
        </LoadingPlaceholder>
      )}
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
            {snapshot.data.summary && <p className="book-recap-answer">{snapshot.data.summary}</p>}
            {!snapshot.data.summary && <p role="status">{t('bookStage.unverified')}</p>}
            {snapshot.data.summary ? (
              <details>
                <summary>
                  {t('bookStage.sources', { count: snapshot.data.passages.length })}
                </summary>
                {sources}
              </details>
            ) : (
              sources
            )}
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
