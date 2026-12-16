import { defineConfig } from '@playwright/test';
import config from './playwright.config';

export default defineConfig(config, {
  testMatch: 'performance.bench.ts',
  timeout: 90000,
  outputDir: '../../artifacts/web-bench',
  use: { serviceWorkers: 'block', viewport: { width: 1510, height: 1010 } },
});
