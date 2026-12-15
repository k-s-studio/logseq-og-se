import { expect } from '@playwright/test'
import { test } from './fixtures'
import { createRandomPage } from './utils'

test('a link preview only opens once the pointer is moved onto the link', async ({ page }) => {
  const preview = page.locator('.hover-bridge-theme')

  await createRandomPage(page)
  await page.keyboard.type('#foo bar')
  await page.keyboard.press('Escape')

  const block = page.locator('.page-blocks-inner .ls-block >> nth=0')
  const { x, y, height } = await block.locator('a.tag').boundingBox()

  // edit the block, and rest the pointer where the link is going to appear
  const uuid = await block.getAttribute('blockid')
  await page.evaluate((uuid) => (window as any).logseq.api.edit_block(uuid, {}), uuid)
  await page.waitForSelector('textarea >> nth=0', { state: 'visible' })
  await page.mouse.move(x + 10, y + height / 2)
  await page.waitForTimeout(500)
  await page.keyboard.press('Escape')
  await expect(block.locator('a.tag')).toBeVisible()
  await page.waitForTimeout(700)
  await expect(preview).toHaveCount(0)

  await page.mouse.move(x + 12, y + height / 2)
  await expect(preview).toBeVisible()

  await page.mouse.move(x + 10, y + 300)
  await expect(preview).toHaveCount(0)
})
