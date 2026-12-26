import { expect } from '@playwright/test'
import { Page } from 'playwright'
import { test } from './fixtures'
import { createRandomPage } from './utils'

/***
 * Test the separator between the main content and the right sidebar
 ***/

const SIDEBAR = '#right-sidebar'
const RESIZER = '#right-sidebar > .resizer'
const WIDTH_KEY = 'ls-right-sidebar-width'

// The last pixel of the grab area, which extends 8px to the right of the visible line
const GRAB_OFFSET = 7

let savedWidth: string | null = null

async function rectOf(page: Page, selector: string) {
  return await page.locator(selector).evaluate(el => {
    const { left, right, top, width, height } = el.getBoundingClientRect()
    return { left, right, top, width, height }
  })
}

// Whether the topmost element at the given point is the separator
async function hitsResizer(page: Page, x: number, y: number): Promise<boolean> {
  return await page.evaluate(([x, y]) => {
    return !!document.elementFromPoint(x, y)?.closest('#right-sidebar > .resizer')
  }, [x, y])
}

// The width is animated, wait until it's settled
async function waitForStableWidth(page: Page): Promise<number> {
  let last = -1
  await expect.poll(async () => {
    const { width } = await rectOf(page, SIDEBAR)
    const stable = width === last
    last = width
    return stable
  }, { intervals: [100] }).toBe(true)
  return last
}

async function openRightSidebar(page: Page) {
  if (!/\bopen\b/.test(await page.locator(SIDEBAR).getAttribute('class') || '')) {
    await page.click('button.toggle-right-sidebar', { delay: 100 })
  }
  await expect(page.locator(SIDEBAR)).toHaveClass(/\bopen\b/)
  await waitForStableWidth(page)
}

async function closeRightSidebar(page: Page) {
  if (/\bopen\b/.test(await page.locator(SIDEBAR).getAttribute('class') || '')) {
    await page.click('button.toggle-right-sidebar', { delay: 100 })
  }
  await expect(page.locator(SIDEBAR)).toHaveClass(/\bclosed\b/)
  await waitForStableWidth(page)
}

// A point on the grab area, vertically centered to stay away from the topbar
async function grabPoint(page: Page, offset = GRAB_OFFSET) {
  const line = await rectOf(page, RESIZER)
  return { x: line.right + offset, y: line.top + line.height / 2 }
}

async function dragBy(page: Page, from: { x: number, y: number }, dx: number) {
  await page.mouse.move(from.x, from.y)
  await page.mouse.down()
  await page.mouse.move(from.x + dx, from.y, { steps: 5 })
  await page.mouse.up()
  await expect(page.locator('html')).not.toHaveClass(/is-resizing-buf/)
}

test.beforeEach(async ({ page }) => {
  savedWidth = await page.evaluate(key => localStorage.getItem(key), WIDTH_KEY)
  await openRightSidebar(page)
})

// All specs share the same window: put the sidebar back to its width, and close it
test.afterEach(async ({ page }) => {
  await page.mouse.up()
  await closeRightSidebar(page)
  // the width is read from the storage when the sidebar opens
  await page.evaluate(([key, width]) => localStorage.setItem(key, width),
    [WIDTH_KEY, savedWidth ?? '"40%"'])
  await openRightSidebar(page)
  await closeRightSidebar(page)
  if (savedWidth === null) {
    await page.evaluate(key => localStorage.removeItem(key), WIDTH_KEY)
  }
})

test('grab area extends into the sidebar while the visible line stays thin', async ({ page }) => {
  const line = await rectOf(page, RESIZER)
  const y = line.top + line.height / 2
  expect(line.width).toBe(3)

  // on the line, and to the right of it
  expect(await hitsResizer(page, line.left + 1, y)).toBe(true)
  expect(await hitsResizer(page, line.right + GRAB_OFFSET, y)).toBe(true)

  // must not cover the content of the sidebar
  const item = await rectOf(page, `${SIDEBAR} .sidebar-item >> nth=0`)
  expect(await hitsResizer(page, item.left, y)).toBe(false)
  expect(await hitsResizer(page, item.left, item.top + item.height / 2)).toBe(false)
  // nor the buttons on the topbar, which start right next to the line
  const button = await rectOf(page, `${SIDEBAR} .cp__right-sidebar-settings-btn >> nth=0`)
  expect(await hitsResizer(page, button.left + 1, button.top + button.height / 2)).toBe(false)
})

