import { defineConfig, devices } from '@playwright/test';
const baseURL = 'http://127.0.0.1:18982';
export default defineConfig({
  testDir: './tests',
  testMatch: 'ui-kit.audit.ts',
  outputDir: '../../artifacts/ui-verification',
  workers: 1,
  use: {
    ...devices['Desktop Chrome'],
    launchOptions: { ignoreDefaultArgs: ['--hide-scrollbars'] },
    baseURL,
    locale: 'zh-CN',
    screenshot: 'only-on-failure',
  },
  webServer: {
    command: 'python3 -m http.server 18982 --bind 127.0.0.1 --directory ../../artifacts/ui-build',
    url: baseURL + '/__ui-kit/',
  },
});
