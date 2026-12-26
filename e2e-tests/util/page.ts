import { Page } from '@playwright/test'

export async function activateNewPage(page: Page) {
  await page.click('.ls-block >> nth=0')
  await page.waitForTimeout(500)
}

export async function renamePage(page: Page, new_name: string) {
  await page.click('.ls-page-title .page-title')
  await page.waitForSelector('input[type="text"]')
  await page.fill('input[type="text"]', '')
  await page.type('.title input', new_name)
  await page.keyboard.press('Enter')
}

// Sets a property from the menu above the page title. The menu is left when done.
export async function setPageProperty(page: Page, key: string, value: string) {
  await page.hover('.ls-page-title')
  await page.click('.ls-set-page-property')
  await fillPagePropertyMenu(page, key, value)
}

// Picks a property in the list the open menu shows, and sets it. The menu is left when done.
export async function fillPagePropertyMenu(page: Page, key: string, value: string) {
  const input = page.locator('.ls-page-property-menu input[type="text"]')
  await input.fill(key)
  await input.press('Enter')
  await page.waitForSelector(`.ls-page-property-menu a[data-property="${key}"]`)
  await input.fill(value)
  await input.press('Enter')
  await page.waitForTimeout(200)
  await page.keyboard.press('Escape')
  await page.waitForSelector('.ls-page-property-menu', { state: 'detached' })
}
