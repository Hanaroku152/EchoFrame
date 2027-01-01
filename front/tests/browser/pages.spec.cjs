const { test, expect } = require('@playwright/test')

// #51 and #52: only these three routes currently inherit the 1090px desktop minimum.
const known = { 360: 730, 390: 700, 768: 322 }
const pages = [
  ['首页', '/', page => page.locator('a.channel-link').first()],
  ['播放', '/video/1001', page => page.getByRole('heading', { name: '山湖之间，风掠过水面' }), known],
  ['搜索有结果', '/search/video?keyword=山湖', page => page.getByRole('link', { name: '山湖之间，风掠过水面' }).first(), known],
  ['搜索空结果', '/search/video?keyword=AI', page => page.getByText('暂无视频'), known],
  ['助手', '/agent', page => page.getByText('查询视频弹幕').first()],
  ['Trace Studio', '/trace?traceId=c8f1bf3f81a1b449c0f9b525c43e2c32', page => page.getByText('运行信息', { exact: true })]
]

test.beforeEach(async ({ page, baseURL }) => {
  await page.route('**/*', route => route.request().url().startsWith(baseURL)
    ? route.continue() : route.abort())
})

test.afterEach(async ({ page }) => {
  expect((await page.pageErrors()).map(error => error.message)).toEqual([])
})

for (const [name, route, ready, limits = {}] of pages) {
  for (const width of [360, 390, 768, 1280, 1440]) {
    test(`${name} · ${width}px`, async ({ page }, info) => {
      await page.setViewportSize({ width, height: width < 500 ? 844 : 900 })
      await page.goto('#' + route)
      await expect(ready(page)).toBeVisible()
      await page.evaluate(async () => { await document.fonts.ready })
      const overflow = await page.evaluate(() => document.documentElement.scrollWidth - innerWidth)
      const limit = limits[width] || 0
      if (overflow > 0) info.annotations.push({ type: '横向溢出', description: `${overflow}px，基线 ${limit}px` })
      expect(overflow).toBeLessThanOrEqual(limit)
    })
  }
}

test('键盘从助手进入运行追踪并返回', async ({ page }) => {
  await page.goto('#/agent')
  for (const name of [/运行追踪/, /返回助手/]) {
    const link = page.getByRole('link', { name })
    await expect(link).toBeVisible()
    for (let i = 0; i < 30 && !await link.evaluate(el => el === document.activeElement); i++) {
      await page.keyboard.press('Tab')
    }
    await expect(link).toBeFocused()
    await page.keyboard.press('Enter')
  }
  await expect(page).toHaveURL(/#\/agent$/)
  await expect(page.getByText('查询视频弹幕').first()).toBeVisible()
})
