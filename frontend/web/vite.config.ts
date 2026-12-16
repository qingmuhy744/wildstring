import react from '@vitejs/plugin-react';
import { defineConfig, loadEnv } from 'vite';
import { createHash } from 'node:crypto';
import { execFileSync } from 'node:child_process';
import { existsSync, readFileSync } from 'node:fs';
import { fileURLToPath } from 'node:url';

export default defineConfig(({ command, mode }) => {
  const env = command === 'serve' ? loadEnv(mode, '../..', 'WILDSTRING_') : {};
  const identityScript = fileURLToPath(new URL('../../scripts/build_identity.py', import.meta.url));
  const identityFile = fileURLToPath(new URL('./build-info.json', import.meta.url));
  const build = existsSync(identityScript)
    ? JSON.parse(execFileSync('python3', [identityScript], { encoding: 'utf8' }))
    : existsSync(identityFile)
      ? JSON.parse(readFileSync(identityFile, 'utf8'))
      : { build_number: null, commit_sha: null, commit_time: null, dirty: false };
  return {
    envDir: command === 'build' ? false : undefined,
    define: { __WILDSTRING_BUILD__: JSON.stringify(build) },
    plugins: [
      react(),
      {
        name: 'wildstring-offline-shell',
        generateBundle(_options, bundle) {
          const publicFiles = [
            '/favicon.ico',
            '/favicon.svg',
            '/manifest.webmanifest',
            '/apple-touch-icon.png',
            '/icon-192.png',
            '/icon-512.png',
            '/icon-maskable.png',
          ];
          const files = [
            '/',
            '/index.html',
            ...publicFiles,
            ...Object.keys(bundle)
              .filter((name) => /\.(js|css|svg|ico|png)$/.test(name))
              .map((name) => `/${name}`),
          ];
          // The manifest, HTML and app icons have stable URLs across updates.
          const hash = createHash('sha256').update(JSON.stringify(files));
          for (const path of [...publicFiles, '/index.html']) {
            hash.update(
              readFileSync(
                new URL(
                  path === '/index.html' ? './index.html' : './public' + path,
                  import.meta.url,
                ),
              ),
            );
          }
          const version = hash.digest('hex').slice(0, 16);
          this.emitFile({
            type: 'asset',
            fileName: 'sw.js',
            source: `
const STATIC = ${JSON.stringify(files)};
const CACHE = 'wildstring-shell-' + ${JSON.stringify(version)};
async function install() {
  const cache = await caches.open(CACHE);
  const previous = (await caches.keys()).find(key => key.startsWith('wildstring-shell-') && key !== CACHE);
  const old = previous && await caches.open(previous);
  await Promise.all(STATIC.map(async path => {
    // Only the build's hashed asset URLs are immutable. Always refresh the shell and icons.
    const existing = old && path.startsWith('/assets/') && await old.match(path);
    if (existing) await cache.put(path, existing);
    else await cache.add(new Request(path, {cache: 'reload'}));
  }));
  await self.skipWaiting();
}
self.addEventListener('install', event => event.waitUntil(install()));
self.addEventListener('activate', event => { event.waitUntil(caches.keys().then(keys => Promise.all(keys.filter(key => key.startsWith('wildstring-shell-') && key !== CACHE).map(key => caches.delete(key)))).then(() => self.clients.claim())); });
self.addEventListener('fetch', event => {
  const url = new URL(event.request.url);
  if (event.request.method !== 'GET' || url.origin !== location.origin || url.pathname.startsWith('/api/') || !STATIC.includes(url.pathname)) return;
  if (event.request.mode === 'navigate') event.respondWith(fetch(event.request, {cache: 'no-cache'}).catch(() => caches.match('/index.html')));
  else event.respondWith(caches.match(event.request).then(cached => cached || fetch(event.request)));
});`,
          });
        },
      },
    ],
    server: {
      port: 18781,
      strictPort: true,
      proxy: {
        '/health': `http://127.0.0.1:${env.WILDSTRING_PORT || '18780'}`,
        '/api': `http://127.0.0.1:${env.WILDSTRING_PORT || '18780'}`,
      },
    },
  };
});
