import { expect, type Page } from '@playwright/test';
import { waitForEntrance, chooseOption, audio, test, section } from './helpers';

test.skip(process.env.WILDSTRING_TEST_BROWSE_LIBRARY !== '1', '独立的连续浏览曲库夹具');

async function login(page: Page) {
  await page.addInitScript(() => localStorage.setItem('wildstring:playback-sync:admin', 'off'));
  await page.goto('/');
  await page.getByLabel('账号', { exact: true }).fill('admin');
  await page.getByLabel('密码', { exact: true }).fill('disposable-browser-test-password');
  await page.getByRole('button', { name: '进入曲库' }).click();
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(51);
}

test('真实拼音索引：远跳未加载的 Z、向前补载、列表去重及保留末尾歌曲的前文', async ({ page }) => {
  await login(page);
  await expect(page.locator('.pagination')).toHaveCount(0);
  const rail = page.getByRole('navigation', { name: '首字母定位' });
  await expect(rail.getByRole('button')).toHaveCount(28);
  for (const theme of ['dark', 'light']) {
    await page.evaluate(
      (theme) =>
        window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: theme })),
      theme,
    );
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    const color = await page.getByRole('navigation', { name: '首字母定位' }).evaluate((rail) => {
      const canvas = document.createElement('canvas');
      canvas.width = canvas.height = 1;
      const context = canvas.getContext('2d')!;
      context.fillStyle = getComputedStyle(rail).backgroundColor;
      context.fillRect(0, 0, 1, 1);
      return Array.from(context.getImageData(0, 0, 1, 1).data);
    });
    expect(color[3]).toBeGreaterThan(200);
    if (theme === 'light') expect(Math.min(...color.slice(0, 3))).toBeGreaterThan(200);
    else expect(Math.max(...color.slice(0, 3))).toBeLessThan(60);
  }
  await expect(rail.getByRole('button', { name: '定位到 C', exact: true })).toBeDisabled();
  const index = await (await page.request.get('/api/v1/browse-index?kind=tracks')).json();
  const last = index.groups.find((group: { key: string }) => group.key === 'Z');
  expect(last.offset).toBeGreaterThan(150);
  const request = page.waitForRequest((request) => {
    const url = new URL(request.url());
    return (
      url.pathname.endsWith('/tracks') && url.searchParams.get('offset') === String(last.offset)
    );
  });
  await rail.getByRole('button', { name: '定位到 Z', exact: true }).click();
  await request;
  await expect(page.getByRole('table').getByRole('row').nth(1)).toContainText('最后');
  // The upper boundary can also preload on mobile as the jump scrolls into place.
  const previousRow = page.locator('.track-row').first();
  const before = await previousRow.getAttribute('data-browse-id');
  await page.getByRole('button', { name: '加载前面的歌曲', exact: true }).click();
  await expect(previousRow).not.toHaveAttribute('data-browse-id', before!);
  const ids = await page
    .locator('.track-row')
    .evaluateAll((rows) => rows.map((row) => row.getAttribute('data-browse-id')));
  expect(new Set(ids).size).toBe(ids.length);
  const target = page
    .getByRole('table')
    .getByRole('button', { name: /^播放 最后/ })
    .first();
  await target.click();
  await expect
    .poll(async () => {
      return page.evaluate(() => {
        const key = Object.keys(localStorage).find((item) =>
          item.startsWith('wildstring:playback:'),
        );
        return key ? JSON.parse(localStorage.getItem(key)!).tracks.length : 0;
      });
    })
    .toBe(100);
  await expect.poll(async () => (await audio(page)).paused).toBe(false);
});

