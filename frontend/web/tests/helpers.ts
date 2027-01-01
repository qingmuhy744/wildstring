import {
  expect,
  test as base,
  type APIRequestContext,
  type Locator,
  type Page,
  type TestInfo,
} from '@playwright/test';

export const test = base.extend({
  page: async ({ page }, use) => {
    try {
      await use(page);
    } finally {
      // Tests can still wait explicitly for handlers they release before teardown.
      await page.unrouteAll({ behavior: 'ignoreErrors' });
    }
  },
});

export async function installControlledAccountEvents(page: Page) {
  await page.addInitScript(() => {
    class ControlledEventSource extends EventTarget {
      onopen?: () => void;
      onerror?: () => void;
      private openStream = () => this.onopen?.();
      private dropStream = () => this.onerror?.();
      private update = (event: Event) => {
        const { name, data } = (event as CustomEvent).detail;
        this.dispatchEvent(new MessageEvent(name, { data: JSON.stringify(data) }));
      };
      private devices = (event: Event) =>
        this.dispatchEvent(
          new MessageEvent('cast.devices', { data: JSON.stringify((event as CustomEvent).detail) }),
        );
      private state = (event: Event) =>
        this.dispatchEvent(
          new MessageEvent('cast.state', { data: JSON.stringify((event as CustomEvent).detail) }),
        );

      constructor() {
        super();
        window.addEventListener('test-sse-update', this.update);
        window.addEventListener('test-sse-open', this.openStream);
        window.addEventListener('test-sse-drop', this.dropStream);
        window.addEventListener('test-sse-devices', this.devices);
        window.addEventListener('test-sse-state', this.state);
      }

      close() {
        window.removeEventListener('test-sse-update', this.update);
        window.removeEventListener('test-sse-open', this.openStream);
        window.removeEventListener('test-sse-drop', this.dropStream);
        window.removeEventListener('test-sse-devices', this.devices);
        window.removeEventListener('test-sse-state', this.state);
      }
    }
    Object.defineProperty(window, 'EventSource', { value: ControlledEventSource });
  });
  return (name: string, data = {}) =>
    page.evaluate(
      ({ name, data }) => {
        if (name === 'open' || name === 'drop') window.dispatchEvent(new Event('test-sse-' + name));
        else window.dispatchEvent(new CustomEvent('test-sse-update', { detail: { name, data } }));
      },
      { name, data },
    );
}

async function openOptions(trigger: Locator) {
  await trigger.click();
  await expect(trigger).toHaveAttribute('aria-controls', /.+/);
  const id = await trigger.getAttribute('aria-controls');
  const list = trigger.page().locator(`[role="listbox"][id=${JSON.stringify(id)}]`);
  await expect(list).toBeVisible();
  return list;
}

export async function chooseOption(trigger: Locator, choice: string | { label: string }) {
  const list = await openOptions(trigger);
  const option =
    typeof choice === 'string'
      ? list.getByRole('option').and(list.locator(`[data-value=${JSON.stringify(choice)}]`))
      : list.getByRole('option', { name: choice.label, exact: true });
  await option.click();
  await expect(list).toBeHidden();
}

export async function inspectOptions(
  trigger: Locator,
  inspect: (options: Locator) => Promise<void>,
) {
  const list = await openOptions(trigger);
  await inspect(list.getByRole('option'));
  await trigger.page().keyboard.press('Escape');
  await expect(list).toBeHidden();
}

export async function expectSelectArrow(trigger: Locator) {
  const arrow = trigger.locator('.ws-select-icon svg');
  await expect(arrow).toBeVisible();
  const icon = (await arrow.boundingBox())!;
  const label = (await trigger.locator('.ws-select-value').boundingBox())!;
  const box = (await trigger.boundingBox())!;
  expect(icon.x).toBeGreaterThan(label.x + label.width);
  expect(icon.x + icon.width).toBeLessThan(box.x + box.width);
  expect(Math.abs(icon.y + icon.height / 2 - box.y - box.height / 2)).toBeLessThan(1);
}

