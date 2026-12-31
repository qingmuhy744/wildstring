import { api } from './api';
import type { Segment } from './podcast-transcript';

export const PODCAST_TRANSCRIPTION_EVENT = 'wildstring:podcast-transcription';

export interface TranscriptionJob {
  id: string;
  episode_id: string;
  job_type: 'transcribe' | 'voiceprint_only';
  status: 'queued' | 'running' | 'completed' | 'failed' | 'cancelled';
  stage: string;
  worker_name: string | null;
  progress_chunk: number;
  total_chunks: number;
  elapsed_sec: number;
  error_code: string | null;
  error_detail: string | null;
  retryable: boolean;
  attempt_count: number;
  created_at: string;
  updated_at: string;
  started_at: string | null;
  completed_at: string | null;
}

export interface ServerTranscript {
  transcript_version: number;
  transcription_model: string | null;
  embedding_model: string | null;
  segment_count: number;
  speaker_count: number;
  audio_source: string | null;
  updated_at: string;
  segments: Segment[];
}

export interface EpisodeTranscriptResponse {
  episode_id: string;
  status: 'none' | 'queued' | 'running' | 'ready' | 'failed';
  can_transcribe: boolean;
  can_edit: boolean;
  transcription_available: boolean;
  transcription_online: boolean;
  hotwords: string[] | null;
  job: TranscriptionJob | null;
  transcript: ServerTranscript | null;
}

export type ContentMode = 'podcast' | 'audiobook' | 'pingshu';
type WorkType = 'audiobook' | TranscriptionJob['job_type'] | 'lyrics_align' | 'text_embed';
export type WorkerQueue = Record<WorkType | 'paused' | 'retry' | 'expired' | 'prefetched', number>;
export type WorkerLease = {
  audiobook?: boolean;
  content_mode?: ContentMode;
  job_type: WorkType;
  stage: string;
  title: string | null;
  role: 'active' | 'suspended' | 'prefetched';
  progress_chunk: number;
  total_chunks: number;
  elapsed_sec: number;
  switch_chunk: number | null;
};
export interface WorkerSample {
  version?: string;
  models_loaded?: boolean;
  gpu?: {
    name?: string;
    utilization_pct?: number;
    used_mib?: number;
    total_mib?: number;
    temperature_c?: number;
    allocated_mib?: number;
    reserved_mib?: number;
    peak_mib?: number;
  };
  tuning?: {
    mode?: 'auto' | 'bounded' | 'fixed';
    preference?: 'auto' | 'batch' | 'interactive';
    strategy?: 'baseline' | 'batch' | 'interactive' | 'custom';
    source?: 'default' | 'file' | 'env' | 'cli' | 'measured';
    prefetch?: boolean;
    vocal_cache_enabled?: boolean;
    chunk_target_sec?: number;
    idle_unload_sec?: number;
    vram_limit_mib?: number;
    wait_limit_sec?: number;
  };
}

export interface TranscriptionWorker {
  jobs: WorkerLease[];
  sampled_at: string | null;
  telemetry: WorkerSample | null;
  recent: {
    count: number;
    speed: number | null;
    elapsed_sec?: number;
    completed_at?: string;
    stages?: Record<string, number>;
    failure?: { error_code: string; completed_at: string };
  };
  library_ids: string[];
  book_library_ids: string[];
  id: string;
  name: string;
  token_prefix: string;
  protocol_version: number;
  capabilities: {
    job_types?: string[];
    text_embed?: boolean;
    embedding_model?: string;
    embedding_dim?: number;
    engines?: string[];
    voiceprint_backends?: string[];
    device?: string;
    dtype?: string;
    chunk_target_sec?: number;
    after_chunk?: boolean;
    lyrics_aligner?: string;
    [key: string]: unknown;
  };
  online: boolean;
  created_at: string;
  last_seen_at: string | null;
}

export interface TranscriptionWorkerCreated {
  worker: Omit<TranscriptionWorker, 'recent' | 'sampled_at' | 'telemetry' | 'jobs' | 'library_ids'>;
  token: string;
}

export type TranscriptionEventPayload =
  | { episode_ids: string[]; status: 'queued' | 'ready' }
  | {
      episode_id: string;
      job_id: string | null;
      status: string;
      stage: string;
      progress_chunk: number;
      total_chunks: number;
    };

export function fetchEpisodeTranscript(episodeId: string): Promise<EpisodeTranscriptResponse> {
  return api<EpisodeTranscriptResponse>(
    `/podcasts/episodes/${encodeURIComponent(episodeId)}/transcript`,
  );
}

export function startEpisodeTranscription(
  episodeId: string,
  options: {
    force?: boolean;
    content_mode?: ContentMode;
    hotwords?: string[];
    replace_hotwords?: boolean;
  } = {},
): Promise<EpisodeTranscriptResponse> {
  return api<EpisodeTranscriptResponse>(
    `/podcasts/episodes/${encodeURIComponent(episodeId)}/transcribe`,
    {
      method: 'POST',
      body: JSON.stringify(options),
    },
  );
}

export function cancelEpisodeTranscription(episodeId: string): Promise<EpisodeTranscriptResponse> {
  return api<EpisodeTranscriptResponse>(
    `/podcasts/episodes/${encodeURIComponent(episodeId)}/transcribe`,
    { method: 'DELETE' },
  );
}

export type WorkerLibrary = { id: string; name: string };
export function listTranscriptionWorkers(signal: AbortSignal) {
  return api<{
    workers: TranscriptionWorker[];
    libraries: WorkerLibrary[];
    book_libraries: WorkerLibrary[];
    queue: WorkerQueue;
  }>('/podcasts/transcription-workers', { signal });
}
export function authorizeWorker(workerId: string, library_ids: string[], books: boolean) {
  return api<{ library_ids: string[] }>(
    `/podcasts/transcription-workers/${encodeURIComponent(workerId)}/${books ? 'book-libraries' : 'libraries'}`,
    {
      method: 'PUT',
      body: JSON.stringify({ library_ids }),
    },
  );
}

export function createTranscriptionWorker(name: string): Promise<TranscriptionWorkerCreated> {
  return api<TranscriptionWorkerCreated>('/podcasts/transcription-workers', {
    method: 'POST',
    body: JSON.stringify({ name }),
  });
}

export async function revokeTranscriptionWorker(workerId: string): Promise<void> {
  await api(`/podcasts/transcription-workers/${encodeURIComponent(workerId)}`, {
    method: 'DELETE',
  });
}