test('grab area does not cover the scrollbar of the main content', async ({ page }) => {
  await createRandomPage(page)
  await page.keyboard.press('Escape')
  // make sure there's something to scroll
  await page.evaluate(() => {
    const spacer = document.createElement('div')
    spacer.id = 'e2e-spacer'
    spacer.style.cssText = 'flex: none; width: 1px; height: 5000px'
    document.getElementById('main-content-container')!.append(spacer)
  })
  try {
    const main = await page.locator('#main-content-container').evaluate((el: HTMLElement) => ({
      right: el.getBoundingClientRect().right,
      scrollbar: el.offsetWidth - el.clientWidth,
      scrollable: el.scrollHeight > el.clientHeight,
    }))
    const sidebar = await rectOf(page, SIDEBAR)
    const { y } = await grabPoint(page)
    expect(main.scrollable).toBe(true)
    expect(main.scrollbar).toBeGreaterThan(0)
    expect(main.right).toBeLessThanOrEqual(sidebar.left + 0.5)

    for (let x = main.right - main.scrollbar; x < main.right; x++) {
      const hit = await page.evaluate(([x, y]) => document.elementFromPoint(x, y)?.id, [x, y])
      expect(hit, `${main.right - x}px from the right edge`).toBe('main-content-container')
    }
  } finally {
    await page.evaluate(() => document.getElementById('e2e-spacer')?.remove())
  }
})

test('drag from the extended grab area resizes the sidebar', async ({ page }) => {
  const { width } = await rectOf(page, SIDEBAR)

  await dragBy(page, await grabPoint(page), -100)
  const wider = await waitForStableWidth(page)
  expect(Math.abs(wider - (width + 100))).toBeLessThanOrEqual(1.5)

  await dragBy(page, await grabPoint(page), 60)
  const narrower = await waitForStableWidth(page)
  expect(Math.abs(narrower - (wider - 60))).toBeLessThanOrEqual(1.5)
})

for (const offset of [-2, GRAB_OFFSET]) {
  test(`small drag does not jump, grabbed ${offset}px from the line`, async ({ page }) => {
    const { width } = await rectOf(page, SIDEBAR)

    await dragBy(page, await grabPoint(page, offset), -3)
    const dragged = await waitForStableWidth(page)
    expect(Math.abs(dragged - (width + 3))).toBeLessThanOrEqual(1.5)
  })
}

test('drag far to the right closes the sidebar, dragging back reopens it', async ({ page }) => {
  const { x, y } = await grabPoint(page, -2)
  const windowWidth = await page.evaluate(() => document.documentElement.clientWidth)

  await page.mouse.move(x, y)
  await page.mouse.down()
  await page.mouse.move(windowWidth - 20, y, { steps: 10 })
  await expect(page.locator(SIDEBAR)).toHaveClass(/\bclosed\b/)

  await page.mouse.move(x, y, { steps: 10 })
  await expect(page.locator(SIDEBAR)).toHaveClass(/\bopen\b/)
  await page.mouse.up()
})

test('arrow keys resize the sidebar', async ({ page }) => {
  const { width } = await rectOf(page, SIDEBAR)

  await page.locator(RESIZER).focus()
  await page.keyboard.press('ArrowLeft')
  const resized = await waitForStableWidth(page)
  expect(Math.abs(resized - (width + 5))).toBeLessThanOrEqual(1.5)
  await page.locator(RESIZER).blur()
})

test('closed sidebar has no grab area', async ({ page }) => {
  await closeRightSidebar(page)

  const line = await rectOf(page, RESIZER)
  const state = await page.evaluate(selector => {
    const { scrollWidth } = document.documentElement
    return {
      scrollWidth,
      grabArea: getComputedStyle(document.querySelector(selector)!, '::after').content,
    }
  }, RESIZER)
  expect(state.grabArea).toBe('none')
  // nothing sticks out of the window further than the line itself
  expect(state.scrollWidth).toBeLessThanOrEqual(Math.ceil(line.right))
})
