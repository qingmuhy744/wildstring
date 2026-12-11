export function parseServerTiming(header) {
  const timings = {};
  for (const entry of (header || '').split(',')) {
    const [rawName, ...params] = entry.trim().split(';');
    const name = rawName.trim().toLowerCase();
    if (!['db', 'app', 'total'].includes(name)) continue;
    for (const param of params) {
      const match = param.trim().match(/^dur\s*=\s*(\d+(?:\.\d+)?|"\d+(?:\.\d+)?")$/i);
      if (!match) continue;
      const duration = Number(match[1].replace(/"/g, ''));
      if (Number.isFinite(duration)) timings[name] = duration;
      break;
    }
  }
  return timings;
}
