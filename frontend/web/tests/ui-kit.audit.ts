import { expect, test } from '@playwright/test';
import { assertLayoutInvariants, expectRenderedTheme, waitForEntrance } from './helpers';

for (const theme of ['light', 'dark'] as const) {
  test('控件、键盘与临界位置的菜单 · ' + theme, async ({ page }, info) => {
    await page.emulateMedia({ colorScheme: theme });
    await page.goto('/__ui-kit/');
    await expect(page.getByRole('heading', { name: '界面组件' })).toBeVisible();
    await expectRenderedTheme(page, theme);
    await expect(
      page.getByRole('tab', { name: theme === 'dark' ? '深色' : '浅色' }),
    ).toHaveAttribute('aria-selected', 'true');
    for (const width of [1440, 930]) {
      await page.setViewportSize({ width, height: 800 });
      await assertLayoutInvariants(page);
      expect(
        await page
          .locator('input[type=search]')
          .evaluateAll((items) => items.map((i) => i.getBoundingClientRect().height)),
      ).toEqual([32, 38, 44]);
      const controls = await page.locator('[data-control]').evaluateAll((items) =>
        items.map((el) => {
          const { height, width } = el.getBoundingClientRect();
          const { fontSize, borderRadius } = getComputedStyle(el);
          return {
            size: el.getAttribute('data-size'),
            height,
            fontSize,
            borderRadius,
            pill: el.classList.contains('ws-filter-pill'),
            square: !el.hasAttribute('data-icon-only') || width === height,
          };
        }),
      );
      const sizes = { sm: [32, '12px'], md: [38, '13px'], lg: [44, '14px'] };
      for (const { size, height, fontSize, borderRadius, square, pill } of controls) {
        expect([height, fontSize]).toEqual(sizes[size as keyof typeof sizes]);
        expect(borderRadius).toBe(pill ? '999px' : controls[0].borderRadius);
        expect(square).toBeTruthy();
      }
      await page.screenshot({ path: info.outputPath('kit-' + width + '-' + theme + '.png') });
    }
    const autoplay = page.getByRole('switch', { name: '自动播放' });
    await autoplay.press('Space');
    await expect(autoplay).not.toBeChecked();
    await autoplay.press('Space');
    await expect(autoplay).toBeChecked();
    await expect(page.getByRole('button', { name: '同步中' })).toBeDisabled();
    const select = page.getByRole('combobox', { name: '音乐库 md' });
    await select.press('Enter');
    const list = page.getByRole('listbox');
    await waitForEntrance(list);
    await assertLayoutInvariants(page);
    await page.keyboard.press('End');
    await expect(page.getByRole('option', { name: '暂不可用' })).toBeDisabled();
    await page.keyboard.press('Enter');
    await expect(list).toBeVisible();
    await page.keyboard.press('ArrowUp');
    await page.keyboard.press('Enter');
    await expect(select).toContainText('数字修复');
    await expect(select).toBeFocused();
    const more = page.getByRole('button', { name: '更多操作' });
    await more.click();
    await waitForEntrance(page.getByRole('menu'));
    await assertLayoutInvariants(page);
    await page.keyboard.press('Escape');
    await expect(more).toBeFocused();
    await more.press('Enter');
    await page.getByRole('menuitem', { name: '编辑资料' }).click();
    await waitForEntrance(page.getByRole('dialog'));
    await page.keyboard.press('Escape');
    await expect(more).toBeFocused();
    const right = page.getByRole('button', { name: /在此右击/ });
    await right.evaluate((el) =>
      Object.assign(el.style, { position: 'fixed', right: '0', bottom: '0' }),
    );
    const button = await right.boundingBox();
    const x = button!.x + button!.width - 5,
      y = button!.y + button!.height - 5;
    await page.mouse.click(x, y, { button: 'right' });
    const menu = page.getByRole('menu');
    await waitForEntrance(menu);
    const bounds = await menu.boundingBox();
    expect(Math.abs(bounds!.x + bounds!.width - x)).toBeLessThanOrEqual(12);
    expect(Math.abs(bounds!.y + bounds!.height - y)).toBeLessThanOrEqual(12);
    await assertLayoutInvariants(page);
    await page.screenshot({ path: info.outputPath('context.png') });
    await page.keyboard.press('Escape');
    await page.getByRole('button', { name: '随机播放' }).hover();
    await expect(page.getByRole('tooltip')).toHaveText('随机播放');
    await page.getByRole('button', { name: '单曲循环' }).hover();
    await expect(page.getByRole('tooltip').filter({ hasText: '单曲循环' })).toBeVisible({
      timeout: 250,
    });
  });
}
test('内嵌选择器、子弹窗与关闭焦点', async ({ page }, info) => {
  await page.setViewportSize({ width: 900, height: 470 });
  await page.goto('/__ui-kit/');
  const edit = page.getByRole('button', { name: '编辑资料' });
  const anchor = page.getByRole('tablist', { name: '配色' });
  const before = await anchor.boundingBox();
  await edit.click();
  const modal = page.getByRole('dialog', { name: '编辑资料' });
  await waitForEntrance(modal);
  expect(await page.locator('header .ws-tabs').boundingBox()).toEqual(before);
  const y = await page.evaluate(() => scrollY);
  await expect(modal.getByRole('textbox')).toBeFocused();
  await modal.getByRole('combobox').click();
  await waitForEntrance(page.getByRole('listbox'));
  await assertLayoutInvariants(page);
  await page.getByRole('option', { name: '家庭音乐库' }).click();
  await expect(modal.getByRole('combobox')).toContainText('家庭音乐库');
  await expect(page.getByRole('listbox')).toHaveCount(0);
  await page.screenshot({ path: info.outputPath('modal.png') });
  await modal.getByRole('button', { name: '查看历史' }).click();
  const nested = page.getByRole('dialog', { name: '修改历史' });
  await waitForEntrance(nested);
  const body = nested.locator('.ws-modal-body');
  await body.hover();
  await page.mouse.wheel(0, 720);
  await expect.poll(() => body.evaluate((el) => el.scrollTop)).toBeGreaterThan(0);
  await page.keyboard.press('Escape');
  await expect(nested).toHaveCount(0);
  await expect(modal.getByRole('button', { name: '查看历史' })).toBeFocused();
  for (const zone of [
    modal.locator('.dialog-title-bar'),
    modal.locator('.dialog-close'),
    modal.locator('footer'),
    modal.locator('.ws-modal-body'),
  ]) {
    await zone.hover();
    await page.mouse.wheel(0, 450);
  }
  await page.mouse.move(5, 5);
  await page.mouse.wheel(0, 450);
  await assertLayoutInvariants(page);
  expect(await page.evaluate(() => scrollY)).toBe(y);
  await page.keyboard.press('Escape');
  await expect(edit).toBeFocused();
  expect(await anchor.boundingBox()).toEqual(before);
  expect(await page.evaluate(() => scrollY)).toBe(y);
  await page.mouse.wheel(0, 450);
  await expect.poll(() => page.evaluate(() => scrollY)).toBeGreaterThan(y);
});

