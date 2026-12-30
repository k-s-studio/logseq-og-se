import { expect } from '@playwright/test'
import { ElectronApplication, Page } from 'playwright'
import { test } from './fixtures'
import { createRandomPage, openLeftSidebar } from './utils'

/***
 * Test the lists of the left sidebar, which scroll under their sticky headers
 ***/

const CONTAINER = '#left-sidebar .nav-contents-container'
const FAVORITES = `${CONTAINER} .nav-content-item.favorites`
const RECENT = `${CONTAINER} .nav-content-item.recent`

// Where the text of a stuck header ends, from the top of the container
const HEADER_TEXT_END = 20

async function resizeWindow(app: ElectronApplication, page: Page, width: number, height: number) {
  await app.evaluate(({ BrowserWindow }, [width, height]) => {
    BrowserWindow.getAllWindows()[0].setSize(width, height)
  }, [width, height])
  await expect.poll(() => page.evaluate(() => [window.innerWidth, window.innerHeight])).toEqual([width, height])
}

// Scrolls until `under` px of the list of a section are above the line where the text of its stuck
// header ends. Without a section, scrolls to the top.
async function scrollList(page: Page, section?: string, under = 0) {
  await page.evaluate(async ([container, section, under, textEnd]) => {
    const nextFrame = () => new Promise(resolve => requestAnimationFrame(resolve))
    const el = document.querySelector(container as string)!
    let top = 0
    if (section) {
      const line = el.getBoundingClientRect().top + el.clientTop + (textEnd as number)
      const list = document.querySelector(`${section} .bd`)!.getBoundingClientRect()
      top = el.scrollTop + list.top - line + (under as number)
    }
    el.scrollTo({ top, behavior: 'instant' as ScrollBehavior })
    // The progress of a scroll-driven animation is updated when a frame is drawn. Two more, as
    // the container gets a border when it's scrolled, which moves its content.
    for (let i = 0; i < 4; i++) await nextFrame()
  }, [CONTAINER, section || '', under, HEADER_TEXT_END])
}

// `value` is the raw custom property, `faded` the same in px, and `under` the measured part of the
// list above the line where the text of the header ends
async function listState(page: Page, section: string) {
  return await page.evaluate(([container, section, textEnd]) => {
    const el = document.querySelector(container as string)!
    const bd = document.querySelector(`${section} .bd`)!
    const header = document.querySelector(`${section} .header`)!
    const list = bd.getBoundingClientRect()
    const top = el.getBoundingClientRect().top + el.clientTop
    const under = Math.min(Math.max(top + (textEnd as number) - list.top, 0), list.height)

    // It's a percentage of the height of the list: let the browser resolve it
    const value = getComputedStyle(bd).getPropertyValue('--ls-nav-scrolled-under').trim()
    const probe = document.createElement('div')
    probe.style.cssText = `position: fixed; visibility: hidden; height: ${list.height}px`
    probe.append(document.createElement('div'))
    ;(probe.firstChild as HTMLElement).style.height = value
    document.body.append(probe)
    const faded = (probe.firstChild as HTMLElement).getBoundingClientRect().height
    probe.remove()

    return {
      value, faded, under,
      height: list.height,
      mask: getComputedStyle(bd).maskImage,
      stuck: header.getBoundingClientRect().bottom > list.top + 1,
    }
  }, [CONTAINER, section, HEADER_TEXT_END])
}

let savedSize: number[] = []
let favorites: string[] = []

async function toggleFavorite(page: Page, text: string) {
  await page.click('.ui__dropdown-trigger .toolbar-dots-btn')
  await page.locator(`text=${text}`).click()
}

test.beforeEach(async ({ page, app }) => {
  await openLeftSidebar(page)
  savedSize = await page.evaluate(() => [window.innerWidth, window.innerHeight])
  favorites = []
  // these are the recent pages as well
  for (let i = 0; i < 4; i++) {
    const name = await createRandomPage(page)
    await toggleFavorite(page, 'Add to Favorites')
    await expect(page.locator(`${FAVORITES} .favorite-item a`, { hasText: name })).toHaveCount(1)
    favorites.push(name)
  }
  for (let i = 0; i < 4; i++) {
    await createRandomPage(page)
  }
  await page.keyboard.press('Escape')
  await resizeWindow(app, page, savedSize[0], 500)
})

// All specs of a shard share the same window: put everything back
test.afterEach(async ({ page, app }) => {
  await resizeWindow(app, page, savedSize[0], savedSize[1])
  await scrollList(page)
  for (const name of favorites) {
    const item = page.locator(`${FAVORITES} .favorite-item a`, { hasText: name })
    await item.click()
    await expect(page.locator('.page-title .title')).toHaveText(name)
    await toggleFavorite(page, 'Unfavorite page')
    await expect(item).toHaveCount(0)
  }
})

test('items fade out before they get to the text of the sticky header', async ({ page }) => {
  // not scrolled: nothing is faded
  await scrollList(page)
  for (const section of [FAVORITES, RECENT]) {
    const state = await listState(page, section)
    expect(state.mask, section).toContain('linear-gradient')
    expect(parseFloat(state.value), section).toBe(0)
    expect(state.faded, section).toBe(0)
    expect(state.under, section).toBe(0)
  }

  for (const section of [FAVORITES, RECENT]) {
    for (const under of [5, 30, 60]) {
      await scrollList(page, section, under)
      const state = await listState(page, section)
      const message = `${section} ${JSON.stringify(state)}`
      expect(state.stuck, message).toBe(true)
      // the scroll offset is limited by the length of the lists: make sure it got there
      expect(Math.abs(state.under - under), message).toBeLessThanOrEqual(2)
      expect(parseFloat(state.value), message).toBeGreaterThan(0)
      expect(Math.abs(state.faded - state.under), message).toBeLessThanOrEqual(1)
    }
  }

  // scrolled past: the whole list is faded, and the next one isn't affected
  await scrollList(page, RECENT, 0)
  const passed = await listState(page, FAVORITES)
  expect(passed.under).toBe(passed.height)
  expect(Math.abs(passed.faded - passed.height)).toBeLessThanOrEqual(1)

  // and back
  await scrollList(page)
  expect((await listState(page, FAVORITES)).faded).toBe(0)
})

test('headers and items stay clickable when the lists are scrolled', async ({ page }) => {
  for (const [section, item] of [[FAVORITES, '.favorite-item'], [RECENT, '.recent-item']]) {
    await scrollList(page, section, 30)
    expect((await listState(page, section)).stuck).toBe(true)

    // a click on the stuck header, on its text
    await page.locator(`${section} .header strong`).click()
    await expect(page.locator(section)).not.toHaveClass(/\bis-expand\b/)
    await expect(page.locator(`${section} .bd`)).toBeHidden()
    await page.locator(`${section} .header`).click()
    await expect(page.locator(section)).toHaveClass(/\bis-expand\b/)
    await expect(page.locator(`${section} .bd`)).toBeVisible()

    // the third item is below the header
    await scrollList(page, section, 30)
    const link = page.locator(`${section} ${item} a`).nth(2)
    const name = (await link.innerText()).trim()
    await expect(page.locator('.page-title .title')).not.toHaveText(name)
    const box = (await link.boundingBox())!
    await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2)
    await expect(page.locator('.page-title .title')).toHaveText(name)
  }
})
