import { expect, test, type Locator, type Page } from '@playwright/test';
import { answerConfirmation, login, section, waitForEntrance } from './helpers';

async function checkFixedActions(dialog: Locator, primary: Locator) {
  await waitForEntrance(dialog);
  const body = dialog.locator('.scroll-dialog-body');
  const close = dialog.locator('.dialog-close');
  const before = await close.boundingBox();
  const actionBefore = await primary.boundingBox();
  expect(
    await body.evaluate((node) => {
      node.scrollTop = node.scrollHeight;
      return node.scrollTop;
    }),
  ).toBeGreaterThan(0);
  expect(await close.boundingBox()).toEqual(before);
  expect(await primary.boundingBox()).toEqual(actionBefore);
  await expect(close).toBeInViewport();
  await expect(primary).toBeInViewport();
}

async function screenshotThemes(page: Page, name: string) {
  for (const theme of ['light', 'dark']) {
    await page.evaluate(
      (value) =>
        window.dispatchEvent(new CustomEvent('wildstring:theme-changed', { detail: value })),
      theme,
    );
    await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
    await page.screenshot({ path: `../../artifacts/${name}-${theme}.png` });
  }
}

test('专辑编辑滚到末尾仍能保存和关闭，未保存时询问', async ({ page }, info) => {
  await page.setViewportSize(
    info.project.name === 'mobile' ? { width: 390, height: 844 } : { width: 1360, height: 600 },
  );
  await login(page);

  // 切换到专辑视图
  await section(page, '专辑');

  const albumCard = page.locator('.album-card').first();
  await expect(albumCard).toBeVisible();

  // 右键或通过操作按钮打开专辑卡片操作菜单
  const actionBtn = albumCard.locator('.album-card-action');
  await actionBtn.click();

  // 菜单应弹出
  const menu = page.locator('.playlist-context');
  await expect(menu).toBeVisible();
  await expect(menu).toContainText('编辑专辑与封面');

  // 点击编辑专辑与封面
  await menu.getByRole('menuitem', { name: '编辑专辑与封面' }).click();

  // 专辑编辑弹窗应弹出
  const dialog = page.getByRole('dialog', { name: '编辑专辑', exact: true });
  await expect(dialog).toBeVisible();
  await expect(dialog).toBeFocused();
  const close = dialog.locator('.dialog-close');
  await expect(close).not.toBeFocused();
  await page.emulateMedia({ colorScheme: 'light' });
  await close.hover();
  await expect(close).toHaveCSS('background-color', 'rgba(0, 0, 0, 0)');
  await expect(close.locator('svg')).toHaveCSS('opacity', '1');
  await page.keyboard.press('Tab');
  await expect(close).toBeFocused();
  await expect(close).toHaveCSS('outline-style', 'solid');
  await expect(dialog).toContainText('专辑名称 (ALBUM)');
  await expect(dialog).toContainText('专辑艺人 (ALBUMARTIST)');
  await expect(dialog).toContainText('发行日期 (DATE)');

  // 展开高级标签
  await dialog.getByRole('button', { name: '展开唱片厂牌、编号与高级标签' }).click();
  await expect(dialog).toContainText('唱片厂牌 (LABEL / ORGANIZATION)');
  await expect(dialog).toContainText('唱片编号 (CATALOGNUMBER)');
  await expect(dialog).toContainText('总碟数 (DISCTOTAL)');

  await checkFixedActions(dialog, dialog.locator('.scroll-dialog-footer .primary'));
  await screenshotThemes(page, `album-editor-fixed-${info.project.name}`);
  const title = dialog.getByRole('textbox', { name: '专辑名称 (ALBUM)', exact: true });
  await title.fill('未保存的合成专辑名称');
  await dialog.getByRole('button', { name: '关闭', exact: true }).click();
  {
    const message = await answerConfirmation(page, '取消');
    expect(message).toBe('放弃未保存的更改？');
  }
  await expect(title).toHaveValue('未保存的合成专辑名称');
  await page.keyboard.press('Escape');
  await answerConfirmation(page, '确认');
  await expect(dialog).toBeHidden();
});

