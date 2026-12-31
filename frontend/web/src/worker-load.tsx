import { useState, type ReactNode } from 'react';
import { useTranslation } from 'react-i18next';
import { time } from './api';
import { Icon } from './icons';
import type { TranscriptionWorker, WorkerQueue } from './podcast-transcription';
import './worker-load.css';

const gib = (mib: number) => Number((mib / 1024).toFixed(1));
const clock = (stamp: string) =>
  new Date(stamp).toLocaleString(undefined, {
    month: 'numeric',
    day: 'numeric',
    hour: '2-digit',
    minute: '2-digit',
    second: '2-digit',
  });

export function WorkerOverview({ queue }: { queue: WorkerQueue }) {
  const { t } = useTranslation();
  return (
    <>
      <dl className="worker-stats">
        {(
          [
            'transcribe',
            'audiobook',
            'voiceprint_only',
            'lyrics_align',
            'text_embed',
            'prefetched',
          ] as const
        ).map((k) => (
          <div key={k}>
            <dt>{t(k === 'text_embed' ? 'computeEmbedding.queue' : 'workerLoad.queue.' + k)}</dt>
            <dd>{queue[k]}</dd>
          </div>
        ))}
      </dl>
      {queue.paused + queue.retry + queue.expired > 0 && (
        <p className="muted">
          {(['paused', 'retry', 'expired'] as const)
            .filter((k) => queue[k])
            .map((k) => t('workerLoad.queue.' + k, { total: queue[k] }))
            .join(' · ')}
        </p>
      )}
    </>
  );
}

