import { expect, type Page } from '@playwright/test';
import {
  inspectOptions,
  chooseOption,
  captureExperience,
  readingModel,
  section,
  test,
} from './helpers';

test.use({ locale: 'en-US' });

const headers = { 'X-Wildstring-Client': 'web' };
const shots = process.env.WILDSTRING_I18N_SCREENSHOTS;

async function signIn(page: Page) {
  await page.addInitScript(() => localStorage.setItem('wildstring:playback-sync:admin', 'off'));
  await page.goto('/');
  await expect(page.locator('html')).toHaveAttribute('lang', 'en');
  await expect(page.getByRole('heading', { name: 'Welcome back' })).toBeVisible();
  await page.getByLabel('Username', { exact: true }).fill('admin');
  await page.getByLabel('Password', { exact: true }).fill('disposable-browser-test-password');
  await page.getByRole('button', { name: /Open library/ }).click();
  await expect(page.locator('.app-shell')).toBeVisible();
}

async function openAccount(page: Page, name: string) {
  const mobile = page.locator('.ws-select.mobile-section');
  if (await mobile.isVisible()) await chooseOption(mobile, 'account');
  else await page.locator('.sidebar .account-entry').click();
  const dialog = page.getByRole('region', { name });
  await expect(dialog).toBeVisible();
  await dialog.getByRole('button', { name: /^Appearance & language/ }).click();
  return dialog;
}

test('interface language follows the browser, then the account setting', async ({
  page,
  browser,
}, info) => {
  await signIn(page);
  try {
    let dialog = await openAccount(page, 'Personal settings');
    const language = dialog.getByRole('combobox', { name: 'Interface language' });
    await expect(language).toHaveAttribute('data-value', 'auto');
    if (shots) {
      await language.scrollIntoViewIfNeeded();
      await page.screenshot({ path: `${shots}/${info.project.name}-account-en.png` });
    }

    await chooseOption(language, 'zh');
    await expect(page.locator('html')).toHaveAttribute('lang', 'zh-CN');
    dialog = page.getByRole('region', { name: '个人设置' });
    await expect(dialog.getByRole('region', { name: '外观与语言' })).toBeVisible();
    await expect
      .poll(
        async () => (await (await page.request.get('/api/v1/auth/status')).json()).user.language,
      )
      .toBe('zh');
    if (shots) {
      await dialog.getByRole('combobox', { name: '界面语言' }).scrollIntoViewIfNeeded();
      await page.screenshot({ path: `${shots}/${info.project.name}-account-zh.png` });
    }

    // Another device with an English browser follows the account once signed in.
    const other = await browser.newContext({ locale: 'en-US', viewport: page.viewportSize()! });
    try {
      const second = await other.newPage();
      await second.goto('/');
      await expect(second.getByRole('heading', { name: 'Welcome back' })).toBeVisible();
      await second.getByLabel('Username', { exact: true }).fill('admin');
      await second.getByLabel('Password', { exact: true }).fill('disposable-browser-test-password');
      await second.getByRole('button', { name: /Open library/ }).click();
      await expect(second.locator('html')).toHaveAttribute('lang', 'zh-CN');
      await expect(second.getByRole('table', { name: '歌曲列表' })).toBeVisible();
    } finally {
      await other.close();
    }

    await chooseOption(dialog.getByRole('combobox', { name: '界面语言' }), 'auto');
    await expect(page.locator('html')).toHaveAttribute('lang', 'en');
    await expect(
      page.getByRole('region', { name: 'Personal settings', exact: true }),
    ).toBeVisible();
  } finally {
    await page.request.put('/api/v1/auth/preferences', { headers, data: { language: 'auto' } });
  }
});

test('unsupported browser languages fall back to English', async ({ browser }) => {
  const context = await browser.newContext({ locale: 'fr-FR' });
  try {
    const page = await context.newPage();
    await page.goto('/');
    await expect(page.locator('html')).toHaveAttribute('lang', 'en');
    await expect(page.getByRole('button', { name: /Open library/ })).toBeVisible();
  } finally {
    await context.close();
  }
});

