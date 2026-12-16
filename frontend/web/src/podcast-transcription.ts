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
  configured_workers: number;
  online_workers: number;
  job: TranscriptionJob | null;
  transcript: ServerTranscript | null;
}

export interface TranscriptionWorker {
  id: string;
  name: string;
  token_prefix: string;
  protocol_version: number;
  capabilities: {
    job_types?: string[];
    engines?: string[];
    voiceprint_backends?: string[];
    device?: string;
    [key: string]: unknown;
  };
  online: boolean;
  created_at: string;
  last_seen_at: string | null;
}

export interface TranscriptionWorkerCreated {
  worker: TranscriptionWorker;
  token: string;
}

export interface TranscriptionEventPayload {
  episode_id: string;
  job_id: string | null;
  status: string;
  stage: string;
  progress_chunk: number;
  total_chunks: number;
  error_code: string | null;
  error_detail: string | null;
}

export function fetchEpisodeTranscript(episodeId: string): Promise<EpisodeTranscriptResponse> {
  return api<EpisodeTranscriptResponse>(
    `/podcasts/episodes/${encodeURIComponent(episodeId)}/transcript`,
  );
}

export function startEpisodeTranscription(
  episodeId: string,
  options: { force?: boolean } = {},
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

export async function listTranscriptionWorkers(): Promise<TranscriptionWorker[]> {
  const data = await api<{ workers: TranscriptionWorker[] }>('/podcasts/transcription-workers');
  return data.workers ?? [];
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
