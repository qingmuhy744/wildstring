import { defineConfig } from '@playwright/test';
import config from './playwright.config';
export default defineConfig(config, {
  testMatch: 'screens.audit.ts',
  timeout: 180000,
  outputDir: '../../artifacts/screens-verification',
  use: { serviceWorkers: 'block' },
});
