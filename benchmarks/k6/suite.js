import http from 'k6/http';
import { fail } from 'k6';
import exec from 'k6/execution';
import { Counter, Rate, Trend } from 'k6/metrics';
import { parseServerTiming } from './timing.mjs';

const API = (__ENV.BENCH_URL || 'http://localhost:8000') + '/api/v1';
const expected = JSON.parse(__ENV.BENCH_EXPECTED || '{}');
const DEFAULT_TRACK_KEYS = [
  'added_at', 'album', 'album_artist_credit', 'album_artists', 'album_id',
  'arrangers', 'artist_credit', 'artists', 'catalog_number', 'channels',
  'composers', 'description', 'disc_number', 'disc_total', 'duration_ms',
  'external_ids', 'format', 'genres', 'has_cover', 'id', 'label',
  'last_played_at', 'library_id', 'listened_ms', 'loved', 'lyricists',
  'original_date', 'path', 'play_count', 'release_date', 'sample_rate',
  'size_bytes', 'status', 'tags', 'title', 'title_source', 'track_number',
  'track_total', 'vocalists',
];
const expectedTrackKeys = __ENV.BENCH_TRACK_KEYS
  ? JSON.parse(__ENV.BENCH_TRACK_KEYS)
  : DEFAULT_TRACK_KEYS;
const seconds = Number(__ENV.BENCH_SECONDS || '20');
const rate = Number(__ENV.BENCH_RATE || '100');
const scenarios = {};
const metrics = {};
const thresholds = { bench_errors: ['rate==0'] };
const errors = new Rate('bench_errors');

function register(name, config) {
  scenarios[name] = { exec: name, gracefulStop: '3s', ...config };
  metrics[name] = Object.fromEntries(
    ['http', 'db', 'app', 'total'].map((type) => [type, new Trend(`${name}_${type}_ms`, true)]),
  );
  const count = `${name}_requests`;
  metrics[name].requests = new Counter(count);
  thresholds[count] = [name === 'cover_grid_24' ? 'count==72' : 'count>0'];
}

if (__ENV.BENCH_PARITY_ONLY !== '1') {
  register('cover_grid_24', {
    executor: 'shared-iterations',
    vus: 1,
    iterations: 1,
    maxDuration: '60s',
  });
  let start = 64;
  for (const [name, vus] of [
    ['tracks_page_c1', 1],
    ['tracks_page_c16', 16],
    ['chinese_search_c16', 16],
    ['browse_index_c16', 16],
    ['range_stream_c16', 16],
    ['mixed_realistic', 16],
  ]) {
    register(name, {
      executor: 'constant-vus',
      vus,
      duration: `${seconds}s`,
      startTime: `${start}s`,
    });
    start += seconds + 4;
  }
  register('open_loop_arrival', {
    executor: 'constant-arrival-rate',
    rate,
    timeUnit: '1s',
    duration: `${seconds}s`,
    preAllocatedVUs: 32,
    maxVUs: 128,
    startTime: `${start}s`,
  });
} else {
  scenarios.parity = { executor: 'shared-iterations', vus: 1, iterations: 1, exec: 'parity' };
  delete thresholds.bench_errors;
}

export const options = {
  scenarios,
  thresholds,
  summaryTrendStats: ['avg', 'med', 'p(90)', 'p(95)', 'p(99)', 'max', 'count'],
  batch: 24,
  batchPerHost: 24,
};

const batchMetrics = Object.fromEntries(
  ['cold', 'warm', '304'].map((phase) => [phase, new Trend(`cover_grid_24_${phase}_ms`, true)]),
);
const coverBatches = new Counter('bench_cover_batches');

function requireThat(condition, message) {
  if (!condition) fail(`Parity gate: ${message}`);
}

function params(cookie, extra = {}, responseType = 'none') {
  return {
    headers: { 'X-Wildstring-Client': 'web', Cookie: cookie, ...extra },
    responseType,
    redirects: 0,
  };
}

function record(res, status) {
  const group = metrics[exec.scenario.name];
  group.requests.add(1);
  group.http.add(res.timings.duration);
  for (const [metric, duration] of Object.entries(
    parseServerTiming(res.headers['Server-Timing']),
  )) {
    group[metric].add(duration);
  }
  errors.add(res.status !== status);
  return res;
}

function get(cookie, path, headers = {}, responseType = 'text') {
  return http.get(API + path, params(cookie, headers, responseType));
}

function json(cookie, path) {
  const res = get(cookie, path);
  requireThat(res.status === 200, `${path} returned ${res.status}`);
  return res.json();
}

