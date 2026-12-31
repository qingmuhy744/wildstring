import { useSyncExternalStore } from 'react';
import { api, ApiError, NetworkError, parseApiError } from './api';
import i18n from './i18n';
import { libraryUser, managementLibrary } from './library-context';
import type { UploadFile } from './upload-files';

export type UploadStatus =
  'pending' | 'review' | 'conflict' | 'uploading' | 'imported' | 'duplicate' | 'error';

export type UploadPhase = 'uploading' | 'processing';

export interface UploadItem extends UploadFile {
  status: UploadStatus;
  phase?: UploadPhase;
  loadedBytes: number;
  totalBytes: number;
  error?: string;
}

export interface UploadProgressSample {
  loaded: number;
  total: number;
  phase: UploadPhase;
}

export function itemTotalBytes(item: Pick<UploadFile, 'file' | 'lyrics' | 'cover'>): number {
  return item.file.size + (item.lyrics?.size ?? 0) + (item.cover?.size ?? 0);
}

export function uploadFormWithProgress<T>(
  path: string,
  body: FormData,
  options: {
    libraryId?: string | null;
    signal?: AbortSignal;
    stallTimeoutMs?: number;
    processingTimeoutMs?: number;
    onProgress?: (sample: UploadProgressSample) => void;
  } = {},
): Promise<T> {
  const expectedOwner = libraryUser();
  const libraryId =
    options.libraryId ??
    (path.startsWith('/manage/') || path.startsWith('/agent/metadata-review')
      ? managementLibrary()
      : undefined);
  const stallTimeoutMs = options.stallTimeoutMs ?? 45_000;
  const processingTimeoutMs = options.processingTimeoutMs ?? 300_000;

  return new Promise<T>((resolve, reject) => {
    const signal = options.signal;
    if (signal?.aborted) {
      reject(new DOMException('Aborted', 'AbortError'));
      return;
    }
    const xhr = new XMLHttpRequest();
    xhr.open('POST', `/api/v1${path}`, true);
    xhr.withCredentials = true;
    xhr.setRequestHeader('X-Wildstring-Client', 'web');
    if (expectedOwner && !path.startsWith('/auth/')) {
      xhr.setRequestHeader('X-Wildstring-Account', expectedOwner);
    }
    if (libraryId) {
      xhr.setRequestHeader('X-Wildstring-Library', libraryId);
    }

    let settled = false;
    let lastTotal = 0;
    let lastLoaded = -1;
    let currentPhase: UploadPhase = 'uploading';
    let stallTimedOut = false;
    let watchdog: ReturnType<typeof setTimeout> | null = null;
    const clearWatchdog = () => {
      if (watchdog !== null) {
        clearTimeout(watchdog);
        watchdog = null;
      }
    };
    const cleanup = () => {
      clearWatchdog();
      if (signal) signal.removeEventListener('abort', onAbort);
    };
    const fail = (err: unknown) => {
      if (settled) return;
      settled = true;
      cleanup();
      reject(err);
    };
    const armWatchdog = (ms: number) => {
      clearWatchdog();
      if (ms <= 0 || settled) return;
      watchdog = setTimeout(() => {
        if (settled) return;
        stallTimedOut = true;
        xhr.abort();
        fail(
          new NetworkError(
            i18n.t(
              currentPhase === 'processing'
                ? 'musicUploader.processingTimeout'
                : 'musicUploader.uploadStalled',
            ),
          ),
        );
      }, ms);
    };
    const onAbort = () => {
      xhr.abort();
      fail(new DOMException('Aborted', 'AbortError'));
    };
    if (signal) {
      signal.addEventListener('abort', onAbort, { once: true });
    }

    xhr.upload.onprogress = (event) => {
      if (settled || !event.lengthComputable) return;
      lastTotal = event.total;
      const loaded = Math.min(event.loaded, event.total);
      const nextPhase: UploadPhase = loaded >= event.total ? 'processing' : 'uploading';
      if (nextPhase === 'processing') {
        if (currentPhase !== 'processing') {
          currentPhase = 'processing';
          armWatchdog(processingTimeoutMs);
        }
      } else if (loaded > lastLoaded) {
        lastLoaded = loaded;
        armWatchdog(stallTimeoutMs);
      }
      options.onProgress?.({
        loaded,
        total: event.total,
        phase: nextPhase,
      });
    };
    xhr.upload.onload = () => {
      if (settled) return;
      if (currentPhase !== 'processing') {
        currentPhase = 'processing';
        armWatchdog(processingTimeoutMs);
      }
      options.onProgress?.({
        loaded: lastTotal,
        total: lastTotal,
        phase: 'processing',
      });
    };
    xhr.onerror = () => {
      if (expectedOwner !== libraryUser()) {
        fail(new DOMException('Account changed', 'AbortError'));
        return;
      }
      fail(new NetworkError(i18n.t('api.networkFailed')));
    };
    xhr.onabort = () => {
      if (stallTimedOut) return;
      fail(new DOMException('Aborted', 'AbortError'));
    };
    xhr.onload = () => {
      if (settled) return;
      settled = true;
      cleanup();
      if (expectedOwner !== libraryUser()) {
        reject(new DOMException('Account changed', 'AbortError'));
        return;
      }
      const payload = xhr.status === 204 ? '' : xhr.responseText;
      if (xhr.status < 200 || xhr.status >= 300) {
        if (xhr.status === 401 && path !== '/auth/login') {
          window.dispatchEvent(new Event('wildstring:unauthorized'));
        }
        reject(parseApiError(path, xhr.status, payload, (name) => xhr.getResponseHeader(name)));
        return;
      }
      try {
        resolve(xhr.status === 204 ? (undefined as T) : JSON.parse(payload));
      } catch (err) {
        reject(err);
      }
    };
    armWatchdog(stallTimeoutMs);
    xhr.send(body);
  });
}