test('字母拖动只预览，松手定位；增量失败保留列表并支持重试', async ({ page }) => {
  await login(page);
  const rail = page.getByRole('navigation', { name: '首字母定位' });
  // Starting a scrub over an empty, disabled group must still capture the rail.
  const a = await rail.getByRole('button', { name: '定位到 C', exact: true }).boundingBox();
  const z = await rail.getByRole('button', { name: '定位到 Z', exact: true }).boundingBox();
  const requests: string[] = [];
  page.on('request', (request) => {
    if (new URL(request.url()).pathname.endsWith('/tracks')) requests.push(request.url());
  });
  let failed = false;
  await page.route('**/api/v1/tracks?*', (route) => {
    const url = new URL(route.request().url());
    if (!failed && Number(url.searchParams.get('offset')) > 230) {
      failed = true;
      return route.fulfill({ status: 503, json: { detail: 'test_failure' } });
    }
    return route.continue();
  });
  await page.mouse.move(a!.x + a!.width / 2, a!.y + a!.height / 2);
  await page.mouse.down();
  await expect(page.locator('.alphabet-preview')).toHaveText('C');
  await page.mouse.move(z!.x + z!.width / 2, z!.y + z!.height / 2, { steps: 8 });
  await expect(page.locator('.alphabet-preview')).toHaveText('Z');
  expect(requests).toHaveLength(0);
  await page.mouse.up();
  await expect(page.getByRole('table').getByRole('row').nth(1)).toContainText('最后');
  await page.locator('.browse-boundary').last().scrollIntoViewIfNeeded();
  await expect(page.getByRole('button', { name: '重试加载', exact: true })).toBeVisible();
  await expect(page.getByRole('table')).toBeVisible();
  await page.getByRole('button', { name: '重试加载', exact: true }).click();
  await expect(page.getByRole('button', { name: '重试加载', exact: true })).toHaveCount(0);
  await expect(page.locator('.browse-boundary').last()).toContainText('已到底');
});

test('从长列表进入管理中心后一次返回原位置和入口焦点', async ({ page }) => {
  await login(page);
  await section(page, '专辑');
  await expect(page.locator('.album-card').first()).toBeVisible();
  const previous = await page.evaluate(() => {
    window.scrollTo(0, 680);
    return scrollY;
  });
  expect(previous).toBeGreaterThan(0);
  const entry = page.getByRole('button', { name: '管理中心', exact: true });
  await entry.focus();
  await page.keyboard.press('Enter');
  await expect(page.getByRole('region', { name: '曲库概览' })).toBeVisible();
  await page.getByRole('button', { name: '返回', exact: true }).click();
  await expect(entry).toBeFocused();
  await expect.poll(() => page.evaluate(() => scrollY)).toBe(previous);
});

test('专辑紧凑曲目、管理收进菜单，返回列表保留位置', async ({ page }, info) => {
  await login(page);
  await section(page, '专辑');
  await page
    .getByRole('navigation', { name: '首字母定位' })
    .getByRole('button', { name: '定位到 J', exact: true })
    .click();
  const card = page.getByRole('button', { name: '打开专辑 紧凑测试专辑', exact: true });
  await card.scrollIntoViewIfNeeded();
  const previous = await page.evaluate(() => scrollY);
  await card.click();
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(13);
  await expect(page.locator('.album-tracks .track-identity img')).toHaveCount(0);
  await expect(page.getByRole('navigation', { name: '首字母定位' })).toHaveCount(0);
  await expect(page.getByRole('button', { name: '更新专辑元数据', exact: true })).not.toBeVisible();
  await page.getByLabel('集合更多操作', { exact: true }).click();
  await expect(page.getByRole('button', { name: '更新专辑元数据', exact: true })).toBeVisible();
  await page.getByLabel('集合更多操作', { exact: true }).click();
  const row = page.locator('.album-tracks .track-row').first();
  expect((await row.boundingBox())!.height).toBeLessThanOrEqual(74);
  await page.screenshot({ path: `../../artifacts/continuous-album-${info.project.name}.png` });
  await page.getByRole('button', { name: '返回专辑', exact: false }).click();
  await expect(card).toBeVisible();
  await expect.poll(() => page.evaluate(() => scrollY)).toBeCloseTo(previous, 0);
  expect(await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth)).toBe(true);
});