export async function expectSidebarAligned(page: Page) {
  await expect
    .poll(() =>
      page.evaluate(() => {
        const nav = document.querySelector('.sidebar')!.getBoundingClientRect();
        const bar = document.querySelector('.player')!.getBoundingClientRect();
        return {
          sidebar: [nav.top, innerHeight - nav.bottom],
          insets: [bar.left - nav.right, document.documentElement.clientWidth - bar.right],
          height: bar.height,
          reserved: Math.round(
            parseFloat(document.documentElement.style.getPropertyValue('--player-bar-height')) +
              bar.top -
              innerHeight,
          ),
        };
      }),
    )
    .toEqual({ sidebar: [0, 0], insets: [12, 12], height: 56, reserved: 0 });
}

export async function section(page: Page, name: string) {
  await expect(page.locator('.app-shell')).toBeVisible();
  if (name === '助手设置') {
    await personalSettings(page, 'assistant');
    return;
  }
  if (name === '跨设备继续') {
    await personalSettings(page, 'downloads');
    return;
  }
  if (name === '账号设置') {
    await personalSettings(page, 'account');
    return;
  }
  if (name === '管理') {
    await manageTab(page, '概览');
    return;
  }
  await leaveSettings(page);
  if (name === '通知中心') {
    const trigger = page.getByRole('button', { name, exact: true });
    if ((await trigger.getAttribute('aria-expanded')) !== 'true') {
      await trigger.click();
    }
    return;
  }
  const workbench = [
    '待核对资料',
    '待审 AI 草案',
    '目录整理与补全',
    '待确认文件',
    '曲库检查',
  ].includes(name);
  const music = ['歌曲', '专辑', '艺人', '歌单', '我喜欢'].includes(name);
  const footprint = ['最近收听', '收听统计', '离线保存'].includes(name);
  const entry = workbench ? '整理台' : music ? '音乐' : footprint ? '个人足迹' : name;
  const openEntry = async () => {
    const mobileSection = page.locator('.ws-select.mobile-section');
    if (await mobileSection.isVisible()) {
      await chooseOption(mobileSection, { label: entry });
    } else {
      await page
        .locator('.sidebar')
        .getByRole('button', { name: new RegExp(`^${entry}(?: |$)`) })
        .click();
    }
  };
  await openEntry();
  if (music || workbench) {
    const tab = name === '我喜欢' ? '歌单' : name;
    const tabs = page.getByRole('tablist', { name: music ? '音乐视图' : '整理台', exact: true });
    // A specific segment request must leave a restored album/artist detail first.
    if (music && !(await tabs.isVisible())) await openEntry();
    await tabs.getByRole('tab', { name: tab, exact: true }).click();
    if (name === '我喜欢')
      await page.getByRole('button', { name: '打开歌单 我喜欢', exact: true }).click();
  }
  if (footprint)
    await page
      .locator('.ws-footprint')
      .getByRole('button', { name: new RegExp(name + '$') })
      .click();
}

export async function login(page: Page, options: { automaticSync?: boolean } = {}) {
  if (!options.automaticSync)
    await page.addInitScript(() => localStorage.setItem('wildstring:playback-sync:admin', 'off'));
  await page.goto('/');
  await page.getByLabel('账号', { exact: true }).fill('admin');
  await page.getByLabel('密码', { exact: true }).fill('disposable-browser-test-password');
  const [signedIn] = await Promise.all([
    page.waitForResponse(
      (response) =>
        response.url().endsWith('/api/v1/auth/login') && response.request().method() === 'POST',
    ),
    page.getByRole('button', { name: '进入曲库' }).click(),
  ]);
  expect(signedIn.ok()).toBeTruthy();
  await expect(page.getByRole('table', { name: '歌曲列表' }).getByRole('row')).toHaveCount(3);
}

