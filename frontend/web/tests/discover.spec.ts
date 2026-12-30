import { expect } from '@playwright/test';
import { login, section, test } from './helpers';

test('每日推荐生成中保留内容，返回和再次刷新均可恢复', async ({ page }) => {
  await login(page);
  const conflict = {
    status: 409,
    json: { detail: { code: 'recommendation_generation_in_progress' } },
  };
  const daily = '**/api/v1/recommendations/daily';
  await page.route(daily + '/refresh', (route) => route.fulfill(conflict), { times: 1 });
  await section(page, '主页');
  const play = page.getByRole('button', { name: '播放推荐', exact: true });
  const refresh = page.getByRole('button', { name: '换一批', exact: true });
  await expect(play).toBeEnabled();
  await refresh.click();
  await expect(page.getByText('每日推荐正在生成，请稍后刷新。')).toBeVisible();
  await expect(play).toBeEnabled();
  await section(page, '歌曲');
  await page.route(daily, (route) => route.fulfill(conflict), { times: 1 });
  await section(page, '主页');
  await expect(play).toBeDisabled();
  await expect(page.getByRole('region', { name: '主页' }).getByRole('alert')).toHaveCount(0);
  await refresh.click();
  await expect(play).toBeEnabled();
  await expect(page.getByText('每日推荐正在生成，请稍后刷新。')).toBeHidden();
});
