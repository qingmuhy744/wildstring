const assert = require('node:assert/strict');
const { spawn } = require('node:child_process');
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const test = require('node:test');

const RUNTIME_DIR = path.resolve(__dirname, '..');
const PAYLOAD_CHARS = 512 * 1024;

function runEntrypointWithLargeMock(scriptName, requestPath, mockModuleIds) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'wildstring-flush-'));
  const preload = path.join(dir, 'preload.cjs');
  const scriptPath = path.join(RUNTIME_DIR, scriptName);
  const largeString = 'x'.repeat(PAYLOAD_CHARS);
  const assignments = mockModuleIds
    .map(
      (moduleId) => `
(() => {
  const resolved = require.resolve(${JSON.stringify(moduleId)}, { paths: [${JSON.stringify(RUNTIME_DIR)}] });
  require(resolved);
  require.cache[resolved].exports = async () => ({
    status: 200,
    body: {
      code: 200,
      error_code: 0,
      candidates: [{ id: 88, accesskey: 'mock-key' }],
      decodeContent: ${JSON.stringify(largeString)},
      payload: ${JSON.stringify(largeString)},
    },
  });
})();`,
    )
    .join('\n');
  fs.writeFileSync(preload, assignments, 'utf8');

  return new Promise((resolve, reject) => {
    const child = spawn(process.execPath, ['-r', preload, scriptPath], {
      cwd: RUNTIME_DIR,
      stdio: ['pipe', 'pipe', 'pipe'],
    });
    const out = [];
    const err = [];
    child.stdout.on('data', (chunk) => out.push(chunk));
    child.stderr.on('data', (chunk) => err.push(chunk));
    child.on('error', (error) => {
      fs.rmSync(dir, { recursive: true, force: true });
      reject(error);
    });
    child.on('close', (code) => {
      fs.rmSync(dir, { recursive: true, force: true });
      resolve({
        code,
        stdout: Buffer.concat(out).toString('utf8'),
        stderr: Buffer.concat(err).toString('utf8'),
      });
    });
    child.stdin.end(JSON.stringify({ path: requestPath, parameters: {}, cookie: '' }));
  });
}

test('netease.cjs flushes >512 KiB JSON stdout cleanly before exiting', async () => {
  const result = await runEntrypointWithLargeMock('netease.cjs', '/cloudsearch', [
    '@wildstring/netease-metadata/module/cloudsearch',
  ]);
  assert.equal(result.code, 0, result.stderr);
  assert.ok(Buffer.byteLength(result.stdout, 'utf8') > PAYLOAD_CHARS);
  const parsed = JSON.parse(result.stdout);
  assert.equal(parsed.payload.length, PAYLOAD_CHARS);
});

test('kugou.cjs flushes >512 KiB JSON stdout cleanly on /search and /lyric/combined', async () => {
  const searchResult = await runEntrypointWithLargeMock('kugou.cjs', '/search', [
    '@wildstring/kugou-metadata/module/search',
  ]);
  assert.equal(searchResult.code, 0, searchResult.stderr);
  assert.ok(Buffer.byteLength(searchResult.stdout, 'utf8') > PAYLOAD_CHARS);
  assert.equal(JSON.parse(searchResult.stdout).payload.length, PAYLOAD_CHARS);

  const combinedResult = await runEntrypointWithLargeMock('kugou.cjs', '/lyric/combined', [
    '@wildstring/kugou-metadata/module/search_lyric',
    '@wildstring/kugou-metadata/module/lyric',
  ]);
  assert.equal(combinedResult.code, 0, combinedResult.stderr);
  assert.ok(Buffer.byteLength(combinedResult.stdout, 'utf8') > PAYLOAD_CHARS);
  const parsed = JSON.parse(combinedResult.stdout);
  assert.equal(parsed.lyric_id, '88');
  assert.equal(parsed.decodeContent.length, PAYLOAD_CHARS);
});