test('歌曲编辑的关闭和预览操作保持可达，歌词草稿也会受保护', async ({ page }, info) => {
  await page.setViewportSize(
    info.project.name === 'mobile' ? { width: 390, height: 844 } : { width: 1360, height: 600 },
  );
  await login(page);
  await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
  await page.getByRole('button', { name: '编辑歌曲信息', exact: true }).click();
  const dialog = page.getByRole('dialog', { name: '编辑歌曲信息', exact: true });
  await expect(dialog).toBeFocused();
  await expect(dialog.locator('.dialog-close')).not.toBeFocused();
  const preview = dialog.getByRole('button', { name: '预览修改', exact: true });
  await expect(dialog.getByLabel('歌名', { exact: true })).toHaveValue('晴天测试曲');
  await expect(preview).toBeDisabled();
  await checkFixedActions(dialog, preview);
  await screenshotThemes(page, `track-editor-fixed-${info.project.name}`);
  await dialog.getByRole('button', { name: '更多操作', exact: true }).click();
  await dialog.getByRole('menuitem', { name: '查看文件属性与重排', exact: true }).click();
  const fileInfo = page.getByRole('dialog', { name: '歌曲文件与属性', exact: true });
  await expect(fileInfo.getByText('文件状态', { exact: true })).toBeVisible();
  await page.keyboard.press('Escape');
  await expect(fileInfo).toBeHidden();
  await expect(dialog).toBeVisible();
  await dialog.getByRole('button', { name: '歌词', exact: true }).click();
  const lyrics = dialog.getByLabel('歌词内容', { exact: true });
  await lyrics.fill('未保存的合成歌词');
  await page.keyboard.press('Escape');
  const prompt = page.getByRole('dialog', { name: '放弃未保存的更改？' });
  await expect(prompt.getByRole('button', { name: '继续编辑' })).toBeFocused();
  await page.keyboard.press('Enter');
  await expect(prompt).toBeHidden();
  await expect(lyrics).toHaveValue('未保存的合成歌词');
  await dialog.getByRole('button', { name: '关闭歌曲编辑', exact: true }).click();
  await prompt.getByRole('button', { name: '放弃修改' }).click();
  await expect(dialog).toBeHidden();
});

test('简洁与对照共用草稿，切换视图和返回编辑保留当前字段', async ({ page }) => {
  await login(page);
  await page.getByRole('button', { name: '歌曲操作 晴天测试曲', exact: true }).click();
  await page.getByRole('button', { name: '编辑歌曲信息', exact: true }).click();
  const editor = page.getByRole('dialog', { name: '编辑歌曲信息', exact: true });
  const action = (name: string) => editor.getByRole('button', { name, exact: true });
  const simple = action('简洁');
  const compare = action('对照');
  const title = editor.getByLabel('歌名', { exact: true });
  const body = editor.locator('.scroll-dialog-body');
  await expect(title).toHaveValue('晴天测试曲');
  await expect(simple).toHaveAttribute('aria-pressed', 'true');
  await expect(body.getByRole('textbox')).toHaveCount(7);
  await expect(body.getByRole('spinbutton')).toHaveCount(3);
  await expect(body.getByRole('textbox', { name: '版本说明', exact: true })).toBeVisible();
  await expect(body.getByRole('spinbutton', { name: '子曲号', exact: true })).toBeVisible();
  await expect(action('使用文件值 · 歌名')).toHaveCount(0);
  const draft = '录音室版';
  await title.fill(draft);
  await expect(body.getByText('文件原值 晴天测试曲')).toBeVisible();
  for (const [width, height] of [
    [1360, 900],
    [900, 720],
  ]) {
    await page.setViewportSize({ width, height });
    for (const mode of [simple, compare]) {
      await mode.click();
      await expect(mode).toHaveAttribute('aria-pressed', 'true');
      await expect(title).toHaveValue(draft);
      const geometry = await editor.evaluate((dialog) => {
        const aligned = ['.cover', 'nav', 'summary', '.song-hint', 'label'];
        if (dialog.querySelector('.song-views button[aria-pressed="true"]:first-child'))
          aligned.push('input');
        const items = aligned.map(
          (selector) => dialog.querySelector(selector)!.getBoundingClientRect().left,
        );
        const body = dialog.querySelector('.scroll-dialog-body')!;
        return {
          offset: Math.max(...items) - Math.min(...items),
          overflow: body.scrollWidth - body.clientWidth,
        };
      });
      expect(geometry).toEqual({ offset: 0, overflow: 0 });
      await screenshotThemes(
        page,
        'track-editor-' + width + '-' + (mode === simple ? 'simple' : 'compare'),
      );
    }
  }
  await expect(body.getByText('文件原值', { exact: true }).filter({ visible: true })).toBeVisible();
  await action('使用文件值 · 歌名').click();
  await expect(title).toHaveValue('晴天测试曲');
  await expect(title).toBeFocused();
  await expect(action('预览修改')).toBeDisabled();
  await body.locator('summary').filter({ hasText: '发行与标签' }).click();
  const description = editor.getByLabel('简介', { exact: true });
  await description.fill(draft);
  await compare.press('ArrowLeft');
  await expect(simple).toBeFocused();
  await expect(description).toBeInViewport();
  await expect(description).toHaveValue(draft);
  await simple.press('ArrowRight');
  await expect(compare).toBeFocused();
  await expect(description).toBeInViewport();
  const offset = await body.evaluate((node) => node.scrollTop);
  await action('预览修改').click();
  await expect(editor.getByLabel('元数据修改预览')).toContainText(draft);
  await action('返回编辑').click();
  await expect(description).toBeInViewport();
  expect(await body.evaluate((node) => node.scrollTop)).toBe(offset);
  await action('歌词').click();
  await action('歌曲信息').click();
  await expect(description).toBeInViewport();
  await expect(description).toHaveValue(draft);
  await action('取消').click();
  const confirm = page.getByRole('dialog', { name: '放弃未保存的更改？' });
  await expect(confirm.getByRole('button', { name: '继续编辑' })).toBeFocused();
  await confirm.getByRole('button', { name: '关闭', exact: true }).click();
  await expect(description).toHaveValue(draft);
  await expect(action('取消')).toBeFocused();
});