test('专辑与艺人远跳、角色及搜索切换重建字母分组', async ({ page }) => {
  await login(page);
  await section(page, '专辑');
  const rail = page.getByRole('navigation', { name: '首字母定位' });
  await rail.getByRole('button', { name: '定位到 Z', exact: true }).click();
  await expect(page.locator('.album-card').first()).toContainText('最后专辑');
  await section(page, '艺人');
  await chooseOption(page.getByRole('combobox', { name: '艺人参与角色' }), 'artist');
  await rail.getByRole('button', { name: '定位到 Z', exact: true }).click();
  await expect(page.locator('.artist-card').first()).toContainText('最后艺人');
  await page.getByLabel('搜索曲库', { exact: true }).fill('北京');
  await page.getByRole('button', { name: '搜索', exact: true }).click();
  await expect(page.locator('.artist-card').first()).toContainText('北京艺人');
  await expect(rail.getByRole('button', { name: '定位到 Z', exact: true })).toBeDisabled();
  await expect(rail.getByRole('button', { name: '定位到 B', exact: true })).toBeEnabled();
  await page.locator('.artist-card').first().click();
  await expect(page.getByRole('table').getByRole('row')).toHaveCount(2);
  await expect(page.getByRole('table')).toContainText('北京歌曲');
});

test('远跳失败重试替换窗口，快速搜索不会回填过期结果', async ({ page }) => {
  await login(page);
  const index = await (await page.request.get('/api/v1/browse-index?kind=tracks')).json();
  const last = index.groups.find((group: { key: string }) => group.key === 'Z');
  let fail = true;
  await page.route('**/api/v1/tracks?*', (route) => {
    if (fail && new URL(route.request().url()).searchParams.get('offset') === String(last.offset)) {
      fail = false;
      return route.fulfill({ status: 503, json: { detail: 'test_failure' } });
    }
    return route.continue();
  });
  await page
    .getByRole('navigation', { name: '首字母定位' })
    .getByRole('button', { name: '定位到 Z', exact: true })
    .click();
  await expect(page.getByRole('button', { name: '重试加载', exact: true })).toBeVisible();
  const retry = page.getByRole('button', { name: '重试加载', exact: true });
  await retry.scrollIntoViewIfNeeded();
  // The error lives below the old 50-row window. Retrying must scroll upwards
  // to Z without interpreting that programmatic move as backward browsing.
  await page.evaluate(
    () =>
      new Promise<void>((resolve) =>
        requestAnimationFrame(() => requestAnimationFrame(() => resolve())),
      ),
  );
  const retryOffsets: number[] = [];
  page.on('request', (request) => {
    const url = new URL(request.url());
    if (url.pathname.endsWith('/tracks')) retryOffsets.push(Number(url.searchParams.get('offset')));
  });
  await retry.click();
  await expect(page.getByRole('table').getByRole('row').nth(1)).toContainText('最后歌曲');
  await page.evaluate(
    () =>
      new Promise<void>((resolve) =>
        requestAnimationFrame(() => requestAnimationFrame(() => resolve())),
      ),
  );
  expect(retryOffsets).toEqual([last.offset]);
  await expect(page.locator('.track-number').first()).toHaveText(String(last.offset + 1));
  // A real upward gesture still extends the window and keeps earlier tracks accessible.
  await page.mouse.wheel(0, -150);
  await expect(page.locator('.track-number').first()).toHaveText(String(last.offset - 50 + 1));
  await page.unroute('**/api/v1/tracks?*');
  let release: (() => void) | undefined;
  let intercepted: (() => void) | undefined;
  const requested = new Promise<void>((resolve) => {
    intercepted = resolve;
  });
  await page.route('**/api/v1/tracks?*', async (route) => {
    if (new URL(route.request().url()).searchParams.get('q') === '北京') {
      intercepted!();
      await new Promise<void>((resolve) => {
        release = resolve;
      });
      await route.continue().catch(() => {});
    } else await route.continue();
  });
  await page.getByLabel('搜索曲库', { exact: true }).fill('北京');
  await page.getByRole('button', { name: '搜索', exact: true }).click();
  await requested;
  await page.getByLabel('搜索曲库', { exact: true }).fill('最后');
  await page.getByRole('button', { name: '搜索', exact: true }).click();
  await expect(page.getByRole('table').getByRole('row').nth(1)).toContainText('最后歌曲');
  release!();
  await expect(page.getByRole('table')).not.toContainText('北京歌曲');
});