export async function audio(page: Page) {
  return page.locator('audio').evaluate((element: HTMLAudioElement) => ({
    paused: element.paused,
    time: element.currentTime,
    duration: element.duration,
    volume: element.volume,
    playbackRate: element.playbackRate,
    source: element.currentSrc,
    ended: element.ended,
  }));
}

/** 电台页只显示本人关注的节目；先关注固定装置里的全部节目，再打开电台页。 */
export async function podcastCatalog(page: Page) {
  const headers = { 'X-Wildstring-Client': 'web' };
  const response = await page.request.get('/api/v1/podcasts');
  const shows: { id: string; followed: boolean }[] = response.ok() ? await response.json() : [];
  let changed = false;
  for (const show of shows) {
    if (show.followed) continue;
    await page.request.put(`/api/v1/podcasts/${encodeURIComponent(show.id)}/follow`, {
      headers,
      data: { followed: true },
    });
    changed = true;
  }
  if (changed) await page.reload();
  await section(page, '播客');
}

export async function leaveSettings(page: Page) {
  const back = page.locator('.settings-center:visible .settings-back');
  if (await back.isVisible()) {
    await back.click();
    await expect(back).toBeHidden();
  }
}
export async function personalCategory(page: Page, category: string) {
  const names: Record<string, string> = {
    account: '账号与安全',
    loginDevices: '登录设备',
    appearance: '外观与语言',
    playback: '播放与歌词',
    downloads: '下载与接续',
    assistant: '助手与通知',
    display: '内容显示',
    about: '关于撒野',
  };
  const root = page.locator('.personal-settings');
  await expect(root).toBeVisible();
  const picker = root.getByRole('combobox', { name: '设置分类' });
  if (await picker.isVisible()) await chooseOption(picker, { label: names[category] });
  else
    await root
      .getByRole('navigation', { name: '设置分类' })
      .getByRole('button', { name: names[category], exact: true })
      .click();
  return root.getByRole('region', { name: '个人设置', exact: true });
}
export async function personalSettings(page: Page, category: string) {
  await section(page, '个人设置');
  return personalCategory(page, category);
}
export async function manageTab(page: Page, tab: string) {
  const mediaTypes: Record<string, string> = {
    概览: 'music',
    歌曲信息: 'music',
    导入与整理: 'music',
    存储与曲库: 'music',
    当前音乐库设置: 'music',
    书目: 'book',
    书库与存储: 'book',
    书库回收站: 'book',
    节目管理: 'podcast',
    重复节目: 'podcast',
    共享音频管理: 'podcast',
    下载管理: 'podcast',
  };
  const categories: Record<string, string> = {
    'AI 服务': 'AI 与数据源',
    音乐数据源: 'AI 与数据源',
    书目来源: 'AI 与数据源',
    播客目录搜索: 'AI 与数据源',
    算力节点: '算力与任务',
    任务记录: '算力与任务',
    诊断: '算力与任务',
    服务状态: '算力与任务',
    库成员: '成员与权限',
    入库审核: '成员与权限',
    用户: '成员与权限',
    存储与成员: '成员与权限',
    转码与缓存: '服务器',
    访问设置: '服务器',
  };
  const root = page.locator('.management');
  if (!(await root.isVisible())) await section(page, '管理中心');
  await expect(root).toBeVisible();
  const media = mediaTypes[tab];
  const category = media ? '媒体库' : categories[tab];
  const picker = root.getByRole('combobox', { name: '设置分类' });
  if (await picker.isVisible()) {
    await chooseOption(picker, { label: category });
  } else {
    await root
      .getByRole('navigation', { name: '设置分类' })
      .getByRole('button', { name: category, exact: true })
      .click();
  }
  const type = root.getByRole('combobox', { name: '管理内容', exact: true });
  if (media && (await type.isVisible()) && (await type.getAttribute('data-value')) !== media) {
    await chooseOption(type, media);
  }
  const target = root
    .getByRole('tablist', { name: '管理分类' })
    .getByRole('tab', { name: tab === '下载管理' ? /^下载管理/ : tab, exact: true });
  await target.click();
  await expect(target).toHaveAttribute('aria-selected', 'true');
}

