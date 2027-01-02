import { api, ApiError } from './api';
import { activeOfflineUserId, ebookTtsCacheName } from './offline';

const chineseVoices = {
  language: 'zh',
  ids: ['zh_male_1', 'zh_female_1', 'zh_male_2', 'zh_female_2', 'warm_narrator', 'bright_narrator'],
} as const;
const englishVoices = {
  language: 'en',
  ids: [
    'calm_narrator',
    'deep_narrator',
    'gentle_storyteller',
    'clear_reader',
    'lively_storyteller',
    'soft_reader',
  ],
} as const;

export const EBOOK_VOICE_IDS = [...chineseVoices.ids, ...englishVoices.ids] as const;

export function ebookVoiceGroups(blocks: readonly { tag: string; text: string }[], title: string) {
  let sample = '';
  for (const { tag, text } of blocks) {
    if (tag === 'img' || /^h[1-6]$/.test(tag)) continue;
    sample += ' ' + text.slice(0, 128);
    if (sample.length >= 512) break;
  }
  // Prefer the language of the prose. Use the book title for empty or ambiguous samples.
  for (const text of [sample, title]) {
    const han = text.match(/\p{Script=Han}/gu)?.length ?? 0;
    const words = text.match(/[a-z]+/gi)?.length ?? 0;
    if (words > han) return [englishVoices, chineseVoices];
    if (han > words) break;
  }
  return [chineseVoices, englishVoices];
}

export type EbookVoiceId = (typeof EBOOK_VOICE_IDS)[number];
export type EbookTargetLang = 'zh-CN' | 'en';

// Strictly matches the 3-field server contract (D7A: engine mode is device-local and omitted).
export interface BookTtsPreferences {
  voice_id: EbookVoiceId;
  speed: number;
  target_lang: EbookTargetLang | null;
}

export const DEFAULT_TTS_PREFERENCES: BookTtsPreferences = {
  voice_id: 'warm_narrator',
  speed: 1,
  target_lang: null,
};

export type ParagraphResponse =
  | {
      status: 'ready';
      cache_key: string;
      audio_url: string;
      duration_ms: number;
      format: 'ogg' | 'opus' | 'wav';
      source: 'cache' | 'worker';
    }
  | {
      status: 'queued';
      job_id: string;
    };

export type TranslationResponse =
  | {
      status: 'ready';
      translation: string;
      source: 'cache' | 'worker' | 'model';
      model: string;
    }
  | {
      status: 'queued';
      job_id: string;
    };

export interface CachedAudioMeta {
  key: string;
  size: number;
  lastAccess: number;
}

const MAX_TTS_CACHE_BYTES = 64 * 1024 * 1024;
const DEFAULT_WAIT_MS = 90_000;

function metaStorageKey(userId: string) {
  return `wildstring:tts-cache:${userId}`;
}

function cacheEntryUrl(userId: string, cacheKey: string) {
  return new URL(
    `/__wildstring-tts/${encodeURIComponent(userId)}/${encodeURIComponent(cacheKey)}`,
    location.origin,
  ).href;
}

function readMeta(userId: string): CachedAudioMeta[] {
  try {
    const raw = localStorage.getItem(metaStorageKey(userId));
    if (!raw) return [];
    const parsed = JSON.parse(raw);
    return Array.isArray(parsed) ? parsed : [];
  } catch {
    return [];
  }
}

function writeMeta(userId: string, entries: CachedAudioMeta[]) {
  try {
    localStorage.setItem(metaStorageKey(userId), JSON.stringify(entries));
  } catch {
    // Quota or private-mode failures leave server streaming functional.
  }
}

export async function readCachedTtsAudio(cacheKey: string): Promise<Blob | null> {
  const userId = activeOfflineUserId();
  if (!userId || !('caches' in window)) return null;
  try {
    const cache = await caches.open(ebookTtsCacheName);
    const url = cacheEntryUrl(userId, cacheKey);
    const response = await cache.match(url);
    if (!response) return null;
    const blob = await response.blob();
    const meta = readMeta(userId);
    const hit = meta.find((item) => item.key === cacheKey);
    if (hit) hit.lastAccess = Date.now();
    else meta.push({ key: cacheKey, size: blob.size, lastAccess: Date.now() });
    writeMeta(userId, meta);
    return blob;
  } catch {
    return null;
  }
}

export async function storeCachedTtsAudio(cacheKey: string, blob: Blob): Promise<void> {
  const userId = activeOfflineUserId();
  if (!userId || !('caches' in window) || blob.size > MAX_TTS_CACHE_BYTES) return;
  try {
    const cache = await caches.open(ebookTtsCacheName);
    const url = cacheEntryUrl(userId, cacheKey);
    await cache.put(
      url,
      new Response(blob, {
        headers: { 'Content-Type': blob.type || 'audio/ogg' },
      }),
    );
    const meta = readMeta(userId).filter((item) => item.key !== cacheKey);
    meta.push({ key: cacheKey, size: blob.size, lastAccess: Date.now() });
    meta.sort((a, b) => a.lastAccess - b.lastAccess);
    let total = meta.reduce((sum, item) => sum + item.size, 0);
    while (total > MAX_TTS_CACHE_BYTES && meta.length > 1) {
      const oldest = meta.shift()!;
      total -= oldest.size;
      await cache.delete(cacheEntryUrl(userId, oldest.key)).catch(() => {});
    }
    writeMeta(userId, meta);
  } catch {
    // Cache writes are opportunistic.
  }
}