test('在虚拟列表中跨标签页切换小大中，保留首个完整可见歌曲及其位置', async ({ page }) => {
  await login(page);
  const table = page.getByRole('table', { name: '歌曲列表' });
  for (const offset of [75, 125, 175]) {
    const block = table.locator(`[data-track-offset="${offset}"]`);
    if (!(await block.count()))
      await page.locator('.browse-boundary').last().scrollIntoViewIfNeeded();
    await expect(block).toBeAttached();
  }
  const lastBlock = table.locator('[data-track-offset]').last();
  const loadedThrough = Number(await lastBlock.getAttribute('data-track-offset'));
  await table.locator('[data-track-offset="75"]').scrollIntoViewIfNeeded();
  const targetTop = 8;
  const targetID = await table
    .getByRole('row')
    .and(table.locator('[aria-rowindex="87"]'))
    .evaluate((row, top) => {
      window.scrollTo({
        top: row.getBoundingClientRect().top + scrollY - top,
        behavior: 'instant',
      });
      return row.getAttribute('data-browse-id');
    }, targetTop);
  async function readAnchor(nextSize?: string) {
    return page.locator('.track-row').evaluateAll(
      (rows, { size, id }) => {
        const edge = Math.min(
          innerHeight,
          document.querySelector('.player')!.getBoundingClientRect().top,
        );
        const row = rows.find(
          (row) =>
            row.getBoundingClientRect().top >= 0 && row.getBoundingClientRect().bottom <= edge,
        );
        const anchor = row && {
          id: row.getAttribute('data-browse-id'),
          top: row.getBoundingClientRect().top,
        };
        if (size && anchor?.id === id) {
          // Capture the position in the same browser task that delivers the
          // cross-tab preference change, before pending scroll adjustments can run.
          const key = 'wildstring:user-preferences:admin:wildstring:track-list-size';
          localStorage.setItem(key, size);
          window.dispatchEvent(new StorageEvent('storage', { key, newValue: size }));
        }
        return anchor;
      },
      { size: nextSize, id: targetID },
    );
  }
  async function expectAnchor(top: number) {
    await expect
      .poll(async () => {
        const row = await readAnchor();
        const offset = row ? row.top - top : Number.POSITIVE_INFINITY;
        return { id: row?.id, offset: Math.abs(offset) <= 1 ? 0 : offset };
      })
      .toEqual({ id: targetID, offset: 0 });
  }
  await expectAnchor(targetTop);
  for (const size of ['small', 'large', 'medium']) {
    let beforeTop: number | undefined;
    await expect
      .poll(async () => {
        const before = await readAnchor(size);
        beforeTop = before?.top;
        return before?.id;
      })
      .toBe(targetID);
    await expect(page.locator('.track-list')).toHaveAttribute('data-list-size', size);
    await expectAnchor(beforeTop!);
  }
  expect(Number(await lastBlock.getAttribute('data-track-offset'))).toBeGreaterThanOrEqual(
    loadedThrough,
  );
});

