import { execFileSync } from 'node:child_process';
import type { Track } from '../src/api';

// The Go host invokes the executable once per request with JSON on stdin.
export function pluginZip(
  id: string,
  name: string,
  {
    version = '1.0.0',
    track,
    slow = false,
    qrLogin = false,
  }: {
    version?: string;
    track?: Pick<Track, 'title' | 'artists' | 'duration_ms'>;
    slow?: boolean;
    qrLogin?: boolean;
  } = {},
) {
  const manifest = {
    id,
    name,
    version,
    api_version: 3,
    runtime: 'native',
    entrypoint: 'fixture',
    capabilities: qrLogin ? ['lyrics', 'qr_login'] : ['lyrics'],
    settings: qrLogin ? [{ key: 'cookie', type: 'secret', label: 'Cookie' }] : [],
    license: 'GPL-3.0-only',
    upstream: 'https://example.com/plugin',
  };
  const candidates = track
    ? [
        {
          id: 'song',
          title: track.title,
          artists: track.artists,
          duration_ms: track.duration_ms,
          source_url: 'https://example.com/song',
        },
      ]
    : [];
  const guest = `#!/bin/sh
case "$(cat)" in
  *'"method":"auth_qr_start"'*)
    echo '{"value":{"qr_url":"https://example.org/login","session":{"stage":"new"},"hint":"请使用合成来源扫码"}}' ;;
  *'"stage":"new"'*)
    echo '{"value":{"status":"scanned","session":{"stage":"scanned"}}}' ;;
  *'"method":"auth_qr_poll"'*)
    echo '{"value":{"status":"authorized","secrets":{"cookie":"synthetic-cookie"}}}' ;;
  *'"method":"search"'*)
    ${slow ? 'sleep 5' : ''}
    cat <<'RESPONSE'
${JSON.stringify({ value: candidates })}
RESPONSE
    ;;
  *'"method":"lyrics"'*)
    echo '{"value":{"format":"yrc","original":"[1000,1000](1000,1000,0)Synthetic lyric","translation":"[00:01]合成中文译文"}}' ;;
  *) echo '{"value":[]}' ;;
esac
`;
  return execFileSync(
    'python3',
    [
      '-c',
      `
import json, sys, zipfile
manifest, guest = json.load(sys.stdin)
with zipfile.ZipFile(sys.stdout.buffer, 'w') as archive:
    archive.writestr('manifest.json', json.dumps(manifest))
    archive.writestr('fixture', guest)
`,
    ],
    { input: JSON.stringify([manifest, guest]) },
  );
}