/** Measure from the first painted frame after activation, including the focused field. */
export async function expectInstantFormFocus(trigger: Locator, form: Locator, target: Locator) {
  await trigger.focus();
  const frames = await form.evaluateHandle((node) => {
    const frames = new Promise<number[][]>((resolve) => {
      document.addEventListener(
        'click',
        () => {
          const samples: number[][] = [];
          function sample() {
            samples.push([
              node.getBoundingClientRect().top,
              document.activeElement!.getBoundingClientRect().top,
            ]);
            if (samples.length === 8) resolve(samples);
            else requestAnimationFrame(sample);
          }
          requestAnimationFrame(sample);
        },
        { once: true },
      );
    });
    return { frames };
  });
  await trigger.press('Enter');
  await expect(target).toBeFocused();
  await expect(target).toBeInViewport();
  const positions = await frames.evaluate(({ frames }) => frames);
  for (const position of positions) expect(position).toEqual(positions[0]);
}

export async function captureThemes(
  page: Page,
  target: Locator,
  info: TestInfo,
  name: string,
  { viewport = false }: { viewport?: boolean } = {},
) {
  for (const theme of ['light', 'dark'] as const) {
    await page.emulateMedia({ colorScheme: theme });
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    expect(await target.evaluate((element) => element.scrollWidth <= element.clientWidth + 1)).toBe(
      true,
    );
    const screenshot = {
      animations: 'disabled' as const,
      scale: 'css' as const,
      path: info.outputPath(`${name}-${theme}.png`),
    };
    if (viewport) {
      await target.scrollIntoViewIfNeeded();
      await page.screenshot(screenshot);
    } else {
      await target.screenshot(screenshot);
    }
  }
}

export async function simulateClipboardFallback(page: Page) {
  const errors: Error[] = [];
  page.on('pageerror', (error) => errors.push(error));
  await page.addInitScript(() => {
    Object.defineProperty(navigator, 'clipboard', { value: undefined });
    document.execCommand = (command) => {
      const field = document.activeElement;
      if (command !== 'copy' || !(field instanceof HTMLTextAreaElement) || !field.readOnly) {
        return false;
      }
      const modal = document.querySelector('dialog:modal');
      if (modal && !modal.contains(field)) return false;
      document.documentElement.dataset.copiedText = field.value.slice(
        field.selectionStart,
        field.selectionEnd,
      );
      return document.documentElement.dataset.failCopy !== 'true';
    };
  });
  return errors;
}

export async function captureExperience(page: Page, name: string, widths = [1360, 900]) {
  const dir = process.env.WILDSTRING_EXPERIENCE_SHOTS;
  if (!dir) return;
  const initial = page.viewportSize()!;
  for (const width of widths) {
    await page.setViewportSize({ width, height: width === 390 ? 844 : width <= 900 ? 720 : 900 });
    for (const theme of ['light', 'dark'] as const) {
      await page.emulateMedia({ colorScheme: theme });
      await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
      if (
        name === 'toc' ||
        name === 'chapter' ||
        name.startsWith('notes-') ||
        name === 'reader-errors' ||
        name === 'search-empty'
      ) {
        const reader = page.locator('.book-reader');
        if (
          (await reader.evaluate((el) => el.classList.contains('book-reader-dark'))) !==
          (theme === 'dark')
        ) {
          await reader.getByRole('button', { name: '排版', exact: true }).click();
          await reader.getByRole('button', { name: '深色阅读' }).click();
          await reader
            .getByRole('button', {
              name:
                name === 'toc'
                  ? '目录'
                  : name.startsWith('notes-')
                    ? '笔记'
                    : name === 'search-empty'
                      ? '搜索'
                      : '排版',
              exact: true,
            })
            .click();
        }
      }
      if (name.startsWith('cast-nodes-'))
        await page
          .getByTestId('cast-nodes-settings')
          .evaluate((el) => el.scrollIntoView({ block: 'center' }));
      if (name === 'draft-revert')
        await page
          .locator('.workspace-confirm')
          .evaluate((el) => el.scrollIntoView({ block: 'center' }));
      await page.evaluate(() => document.fonts.ready);
      await page.screenshot({
        path: `${dir}/${name}-${width}-${theme}.png`,
        scale: 'css',
        animations: 'disabled',
      });
      expect(
        await page.evaluate(() => document.documentElement.scrollWidth <= innerWidth),
      ).toBeTruthy();
    }
  }
  await page.setViewportSize(initial);
  await page.emulateMedia({ colorScheme: null });
}

