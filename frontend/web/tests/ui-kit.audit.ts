import { expect, test } from '@playwright/test';
import { assertLayoutInvariants, expectRenderedTheme, waitForEntrance } from './helpers';

for (const theme of ['light', 'dark'] as const) {
  test('控件、键盘与临界位置的菜单 · ' + theme, async ({ page }, info) => {
    await page.emulateMedia({ colorScheme: theme });
    await page.goto('/__ui-kit/');
    await expect(page.getByRole('heading', { name: '界面组件' })).toBeVisible();
    await expectRenderedTheme(page, theme);
    const surfaceRules = await page.evaluate(() => ({
      tapHighlight: getComputedStyle(document.documentElement).getPropertyValue(
        '-webkit-tap-highlight-color',
      ),
      buttons: Array.from(document.querySelectorAll('.ws-button')).map((el) => ({
        boxShadow: getComputedStyle(el).boxShadow,
        filter: getComputedStyle(el).filter,
      })),
      indicatorShadows: Array.from(document.querySelectorAll('.ws-segmented .ws-indicator')).map(
        (el) => getComputedStyle(el).boxShadow,
      ),
    }));
    expect(surfaceRules.tapHighlight).toBe('rgba(0, 0, 0, 0)');
    expect(surfaceRules.buttons.length).toBeGreaterThan(0);
    for (const button of surfaceRules.buttons) {
      expect(button).toEqual({ boxShadow: 'none', filter: 'none' });
    }
    expect(surfaceRules.indicatorShadows.length).toBeGreaterThan(0);
    for (const shadow of surfaceRules.indicatorShadows) {
      expect(shadow).toBe('none');
    }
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
    await expect(page.getByRole('combobox', { name: '书库', exact: true })).toContainText(
      '全部书库',
    );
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
  await page.mouse.wheel(0, 8000);
  await expect
    .poll(() => body.evaluate((el) => el.scrollHeight - el.clientHeight - el.scrollTop))
    .toBeLessThanOrEqual(1);
  await page.mouse.wheel(0, -8000);
  await expect.poll(() => body.evaluate((el) => el.scrollTop)).toBe(0);
  await page.mouse.move(5, 5);
  await page.mouse.down();
  await expect(nested).toHaveCount(0);
  await page.mouse.up();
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

test('暖色页面在合成表面保持可读，真实图和默认封面使用同一内缘', async ({ page }, info) => {
  await page.setViewportSize({ width: 1360, height: 2000 });
  await page.goto('/__ui-kit/');
  for (const theme of ['light', 'dark'] as const) {
    await page.getByRole('tab', { name: theme === 'light' ? '浅色' : '深色' }).click();
    await expectRenderedTheme(page, theme);
    const media = page.locator('.ws-kit-media');
    const showcase = media.getByRole('region', { name: '品牌与默认封面' });
    await expect(showcase.locator('.mark')).toHaveAttribute('src', '/favicon.svg');
    await expect(showcase.locator('.mark')).not.toHaveJSProperty('naturalWidth', 0);
    const placeholders = showcase.locator('.ws-art');
    await expect(placeholders).toHaveCount(6);
    expect(
      await placeholders.evaluateAll((arts) => arts.map((art) => art.getAttribute('data-ink'))),
    ).toEqual(['clay', 'rose', 'moss', 'slate', 'sand', 'caramel']);
    await expect(showcase.locator('.ws-art-favorite')).toHaveCSS('color', 'rgb(255, 244, 236)');
    await expect(showcase.locator('.ws-art-playlist')).toHaveCSS(
      'color',
      theme === 'dark' ? 'rgb(235, 242, 236)' : 'rgb(53, 82, 59)',
    );
    await expect(media.locator('.ws-book-cover')).toHaveCount(4);
    await expect(media.locator('.ws-art-square img')).toBeVisible();
    await expect(media.locator('.ws-art-square canvas')).toBeVisible();
    await expect(media.locator('.ws-art-square img')).toHaveCSS('object-fit', 'contain');
    await expect(media.locator('.ws-art-square .ws-book-badge svg')).toBeVisible();
    await expect(media.locator('.ws-art-square + .ws-progress > span')).toHaveAttribute(
      'style',
      /63%/,
    );
    await expect(media.locator('.ws-detail-hero')).toHaveAttribute(
      'style',
      /--hero-color: rgb\(94 124 149\)/,
    );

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
      // Black and white artwork yield the two extremes after desaturation.
      const glow = getComputedStyle(root.querySelector('.ws-detail-hero > .ws-glow')!);
      const intensity = parseFloat(glow.getPropertyValue('--hero-opacity')) / 100;
      const extreme = style.colorScheme === 'light' ? 38 : 217;
      if (!(intensity >= 0.08 && intensity <= 0.1)) errors.push('hero opacity');
      for (const surface of ['bg', 'surface', 'surface-high', 'surface-low']) {
        for (const ink of ['text', 'muted', 'accent-text']) {
          compare(ink, surface);
          if (surface === 'bg' || surface === 'surface')
            compare(
              ink,
              surface + ' + glow',
              rgb(surface).map((v) => v * (1 - intensity) + extreme * intensity),
            );
        }
      }
      for (const art of root.querySelectorAll('.ws-art')) {
        const cover = art.getBoundingClientRect();
        const surface = getComputedStyle(art);
        const edge = getComputedStyle(art, '::after');
        if (
          !edge.boxShadow.includes('1px inset') ||
          !edge.boxShadow.includes(style.colorScheme === 'light' ? '0.09)' : '0.1)') ||
          edge.borderRadius !== surface.borderRadius ||
          edge.pointerEvents !== 'none'
        )
          errors.push('edge ' + art.className);
        if (art.textContent || art.getAttribute('aria-hidden') !== 'true')
          errors.push('decorative ' + art.className);
        const glyph = art.querySelector(':scope > svg');
        if (art.hasAttribute('data-ink')) {
          if (
            art.querySelectorAll('svg').length !== 1 ||
            surface.backgroundImage.match(/radial-gradient/g)?.length !== 2
          )
            errors.push('placeholder ' + art.className);
        } else if (glyph) errors.push('loaded ' + art.className);
        const inner = (glyph || art.querySelector('img'))!.getBoundingClientRect();
        if (
          Math.abs(inner.x + inner.width / 2 - cover.x - cover.width / 2) > 1 ||
          Math.abs(inner.y + inner.height / 2 - cover.y - cover.height / 2) > 1
        )
          errors.push('center ' + art.className);
        if (
          art.matches('.ws-art-square') &&
          (Math.abs(inner.width - inner.height) > 1 ||
            Math.abs(inner.width / cover.width - 0.82) > 0.01)
        )
          errors.push('square');
      }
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

test('删除保护在提前松手、焦点丢失和无空格地址下保持可取消', async ({ page }) => {
  await page.goto('/__ui-kit/');
  const group = page.getByRole('region', { name: '删除保护' });
  const hold = group.getByRole('button', { name: '按住删除' });
  await hold.hover();
  await page.mouse.down();
  await expect(hold).toHaveAttribute('data-holding', 'true');
  const fill = () =>
    hold.evaluate((el) => new DOMMatrix(getComputedStyle(el, '::after').transform).a);
  await expect.poll(fill).toBeGreaterThan(0.15);
  await page.mouse.up();
  await expect.poll(fill).toBe(0);
  await hold.focus();
  await page.keyboard.down('Space');
  await expect(hold).toHaveAttribute('data-holding', 'true');
  await page.keyboard.press('Tab');
  await page.keyboard.up('Space');
  await expect(hold).not.toHaveAttribute('data-holding', 'true');
  await hold.press('Enter');
  await hold.press('Escape');
  await expect(hold).not.toHaveAttribute('data-armed', 'true');
  await page.waitForTimeout(1250);
  await expect(group.locator('output')).toHaveText('0');
  await hold.hover();
  await page.mouse.down();
  await expect(group.locator('output')).toHaveText('1');
  await page.mouse.up();
  await group.getByRole('switch').click();
  const remove = group.getByRole('button', { name: '删除资料库' });
  for (const width of [1360, 390]) {
    await page.setViewportSize({ width, height: 680 });
    await remove.click();
    const dialog = page.getByRole('dialog', { name: '确认操作' });
    await expect(dialog).toContainText('2026/master');
    const content = dialog.locator('.ws-modal-body');
    expect(await content.evaluate((el) => el.scrollWidth - el.clientWidth)).toBe(0);
    await expect(dialog.getByRole('button', { name: '取消' })).toBeFocused();
    await page.keyboard.press('Escape');
    await expect(remove).toBeFocused();
  }
});

test('减弱动效时长按显示剩余时间，读屏只播报操作状态', async ({ page }, info) => {
  await page.emulateMedia({ reducedMotion: 'reduce' });
  await page.goto('/__ui-kit/');
  const group = page.getByRole('region', { name: '删除保护' });
  const hold = group.getByRole('button', { name: '按住删除' });
  const status = group.locator('[aria-live="polite"]');
  await hold.focus();
  const before = await hold.boundingBox();
  await page.clock.install({ time: new Date(2026, 0, 1) });
  await page.clock.pauseAt(new Date(2026, 0, 1, 0, 0, 1));
  await page.keyboard.down('Space');
  expect(await hold.evaluate((el) => getComputedStyle(el, '::after').content)).toBe('none');
  await expect(status).toHaveText('松手取消');
  await page.clock.runFor(400);
  await expect(hold.getByText('继续按住 0.8s…')).toBeVisible();
  for (const theme of ['light', 'dark']) {
    await page.evaluate((value) => (document.documentElement.dataset.theme = value), theme);
    await group.screenshot({ path: info.outputPath('hold-countdown-' + theme + '.png') });
  }
  expect(await hold.boundingBox()).toEqual(before);
  await page.clock.runFor(799);
  await expect(hold.getByText('继续按住 0.1s…')).toBeVisible();
  await page.keyboard.up('Space');
  await page.clock.runFor(100);
  await expect(status).toBeEmpty();
  await expect(group.locator('output')).toHaveText('0');
  await hold.press('Enter');
  await expect(status).toHaveText('再按一次回车确认');
  await hold.press('Escape');
  await hold.hover();
  await page.mouse.down();
  await page.clock.runFor(1200);
  await expect(group.locator('output')).toHaveText('1');
  await page.mouse.up();
  await expect(status).toBeEmpty();
});

test('任务反馈保留位置，未知总量不报百分比，减弱动效时静止', async ({ page }) => {
  await page.goto('/__ui-kit/');
  const task = page.getByRole('region', { name: '任务进度' });
  const upload = task.getByRole('progressbar', { name: '音乐上传进度' });
  await expect(upload).toHaveAttribute('aria-valuenow', '12');
  await expect(upload).toHaveAttribute('aria-valuemax', '20');
  await expect(upload).toHaveCSS('height', '4px');
  const ratio = await upload.evaluate(
    (track) =>
      track.firstElementChild!.getBoundingClientRect().width / track.getBoundingClientRect().width,
  );
  expect(ratio).toBeCloseTo(0.6, 3);
  await page.clock.install({ time: new Date(2026, 0, 1) });
  await page.clock.pauseAt(new Date(2026, 0, 1, 0, 0, 1));
  await task.getByRole('button', { name: '重新查找' }).click();
  const query = task.getByRole('progressbar', { name: '查找歌词' });
  await expect(query).not.toHaveAttribute('aria-valuenow');
  await expect(query).toHaveCSS('height', '2px');
  const reserved = await query.boundingBox();
  await page.clock.runFor(249);
  await expect(query).toHaveCSS('opacity', '0');
  await page.clock.runFor(1);
  await expect(query).toHaveCSS('opacity', '1');
  expect(await query.boundingBox()).toEqual(reserved);

  const busy = page.getByRole('button', { name: '同步中' });
  await expect(busy).toHaveAttribute('aria-busy', 'true');
  await expect(busy.locator('svg path')).toHaveAttribute('stroke-width', '2');
  const ring = task.locator('svg');
  await expect(ring).toHaveAttribute('aria-hidden', 'true');
  const line = query.locator('span');
  for (const part of [ring, line]) await expect(part).not.toHaveCSS('animation-name', 'none');
  await page.emulateMedia({ reducedMotion: 'reduce' });
  for (const part of [ring, line]) await expect(part).toHaveCSS('animation-name', 'none');
  const segment = (await line.boundingBox())!;
  expect(segment.x).toBeGreaterThan(reserved!.x);
  expect(segment.x + segment.width).toBeLessThan(reserved!.x + reserved!.width);
});

test('普通滑块与数字框保留键盘步进及边界', async ({ page }) => {
  await page.goto('/__ui-kit/');
  const slider = page.getByRole('slider', { name: '阅读字号' });
  await expect(slider).toHaveCSS('--slider-fill', '50%');
  for (const [key, value, filled] of [
    ['Home', '12', '0%'],
    ['ArrowRight', '13', '6.25%'],
    ['End', '28', '100%'],
  ]) {
    await slider.press(key);
    await expect(slider).toHaveValue(value);
    await expect(slider).toHaveCSS('--slider-fill', filled);
  }
  const number = page.getByRole('spinbutton', { name: '每页条数' });
  await expect(number).toHaveCSS('appearance', 'textfield');
  await number.press('ArrowUp');
  await expect(number).toHaveValue('21');
});