for (const reduced of [false, true]) {
  test('抽屉与可打断标签逐帧落位 · 减弱动效 ' + reduced, async ({ page }, info) => {
    await page.emulateMedia({ reducedMotion: reduced ? 'reduce' : 'no-preference' });
    await page.goto('/__ui-kit/');
    const open = page.getByRole('button', { name: '打开待播' });
    const frames = await open.evaluate(async (btn, reduced) => {
      const values: number[] = [];
      const anchor = btn.getBoundingClientRect();
      let drift = 0;
      const sample = async () => {
        // A busy runner may only deliver one frame near the end of the budget.
        // Measure three actual frames after the deadline, including with motion disabled.
        const deadline = performance.now() + (reduced ? 120 : 480);
        let afterDeadline = 0;
        while (afterDeadline < 3) {
          const frame = await new Promise<number>((resolve) => requestAnimationFrame(resolve));
          if (frame >= deadline) afterDeadline++;
          const box = btn.getBoundingClientRect();
          drift = Math.max(drift, Math.abs(box.left - anchor.left), Math.abs(box.top - anchor.top));
          values.push(document.querySelector('dialog')?.getBoundingClientRect().x ?? innerWidth);
        }
      };
      (btn as HTMLElement).click();
      await sample();
      const enter = values.splice(0);
      (document.querySelector('.dialog-close') as HTMLButtonElement).click();
      await sample();
      return { edges: [enter, values], drift, right: innerWidth };
    }, reduced);
    await info.attach('drawer-frames', {
      body: JSON.stringify(frames),
      contentType: 'application/json',
    });
    expect(frames.drift).toBeLessThan(0.5);
    expect(frames.edges[0].at(-1)).toBeLessThan(frames.right);
    expect(frames.edges[1].at(-1)).toBe(frames.right);
    for (const [i, v] of frames.edges.entries()) {
      expect(v.length).toBeGreaterThan(2);
      expect(v.slice(-3).every((x) => Math.abs(x - v.at(-1)!) < 0.5)).toBeTruthy();
      expect(v.every((x, j) => !j || (x - v[j - 1]) * (i ? 1 : -1) >= -0.5)).toBeTruthy();
      if (reduced) expect(Math.max(...v) - Math.min(...v)).toBeLessThan(1);
      else expect(Math.max(...v) - Math.min(...v)).toBeGreaterThan(30);
    }
    const tabs = page.getByRole('tablist', { name: '媒体' });
    await tabs.getByRole('tab', { name: '书架' }).click();
    await tabs.getByRole('tab', { name: '播客' }).click();
    const selected = tabs.getByRole('tab', { name: '播客' });
    await expect(selected).toHaveAttribute('aria-selected', 'true');
    await expect
      .poll(async () =>
        selected.evaluate((el) =>
          Math.abs(
            el.getBoundingClientRect().x -
              el.querySelector('.ws-indicator')!.getBoundingClientRect().x,
          ),
        ),
      )
      .toBeLessThan(0.25);
    await assertLayoutInvariants(page);
  });
}