export async function expectRenderedTheme(page: Page, theme: 'light' | 'dark') {
  const root = page.locator('html');
  await expect(root).toHaveAttribute('data-theme', theme);
  await expect(root).toHaveCSS('color-scheme', theme);
  await expectContrast(root, theme);
}

export async function tokenColor(target: Locator, token: string) {
  return target.evaluate((element, cssVar) => {
    const sample = document.createElement('span');
    sample.style.color = getComputedStyle(element).getPropertyValue(cssVar);
    element.append(sample);
    const resolved = getComputedStyle(sample).color;
    sample.remove();
    return resolved;
  }, token);
}

export async function expectContrast(label: Locator, theme?: 'light' | 'dark') {
  await expect(label).toBeVisible();
  const { ratio, light } = await label.evaluate(async (element) => {
    function rgba(color: string) {
      const channels = color.match(/-?[\d.]+/g)!.map(Number);
      const scale = color.startsWith('color(srgb') ? 255 : 1;
      return [...channels.slice(0, 3).map((value) => value * scale), channels[3] ?? 1];
    }
    function over(color: number[], background: number[]) {
      return color.slice(0, 3).map((value, index) => {
        return value * color[3] + background[index] * (1 - color[3]);
      });
    }
    function luminance(rgb: number[]) {
      const linear = rgb.map((channel) => {
        const value = channel / 255;
        return value <= 0.04045 ? value / 12.92 : ((value + 0.055) / 1.055) ** 2.4;
      });
      return linear[0] * 0.2126 + linear[1] * 0.7152 + linear[2] * 0.0722;
    }

    const surfaces: Element[] = [];
    for (let surface: Element | null = element; surface; surface = surface.parentElement) {
      surfaces.push(surface);
    }
    await Promise.allSettled(
      surfaces.flatMap((surface) =>
        surface
          .getAnimations()
          .filter(
            (animation) =>
              animation instanceof CSSTransition &&
              ['color', 'background-color'].includes(animation.transitionProperty),
          )
          .map((animation) => animation.finished),
      ),
    );

    // These checks use flat backgrounds, composited from the nearest opaque surface.
    const layers: number[][] = [];
    for (const surface of surfaces) {
      if (surface.classList.contains('player')) {
        // Use the least favorable cover behind the blurred glass in each theme.
        const channel = document.documentElement.dataset.theme === 'light' ? 0 : 255;
        layers.unshift(
          [channel, channel, channel, 1],
          rgba(getComputedStyle(surface, '::before').backgroundColor),
        );
        break;
      }
      const style = getComputedStyle(surface);
      if (style.backgroundImage !== 'none') throw new Error('Expected a flat background');
      const color = rgba(style.backgroundColor);
      layers.unshift(color);
      if (color[3] === 1) break;
    }
    if (layers[0][3] !== 1) throw new Error('Expected an opaque background behind the label');
    const background = layers.reduce((behind, color) => over(color, behind));
    const ink = luminance(over(rgba(getComputedStyle(element).color), background));
    const surface = luminance(background);
    return {
      ratio: (Math.max(ink, surface) + 0.05) / (Math.min(ink, surface) + 0.05),
      light: surface > ink,
    };
  });
  if (theme) expect(light ? 'light' : 'dark', '实际前景与底色').toBe(theme);
  expect(ratio, `contrast for ${theme ?? (await label.innerText())}`).toBeGreaterThanOrEqual(4.5);
}