export function WorkerRow({
  worker: w,
  children,
}: {
  worker: TranscriptionWorker;
  children: ReactNode;
}) {
  const { t } = useTranslation();
  const [open, setOpen] = useState(false);
  const { jobs, recent, capabilities: caps, telemetry: sample } = w;
  const gpu = sample?.gpu;
  const tuning = sample?.tuning;
  const current = jobs.find((j) => j.role === 'active');
  const unavailable = !w.online
    ? '—'
    : w.sampled_at && !sample
      ? t('workerLoad.stale')
      : t('workerLoad.noSensor');
  const memory =
    gpu?.used_mib != null && gpu.total_mib
      ? (gpu.used_mib < 1024 ? gpu.used_mib + ' MiB' : gib(gpu.used_mib)) +
        ' / ' +
        gib(gpu.total_mib) +
        ' GiB'
      : null;
  const device = [caps.device, caps.dtype].filter(Boolean).join(' · ') || gpu?.name;
  const typeName = (kind: string) =>
    t(kind === 'text_embed' ? 'computeEmbedding.type' : 'workerLoad.types.' + kind);
  const workloads = caps.job_types?.map(typeName).join(' · ');
  const stage =
    current &&
    t(
      current.stage === 'embedding'
        ? 'computeEmbedding.stage'
        : 'workerLoad.stages.' + current.stage,
      {
        defaultValue: t('workerLoad.processing'),
      },
    );
  const chunk = tuning?.chunk_target_sec ?? caps.chunk_target_sec;
  const infoId = 'worker-' + w.id;
  const metrics = [
    [t('workerLoad.capabilities'), workloads],
    [
      t('computeEmbedding.model'),
      caps.text_embed && caps.job_types?.includes('text_embed')
        ? t('computeEmbedding.modelDetails', {
            model: caps.embedding_model,
            dim: caps.embedding_dim,
          })
        : null,
    ],
    [t('workerLoad.gpuName'), gpu?.name],
    [t('workerLoad.runtime'), [caps.device, caps.dtype].filter(Boolean).join(' · ')],
    [t('workerLoad.seen'), w.last_seen_at ? clock(w.last_seen_at) : t('workerLoad.never')],
    [t('workerLoad.sampled'), w.sampled_at && clock(w.sampled_at)],
    [
      t('workerLoad.engine'),
      [...(caps.engines ?? []), caps.lyrics_aligner, ...(caps.voiceprint_backends ?? [])]
        .filter(Boolean)
        .join(' · '),
    ],
    [
      t('workerLoad.residency'),
      sample?.models_loaded != null
        ? t(sample.models_loaded ? 'workerLoad.loaded' : 'workerLoad.unloaded')
        : null,
    ],
    [t('workerLoad.process'), gpu?.allocated_mib != null ? gpu.allocated_mib + ' MiB' : null],
    [t('workerLoad.peak'), gpu?.peak_mib != null ? gpu.peak_mib + ' MiB' : null],
    [
      t('workerLoad.mode'),
      tuning?.mode &&
        [
          t('workerLoad.modes.' + tuning.mode),
          tuning.source && t('workerLoad.sources.' + tuning.source),
        ]
          .filter(Boolean)
          .join(' · '),
    ],
    [
      t('workerLoad.preference'),
      tuning?.preference && tuning.preference !== tuning.strategy && tuning.mode !== 'fixed'
        ? t('workerLoad.strategies.' + tuning.preference)
        : null,
    ],
    [t('workerLoad.strategy'), tuning?.strategy && t('workerLoad.strategies.' + tuning.strategy)],
    [t('workerLoad.chunk'), chunk ? time(chunk) : null],
    [
      t('workerLoad.prefetch'),
      tuning?.prefetch != null ? t(tuning.prefetch ? 'workerLoad.on' : 'workerLoad.off') : null,
    ],
    [
      t('workerLoad.vocalCache'),
      tuning?.vocal_cache_enabled != null
        ? t(tuning.vocal_cache_enabled ? 'workerLoad.on' : 'workerLoad.off')
        : null,
    ],
    [t('workerLoad.unload'), tuning?.idle_unload_sec != null ? time(tuning.idle_unload_sec) : null],
    [t('workerLoad.maxVram'), tuning?.vram_limit_mib ? gib(tuning.vram_limit_mib) + ' GiB' : null],
    [t('workerLoad.maxWait'), tuning?.wait_limit_sec ? time(tuning.wait_limit_sec) : null],
    [t('workerLoad.version'), sample?.version],
    [t('workerLoad.token'), w.token_prefix + '…'],
  ];
  return (
    <article data-testid={'transcription-worker-row-' + w.name}>
      <button
        type="button"
        className="worker-columns worker-toggle"
        aria-expanded={open}
        aria-controls={infoId}
        onClick={() => setOpen(!open)}
      >
        <span>
          <strong title={w.name}>{w.name}</strong>
          <small>{device || t(w.last_seen_at ? 'workerLoad.noDevice' : 'workerLoad.never')}</small>
        </span>
        <span>
          <strong className={w.online ? 'worker-live' : ''}>
            {w.online
              ? current
                ? (current.audiobook ? t('bookshelf.audiobook') : typeName(current.job_type)) +
                  ' · ' +
                  stage
                : t(jobs.length ? 'workerLoad.preparing' : 'workerLoad.idle')
              : t('transcriptionWorkers.offline')}
          </strong>
          <small>
            {!w.online
              ? w.last_seen_at && clock(w.last_seen_at)
              : [
                  current?.total_chunks
                    ? t(
                        current.job_type === 'text_embed'
                          ? 'computeEmbedding.batches'
                          : 'workerLoad.chunks',
                        {
                          done: current.progress_chunk,
                          total: current.total_chunks,
                        },
                      )
                    : null,
                  jobs.some((j) => j.role === 'suspended') && t('workerLoad.suspended'),
                  jobs.some((j) => j.role === 'prefetched') && t('workerLoad.prefetched'),
                  !jobs.length && workloads,
                ]
                  .filter(Boolean)
                  .join(' · ')}
          </small>
        </span>
        <span className="worker-gpu">
          {gpu && (gpu.utilization_pct != null || gpu.temperature_c != null || memory) ? (
            <>
              <strong>
                {[
                  gpu.utilization_pct != null ? 'GPU ' + gpu.utilization_pct + '%' : null,
                  gpu.temperature_c != null ? gpu.temperature_c + ' °C' : null,
                ]
                  .filter(Boolean)
                  .join(' · ')}
              </strong>
              {memory && gpu.total_mib && gpu.used_mib != null ? (
                <>
                  <small>
                    {t('workerLoad.vram')} {memory}
                  </small>
                  <span aria-hidden="true" className="worker-meter">
                    <span
                      style={{ width: Math.min(100, (100 * gpu.used_mib) / gpu.total_mib) + '%' }}
                    />
                  </span>
                </>
              ) : null}
            </>
          ) : (
            <small>{unavailable}</small>
          )}
        </span>
        <span className="worker-rate">
          <strong>{recent.speed != null ? recent.speed + '×' : '—'}</strong>
          <small>
            {recent.speed != null
              ? t('workerLoad.runs', { total: recent.count })
              : t('workerLoad.noRuns')}
          </small>
        </span>
        <Icon name="chevron" />
      </button>
      <div className="worker-detail" id={infoId} hidden={!open}>
        <div className="worker-detail-grid">
          {(jobs.length > 0 ||
            recent.speed != null ||
            recent.elapsed_sec != null ||
            recent.failure) && (
            <div>
              {jobs.length > 0 && (
                <>
                  <h3>{t('workerLoad.leases')}</h3>
                  {jobs.map((job, index) => (
                    <p className="worker-lease" key={index}>
                      <strong>
                        {t(!w.online ? 'workerLoad.unconfirmed' : 'workerLoad.roles.' + job.role)}
                      </strong>
                      <span>
                        {job.content_mode === 'pingshu' ? t('podcastStage.pingshu') + ' · ' : ''}
                        {job.job_type === 'text_embed' ? typeName(job.job_type) : job.title}
                      </span>
                      {!!job.switch_chunk && (
                        <small>{t('lyricsAlignment.switched', { chunk: job.switch_chunk })}</small>
                      )}
                      {job.total_chunks > 0 && (
                        <small>
                          {job.progress_chunk} / {job.total_chunks}
                        </small>
                      )}
                    </p>
                  ))}
                </>
              )}
              {recent.speed != null && (
                <p className="worker-timing">
                  {t('workerLoad.speed')} · {t('workerLoad.runs', { total: recent.count })}
                  <strong>{recent.speed}×</strong>
                </p>
              )}
              {recent.elapsed_sec != null && (
                <>
                  <h3>{t('workerLoad.lastRun')}</h3>
                  <p className="worker-timing">
                    {t('workerLoad.duration')}{' '}
                    <strong>{time(Math.round(recent.elapsed_sec))}</strong>
                  </p>
                  <dl className="worker-facts">
                    {Object.entries(recent.stages ?? {}).map(([key, sec]) => (
                      <div key={key}>
                        <dt>{t('workerLoad.stages.' + key)}</dt>
                        <dd>{sec} s</dd>
                      </div>
                    ))}
                  </dl>
                </>
              )}
              {recent.failure && (
                <p className="worker-failure">
                  {t('workerLoad.failure', { code: recent.failure.error_code })}
                </p>
              )}
            </div>
          )}
          <div>
            <h3>{t('workerLoad.settings')}</h3>
            <dl className="worker-facts">
              {metrics.map(([key, value]) =>
                value ? (
                  <div key={key}>
                    <dt>{key}</dt>
                    <dd>{value}</dd>
                  </div>
                ) : null,
              )}
            </dl>
          </div>
        </div>
        {children}
      </div>
    </article>
  );
}