test('暖色页面的文字、元数据与纸封在合成表面保持可读', async ({ page }, info) => {
  await page.goto('/__ui-kit/');
  for (const theme of ['light', 'dark'] as const) {
    await page.getByRole('tab', { name: theme === 'light' ? '浅色' : '深色' }).click();
    await expectRenderedTheme(page, theme);
    const media = page.locator('.ws-kit-media');
    await expect(media.locator('.ws-book-cover')).toHaveCount(2);
    const failures = await media.evaluate((root) => {
      const style = getComputedStyle(root);
      const pixel = document.createElement('canvas').getContext('2d')!;
      const rgb = (name: string) => {
        const color = style.getPropertyValue('--' + name).trim();
        if (!CSS.supports('color', color)) throw new Error(name);
        pixel.fillStyle = color;
        pixel.fillRect(0, 0, 1, 1);
        return Array.from(pixel.getImageData(0, 0, 1, 1).data.slice(0, 3));
      };
      const lum = (channels: number[]) =>
        channels.reduce((total, c, i) => {
          const s = c / 255;
          return (
            total +
            [0.2126, 0.7152, 0.0722][i] * (s <= 0.04045 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4)
          );
        }, 0) + 0.05;
      const errors: string[] = [];
      function compare(ink: string, surface: string, back = rgb(surface)) {
        const r = lum(rgb(ink)) / lum(back);
        if (Math.max(r, 1 / r) < 4.5) errors.push(ink + ' / ' + surface);
      }
      for (const surface of ['bg', 'surface', 'surface-high', 'surface-low']) {
        for (const ink of ['text', 'muted', 'accent-text']) {
          compare(ink, surface);
          if (surface === 'bg' || surface === 'surface')
            compare(
              ink,
              surface + ' + glow',
              rgb(surface).map((v, i) => v * 0.92 + rgb('accent')[i] * 0.08),
            );
        }
      }
      for (const pigment of ['forest', 'slate', 'indigo', 'olive', 'walnut', 'oak'])
        compare('art-paper', 'art-' + pigment);
      compare('on-accent', 'accent');
      compare('on-accent-container', 'accent-container');
      for (const cover of root.querySelectorAll('.ws-book-cover, .ws-media-art')) {
        const { width, height } = cover.getBoundingClientRect();
        if (
          width <= 0 ||
          Math.abs(height - width * (cover.matches('.ws-book-cover') ? 1.5 : 1)) > 1
        )
          errors.push(cover.className);
      }
      return errors;
    });
    expect(failures).toEqual([]);
    await media.screenshot({ path: info.outputPath('media-' + theme + '.png') });
  }
});