export async function mockAssistantModel(page: Page) {
  await page.route('**/api/v1/agent/connections?*', (route) =>
    route.fulfill({
      json: {
        items: [{ id: 'fixture', enabled: true, name: '测试连接', model: 'test' }],
        total: 1,
      },
    }),
  );
}

export async function readingModel(page: Page) {
  const path = '/api/v1/agent/connections';
  const headers = { 'X-Wildstring-Client': 'web' };
  const response = await page.request.post(path, {
    headers,
    data: {
      name: '阅读测试' + Date.now(),
      model: 'reading-fixture',
      base_url: 'https://fixture.invalid',
    },
  });
  expect(response.ok()).toBeTruthy();
  const { id } = await response.json();
  await page.reload();
  return async () => {
    await page.request.delete(path + '/' + id, { headers });
  };
}

export async function grantRole(
  request: APIRequestContext,
  space: string,
  user: string,
  role: import('../src/sharing').Role,
) {
  const response = await request.put('/api/v1/sharing/' + space + '/members/' + user, {
    headers: { 'X-Wildstring-Client': 'web' },
    data: { role },
  });
  expect(response.status(), await response.text()).toBe(200);
}

export async function openBookLibrary(page: Page, id: string) {
  const { spaces } = (await page.evaluate(async () => (await fetch('/api/v1/sharing')).json())) as {
    spaces: import('../src/sharing').Space[];
  };
  const books = spaces.filter((item) => item.kind === 'book' && item.displayed);
  expect(books.some((item) => item.id === id)).toBeTruthy();
  await page.evaluate(() => window.dispatchEvent(new Event('wildstring:libraries-updated')));
  await section(page, '书架');
  if (books.length > 1) {
    const filter = page.getByRole('combobox', { name: '筛选书库' });
    await chooseOption(filter, id);
    await expect(filter).toHaveAttribute('data-value', id);
  }
}

export async function newTestShelf(page: Page) {
  const response = await page.request.post('/api/v1/book-libraries', {
    headers: { 'X-Wildstring-Client': 'web' },
    data: { name: '书目测试 ' + crypto.randomUUID() },
  });
  expect(response.status()).toBe(201);
  return (await response.json()).id as string;
}

