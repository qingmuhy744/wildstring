import { Icon } from './icons';
import { useEffect, useState } from 'react';
import { useTranslation } from 'react-i18next';
import type { AgentRun } from './agent-api';
import { errorCodeMessage } from './api';

export function AssistantSteps({ run, onDraft }: { run: AgentRun; onDraft: (id: string) => void }) {
  const { t, i18n } = useTranslation();
  const running = run.status === 'running';
  const [openOverride, setOpenOverride] = useState<{ running: boolean; open: boolean }>();
  const [tick, setTick] = useState(Date.now);
  const open = openOverride?.running === running ? openOverride.open : running;
  useEffect(() => {
    if (!running) return;
    const timer = setInterval(() => setTick(Date.now()), 100);
    return () => clearInterval(timer);
  }, [running]);

  const steps = run.steps ?? [];
  if (!steps.length) return null;
  const current = steps.filter((step) => step.kind === 'model').at(-1);
  const retries = steps.filter((step) => step.kind === 'retry').length;
  const started = Date.parse(run.created_at ?? steps[0].started_at);
  const ended = running ? tick : Date.parse(run.updated_at ?? steps.at(-1)!.started_at);
  const formatTime = (ms: number) =>
    t('assistant.timeline.seconds', {
      value: new Intl.NumberFormat(i18n.language, {
        minimumFractionDigits: 1,
        maximumFractionDigits: 1,
      }).format(Math.max(0, ms) / 1000),
    });
  const phase =
    run.stage === 'search'
      ? 'stageSearch'
      : run.stage === 'tools'
        ? 'stageTools'
        : run.stage === 'writing'
          ? 'stageWriting'
          : 'stageModel';
  const labels = running
    ? [
        current &&
          t('assistant.timeline.round', { round: current.round, total: current.max_rounds }),
        t(`assistant.${phase}`),
      ]
    : [
        t('assistant.timeline.count', { count: steps.length }),
        !!run.draft_ids.length && t('assistant.timeline.drafts', { count: run.draft_ids.length }),
        !!retries && t('assistant.timeline.retries', { count: retries }),
      ];

  return (
    <section className="assistant-steps" aria-label={t('assistant.timeline.label')}>
      <button
        type="button"
        className="assistant-steps-toggle"
        aria-expanded={open}
        onClick={() => setOpenOverride({ running, open: !open })}
      >
        <span aria-hidden="true">
          <Icon name={open ? 'down' : 'chevron'} />
        </span>
        <span
          className={
            running ? 'assistant-steps-phase assistant-live-status' : 'assistant-steps-phase'
          }
          role={running ? 'status' : undefined}
        >
          {labels.filter(Boolean).join(' · ')}
        </span>
        {Number.isFinite(ended - started) && <span>{formatTime(ended - started)}</span>}
      </button>
      {open && (
        <ol className="assistant-step-list">
          {steps.map((step) => {
            const toolKey = `assistant.timeline.tools.${step.tool_name}`;
            const label =
              step.kind === 'tool' && i18n.exists(toolKey)
                ? t(toolKey)
                : t(`assistant.timeline.${step.kind}`);
            const draftId = step.draft_id;
            return (
              <li key={step.id} data-status={step.status}>
                <div className="assistant-step-row">
                  <span
                    className="assistant-step-state"
                    role="img"
                    aria-label={t(`assistant.timeline.${step.status}`)}
                  >
                    <Icon
                      name={
                        step.status === 'error'
                          ? 'warning'
                          : step.status === 'running'
                            ? 'history'
                            : 'check'
                      }
                    />
                  </span>
                  {draftId ? (
                    <button type="button" onClick={() => onDraft(draftId)}>
                      {label}
                    </button>
                  ) : (
                    <span>{label}</span>
                  )}
                  {step.error_code && step.kind !== 'retry' && (
                    <span>{errorCodeMessage(step.error_code)}</span>
                  )}
                  {step.count !== undefined && (
                    <span>{t('assistant.timeline.matches', { count: step.count })}</span>
                  )}
                  {step.elapsed_ms !== undefined && <span>{formatTime(step.elapsed_ms)}</span>}
                </div>
                {step.summary && (
                  <div
                    className="assistant-step-thought"
                    tabIndex={0}
                    role="region"
                    aria-label={label}
                  >
                    {step.summary}
                  </div>
                )}
              </li>
            );
          })}
        </ol>
      )}
    </section>
  );
}
