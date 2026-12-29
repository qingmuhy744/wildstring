export type UploadFile = {
  file: File;
  relativePath: string;
  lyrics?: File;
  cover?: File;
};

const audio = ['.mp3', '.flac', '.m4a'];
const lyrics = ['.lrc', '.lryc', '.txt'];
const images = ['.jpg', '.jpeg', '.png'];
export const managementFiles = [...audio, ...lyrics];
export const addFiles = [...managementFiles, ...images];

/** Match only siblings from this selection. Never send a client directory to the add endpoint. */
export function pairMusicFiles(files: UploadFile[]): UploadFile[] {
  const siblings = new Map<string, File>();
  const tracks: UploadFile[] = [];
  for (const item of files) {
    const name = item.file.name.toLowerCase();
    const ext = name.slice(name.lastIndexOf('.'));
    if (audio.includes(ext)) tracks.push(item);
    else if (lyrics.includes(ext) || images.includes(ext)) {
      const dir = item.relativePath.slice(0, -item.file.name.length);
      siblings.set(dir + name, item.file);
    }
  }
  for (const track of tracks) {
    const dir = track.relativePath.slice(0, -track.file.name.length);
    const stem = track.file.name.toLowerCase().slice(0, track.file.name.lastIndexOf('.'));
    const find = (bases: string[], extensions: string[]) => {
      for (const base of bases) {
        for (const ext of extensions) {
          const file = siblings.get(dir + base + ext);
          if (file) return file;
        }
      }
    };
    track.lyrics = find([stem], lyrics);
    track.cover = find([stem, 'cover', 'folder', 'front'], images);
  }
  return tracks;
}

async function readEntry(entry: FileSystemEntry, prefix = ''): Promise<UploadFile[]> {
  if (entry.isFile) {
    const file = await new Promise<File>((resolve, reject) =>
      (entry as FileSystemFileEntry).file(resolve, reject),
    );
    return [{ file, relativePath: prefix + file.name }];
  }
  const reader = (entry as FileSystemDirectoryEntry).createReader();
  const results: UploadFile[] = [];
  for (;;) {
    const batch = await new Promise<FileSystemEntry[]>((resolve, reject) =>
      reader.readEntries(resolve, reject),
    );
    if (!batch.length) return results;
    const nested = await Promise.all(
      batch.map((child) => readEntry(child, prefix + entry.name + '/')),
    );
    for (const list of nested) for (const item of list) results.push(item);
  }
}

export function selectedFiles(files: FileList): UploadFile[] {
  return Array.from(files, (file) => ({
    file,
    relativePath: file.webkitRelativePath || file.name,
  }));
}

// Capture all entries before the browser releases the drag data store.
export async function droppedFiles(data: DataTransfer): Promise<UploadFile[]> {
  if (!data.items.length) return selectedFiles(data.files);
  const groups = await Promise.all(
    Array.from(data.items, (item) => {
      const entry = item.webkitGetAsEntry?.();
      if (entry) return readEntry(entry);
      const file = item.getAsFile();
      return file ? [{ file, relativePath: file.name }] : [];
    }),
  );
  return groups.flat();
}