/** Compare only sibling controls in the same physical row. Wrapped groups can start a new line. */
export async function assertLayoutInvariants(page: Page) {
  const issues = await page.evaluate(async () => {
    await document.fonts.ready;
    const errors = new Set<string>();
    const rect = (node: Element) => node.getBoundingClientRect();
    const visible = (query: string) =>
      [...document.querySelectorAll<HTMLElement>(query)].filter(
        (el) => !!el.offsetWidth && !!el.offsetHeight,
      );
    const label = (el: HTMLElement) =>
      el.getAttribute('aria-label') || el.innerText.slice(0, 32) || el.className;
    const rows = visible('[data-control-row]');
    const controls = visible(
      '[data-control], [data-control-row] > button:not(.icon-button,.play-button,.transport-button), [data-control-row] > input:is([type=text],[type=search],:not([type]))',
    );
    const popups = visible(
      '[role=menu],[role=listbox],[role=tooltip],.ws-action-popover:popover-open',
    );
    if (document.documentElement.scrollWidth > innerWidth) errors.add('页面横向溢出');
    for (const row of rows) {
      const group = controls.filter((c) => c.closest('[data-control-row]') === row);
      for (const [index, c] of group.entries()) {
        const box = rect(c);
        const prev = group[index - 1];
        if (!prev) continue;
        const last = rect(prev);
        if (box.top >= last.bottom || box.bottom <= last.top) continue;
        const pair = label(prev) + ' / ' + label(c);
        if (Math.abs(last.height - box.height) > 1) errors.add(pair + ' 高度不一致');
        if (Math.abs(last.top + last.height / 2 - box.top - box.height / 2) > 1)
          errors.add(pair + ' 中线不一致');
        if (getComputedStyle(c).fontSize !== getComputedStyle(prev).fontSize)
          errors.add(pair + ' 字号不一致');
        if (Math.min(last.right, box.right) - Math.max(last.left, box.left) > 1)
          errors.add(pair + ' 相互遮挡');
      }
    }
    for (const b of visible('button[data-control], [data-control-row] button, .ws-tab')) {
      const text = b.querySelector('.ws-button-label') ?? b;
      const range = document.createRange();
      const walker = document.createTreeWalker(text, NodeFilter.SHOW_TEXT);
      while (walker.nextNode()) {
        if (!walker.currentNode.textContent?.trim()) continue;
        range.selectNodeContents(walker.currentNode);
        const fragments = Array.from(range.getClientRects());
        if (fragments.some((r) => r.top >= fragments[0].bottom))
          errors.add(label(b) + ' 文字意外换行');
      }
    }
    for (const menu of popups) {
      const r = rect(menu);
      if (Math.min(r.left, r.top, innerWidth - r.right, innerHeight - r.bottom) < -1)
        errors.add(label(menu) + ' 菜单越界');
      const trigger =
        menu.id &&
        document.querySelector(
          '[aria-controls="' +
            CSS.escape(menu.id) +
            '"],[popovertarget="' +
            CSS.escape(menu.id) +
            '"],[aria-describedby~="' +
            CSS.escape(menu.id) +
            '"]',
        );
      if (trigger) {
        const a = rect(trigger);
        if (Math.max(a.left - r.right, r.left - a.right, a.top - r.bottom, r.top - a.bottom) > 12)
          errors.add(label(menu) + ' 远离触发点');
      }
    }
    const watch = [...controls, ...popups, ...visible('.ws-indicator,dialog[open]')];
    const positions = () =>
      watch.flatMap((n) => {
        const b = rect(n);
        return [b.left, b.top, b.right, b.bottom];
      });
    const atRest = positions();
    for (let i = 0; i < 5; i++) {
      await new Promise(requestAnimationFrame);
      positions().forEach((v, j) => {
        if (Math.abs(v - atRest[j]) > 0.5)
          errors.add(label(watch[Math.floor(j / 4)]) + ' 落位后仍有位移');
      });
    }
    return [...errors];
  });
  expect(issues).toEqual([]);
}

export async function waitForEntrance(target: Locator) {
  await expect(target).toBeVisible();
  await target.evaluate(async (node) => {
    // Floating positioning and CSS entry styles are published on adjacent frames.
    await new Promise(requestAnimationFrame);
    await new Promise(requestAnimationFrame);
    await Promise.allSettled(node.getAnimations().map((a) => a.finished));
  });
}

export async function answerConfirmation(page: Page, choice: '确认' | '取消') {
  const prompt = page.getByRole('dialog', { name: '确认操作', exact: true });
  const message = await prompt.getByRole('paragraph').innerText();
  await prompt.getByRole('button', { name: choice, exact: true }).click();
  await expect(prompt).toBeHidden();
  return message;
}

export async function confirmWithKeyboard(button: Locator) {
  await expect(button).toBeEnabled();
  await button.press('Enter');
  await expect(button).toHaveAttribute('data-armed', 'true');
  await button.press('Enter');
}