test('曲目资料仅滚动正文，关闭最后一个模态窗口后恢复原位滚动', async ({ page }) => {
  await login(page);
  await page.evaluate(() => window.scrollTo(0, 120));
  const trigger = page
    .locator('.track-row')
    .nth(5)
    .getByRole('button', { name: /^歌曲操作 / });
  await trigger.focus();
  const before = await trigger.boundingBox();
  const y = await page.evaluate(() => scrollY);
  expect(y).toBeGreaterThan(0);
  await trigger.click();
  await page.getByRole('button', { name: '曲目资料', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '曲目资料', exact: true });
  const body = dialog.locator('.scroll-dialog-body');
  await expect(dialog).toBeVisible();
  expect(await trigger.boundingBox()).toEqual(before);

  async function wheelLocked(delta: number) {
    const top = await body.evaluate((el) => el.scrollTop);
    await page.mouse.wheel(0, delta);
    // Wait for the compositor to deliver the scroll before asserting no movement.
    await page.evaluate(
      () =>
        new Promise<void>((resolve) =>
          requestAnimationFrame(() => requestAnimationFrame(() => resolve())),
        ),
    );
    expect(await page.evaluate(() => scrollY)).toBe(y);
    expect(await body.evaluate((el) => el.scrollTop)).toBe(top);
  }

  expect(await body.evaluate((el) => el.scrollHeight === el.clientHeight)).toBe(true);
  const close = dialog.getByRole('button', { name: '关闭曲目资料' });
  const heading = dialog.getByRole('heading', { name: '曲目资料', exact: true });
  const icon = close.locator('svg');
  await waitForEntrance(dialog);
  const frame = (await dialog.boundingBox())!;
  const title = (await heading.boundingBox())!;
  const hit = (await close.boundingBox())!;
  const dot = (await icon.boundingBox())!;
  expect(title.x + title.width / 2).toBeCloseTo(frame.x + frame.width / 2, 0);
  expect(title.y + title.height / 2).toBeCloseTo(dot.y + dot.height / 2, 0);
  expect(dot.width).toBe(12);
  expect(dot.height).toBe(12);
  expect(dot.x - frame.x).toBeLessThanOrEqual(17);
  expect(Math.min(hit.width, hit.height)).toBeGreaterThanOrEqual(32);
  await expect(icon).toHaveCSS('opacity', '0');
  await close.hover();
  await expect(icon).toHaveCSS('opacity', '1');
  await page.mouse.move(12, 12);
  await page.keyboard.press('Tab');
  await expect(close).toBeFocused();
  await expect(icon).toHaveCSS('opacity', '1');
  await expect(close).toHaveCSS('outline-style', 'solid');

  async function wheelOutsideBody() {
    for (const target of [heading, close, dialog.locator('footer')]) {
      await target.hover();
      await wheelLocked(160);
    }
    await page.mouse.move(12, 12);
    await wheelLocked(160);
  }
  await body.hover();
  await wheelLocked(160);
  await wheelOutsideBody();

  // Expand the same fixture without changing the user's library.
  await body.evaluate((el) => {
    const description = document.createElement('p');
    description.textContent = '很长的曲目介绍。'.repeat(600);
    el.append(description);
  });
  await body.hover();
  await page.mouse.wheel(0, 160);
  await expect.poll(() => body.evaluate((el) => el.scrollTop)).toBeGreaterThan(0);
  await wheelOutsideBody();
  await body.hover();
  for (const delta of [160, -160]) {
    await body.evaluate((el, down) => (el.scrollTop = down ? el.scrollHeight : 0), delta > 0);
    await wheelLocked(delta);
  }

  await dialog.evaluate((el) => {
    const child = document.createElement('dialog');
    el.append(child);
    child.showModal();
  });
  await page.mouse.move(12, 12);
  await wheelLocked(160);
  await page.keyboard.press('Escape');
  await expect(dialog).toBeVisible();
  await expect(page.locator('dialog:modal')).toHaveCount(1);
  await wheelLocked(160);
  await page.keyboard.press('Escape');
  await expect(dialog).toBeHidden();
  await expect(trigger).toBeFocused();
  expect(await page.evaluate(() => scrollY)).toBe(y);
  await page.mouse.move(600, 300);
  await page.mouse.wheel(0, 160);
  await expect.poll(() => page.evaluate(() => scrollY)).toBeGreaterThan(y);
});