export interface PersistentUploadSnapshot {
  items: UploadItem[];
  importedTrackIds: string[];
  libraryId: string | null;
  uploading: boolean;
  message: string;
  overrideArtist: string;
  overrideAlbum: string;
  completedCount: number;
  uploadedBytes: number;
  totalBytes: number;
  percent: number;
  speedBps: number;
  etaSeconds: number | null;
}

const INITIAL_SNAPSHOT: PersistentUploadSnapshot = {
  items: [],
  importedTrackIds: [],
  libraryId: null,
  uploading: false,
  message: '',
  overrideArtist: '',
  overrideAlbum: '',
  completedCount: 0,
  uploadedBytes: 0,
  totalBytes: 0,
  percent: 0,
  speedBps: 0,
  etaSeconds: null,
};

let state: PersistentUploadSnapshot = INITIAL_SNAPSHOT;
const listeners = new Set<() => void>();
let activeControllers = new Set<AbortController>();
let abortedByUser = false;
let beforeUnloadBound = false;
let speedSamples: { t: number; bytes: number }[] = [];
let onUploadedCallback: (() => void) | null = null;
let uploadSession = 0;

function onBeforeUnload(event: BeforeUnloadEvent) {
  event.preventDefault();
  event.returnValue = '';
}

function syncBeforeUnload(uploading: boolean) {
  if (typeof window === 'undefined') return;
  if (uploading && !beforeUnloadBound) {
    window.addEventListener('beforeunload', onBeforeUnload);
    beforeUnloadBound = true;
  } else if (!uploading && beforeUnloadBound) {
    window.removeEventListener('beforeunload', onBeforeUnload);
    beforeUnloadBound = false;
  }
}

function recompute(
  items: UploadItem[],
  uploading: boolean,
  now = performance.now(),
): Pick<
  PersistentUploadSnapshot,
  'completedCount' | 'uploadedBytes' | 'totalBytes' | 'percent' | 'speedBps' | 'etaSeconds'
> {
  const totalBytes = items.reduce((sum, item) => sum + item.totalBytes, 0);
  let uploadedBytes = 0;
  let completedCount = 0;
  for (const item of items) {
    if (
      item.status === 'imported' ||
      item.status === 'duplicate' ||
      item.status === 'review' ||
      item.status === 'conflict' ||
      item.status === 'error'
    ) {
      completedCount += 1;
      uploadedBytes += item.totalBytes;
    } else if (item.status === 'uploading') {
      uploadedBytes += Math.min(item.loadedBytes, item.totalBytes);
    }
  }
  const percent =
    totalBytes > 0 ? Math.min(100, Math.round((uploadedBytes / totalBytes) * 100)) : 0;

  let speedBps = 0;
  let etaSeconds: number | null = null;
  if (uploading) {
    const last = speedSamples[speedSamples.length - 1];
    if (!last || now - last.t >= 200) {
      speedSamples.push({ t: now, bytes: uploadedBytes });
    } else {
      last.bytes = uploadedBytes;
    }
    const cutoff = now - 3500;
    while (speedSamples.length > 2 && speedSamples[0].t < cutoff) {
      speedSamples.shift();
    }
    if (speedSamples.length >= 2) {
      const oldest = speedSamples[0];
      const dt = (now - oldest.t) / 1000;
      const db = uploadedBytes - oldest.bytes;
      if (dt > 0.25 && db > 0) {
        speedBps = db / dt;
        const remaining = Math.max(0, totalBytes - uploadedBytes);
        etaSeconds = remaining > 0 ? Math.ceil(remaining / speedBps) : 0;
      }
    }
  }
  return { completedCount, uploadedBytes, totalBytes, percent, speedBps, etaSeconds };
}

