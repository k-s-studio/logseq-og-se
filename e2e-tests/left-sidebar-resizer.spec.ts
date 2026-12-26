import { expect } from '@playwright/test'
import { ElectronApplication, Page } from 'playwright'
import { test } from './fixtures'
import { createRandomPage, openLeftSidebar } from './utils'

/***
 * Test the separator between the left sidebar and the main content
 ***/

const SIDEBAR = '#left-sidebar'
const RESIZER = '#left-sidebar > .left-sidebar-resizer'
const WIDTH_KEY = 'ls-left-sidebar-width'
const WIDTH_VAR = '--ls-left-sidebar-width'

const RIGHT_SIDEBAR = '#right-sidebar'
const RIGHT_RESIZER = '#right-sidebar > .resizer'
const RIGHT_WIDTH_KEY = 'ls-right-sidebar-width'

// The grab area extends 4px to the right of the visible line
const GRAB_WIDTH = 4

let savedWidth: string | null = null
let savedWidthVar = ''
let savedSize: number[] = []

async function rectOf(page: Page, selector: string) {
  return await page.locator(selector).first().evaluate(el => {
    const { left, right, top, width, height } = el.getBoundingClientRect()
    return { left, right, top, width, height }
  })
}

// Whether the topmost element at the given point is (inside) the given one
async function hits(page: Page, selector: string, x: number, y: number): Promise<boolean> {
  return await page.evaluate(([selector, x, y]) => {
    return !!document.elementFromPoint(x as number, y as number)?.closest(selector as string)
  }, [selector, x, y])
}

// The width is animated, wait until it's settled
async function waitForStableWidth(page: Page, selector = SIDEBAR): Promise<number> {
  let last = -1
  await expect.poll(async () => {
    const { width } = await rectOf(page, selector)
    const stable = width === last
    last = width
    return stable
  }, { intervals: [100] }).toBe(true)
  return last
}

async function closeLeftSidebar(page: Page) {
  if (/\bis-open\b/.test(await page.locator(SIDEBAR).getAttribute('class') || '')) {
    await page.click('#left-menu.button')
  }
  await expect(page.locator(SIDEBAR)).not.toHaveClass(/\bis-open\b/)
  await waitForStableWidth(page)
}

// The toggle button moves while the sidebar is animated, and a click on a moving button can get
// lost. So go by the state instead of the number of clicks, and wait for the animation.
async function toggleRightSidebar(page: Page, open: boolean) {
  const sidebar = page.locator(RIGHT_SIDEBAR)
  if (/\bopen\b/.test(await sidebar.getAttribute('class') || '') !== open) {
    await page.click('button.toggle-right-sidebar', { delay: 100 })
  }
  await expect(sidebar).toHaveClass(open ? /\bopen\b/ : /\bclosed\b/)
  await waitForStableWidth(page, RIGHT_SIDEBAR)
}

async function resizeWindow(app: ElectronApplication, page: Page, width: number, height: number) {
  await app.evaluate(({ BrowserWindow }, [width, height]) => {
    BrowserWindow.getAllWindows()[0].setSize(width, height)
  }, [width, height])
  // a resize that arrives during a drag would interrupt it
  await expect.poll(() => page.evaluate(() => [window.innerWidth, window.innerHeight])).toEqual([width, height])
  await waitForStableWidth(page)
}

// A point relative to the right edge of the line, vertically centered
async function grabPoint(page: Page, offset = GRAB_WIDTH - 1) {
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
  savedWidthVar = await page.evaluate(name =>
    document.documentElement.style.getPropertyValue(name), WIDTH_VAR)
  savedSize = await page.evaluate(() => [window.innerWidth, window.innerHeight])
  await openLeftSidebar(page)
  await waitForStableWidth(page)
})

// All specs share the same window: put everything back
test.afterEach(async ({ page, app }) => {
  await page.mouse.up()
  await resizeWindow(app, page, savedSize[0], savedSize[1])
  await page.evaluate(([key, width, name, value]) => {
    if (width === null) {
      localStorage.removeItem(key!)
    } else {
      localStorage.setItem(key!, width)
    }
    document.documentElement.style.setProperty(name!, value)
  }, [WIDTH_KEY, savedWidth, WIDTH_VAR, savedWidthVar])
  await openLeftSidebar(page)
  await waitForStableWidth(page)
})