test('error codes are translated for English', async ({ page }) => {
  await page.goto('/');
  await page.getByLabel('Username', { exact: true }).fill('admin');
  await page.getByLabel('Password', { exact: true }).fill('wrong-password-for-i18n-test');
  await page.getByRole('button', { name: /Open library/ }).click();
  await expect(page.locator('.error, [role="alert"]').first()).toBeVisible();
  await expect(page.locator('.error, [role="alert"]').first()).not.toContainText(/[\u4e00-\u9fff]/);
});

test('recommendation page, preferences and charts are translated', async ({ page }, info) => {
  await signIn(page);
  await section(page, 'For you');
  const panel = page.getByRole('region', { name: 'For you', exact: true });
  await expect(panel.getByRole('heading', { name: 'For you' })).toBeVisible();
  await expect(panel.getByRole('button', { name: 'Play picks', exact: true })).toBeVisible();
  await expect(panel.getByRole('button', { name: 'New batch', exact: true })).toBeVisible();
  await expect(panel.getByRole('button', { name: 'Select tracks', exact: true })).toBeVisible();
  await expect(panel.locator('.daily-hero-copy h2')).not.toHaveText(/[\u4e00-\u9fff]/);
  await expect(panel.locator('.daily-hero-copy .muted')).not.toHaveText(/[\u4e00-\u9fff]/);
  await expect(panel.locator('.daily-track')).toHaveCount(2);
  if (shots) await page.screenshot({ path: `${shots}/${info.project.name}-discover-en.png` });

  await panel.getByText('Recommendation preferences', { exact: true }).click();
  await expect(panel.getByText('Library pick sources', { exact: true })).toBeVisible();
  await expect(panel.getByLabel('Tracks per day')).toBeVisible();
  await expect(panel.getByRole('button', { name: 'Save preferences', exact: true })).toBeVisible();

  await panel.getByRole('button', { name: 'Listening charts', exact: true }).click();
  const charts = page.getByRole('region', { name: 'Listening charts', exact: true });
  await expect(charts.getByRole('heading', { name: 'Listening charts' })).toBeVisible();
  await expect(charts.getByRole('button', { name: 'Play chart', exact: true })).toBeVisible();
  await expect(
    charts.getByRole('button', { name: 'Community repeats', exact: true }),
  ).toBeVisible();

  await panel.getByRole('button', { name: 'Beyond your library', exact: true }).click();
  await expect(
    page
      .getByRole('region', { name: 'Beyond your library', exact: true })
      .getByRole('heading', { name: 'Beyond your library', exact: true }),
  ).toBeVisible();
});

test('online recommendation reasons are translated without labeling ListenBrainz as AI', async ({
  page,
}) => {
  await signIn(page);
  const { items } = await (await page.request.get('/api/v1/tracks')).json();
  await page.route('**/api/v1/recommendations/daily', (route) =>
    route.fulfill({
      json: {
        engine: 'local+apple_music+listenbrainz',
        degraded: true,
        warnings: [{ source: 'apple_music_charts', region: 'tw', code: 'source_rate_limited' }],
        source_status: [
          { id: 'apple_music_charts', status: 'ok', matched: 1 },
          { id: 'listenbrainz_artists', status: 'ok', matched: 1 },
        ],
        items: [
          {
            track: items[0],
            source_ids: ['apple_music_charts'],
            reason: '这首歌登上了 Apple Music 地区榜单',
          },
          {
            track: items[1],
            source_ids: ['listenbrainz_artists'],
            reason: 'ListenBrainz 找到了与你常听或收藏的艺人相似的艺人',
          },
        ],
      },
    }),
  );
  await section(page, 'For you');
  const summary = page.locator('.daily-hero-copy');
  await expect(summary).toContainText('Apple Music regional charts');
  await expect(summary).toContainText('ListenBrainz similar artists');
  await expect(summary).not.toContainText('AI arranged');
  const provenance = page.locator('.daily-hero .recommendation-provenance');
  await provenance.locator('summary').click();
  await expect(provenance).toContainText('Apple Music Taiwan chart');
  await expect(provenance).toContainText('rate-limited');
  await captureExperience(page, 'recommendation-sources-en');
  await expect(page.getByTitle('This song appears on a regional Apple Music chart')).toBeVisible();
  await expect(
    page.getByTitle('ListenBrainz linked this artist to one you listen to or love'),
  ).toBeVisible();
});