export function setup() {
  const login = http.post(
    API + '/auth/login',
    JSON.stringify({ username: 'admin', password: __ENV.BENCH_PASSWORD }),
    params('', { 'Content-Type': 'application/json' }, 'text'),
  );
  requireThat(login.status === 200, `login returned ${login.status}`);
  const cookie = Object.entries(login.cookies)
    .map(([name, values]) => `${name}=${values[0].value}`)
    .join('; ');
  requireThat(cookie.length > 0, 'session cookie missing');
  const page = json(cookie, '/tracks?limit=25');
  requireThat(page.total === expected.tracks, 'track count');
  requireThat(page.items.length > 0, 'first track present');
  const missingTrackKeys = expectedTrackKeys.filter((key) => !(key in page.items[0]));
  requireThat(
    missingTrackKeys.length === 0,
    `/tracks item missing keys: ${missingTrackKeys.join(', ')}`,
  );
  requireThat(json(cookie, '/albums').total === expected.albums, 'album count');
  requireThat(json(cookie, '/artists').total === expected.artists, 'artist count');
  const index = json(cookie, '/browse-index?kind=tracks');
  const keys = ['0–9', ...'ABCDEFGHIJKLMNOPQRSTUVWXYZ', '#'];
  let offset = 0;
  requireThat(
    index.total === expected.tracks && index.groups.length === keys.length,
    'index totals',
  );
  for (const [i, key] of keys.entries()) {
    const group = index.groups[i];
    const count = expected.buckets[key] || 0;
    requireThat(
      group.key === key && group.count === count && group.offset === (count ? offset : null),
      `pinyin group ${key}`,
    );
    offset += count;
  }
  const search = json(cookie, `/albums?q=${encodeURIComponent(expected.search)}`);
  requireThat(
    search.total === 1 && search.items[0].track_count === expected.search_tracks,
    'Chinese album search preserves full album count',
  );
  const album = search.items[0];
  requireThat(
    json(cookie, `/albums/${album.id}/tracks`).total === expected.search_tracks,
    'Chinese album members',
  );
  const sample = page.items[0].id;
  const cover = get(cookie, `/tracks/${sample}/cover?size=320`, {}, 'binary');
  const tag = cover.headers.Etag;
  requireThat(
    cover.status === 200 &&
      cover.body.byteLength > 0 &&
      tag &&
      cover.headers['X-Wildstring-Cover-Source'] === 'embedded',
    'embedded cover 200',
  );
  const cached = get(
    cookie,
    `/tracks/${sample}/cover?size=320`,
    { 'If-None-Match': tag },
    'binary',
  );
  requireThat(
    cached.status === 304 &&
      (!cached.body || cached.body.byteLength === 0) &&
      cached.headers['X-Wildstring-Cover-Source'] === 'embedded',
    'conditional cover 304',
  );
  const range = get(cookie, `/tracks/${sample}/stream`, { Range: 'bytes=0-65535' }, 'binary');
  requireThat(
    range.status === 206 &&
      range.body.byteLength === 65536 &&
      (range.headers['Content-Range'] || '').startsWith('bytes 0-65535/'),
    '64 KiB range',
  );
  const grid = page.items.slice(1).map((item) => item.id);
  requireThat(
    __ENV.BENCH_PARITY_ONLY === '1' || new Set(grid).size === 24,
    '24 distinct cold covers',
  );
  return { cookie, sample, grid, parity: true };
}

export function parity() {}

function page(data) {
  const start = (exec.scenario.iterationInTest * 50) % expected.tracks;
  record(get(data.cookie, `/tracks?limit=50&offset=${start}`, {}, 'none'), 200);
}

export function tracks_page_c1(data) {
  page(data);
}
export function tracks_page_c16(data) {
  page(data);
}
export function open_loop_arrival(data) {
  page(data);
}
export function chinese_search_c16(data) {
  record(get(data.cookie, `/albums?q=${encodeURIComponent(expected.search)}`, {}, 'none'), 200);
}
export function browse_index_c16(data) {
  record(get(data.cookie, '/browse-index?kind=tracks', {}, 'none'), 200);
}
export function range_stream_c16(data) {
  record(
    get(data.cookie, `/tracks/${data.sample}/stream`, { Range: 'bytes=0-65535' }, 'none'),
    206,
  );
}

export function cover_grid_24(data) {
  let tags = [];
  for (const phase of ['cold', 'warm', '304']) {
    const requests = data.grid.map((id, i) => ({
      method: 'GET',
      url: API + `/tracks/${id}/cover?size=320`,
      params: params(
        data.cookie,
        phase === '304' ? { 'If-None-Match': tags[i] || '"missing"' } : {},
      ),
    }));
    const started = Date.now();
    const responses = http.batch(requests);
    batchMetrics[phase].add(Date.now() - started);
    coverBatches.add(1);
    for (const res of responses) {
      record(res, phase === '304' ? 304 : 200);
      if (phase !== '304') errors.add(!res.headers.Etag);
    }
    if (phase === 'cold') tags = responses.map((res) => res.headers.Etag);
  }
}

export function mixed_realistic(data) {
  const i = exec.scenario.iterationInTest;
  const slot = i % 20;
  if (slot < 17) {
    switch (slot % 5) {
      case 0:
        page(data);
        break;
      case 1:
        chinese_search_c16(data);
        break;
      case 2:
        browse_index_c16(data);
        break;
      case 3:
        range_stream_c16(data);
        break;
      default:
        record(get(data.cookie, `/tracks/${data.grid[i % 24]}/cover?size=320`, {}, 'none'), 200);
    }
    return;
  }
  const headers = params(data.cookie, { 'Content-Type': 'application/json' });
  if (slot === 17) {
    const session = `00000000-0000-4000-8000-${String(exec.vu.idInTest).padStart(12, '0')}`;
    record(
      http.post(
        API + '/listening',
        JSON.stringify({
          session_id: session,
          track_id: data.sample,
          listened_ms: Math.min(86400000, 1000 + exec.vu.iterationInScenario * 100),
          state: 'paused',
        }),
        headers,
      ),
      200,
    );
  } else {
    record(
      http.put(
        API + `/tracks/${data.grid[i % 24]}/favorite`,
        JSON.stringify({ loved: slot === 18 }),
        headers,
      ),
      200,
    );
  }
}

export function teardown(data) {
  if (json(data.cookie, '/tracks').total !== expected.tracks) {
    exec.test.abort('Track count changed during workload');
  }
}

export function handleSummary(summary) {
  return { stdout: JSON.stringify(summary) + '\n' };
}