test('grab area extends to the main content while the visible line stays thin', async ({ page }) => {
  const line = await rectOf(page, RESIZER)
  const sidebar = await rectOf(page, SIDEBAR)
  const y = line.top + line.height / 2
  expect(line.width).toBe(3)
  expect(line.right - sidebar.right).toBe(2)

  for (let x = line.left; x < line.right + GRAB_WIDTH; x++) {
    expect(await hits(page, RESIZER, x, y), `${x - line.left}px from the line`).toBe(true)
  }
  expect(await hits(page, RESIZER, line.left - 1, y)).toBe(false)
  expect(await hits(page, RESIZER, line.right + GRAB_WIDTH, y)).toBe(false)

  // the topbar stays on top of it
  const head = await rectOf(page, '#head')
  for (let x = line.left; x < line.right + GRAB_WIDTH; x++) {
    expect(await hits(page, '#head', x, head.top + head.height / 2)).toBe(true)
  }
})

test('grab area does not cover the scrollbar of the sidebar', async ({ page }) => {
  // make sure there's something to scroll
  await page.evaluate(() => {
    const spacer = document.createElement('div')
    spacer.id = 'e2e-spacer'
    spacer.style.cssText = 'flex: none; width: 1px; height: 5000px'
    document.querySelector('#left-sidebar .nav-contents-container')!.append(spacer)
  })
  try {
    const nav = await page.locator(`${SIDEBAR} .nav-contents-container`).evaluate((el: HTMLElement) => ({
      right: el.getBoundingClientRect().right,
      scrollbar: el.offsetWidth - el.clientWidth,
      scrollable: el.scrollHeight > el.clientHeight,
    }))
    const { y } = await grabPoint(page)
    expect(nav.scrollable).toBe(true)
    expect(nav.scrollbar).toBeGreaterThan(0)

    for (let x = nav.right - nav.scrollbar; x < nav.right; x++) {
      expect(await hits(page, '.nav-contents-container', x, y), `${nav.right - x}px from the right edge`).toBe(true)
    }
  } finally {
    await page.evaluate(() => document.getElementById('e2e-spacer')?.remove())
  }
})

test('grab area does not cover the icon of the fold arrows in a narrow window', async ({ page, app }) => {
  await createRandomPage(page)
  await page.keyboard.press('Escape')
  await resizeWindow(app, page, 700, 700)

  // the leftmost thing to click on a page is the fold arrow of the references
  await page.locator('.foldable-title .block-control').first().scrollIntoViewIfNeeded()
  const result = await page.evaluate(([resizer, grabWidth]) => {
    // The closed right sidebar sticks out of the window by a few pixels, and the specs before may
    // have scrolled there, which moves the main content below the left sidebar. Scrolling is smooth
    // by default: go back instantly, and measure before anything else scrolls.
    document.documentElement.scrollTo({ left: 0, behavior: 'instant' })
    const icon = document.querySelector('.foldable-title .block-control svg')!.getBoundingClientRect()
    const line = document.querySelector(resizer as string)!.getBoundingClientRect()
    const y = icon.top + icon.height / 2
    const hits = (selector: string, x: number) => !!document.elementFromPoint(x, y)?.closest(selector)
    const covered: number[] = []
    for (let x = icon.left; x < icon.right; x++) {
      if (!hits('.foldable-title .block-control', x)) covered.push(x - icon.left)
    }
    return {
      distance: icon.left - line.right,
      grabbable: hits(resizer as string, line.right + (grabWidth as number) - 1),
      covered,
    }
  }, [RESIZER, GRAB_WIDTH])
  // right next to the grab area
  expect(result).toEqual({ distance: GRAB_WIDTH, grabbable: true, covered: [] })
})

test('drag from the extended grab area resizes the sidebar', async ({ page }) => {
  const { width } = await rectOf(page, SIDEBAR)

  await dragBy(page, await grabPoint(page), 100)
  const wider = await waitForStableWidth(page)
  expect(Math.abs(wider - (width + 100))).toBeLessThanOrEqual(1.5)

  await dragBy(page, await grabPoint(page), -60)
  const narrower = await waitForStableWidth(page)
  expect(Math.abs(narrower - (wider - 60))).toBeLessThanOrEqual(1.5)
})