test('assistant chat uses English labels and the selected model', async ({ page }, info) => {
  await signIn(page);
  const remove = await readingModel(page);
  try {
    await section(page, 'Assistant');
    const panel = page.getByRole('region', { name: 'WildString Assistant', exact: true });
    await expect(
      panel.getByRole('heading', { name: 'WildString Assistant', level: 1 }),
    ).toHaveCount(1);
    await expect(panel.getByRole('button', { name: 'Refresh', exact: true })).toBeEnabled();
    const composer = panel.getByLabel('Message for the assistant');
    await expect(composer).toBeVisible();
    await expect(panel.getByText('Enter to send · Shift + Enter for newline')).toBeVisible();
    await composer.fill('calm music for tonight');
    await panel.getByRole('button', { name: 'Send', exact: true }).click();
    await expect(panel.locator('.workspace-message.assistant')).toContainText('Synthetic response');
    await inspectOptions(
      panel.getByRole('combobox', { name: 'Assistant model' }),
      async (options) => {
        await expect(options.and(page.locator('[data-value="local"]'))).toHaveCount(0);
      },
    );
    if (shots) await page.screenshot({ path: `${shots}/${info.project.name}-assistant-en.png` });
  } finally {
    await remove();
  }
});

test('AI find uses English fallback titles', async ({ page }) => {
  await signIn(page);
  const current = await (await page.request.get('/api/v1/recommendations/preferences')).json();
  await page.route('**/api/v1/recommendations/preferences', (route) =>
    route.fulfill({ json: { ...current, sources: ['personal', 'discovery'] } }),
  );
  await page.route('**/api/v1/ai/discover', (route) =>
    route.fulfill({ json: { title: '曲库里的发现', items: [], mode: 'local' } }),
  );
  await section(page, 'For you');
  const panel = page.getByRole('region', { name: 'For you', exact: true });
  await panel.locator('.ai-discover > summary').click();
  await panel.getByLabel('Find tracks or build a playlist').fill('calm');
  await panel.getByRole('button', { name: 'Generate picks', exact: true }).click();
  await expect(panel.locator('.ai-discover h3')).toHaveText('Local library finds');
});

test('assistant compact quota explains the remaining daily calls in English', async ({ page }) => {
  await page.route('**/api/v1/agent/access', (route) =>
    route.fulfill({
      json: {
        enabled: true,
        daily_limit: 200,
        used_today: 26,
        remaining: 174,
        background_allowed: false,
        search_available: false,
        search_enabled: false,
      },
    }),
  );
  await page.route('**/api/v1/agent/connections?*', (route) =>
    route.fulfill({
      json: {
        items: [
          {
            id: 'quota-test',
            name: 'Google AI Studio',
            model: 'gemini-4-hydrogen',
            enabled: true,
          },
        ],
        total: 1,
        offset: 0,
        limit: 100,
      },
    }),
  );
  await signIn(page);
  await page.locator('.sidebar').getByRole('button', { name: 'Assistant', exact: true }).click();
  await chooseOption(
    page.locator('.assistant-page .model-connection-choice .ws-select'),
    'quota-test',
  );
  const quota = page.locator('.assistant-page .model-budget-chip');
  await expect(quota).toHaveText('174/200 left');
  await expect(quota).toHaveAttribute('aria-label', /174/);
});