export async function fetchTtsPreferences(
  bookId: string,
  signal?: AbortSignal,
): Promise<BookTtsPreferences> {
  const result = await api<Partial<BookTtsPreferences>>(
    `/books/${encodeURIComponent(bookId)}/tts-preferences`,
    { signal },
  );
  const voice = EBOOK_VOICE_IDS.includes(result.voice_id as EbookVoiceId)
    ? (result.voice_id as EbookVoiceId)
    : 'warm_narrator';
  const speed =
    typeof result.speed === 'number' && result.speed >= 0.5 && result.speed <= 2 ? result.speed : 1;
  const target_lang =
    result.target_lang === 'zh-CN' || result.target_lang === 'en' ? result.target_lang : null;
  return { voice_id: voice, speed, target_lang };
}

export async function saveTtsPreferences(
  bookId: string,
  prefs: BookTtsPreferences,
): Promise<BookTtsPreferences> {
  // Always transmit only the 3 contract fields — never engine_mode (D7A).
  return api<BookTtsPreferences>(`/books/${encodeURIComponent(bookId)}/tts-preferences`, {
    method: 'PUT',
    body: JSON.stringify({
      voice_id: prefs.voice_id,
      speed: prefs.speed,
      target_lang: prefs.target_lang,
    }),
  });
}

function sleep(ms: number, signal: AbortSignal): Promise<void> {
  return new Promise((resolve, reject) => {
    if (signal.aborted) {
      reject(new DOMException('Aborted', 'AbortError'));
      return;
    }
    const timer = window.setTimeout(() => {
      signal.removeEventListener('abort', onAbort);
      resolve();
    }, ms);
    const onAbort = () => {
      window.clearTimeout(timer);
      reject(new DOMException('Aborted', 'AbortError'));
    };
    signal.addEventListener('abort', onAbort, { once: true });
  });
}

async function pollReady<T extends { status: 'ready' | 'queued' }>(
  request: () => Promise<T>,
  signal: AbortSignal,
  onQueued?: () => void,
  maxWaitMs = DEFAULT_WAIT_MS,
): Promise<Extract<T, { status: 'ready' }>> {
  const deadline = performance.now() + maxWaitMs;
  let delayMs = 500;
  for (;;) {
    const result = await request();
    if (result.status === 'ready') return result as Extract<T, { status: 'ready' }>;
    onQueued?.();
    const remaining = deadline - performance.now();
    if (remaining <= 0) {
      throw new ApiError(502, 'ebook_worker_failed', 'ebook_worker_failed');
    }
    await sleep(Math.min(delayMs, remaining), signal);
    delayMs = 1000;
  }
}

export async function requestParagraphTts(
  bookId: string,
  spineIndex: number,
  blockIndex: number,
  voiceId: EbookVoiceId,
  prefetch: number,
  signal: AbortSignal,
  onQueued?: () => void,
): Promise<{
  cacheKey: string;
  audioUrl: string;
  durationMs: number;
  source: 'cache' | 'worker';
}> {
  const result = await pollReady<ParagraphResponse>(
    () =>
      api<ParagraphResponse>(`/books/${encodeURIComponent(bookId)}/ebook/tts`, {
        method: 'POST',
        signal,
        body: JSON.stringify({
          spine_index: spineIndex,
          block_index: blockIndex,
          voice_id: voiceId,
          prefetch: Math.max(0, Math.min(3, Math.trunc(prefetch))),
        }),
      }),
    signal,
    onQueued,
  );
  return {
    cacheKey: result.cache_key,
    audioUrl: result.audio_url,
    durationMs: result.duration_ms,
    source: result.source,
  };
}

export async function fetchParagraphAudioSrc(
  cacheKey: string,
  audioUrl: string,
  signal: AbortSignal,
): Promise<{ url: string; revoke: boolean }> {
  const cached = await readCachedTtsAudio(cacheKey);
  if (cached) {
    return { url: URL.createObjectURL(cached), revoke: true };
  }
  const response = await fetch(audioUrl, {
    credentials: 'same-origin',
    signal,
    headers: { 'X-Wildstring-Client': 'web' },
  });
  if (!response.ok) {
    throw new ApiError(response.status, `HTTP ${response.status}`);
  }
  const blob = await response.blob();
  void storeCachedTtsAudio(cacheKey, blob);
  return { url: URL.createObjectURL(blob), revoke: true };
}

export async function requestParagraphTranslation(
  bookId: string,
  spineIndex: number,
  blockIndex: number,
  targetLang: EbookTargetLang,
  signal: AbortSignal,
  onQueued?: () => void,
): Promise<{ translation: string; source: 'cache' | 'worker' | 'model'; model: string }> {
  const result = await pollReady<TranslationResponse>(
    () =>
      api<TranslationResponse>(`/books/${encodeURIComponent(bookId)}/ebook/translate`, {
        method: 'POST',
        signal,
        body: JSON.stringify({
          spine_index: spineIndex,
          block_index: blockIndex,
          target_lang: targetLang,
        }),
      }),
    signal,
    onQueued,
  );
  return { translation: result.translation, source: result.source, model: result.model };
}

export type NarrationErrorKind =
  'unavailable' | 'viewOnly' | 'empty' | 'tooLarge' | 'quota' | 'failed';

export function classifyNarrationError(cause: unknown): NarrationErrorKind {
  if (cause instanceof ApiError) {
    const code = cause.code;
    if (
      cause.status === 503 ||
      code === 'tts_worker_unavailable' ||
      code === 'translation_provider_unavailable'
    ) {
      return 'unavailable';
    }
    if (cause.status === 403 || code === 'permission_denied') return 'viewOnly';
    if (code === 'empty_tts_block' || code === 'empty_translation_block') return 'empty';
    if (code === 'ebook_block_too_large') return 'tooLarge';
    if (cause.status === 429) return 'quota';
  }
  return 'failed';
}