function emit(patch: Partial<PersistentUploadSnapshot>) {
  const nextItems = patch.items ?? state.items;
  const uploading = patch.uploading ?? state.uploading;
  state = {
    ...state,
    ...patch,
    uploading,
    ...recompute(nextItems, uploading),
  };
  syncBeforeUnload(uploading);
  for (const listener of listeners) listener();
}

export function subscribeMusicUploads(listener: () => void): () => void {
  listeners.add(listener);
  return () => listeners.delete(listener);
}

export function getMusicUploadsSnapshot(): PersistentUploadSnapshot {
  return state;
}

export function useMusicUploads(): PersistentUploadSnapshot {
  return useSyncExternalStore(
    subscribeMusicUploads,
    getMusicUploadsSnapshot,
    getMusicUploadsSnapshot,
  );
}

export function stageMusicUploads(
  selection: UploadFile[],
  libraryId: string,
  emptyMessage: string,
) {
  if (state.uploading || managementLibrary() !== libraryId) return;
  if (state.libraryId && state.libraryId !== libraryId) clearMusicUploads();
  const additions: UploadItem[] = selection.map((item) => ({
    ...item,
    status: 'pending',
    loadedBytes: 0,
    totalBytes: itemTotalBytes(item),
  }));
  emit({
    libraryId,
    items: [...state.items, ...additions],
    message: additions.length ? '' : emptyMessage,
  });
}

export function setMusicUploadMessage(message: string) {
  emit({ message });
}

export function setMusicUploadOverrides(artist: string, album: string) {
  emit({ overrideArtist: artist, overrideAlbum: album });
}

export function clearMusicUploads() {
  if (state.uploading) return;
  speedSamples = [];
  emit({ ...INITIAL_SNAPSHOT });
}

export function cancelMusicUploads() {
  if (!state.uploading) return;
  abortedByUser = true;
  for (const controller of activeControllers) controller.abort();
}

export function resetMusicUploadManager() {
  uploadSession += 1;
  abortedByUser = true;
  for (const controller of activeControllers) controller.abort();
  activeControllers = new Set();
  speedSamples = [];
  onUploadedCallback = null;
  state = INITIAL_SNAPSHOT;
  syncBeforeUnload(false);
  for (const listener of listeners) listener();
}