test('drag next to a draggable page of the sidebar resizes the sidebar', async ({ page }) => {
  await createRandomPage(page)
  await page.keyboard.press('Escape')
  const { width } = await rectOf(page, SIDEBAR)
  const item = await rectOf(page, `${SIDEBAR} .recent-item`)
  const { x } = await grabPoint(page)

  // the first move already puts the item below the point where the drag started
  await dragBy(page, { x, y: item.top + item.height / 2 }, 100)
  const wider = await waitForStableWidth(page)
  expect(Math.abs(wider - (width + 100))).toBeLessThanOrEqual(1.5)
})

for (const offset of [-3, GRAB_WIDTH - 1]) {
  test(`small drag does not jump, grabbed ${offset}px from the right edge of the line`, async ({ page }) => {
    const { width } = await rectOf(page, SIDEBAR)

    await dragBy(page, await grabPoint(page, offset), 5)
    const dragged = await waitForStableWidth(page)
    // the edge of the sidebar is 1px off the line, wherever it's grabbed
    expect(Math.abs(dragged - (width + 5))).toBeLessThanOrEqual(1.5)
  })
}

test('closed sidebar has no extended grab area', async ({ page }) => {
  await closeLeftSidebar(page)

  const { x, y } = await grabPoint(page, 0)
  for (let i = 0; i < GRAB_WIDTH; i++) {
    expect(await hits(page, SIDEBAR, x + i, y), `${i}px from the line`).toBe(false)
  }
})

test('overlay sidebar on small screens has no extended grab area', async ({ page, app }) => {
  const minimumSize = await app.evaluate(({ BrowserWindow }) => {
    const win = BrowserWindow.getAllWindows()[0]
    const size = win.getMinimumSize()
    win.setMinimumSize(200, 200)
    return size
  })
  const grabArea = () => page.locator(RESIZER).evaluate(el => ({
    content: getComputedStyle(el, '::after').content,
    overflow: getComputedStyle(el).overflow,
  }))
  try {
    await resizeWindow(app, page, 600, 700)
    await openLeftSidebar(page)
    expect(await grabArea()).toEqual({ content: 'none', overflow: 'hidden' })

    // closed by a click on the mask next to the sidebar
    await page.mouse.click(590, 350)
    await expect(page.locator(SIDEBAR)).not.toHaveClass(/\bis-open\b/)
    expect(await grabArea()).toEqual({ content: 'none', overflow: 'hidden' })
  } finally {
    await app.evaluate(({ BrowserWindow }, [width, height]) => {
      BrowserWindow.getAllWindows()[0].setMinimumSize(width, height)
    }, minimumSize)
  }
})

test('left and right sidebars are resized independently', async ({ page }) => {
  const savedRight = await page.evaluate(key => localStorage.getItem(key), RIGHT_WIDTH_KEY)
  try {
    await toggleRightSidebar(page, true)
    const before = {
      left: await waitForStableWidth(page),
      right: await waitForStableWidth(page, RIGHT_SIDEBAR),
    }

    const grab = await grabPoint(page)
    expect(await hits(page, RESIZER, grab.x, grab.y)).toBe(true)
    await dragBy(page, grab, 40)
    const left = await waitForStableWidth(page)
    expect(Math.abs(left - (before.left + 40))).toBeLessThanOrEqual(1.5)
    expect(await waitForStableWidth(page, RIGHT_SIDEBAR)).toBe(before.right)

    const line = await rectOf(page, RIGHT_RESIZER)
    const from = { x: line.right + 7, y: line.top + line.height / 2 }
    expect(await hits(page, RIGHT_RESIZER, from.x, from.y)).toBe(true)
    await dragBy(page, from, -30)
    const right = await waitForStableWidth(page, RIGHT_SIDEBAR)
    expect(Math.abs(right - (before.right + 30))).toBeLessThanOrEqual(1.5)
    expect(await waitForStableWidth(page)).toBe(left)
  } finally {
    await page.mouse.up()
    await toggleRightSidebar(page, false)
    // the width is read from the storage when the sidebar opens
    await page.evaluate(([key, width]) => localStorage.setItem(key, width),
      [RIGHT_WIDTH_KEY, savedRight ?? '"40%"'])
    await toggleRightSidebar(page, true)
    await toggleRightSidebar(page, false)
    if (savedRight === null) {
      await page.evaluate(key => localStorage.removeItem(key), RIGHT_WIDTH_KEY)
    }
  }
  // left open, its blocks would be counted by the specs that follow
  await expect(page.locator(RIGHT_SIDEBAR)).toHaveClass(/\bclosed\b/)
})
