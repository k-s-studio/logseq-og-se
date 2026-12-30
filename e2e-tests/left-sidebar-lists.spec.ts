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

const SECTIONS = [[FAVORITES, '.favorite-item'], [RECENT, '.recent-item']]

// The text and icon of an item fade out while its top gets from the first to the second of these
// distances from the top of the container
const FADE_START = 34
const FADE_END = 4

async function resizeWindow(app: ElectronApplication, page: Page, width: number, height: number) {
  await app.evaluate(({ BrowserWindow }, [width, height]) => {
    BrowserWindow.getAllWindows()[0].setSize(width, height)
  }, [width, height])
  await expect.poll(() => page.evaluate(() => [window.innerWidth, window.innerHeight])).toEqual([width, height])
}

// Scrolls until the top of an item is `top` px below the top of the container (inside its border).
// Without an item, scrolls to the top.
async function scrollList(page: Page, item?: string, index = 0, top = 0) {
  await page.evaluate(async ([container, item, index, top]) => {
    const nextFrame = () => new Promise(resolve => requestAnimationFrame(resolve))
    const el = document.querySelector(container as string)!
    const scroll = async () => {
      let to = 0
      if (item) {
        const li = document.querySelectorAll(item as string)[index as number]
        to = el.scrollTop + li.getBoundingClientRect().top
          - el.getBoundingClientRect().top - el.clientTop - (top as number)
      }
      el.scrollTo({ top: to, behavior: 'instant' as ScrollBehavior })
      // The progress of a scroll-driven animation is updated when a frame is drawn
      for (let i = 0; i < 3; i++) await nextFrame()
    }
    await scroll()
    // the container gets a border when it's scrolled, which may change its size
    await scroll()
  }, [CONTAINER, item || '', index, top])
}

interface ItemState { top: number, title: number, icon: number, link: number, linkAnimations: number }

async function itemStates(page: Page, items: string): Promise<ItemState[]> {
  return await page.evaluate(([container, items]) => {
    const el = document.querySelector(container)!
    const start = el.getBoundingClientRect().top + el.clientTop
    const opacity = (el: Element) => parseFloat(getComputedStyle(el).opacity)
    return [...document.querySelectorAll(items)].map(li => {
      const link = li.querySelector('a')!
      return {
        top: li.getBoundingClientRect().top - start,
        title: opacity(li.querySelector('.page-title')!),
        icon: opacity(li.querySelector('.page-icon')!),
        link: opacity(link),
        // hovering starts transitions, which are fine
        linkAnimations: link.getAnimations().filter(a => a instanceof CSSAnimation).length,
      }
    })
  }, [CONTAINER, items])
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

test('text and icon of the items fade out on the way to the sticky header', async ({ page }) => {
  // not scrolled: nothing is faded
  await page.mouse.move(savedSize[0] / 2, 5)
  await scrollList(page)
  for (const [section, item] of SECTIONS) {
    const states = await itemStates(page, `${section} ${item}`)
    expect(states.length).toBeGreaterThanOrEqual(4)
    for (const state of states) {
      expect(state, section).toMatchObject({ title: 1, icon: 1 })
    }
  }

  for (const [section, item] of SECTIONS) {
    const items = `${section} ${item}`
    for (const top of [28, 19, 10]) {
      await scrollList(page, items, 1, top)
      const states = await itemStates(page, items)
      const message = `${section} ${JSON.stringify(states)}`
      // the scroll offset is limited by the length of the lists: make sure it got there
      expect(Math.abs(states[1].top - top), message).toBeLessThanOrEqual(1)

      for (const state of states) {
        const expected = Math.min(Math.max((state.top - FADE_END) / (FADE_START - FADE_END), 0), 1)
        expect(Math.abs(state.title - expected), message).toBeLessThanOrEqual(0.04)
        expect(Math.abs(state.icon - expected), message).toBeLessThanOrEqual(0.04)
        // only the text and the icon are animated
        expect(state.linkAnimations, message).toBe(0)
        expect(state.link, message).toBe(states[3].link)
      }
      // behind the header, in the middle of the fade, and still opaque
      expect(states[0], message).toMatchObject({ title: 0, icon: 0 })
      expect(states[1].title, message).toBeGreaterThan(0.1)
      expect(states[1].title, message).toBeLessThan(0.9)
      expect(states[3], message).toMatchObject({ title: 1, icon: 1 })
    }
  }

  // and back
  await scrollList(page)
  for (const [section, item] of SECTIONS) {
    for (const state of await itemStates(page, `${section} ${item}`)) {
      expect(state, section).toMatchObject({ title: 1, icon: 1 })
    }
  }
})

test('hover background of a fading item is the same as of an opaque one', async ({ page }) => {
  // the background and opacity of the link, once their transitions are done
  const hovered = async (items: string, index: number) => {
    const link = page.locator(`${items} a`).nth(index)
    const box = (await link.boundingBox())!
    // the upper part of a fading item is behind the header
    await page.mouse.move(box.x + box.width / 2, box.y + box.height - 3)
    return await link.evaluate(async el => {
      const nextFrame = () => new Promise(resolve => requestAnimationFrame(resolve))
      for (let i = 0; i < 2; i++) await nextFrame()
      await Promise.all(el.getAnimations().map(a => a.finished))
      const { backgroundColor, opacity } = getComputedStyle(el)
      return { hover: el.matches(':hover'), backgroundColor, opacity }
    })
  }

  for (const [section, item] of SECTIONS) {
    const items = `${section} ${item}`
    await scrollList(page, items, 1, 19)
    const opaque = await hovered(items, 3)
    expect(opaque).toMatchObject({ hover: true, opacity: '1' })
    expect(opaque.backgroundColor).not.toBe('rgba(0, 0, 0, 0)')

    expect(await hovered(items, 1), section).toEqual(opaque)
    const { title, icon } = (await itemStates(page, items))[1]
    expect(title, section).toBeLessThan(0.9)
    expect(icon, section).toBeLessThan(0.9)
  }
})

test('headers and items stay clickable when the lists are scrolled', async ({ page }) => {
  for (const [section, item] of SECTIONS) {
    const items = `${section} ${item}`
    // the first item is behind the header
    await scrollList(page, items, 1, 19)
    expect((await itemStates(page, items))[0].title).toBe(0)

    // a click on the stuck header, on its text
    await page.locator(`${section} .header strong`).click()
    await expect(page.locator(section)).not.toHaveClass(/\bis-expand\b/)
    await expect(page.locator(`${section} .bd`)).toBeHidden()
    await page.locator(`${section} .header`).click()
    await expect(page.locator(section)).toHaveClass(/\bis-expand\b/)
    await expect(page.locator(`${section} .bd`)).toBeVisible()

    // the third item is below the header
    await scrollList(page, items, 1, 19)
    const link = page.locator(`${items} a`).nth(2)
    const name = (await link.innerText()).trim()
    await expect(page.locator('.page-title .title')).not.toHaveText(name)
    const box = (await link.boundingBox())!
    await page.mouse.click(box.x + box.width / 2, box.y + box.height / 2)
    await expect(page.locator('.page-title .title')).toHaveText(name)
  }
})