export function startMusicUploads(libraryId: string, onUploaded: () => void) {
  if (state.uploading || state.libraryId !== libraryId) return;
  const queue = state.items
    .map((item, index) => ({ item, index }))
    .filter(({ item }) => item.status === 'pending' || item.status === 'error');
  if (!queue.length) return;

  const isLyric = (file: File) => /\.(lrc|lryc|txt)$/i.test(file.name);
  const audioQueue = queue.filter(({ item }) => !isLyric(item.file));
  const lyricQueue = queue.filter(({ item }) => isLyric(item.file));

  const session = ++uploadSession;
  onUploadedCallback = onUploaded;
  abortedByUser = false;
  activeControllers = new Set();

  const resetItems = state.items.slice();
  for (const { index } of queue) {
    resetItems[index] = {
      ...resetItems[index],
      status: 'pending',
      phase: undefined,
      loadedBytes: 0,
      error: undefined,
    };
  }
  const initialUploadedBytes = resetItems.reduce((sum, item) => {
    if (
      item.status === 'imported' ||
      item.status === 'duplicate' ||
      item.status === 'review' ||
      item.status === 'conflict'
    ) {
      return sum + item.totalBytes;
    }
    return sum;
  }, 0);
  speedSamples = [{ t: performance.now(), bytes: initialUploadedBytes }];
  emit({
    libraryId,
    items: resetItems,
    uploading: true,
    message: '',
  });

  const patchItem = (index: number, patch: Partial<UploadItem>) => {
    if (session !== uploadSession) return;
    const next = state.items.slice();
    if (!next[index]) return;
    next[index] = { ...next[index], ...patch };
    emit({ items: next });
  };

  let imported = false;
  const importedTrackIds = new Set(state.importedTrackIds);
  const runOne = async ({ item, index }: { item: UploadItem; index: number }) => {
    if (session !== uploadSession || abortedByUser) return;
    const controller = new AbortController();
    activeControllers.add(controller);
    patchItem(index, { status: 'uploading', phase: 'uploading', loadedBytes: 0, error: undefined });
    const body = new FormData();
    body.append('file', item.file, item.file.name);
    body.append('relative_path', item.relativePath);
    if (state.overrideArtist.trim()) body.append('override_artist', state.overrideArtist.trim());
    if (state.overrideAlbum.trim()) body.append('override_album', state.overrideAlbum.trim());
    try {
      const { status, id } = await uploadFormWithProgress<{
        status: 'imported' | 'duplicate' | 'pending' | 'conflict';
        id?: string;
      }>('/manage/library/upload?library_id=' + encodeURIComponent(libraryId), body, {
        libraryId,
        signal: controller.signal,
        onProgress: ({ loaded, total, phase }) => {
          const scaled =
            total > 0 && item.totalBytes > 0
              ? Math.min(item.totalBytes, Math.round((loaded / total) * item.totalBytes))
              : item.totalBytes;
          patchItem(index, {
            phase,
            loadedBytes: phase === 'processing' ? item.totalBytes : scaled,
          });
        },
      });
      patchItem(index, {
        status: status === 'pending' ? 'review' : status,
        phase: undefined,
        loadedBytes: item.totalBytes,
      });
      if (status === 'imported') {
        imported = true;
        // A standalone lyric upload returns the existing song's ID too.
        if (id && !isLyric(item.file)) importedTrackIds.add(id);
      }
    } catch (reason) {
      if (controller.signal.aborted || abortedByUser) {
        patchItem(index, { status: 'pending', phase: undefined, loadedBytes: 0 });
        return;
      }
      if (reason instanceof ApiError && reason.status === 403) {
        resetMusicUploadManager();
        setMusicUploadMessage(reason.message);
        return;
      }
      patchItem(index, {
        status: 'error',
        phase: undefined,
        loadedBytes: 0,
        error: reason instanceof Error ? reason.message : i18n.t('musicUploader.uploadFailed'),
      });
    } finally {
      activeControllers.delete(controller);
    }
  };

  const runPool = async (entries: { item: UploadItem; index: number }[], concurrency: number) => {
    let cursor = 0;
    const worker = async () => {
      while (cursor < entries.length && !abortedByUser && session === uploadSession) {
        const current = entries[cursor++];
        await runOne(current);
      }
    };
    const workers = Array.from({ length: Math.min(concurrency, entries.length) }, () => worker());
    await Promise.all(workers);
  };

  void (async () => {
    let remainingAudio = audioQueue;
    if (audioQueue.length) {
      const existingPaths = new Set<string>();
      const checkController = new AbortController();
      activeControllers.add(checkController);
      try {
        for (let offset = 0; offset < audioQueue.length; offset += 500) {
          if (abortedByUser || session !== uploadSession) break;
          const batch = audioQueue.slice(offset, offset + 500);
          const result = await api<{ existing?: string[] }>(
            '/manage/library/upload/check?library_id=' + encodeURIComponent(libraryId),
            {
              method: 'POST',
              libraryId,
              signal: checkController.signal,
              body: JSON.stringify({
                items: batch.map(({ item }) => ({
                  relative_path: item.relativePath,
                  size_bytes: item.file.size,
                })),
              }),
            },
          );
          for (const rel of result.existing ?? []) existingPaths.add(rel);
        }
      } catch (reason) {
        if (checkController.signal.aborted || abortedByUser || session !== uploadSession) {
          if (session === uploadSession) {
            speedSamples = [];
            emit({ uploading: false, message: i18n.t('musicUploader.stopped') });
          }
          return;
        }
        if (reason instanceof ApiError && (reason.status === 401 || reason.status === 403)) {
          resetMusicUploadManager();
          setMusicUploadMessage(reason.message);
          return;
        }
        // Gracefully fall back to regular upload if pre-flight check is unavailable.
      } finally {
        activeControllers.delete(checkController);
      }
      if (abortedByUser || session !== uploadSession) {
        if (session === uploadSession) {
          speedSamples = [];
          emit({ uploading: false, message: i18n.t('musicUploader.stopped') });
        }
        return;
      }
      if (existingPaths.size > 0) {
        const nextItems = state.items.slice();
        remainingAudio = [];
        for (const entry of audioQueue) {
          if (existingPaths.has(entry.item.relativePath)) {
            nextItems[entry.index] = {
              ...nextItems[entry.index],
              status: 'duplicate',
              phase: undefined,
              loadedBytes: entry.item.totalBytes,
              error: undefined,
            };
          } else {
            remainingAudio.push(entry);
          }
        }
        const baseline = nextItems.reduce((sum, item) => {
          if (
            item.status === 'imported' ||
            item.status === 'duplicate' ||
            item.status === 'review' ||
            item.status === 'conflict'
          ) {
            return sum + item.totalBytes;
          }
          return sum;
        }, 0);
        speedSamples = [{ t: performance.now(), bytes: baseline }];
        emit({ items: nextItems });
      }
    }
    if (remainingAudio.length) {
      await runPool(remainingAudio, 2);
    }
    if (!abortedByUser && session === uploadSession && lyricQueue.length) {
      await runPool(lyricQueue, 2);
    }
    if (session !== uploadSession) return;
    speedSamples = [];
    emit({
      uploading: false,
      importedTrackIds: [...importedTrackIds],
      message: abortedByUser ? i18n.t('musicUploader.stopped') : '',
    });
    if (imported) onUploadedCallback?.();
  })();
}
