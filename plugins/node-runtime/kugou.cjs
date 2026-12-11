// Only metadata and lyrics endpoints are included in this provider-owned executable bundle.
const request = require('@wildstring/kugou-metadata/util/request').createRequest;
const { paced, observeAxios } = require('./rate.cjs');
observeAxios(require('axios'));
const methods = {
  '/search': require('@wildstring/kugou-metadata/module/search'),
  '/krm/audio': require('@wildstring/kugou-metadata/module/krm_audio'),
  '/search/lyric': require('@wildstring/kugou-metadata/module/search_lyric'),
  '/lyric': require('@wildstring/kugou-metadata/module/lyric'),
};
console.log = console.info = console.warn = console.error = () => {};
let input = '';
function finish(payload) {
  process.stdout.end(JSON.stringify(payload), () => {
    process.exit(0);
  });
}
process.stdin.setEncoding('utf8');
process.stdin.on('data', (chunk) => {
  input += chunk;
  if (input.length > 100000) process.exit(1);
});
process.stdin.on('end', async () => {
  try {
    const data = JSON.parse(input);
    const cookie = Object.fromEntries(
      (data.cookie || '')
        .split(';')
        .filter((v) => v.includes('='))
        .map((v) => {
          const i = v.indexOf('=');
          return [v.slice(0, i).trim(), v.slice(i + 1).trim()];
        }),
    );
    const run = paced(data, (options) => request({ ...options, timeout: 12000 }));
    if (data.path === '/lyric/combined') {
      const found = await methods['/search/lyric']({ ...data.parameters, cookie }, run);
      const candidates = found.body?.candidates || found.body?.data?.candidates || [];
      if (!candidates.length) {
        finish({ code: 200, error_code: 0, no_lyrics: true });
        return;
      }
      const lyric = candidates[0];
      const decoded = await methods['/lyric'](
        { id: lyric.id, accesskey: lyric.accesskey, fmt: 'krc', decode: 'true', cookie },
        run,
      );
      finish({
        ...(decoded.body || {}),
        lyric_id: String(lyric.id),
      });
      return;
    }
    const method = methods[data.path];
    if (!method) throw Error('method');
    const result = await method({ ...data.parameters, cookie }, run);
    finish(result.body);
  } catch (error) {
    finish(error?.wildstring_error ? error : { error_code: 1 });
  }
});