test('一级入口保存歌曲搜索、排序与滚动，重选音乐才回到根页', async ({ page }) => {
  await login(page);
  const music = page.locator('.sidebar .music-entry');
  const search = page.getByLabel('搜索曲库');
  await search.fill('歌曲');
  await search.press('Enter');
  await expect(page).toHaveURL(/q=/);
  await page.getByRole('button', { name: '切换为降序' }).click();
  await expect(page.getByRole('button', { name: '切换为升序' })).toBeVisible();
  const rows = page.locator('.track-row');
  await expect(rows.first()).toBeVisible();
  const first = await rows.first().getAttribute('data-browse-id');
  await page.evaluate(() => window.scrollTo(0, 1300));
  await expect.poll(() => page.evaluate(() => scrollY)).toBe(1300);
  await section(page, '主页');
  await music.click();
  await expect(page.getByRole('tab', { name: '歌曲', exact: true })).toHaveAttribute(
    'aria-selected',
    'true',
  );
  await expect(search).toHaveValue('歌曲');
  await expect(rows.first()).toHaveAttribute('data-browse-id', first!);
  await expect.poll(() => page.evaluate(() => scrollY)).toBe(1300);
  await music.click();
  await expect(page.getByRole('tab', { name: '专辑', exact: true })).toHaveAttribute(
    'aria-selected',
    'true',
  );
  await expect(search).toHaveValue('');
  await expect.poll(() => page.evaluate(() => scrollY)).toBe(0);
});

test('刷新、前进后退恢复当前首屏，失权和退出清理滚动记录', async ({ page }) => {
  await login(page);
  const top = () => page.evaluate(() => scrollY);
  const rows = page.locator('.track-row');
  await page.evaluate(() => window.scrollTo(0, 1200));
  await page.reload();
  await expect(rows).toHaveCount(50);
  await expect.poll(top).toBe(1200);
  await section(page, '主页');
  await page.goBack();
  await expect.poll(top).toBe(1200);
  await page.evaluate(() => window.scrollTo(0, 850));
  await page.goForward();
  await expect(page.getByRole('region', { name: '主页', exact: true })).toBeVisible();
  await page.goBack();
  await expect.poll(top).toBe(850);
  const saves = () =>
    page.evaluate(() =>
      Object.keys(sessionStorage).filter((key) => key.startsWith('wildstring:catalog-scroll')),
    );
  await page.evaluate(() => window.dispatchEvent(new Event('pagehide')));
  expect((await saves()).length).toBeGreaterThan(0);
  await page.evaluate(() => window.dispatchEvent(new Event('wildstring:library-access-changed')));
  await expect.poll(saves).toEqual([]);
  await page.evaluate(() => {
    window.scrollTo(0, 630);
    window.dispatchEvent(new Event('pagehide'));
  });
  expect((await saves()).length).toBeGreaterThan(0);
  await page
    .getByRole('button', { name: '退出登录', exact: true })
    .filter({ visible: true })
    .click();
  await expect(page.getByLabel('账号', { exact: true })).toBeVisible();
  expect(await saves()).toEqual([]);
});

test('深滚动刷新只恢复到第一页底部，用户可继续加载', async ({ page }) => {
  await login(page);
  const end = page.locator('.browse-boundary').last();
  await end.scrollIntoViewIfNeeded();
  await expect(page.locator('.track-row').nth(50)).toBeAttached();
  await page.evaluate(() => window.scrollTo(0, 4200));
  const offsets: number[] = [];
  page.on('request', (request) => {
    const url = new URL(request.url());
    if (url.pathname.endsWith('/tracks')) offsets.push(Number(url.searchParams.get('offset')));
  });
  await page.reload();
  await expect.poll(() => page.evaluate(() => scrollY)).toBeGreaterThan(1000);
  await expect(end).toBeInViewport();
  await page.waitForLoadState('networkidle');
  expect(offsets).toEqual([0]);
  await end.getByRole('button').click();
  await expect.poll(() => offsets).toContain(50);
});
