import { expect } from '@playwright/test';
import {
  test,
  assertLayoutInvariants,
  login,
  section,
  readingModel,
  newTestShelf,
  personalCategory,
  leaveSettings,
  manageTab,
} from './helpers';

test('合成库逐页检查可见工具栏与页面边界', async ({ page }, info) => {
  await login(page);
  const library = await newTestShelf(page);
  await newTestShelf(page);
  const uploaded = await page.request.post('/api/v1/books', {
    headers: { 'X-Wildstring-Client': 'web' },
    multipart: {
      library_id: library,
      file: {
        name: '海边来信.txt',
        mimeType: 'text/plain',
        buffer: Buffer.from('第一章\n沿海。\n第二章\n晚风。'),
      },
    },
  });
  expect(uploaded.ok()).toBeTruthy();
  const cleanModel = await readingModel(page);
  async function review(name: string) {
    await test.step(name, async () => {
      await expect(page.locator('.app-shell')).toBeVisible();
      await expect(
        page.locator('main [role=status]:visible').filter({ hasText: /^正在(加载|打开|读取)/ }),
      ).toHaveCount(0);
      await expect(
        page.locator(
          '.bookshelf-loading:visible,.podcasts-loading:visible,.assistant-page[aria-busy=true]:visible',
        ),
      ).toHaveCount(0);
      for (const width of [1440, 930]) {
        await page.setViewportSize({ width, height: 850 });
        for (const theme of ['light', 'dark'] as const) {
          await page.emulateMedia({ colorScheme: theme });
          await expect(page.locator('html')).toHaveAttribute('data-theme', theme);
          await page.screenshot({
            path: info.outputPath(name + '-' + width + '-' + theme + '.png'),
            animations: 'disabled',
          });
          await assertLayoutInvariants(page);
        }
      }
    });
  }
  try {
    for (const name of [
      '书架',
      '播客',
      '推荐',
      '全部歌曲',
      '专辑',
      '艺人',
      '歌单',
      '我喜欢',
      '收听记录',
      '离线音乐',
      '助手',
      '整理',
      '个人设置',
    ]) {
      await section(page, name);
      await review(name);
    }
    for (const id of ['appearance', 'playback', 'downloads', 'assistant', 'display', 'about']) {
      await personalCategory(page, id);
      await review(id);
    }
    await leaveSettings(page);
    for (const name of [
      '概览',
      '歌曲信息',
      '导入与整理',
      '存储与曲库',
      '当前音乐库设置',
      '节目管理',
      '目录搜索',
      '下载管理',
      '书目',
      '元数据来源',
      'AI 服务',
      '用户',
      '存储与成员',
      '任务记录',
      '转码与缓存',
      '算力节点',
    ]) {
      await manageTab(page, name);
      await review(name);
    }
  } finally {
    await cleanModel();
  }
});
