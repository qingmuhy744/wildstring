import { expect, test, type Page } from '@playwright/test';
import { mkdir } from 'node:fs/promises';
import { captureExperience, login, manageTab, mockAssistantModel, section } from './helpers';

async function expectFocusAbovePlayer(page: Page) {
  await expect
    .poll(() =>
      page.evaluate(() => {
        const focused = document.activeElement as HTMLElement;
        const rect = focused.getBoundingClientRect();
        const player = document.querySelector('.player')!.getBoundingClientRect();
        const hit = document.elementFromPoint(
          rect.left + rect.width / 2,
          rect.top + rect.height / 2,
        );
        return {
          abovePlayer: rect.bottom <= player.top,
          belowViewportTop: rect.top >= 0,
          hitFocusedControl: focused.contains(hit),
        };
      }),
    )
    .toEqual({ abovePlayer: true, belowViewportTop: true, hitFocusedControl: true });
}

for (const theme of ['light', 'dark'] as const) {
  test(`固定播放栏为管理表单的正反向键盘焦点留出空间（${theme}）`, async ({ page }, info) => {
    if (info.project.name === 'mobile') await page.setViewportSize({ width: 390, height: 900 });
    await page.emulateMedia({ colorScheme: theme });
    await login(page);
    await page.getByRole('button', { name: '播放 晴天测试曲', exact: true }).click();
    await page.locator('.player').getByRole('button', { name: '暂停', exact: true }).click();

    const name = `焦点回归书库 ${info.project.name} ${theme} ${Date.now()}`;
    const source = info.outputPath('focus-source');
    await mkdir(source, { recursive: true });
    const headers = { 'X-Wildstring-Client': 'web' };
    const member = `focus-member-${info.project.name}-${theme}`;
    const account = await page.request.post('/api/v1/manage/users', {
      headers,
      data: { username: member, password: 'disposable-focus-password', library_ids: [] },
    });
    expect(account.status()).toBe(201);
    const created = await page.request.post('/api/v1/book-libraries', {
      headers,
      data: { name, source_roots: [source], paused_source_roots: [source] },
    });
    expect(created.status()).toBe(201);
    await manageTab(page, '书库与存储');
    const panel = page.getByRole('region', { name: '书库与存储配置', exact: true });
    await panel.getByRole('button', { name: name, exact: true }).click();
    await panel.getByRole('button', { name: '编辑配置', exact: true }).click();
    await panel.getByRole('textbox', { name: '名称', exact: true }).focus();

    for (const key of ['Tab', 'Shift+Tab']) {
      let inspected = 0;
      for (let index = 0; index < 50; index++) {
        const focusedInPanel = await panel.evaluate((element) =>
          element.contains(document.activeElement),
        );
        if (!focusedInPanel) break;
        await expectFocusAbovePlayer(page);
        inspected++;
        await page.keyboard.press(key);
      }
      expect(inspected).toBeGreaterThanOrEqual(8);
      if (key === 'Tab') await page.keyboard.press('Shift+Tab');
    }
    await expect(page.getByText(/^已准备 \d+ 首歌曲$/)).toHaveCount(0);
    await panel.getByRole('button', { name: '取消', exact: true }).focus();
    await page.screenshot({
      path: info.outputPath(`management-focus-${theme}.png`),
      scale: 'css',
    });
    await panel.getByRole('button', { name: '取消', exact: true }).click();

    await panel.getByLabel('新托管目录').fill(`${source}-target`);
    const first = panel.getByRole('button', { name: '立即扫描', exact: true });
    const last = panel.getByRole('button', { name: '删除书库', exact: true });
    const migrate = panel.getByRole('button', { name: '迁移书库存储', exact: true });

    for (const [key, start, end] of [
      ['Tab', first, last],
      ['Shift+Tab', last, first],
    ] as const) {
      await start.focus();
      const visited = new Set<string>();
      for (let index = 0; index < 60; index++) {
        await expectFocusAbovePlayer(page);
        if (await migrate.evaluate((node) => node === document.activeElement))
          visited.add('migrate');
        if (await end.evaluate((node) => node === document.activeElement)) {
          visited.add('end');
          break;
        }
        await page.keyboard.press(key);
      }
      expect([...visited].sort()).toEqual(['end', 'migrate']);
    }
    await page.screenshot({
      path: info.outputPath(`books-detail-focus-${theme}.png`),
      scale: 'css',
    });
    await manageTab(page, '存储与成员');
    const library = page.getByRole('region', { name, exact: true });
    const expand = library.getByRole('button', { name: '库成员' });
    await expand.click();
    const grant = library
      .locator('.sharing-row')
      .filter({ hasText: member })
      .getByRole('button', { name: '添加为只读' });
    await grant.focus();
    for (const key of ['Tab', 'Shift+Tab', 'Shift+Tab', 'Tab']) {
      await page.keyboard.press(key);
      await expectFocusAbovePlayer(page);
    }
    await expect(grant).toBeFocused();
  });
}

test('专辑菜单、普通队列与助手示例保留键盘上下文', async ({ page }) => {
  await mockAssistantModel(page);
  await login(page);
  for (const [width, height] of [
    [1360, 900],
    [900, 720],
  ]) {
    await page.setViewportSize({ width, height });
    const nav = page.getByRole('navigation', { name: '主导航' });
    await expect(nav.getByRole('button', { name: 'AI 助手', exact: true })).toBeVisible();
    expect(await nav.evaluate((el) => el.scrollHeight - el.clientHeight)).toBeLessThanOrEqual(1);
  }
  await page.setViewportSize({ width: 1360, height: 900 });
  await section(page, '专辑');
  const trigger = page.locator('.album-card-action').first();
  if (process.env.WILDSTRING_EXPERIENCE_SHOTS) {
    for (const width of [1360, 900]) {
      await page.setViewportSize({ width, height: width === 900 ? 720 : 900 });
      await page.evaluate(() => new Promise(requestAnimationFrame));
      await trigger.press('Enter');
      await expect(page.getByRole('menuitem').first()).toBeFocused();
      await captureExperience(page, 'album-menu', [width]);
      await page.keyboard.press('Escape');
    }
    await page.setViewportSize({ width: 1360, height: 900 });
    await page.evaluate(() => new Promise(requestAnimationFrame));
  }
  await trigger.press('Enter');
  const options = page.getByRole('menuitem');
  await expect(options.first()).toBeFocused();
  await page.keyboard.press('ArrowUp');
  await expect(options.last()).toBeFocused();
  await page.keyboard.press('ArrowDown');
  await expect(options.first()).toBeFocused();
  await page.keyboard.press('Escape');
  await expect(trigger).toBeFocused();
  const queue = page.locator('.player').getByRole('button', { name: '播放队列', exact: true });
  await queue.press('Enter');
  await expect(page.locator('.queue-panel .queue-heading button')).toBeFocused();
  await expect(page.locator('.notification-entry')).toBeHidden();
  await page.keyboard.press('Escape');
  await expect(queue).toBeFocused();
  await captureExperience(page, 'albums');
  await section(page, 'AI 助手');
  const example = page.locator('.workspace-prompts button').first();
  await captureExperience(page, 'assistant');
  await example.click();
  const input = page.locator('.assistant-page textarea');
  await expect(input).toHaveValue('来几首节奏舒缓的歌，适合现在听');
  await expect(input).toBeFocused();
  await input.fill('自己的问题');
  await expect(example).toBeDisabled();
  await expect(input).toHaveValue('自己的问题');
});
