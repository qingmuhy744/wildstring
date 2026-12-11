// Metadata uses explicit cookies only; the provider owns no filesystem token cache.
global.deviceId = 'WildStringSourcePlugin';
console.log = console.info = console.warn = console.error = () => {};
const request = require('@wildstring/netease-metadata/util/request');
const { paced, observeAxios } = require('./rate.cjs');
observeAxios(require('axios'));
const methods = {
  '/cloudsearch': require('@wildstring/netease-metadata/module/cloudsearch'),
  '/song/detail': require('@wildstring/netease-metadata/module/song_detail'),
  '/album': require('@wildstring/netease-metadata/module/album'),
  '/lyric/new': require('@wildstring/netease-metadata/module/lyric_new'),
};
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
    const method = methods[data.path];
    if (!method) throw Error('method');
    const cookie = Object.fromEntries(
      (data.cookie || '')
        .split(';')
        .filter((v) => v.includes('='))
        .map((v) => {
          const i = v.indexOf('=');
          return [v.slice(0, i).trim(), v.slice(i + 1).trim()];
        }),
    );
    const result = await method({ ...data.parameters, cookie, timeout: 12000 }, paced(data, request));
    finish(result.body);
  } catch (error) {
    finish(error?.wildstring_error ? error : { code: 502 });
  }
});
