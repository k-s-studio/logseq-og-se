import fs from 'fs'
import path from 'path'
import { expect } from '@playwright/test'
import { Page } from 'playwright'
import { test } from './fixtures'
import { createPage, modKey, moveCursorToBeginning, randomLowerString, searchAndJumpToPage } from './utils'
import { fillPagePropertyMenu, setPageProperty } from './util/page'

const readPage = (graphDir: string, name: string) => {
  const file = path.join(graphDir, 'pages', name + '.md')
  return fs.existsSync(file) ? fs.readFileSync(file, 'utf8') : ''
}

// Everything below the title: the panel and the blocks of the page on the screen
const panel = (page: Page) => page.locator('#main-content-container .ls-page-properties')
const value = (page: Page, key: string) =>
  panel(page).locator(`.ls-page-property-row:has([data-property="${key}"]) .ls-page-property-value`)
const blocks = (page: Page) => page.locator('#main-content-container .page-blocks-inner .ls-block')
const menu = (page: Page) => page.locator('.ls-page-property-menu')

// Writes a file next to the app and opens its page
const openFile = async (page: Page, graphDir: string, name: string, content: string, file = `pages/${name}.md`) => {
  fs.mkdirSync(path.dirname(path.join(graphDir, file)), { recursive: true })
  fs.writeFileSync(path.join(graphDir, file), content)
  await expect.poll(() => page.evaluate(async (name) =>
    !!(await (window as any).logseq.api.get_page(name))?.file, name), { timeout: 20000 }).toBe(true)
  await searchAndJumpToPage(page, name)
  await expect(page.locator(`.page-title [data-ref="${name}"]`)).toBeVisible()
}

const fileIs = (graphDir: string, name: string, content: string) =>
  expect.poll(() => readPage(graphDir, name), { timeout: 10000 }).toBe(content)

const newName = (prefix: string) => `${prefix} ${randomLowerString(8)}`

const editBlock = async (page: Page, nth: number) => {
  await blocks(page).nth(nth).locator('.block-content').first().click()
  await expect(blocks(page).nth(nth).locator('textarea').first()).toBeFocused()
}

test('key:: value in the first block stays in the block', async ({ page, block, graphDir }) => {
  const name = 'first block ' + randomLowerString(8)
  await createPage(page, name)
  await block.mustFill('tags:: in-block\nfoo:: bar')
  await block.escapeEditing()
  await expect.poll(() => readPage(graphDir, name), { timeout: 10000 })
    .toBe('- tags:: in-block\n  foo:: bar')
})

test('set page properties above the title', async ({ page, block, graphDir }) => {
  const name = 'page props ' + randomLowerString(8)
  await createPage(page, name)
  await block.mustFill('hello')
  await block.escapeEditing()

  await setPageProperty(page, 'tags', 'some tag')
  await setPageProperty(page, 'tags', 'other')
  await setPageProperty(page, 'status', 'a: b')
  await expect.poll(() => readPage(graphDir, name), { timeout: 10000 })
    .toBe('---\ntags: [some tag, other]\nstatus: "a: b"\n---\n\n- hello')
  await expect(value(page, 'tags')).toHaveText('some tag, other')
  await expect(value(page, 'status')).toHaveText('a: b')
})

test('key:: value lines at the start of a file become frontmatter', async ({ page, block, graphDir }) => {
  const name = 'old props ' + randomLowerString(8)
  const old = 'tags:: [[some tag]], other\nauthor::\n\n- hello'
  fs.mkdirSync(path.join(graphDir, 'pages'), { recursive: true })
  fs.writeFileSync(path.join(graphDir, 'pages', name + '.md'), old)

  // wait for the app to pick the file up
  await expect.poll(() => page.evaluate(async (name) =>
    !!(await (window as any).logseq.api.get_page(name))?.file, name), { timeout: 20000 }).toBe(true)
  await searchAndJumpToPage(page, name)
  await expect(value(page, 'tags')).toHaveText('some tag, other')
  expect(readPage(graphDir, name)).toBe(old)

  await page.click('.ls-block:has-text("hello") .block-content >> nth=-1')
  await block.mustFill('hello again')
  await block.escapeEditing()
  await expect.poll(() => readPage(graphDir, name), { timeout: 10000 })
    .toBe('---\ntags: [some tag, other]\nauthor:\n---\n\n- hello again')
})

const FRONTMATTER = '---\ntags: [aa, bb]\nstatus: draft\n---\n\n'

test('the properties are a panel under the title, not a block', async ({ page, graphDir }) => {
  const name = newName('panel')
  await openFile(page, graphDir, name, FRONTMATTER + '- one\n- two')

  await expect(value(page, 'tags').locator('a')).toHaveText(['aa', 'bb'])
  await expect(value(page, 'status')).toHaveText('draft')
  await expect(blocks(page)).toHaveCount(2)
  await expect(page.locator('#main-content-container .page-properties, #main-content-container .pre-block')).toHaveCount(0)

  const title = await page.locator('.ls-page-title .page-title').boundingBox()
  const rows = await panel(page).boundingBox()
  const first = await blocks(page).first().boundingBox()
  expect(rows.y).toBeGreaterThanOrEqual(title.y + title.height)
  expect(first.y).toBeGreaterThanOrEqual(rows.y + rows.height)
  expect(Math.abs(rows.x - title.x)).toBeLessThanOrEqual(1)
})

test('change a property from its name or value in the panel', async ({ page, graphDir }) => {
  const name = newName('panel menu')
  await openFile(page, graphDir, name, FRONTMATTER + '- one')

  await panel(page).locator('a[data-property="status"]').click()
  await expect(menu(page).locator('a[data-property="status"]')).toBeVisible()
  const input = menu(page).locator('input[type="text"]')
  await expect(input).toHaveValue('draft')
  await input.fill('done')
  await input.press('Enter')
  await expect(menu(page)).toHaveCount(0)
  await expect(value(page, 'status')).toHaveText('done')

  // next to the links
  const { width, height } = await value(page, 'tags').boundingBox()
  await value(page, 'tags').click({ position: { x: width - 5, y: height / 2 } })
  await expect(menu(page).locator('a[data-property="tags"]')).toBeVisible()
  await input.fill('cc')
  await input.press('Enter')
  await expect(value(page, 'tags')).toHaveText('aa, bb, cc')
  await expect(menu(page)).toHaveCount(1)
  await page.keyboard.press('Escape')
  await expect(menu(page)).toHaveCount(0)
  await fileIs(graphDir, name, '---\ntags: [aa, bb, cc]\nstatus: done\n---\n\n- one')

  await value(page, 'tags').locator('a', { hasText: 'bb' }).click()
  await expect(page.locator('.page-title [data-ref="bb"]')).toBeVisible()
  await expect(menu(page)).toHaveCount(0)
})

test('the name of a property opens its page with the mod key', async ({ page, graphDir }) => {
  await openFile(page, graphDir, newName('panel mod key'), FRONTMATTER + '- one')
  await panel(page).locator('a[data-property="status"]').click({ modifiers: [modKey] })
  await expect(page.locator('.page-title [data-ref="status"]')).toBeVisible()
  await expect(menu(page)).toHaveCount(0)
})

test('add a property with the button, and undo it', async ({ page, graphDir }) => {
  const name = newName('panel button')
  await openFile(page, graphDir, name, FRONTMATTER + '- one')

  await panel(page).locator('.ls-add-page-property').click()
  await fillPagePropertyMenu(page, 'note', 'new')
  await expect(value(page, 'note')).toHaveText('new')
  await fileIs(graphDir, name, '---\ntags: [aa, bb]\nstatus: draft\nnote: new\n---\n\n- one')

  await page.keyboard.press(modKey + '+z')
  await expect(value(page, 'note')).toHaveCount(0)
  await expect(blocks(page)).toHaveCount(1)
  await fileIs(graphDir, name, FRONTMATTER + '- one')
  await page.keyboard.press(modKey + '+Shift+z')
  await expect(value(page, 'note')).toHaveText('new')
})

test('a page without visible properties has neither panel nor button', async ({ page, block, graphDir }) => {
  const name = newName('no panel')
  await createPage(page, name)
  await block.mustFill('hello')
  await block.escapeEditing()
  await expect(panel(page)).toHaveCount(0)

  await setPageProperty(page, 'status', 'draft')
  await expect(value(page, 'status')).toHaveText('draft')
  await page.keyboard.press(modKey + '+z')
  await expect(panel(page)).toHaveCount(0)
  await expect(blocks(page)).toHaveText(['hello'])
})

test('the menu keeps the focus on a page with a single empty block', async ({ page, block, graphDir }) => {
  const name = newName('empty page')
  await createPage(page, name)
  await block.escapeEditing()
  await page.hover('.ls-page-title')
  await page.click('.ls-set-page-property')
  const input = menu(page).locator('input[type="text"]')
  await input.fill('tags')
  await input.press('Enter')
  await expect(menu(page).locator('a[data-property="tags"]')).toBeVisible()
  for (const tag of ['aa', 'bb', 'cc']) {
    await page.keyboard.type(tag, { delay: 30 })
    await page.keyboard.press('Enter')
    await page.waitForTimeout(300)
  }
  await expect(value(page, 'tags')).toHaveText('aa, bb, cc')
  await page.keyboard.press('Escape')
  await expect(menu(page)).toHaveCount(0)
  await block.escapeEditing()
})

test('the panel follows changes to the file, and leaves YAML it cannot read alone', async ({ page, graphDir }) => {
  const name = newName('panel file')
  await openFile(page, graphDir, name, FRONTMATTER + '- one')
  await expect(value(page, 'status')).toHaveText('draft')

  const nested = 'nested:\n  a: 1\n  b:\n    - c'
  fs.writeFileSync(path.join(graphDir, 'pages', name + '.md'), `---\nstatus: changed\n${nested}\n---\n\n- one\n- two`)
  await expect(value(page, 'status')).toHaveText('changed', { timeout: 20000 })
  await expect(value(page, 'tags')).toHaveCount(0)
  await expect(blocks(page)).toHaveCount(2)

  await panel(page).locator('.ls-add-page-property').click()
  await fillPagePropertyMenu(page, 'note', 'new')
  await fileIs(graphDir, name, `---\nstatus: changed\n${nested}\nnote: new\n---\n\n- one\n- two`)
})

test('type into a page that has only frontmatter', async ({ page, block, graphDir }) => {
  const name = newName('only frontmatter')
  await openFile(page, graphDir, name, FRONTMATTER)
  await expect(value(page, 'status')).toHaveText('draft')
  await expect(blocks(page)).toHaveCount(0)

  await page.click('#main-content-container span:text-is("Click here to edit...")')
  await block.mustType('typed')
  await block.enterNext()
  await block.mustType('more')
  await block.escapeEditing()
  await expect(blocks(page)).toHaveText(['typed', 'more'])
  await fileIs(graphDir, name, FRONTMATTER + '- typed\n- more')

  // all blocks away again, the last one stays while it is edited
  await editBlock(page, 1)
  for (let i = 0; i < 5; i++) await page.keyboard.press('Backspace')
  await expect(blocks(page)).toHaveCount(1)
  for (let i = 0; i < 7; i++) await page.keyboard.press('Backspace')
  await expect(blocks(page).locator('textarea')).toHaveText('')
  await block.mustType('x')
  await block.escapeEditing()
  await fileIs(graphDir, name, FRONTMATTER + '- x')
})

test('no key in the first block gets at the frontmatter', async ({ page, block, graphDir }) => {
  const name = newName('first block keys')
  const content = FRONTMATTER + '- one\n- two'
  await openFile(page, graphDir, name, content)
  const firstEditor = blocks(page).first().locator('textarea')

  await editBlock(page, 0)
  await moveCursorToBeginning(page)
  for (const key of ['Backspace', 'ArrowUp', 'ArrowLeft', 'Tab', 'Alt+Shift+ArrowUp']) {
    await page.keyboard.press(key, { delay: 20 })
    await page.waitForTimeout(200)
    await expect(firstEditor, key).toHaveText('one')
    await expect(blocks(page), key).toHaveCount(2)
  }
  await page.keyboard.press('Shift+ArrowUp')
  await page.keyboard.press('Shift+ArrowUp')
  await expect(page.locator('.ls-block.selected')).toHaveCount(1)
  await block.escapeEditing()

  // a change to tell that the file has been written
  await editBlock(page, 1)
  await block.mustFill('2')
  // the second time there is nowhere to go
  await page.keyboard.press('Alt+Shift+ArrowUp')
  await page.waitForTimeout(200)
  await page.keyboard.press('Alt+Shift+ArrowUp')
  await block.escapeEditing()
  await expect(blocks(page)).toHaveText(['2', 'one'])
  await fileIs(graphDir, name, FRONTMATTER + '- 2\n- one')
  await expect(value(page, 'status')).toHaveText('draft')

  // a new block above the first one
  await editBlock(page, 0)
  await moveCursorToBeginning(page)
  await page.keyboard.press('Enter')
  await expect(blocks(page)).toHaveCount(3)
  await block.mustFill('zero')
  await block.escapeEditing()
  await fileIs(graphDir, name, FRONTMATTER + '- zero\n- 2\n- one')
})

test('Backspace in an empty first block', async ({ page, block, graphDir }) => {
  const name = newName('empty first block')
  await openFile(page, graphDir, name, FRONTMATTER + '- one\n- two')
  await editBlock(page, 0)
  await block.mustFill('')
  await page.keyboard.press('Backspace')
  await expect(blocks(page)).toHaveText(['two'])
  await expect(page.locator('.ls-block textarea')).toHaveCount(0)
  await fileIs(graphDir, name, FRONTMATTER + '- two')
  await page.keyboard.press(modKey + '+z')
  await expect(blocks(page)).toHaveCount(2)
  await block.escapeEditing()
})

test('drop a block above the first one', async ({ page, graphDir }) => {
  const name = newName('drop first')
  await openFile(page, graphDir, name, FRONTMATTER + '- one\n- two\n- three')
  await blocks(page).nth(2).locator('span.bullet-container').dragTo(blocks(page).first(), {
    targetPosition: { x: 0, y: 0 }
  })
  await expect(blocks(page)).toHaveText(['three', 'one', 'two'])
  await fileIs(graphDir, name, FRONTMATTER + '- three\n- one\n- two')
  await page.keyboard.press('Escape')
})

test('drop a block on a page that has only frontmatter', async ({ page, block, graphDir }) => {
  const source = newName('drop source')
  const target = newName('drop target')
  await openFile(page, graphDir, target, FRONTMATTER)
  await openFile(page, graphDir, source, `- see [[${target}]]\n- moved`)
  await page.locator('.ls-page-title .page-title').click({ modifiers: ['Shift'] })
  const sidebar = page.locator('.cp__right-sidebar-inner')
  await expect(sidebar.locator('.ls-block')).toHaveCount(2)
  await blocks(page).locator(`a.page-ref[data-ref="${target}"]`).click()
  await expect(value(page, 'status')).toHaveText('draft')

  await sidebar.locator('.ls-block', { hasText: 'moved' }).locator('span.bullet-container')
    .dragTo(page.locator('#main-content-container span:text-is("Click here to edit...")'))
  await expect(blocks(page)).toHaveCount(2)
  await block.escapeEditing()
  await fileIs(graphDir, target, FRONTMATTER + '- moved\n-')
  await fileIs(graphDir, source, `- see [[${target}]]`)

  await sidebar.locator('.sidebar-item', { hasText: source }).locator('button[title="Close"]').first().click()
  await expect(sidebar).toBeHidden()
})

test('collapse and expand all blocks of a page with frontmatter', async ({ page, graphDir }) => {
  await openFile(page, graphDir, newName('collapse'), FRONTMATTER + '- one\n\t- child\n- two')
  await expect(blocks(page)).toHaveCount(3)
  await page.keyboard.press(modKey + '+ArrowUp')
  await expect(blocks(page)).toHaveCount(2)
  await page.keyboard.press(modKey + '+ArrowDown')
  await expect(blocks(page)).toHaveCount(3)
})

test('delete all blocks of a page with frontmatter, and undo it', async ({ page, block, graphDir }) => {
  const name = newName('delete all')
  await openFile(page, graphDir, name, FRONTMATTER + '- one\n\t- child\n- two')
  for (const key of ['Backspace', modKey + '+x']) {
    await page.keyboard.press(modKey + '+Shift+a')
    await expect(page.locator('.ls-block.selected')).toHaveCount(3)
    await page.keyboard.press(key)
    await expect(blocks(page)).toHaveCount(0)
    await expect(value(page, 'status')).toHaveText('draft')
    await expect.poll(() => readPage(graphDir, name).trim(), { timeout: 10000 }).toBe(FRONTMATTER.trim())
    await page.keyboard.press(modKey + '+z')
    await expect(blocks(page)).toHaveCount(3)
    await fileIs(graphDir, name, FRONTMATTER + '- one\n\t- child\n- two')
    await block.escapeEditing()
  }
})

test('text that shares the block of the frontmatter stays visible', async ({ page, block, graphDir }) => {
  const name = newName('shared block')
  await openFile(page, graphDir, name, '---\nstatus: draft\n---\n\nbody text\n\n- one')
  await expect(value(page, 'status')).toHaveText('draft')
  await expect(blocks(page)).toHaveText(['body text', 'one'])
  await expect(page.locator('#main-content-container .page-properties')).toHaveCount(0)

  // nothing gets above the frontmatter
  await editBlock(page, 1)
  await page.keyboard.press('Alt+Shift+ArrowUp')
  await page.waitForTimeout(200)
  await block.mustFill('1')
  await block.escapeEditing()
  await fileIs(graphDir, name, '---\nstatus: draft\n---\n\nbody text\n\n- 1')

  await editBlock(page, 0)
  await expect(page.locator('.ls-block textarea')).toHaveText(/^---\nstatus: draft\n---\n+body text$/)
  await block.mustFill('---\nstatus: draft\n---\n\nother text')
  await block.escapeEditing()
  await expect(blocks(page)).toHaveText(['other text', '1'])
  await fileIs(graphDir, name, '---\nstatus: draft\n---\n\nother text\n\n- 1')
})

test('blocks indented under the frontmatter stay visible', async ({ page, graphDir }) => {
  const name = newName('indented')
  await openFile(page, graphDir, name, '---\nstatus: draft\n---\n\n\t- child\n- one')
  await expect(value(page, 'status')).toHaveText('draft')
  await expect(blocks(page).filter({ hasText: 'child' }).last()).toBeVisible()
  await expect(blocks(page).first()).toContainText('Properties')
})

test('an Org page keeps its properties in the first block', async ({ page, graphDir }) => {
  const name = newName('org page')
  await openFile(page, graphDir, name, '#+STATUS: draft\n\n* one', `pages/${name}.org`)
  await expect(panel(page)).toHaveCount(0)
  await expect(blocks(page)).toHaveCount(2)
  await expect(page.locator('#main-content-container .page-properties')).toContainText('draft')
})

test('all blocks of a long page load', async ({ page, graphDir }) => {
  const name = newName('long page')
  const lines = Array.from({ length: 200 }, (_, i) => `- line ${i}`)
  await openFile(page, graphDir, name, FRONTMATTER + lines.join('\n'))
  await expect(async () => {
    await page.locator('#main-content-container').evaluate((el) => { el.scrollTop = el.scrollHeight })
    await expect(blocks(page)).toHaveCount(200, { timeout: 300 })
  }).toPass({ timeout: 20000 })
  await expect(blocks(page).last()).toHaveText('line 199')
})

test('the sidebar has the panel too, the preview only to read', async ({ page, graphDir }) => {
  const target = newName('sidebar target')
  await openFile(page, graphDir, target, FRONTMATTER + '- one')
  await openFile(page, graphDir, newName('sidebar source'), `- see [[${target}]]`)
  const link = blocks(page).locator(`a.page-ref[data-ref="${target}"]`)

  await link.hover()
  const preview = page.locator('.tippy-wrapper')
  await expect(preview.locator('.ls-page-property-row')).toHaveCount(2)
  await expect(preview.locator('button, a[data-property]')).toHaveCount(0)
  await expect(preview.locator('.ls-block')).toHaveCount(1)
  await page.mouse.move(5, 400)
  await expect(preview).toHaveCount(0)

  await link.click({ modifiers: ['Shift'] })
  const sidebar = page.locator('.cp__right-sidebar-inner')
  await expect(sidebar.locator('.ls-page-property-row')).toHaveCount(2)
  await sidebar.locator('a[data-property="status"]').click()
  await expect(menu(page).locator('input[type="text"]')).toHaveValue('draft')
  await page.keyboard.press('Escape')
  await expect(menu(page)).toHaveCount(0)

  await sidebar.locator('.sidebar-item', { hasText: target }).locator('button[title="Close"]').first().click()
  await expect(sidebar).toBeHidden() // with its last item
})

test('journal pages have the panel, alone and in the list', async ({ page, block, graphDir }) => {
  await page.click('#left-sidebar .journals-nav a, #left-sidebar a:has-text("Journals")')
  const journal = page.locator('#journals .journal-item').first()
  await expect(journal).toBeVisible()
  await journal.hover()
  await journal.locator('.ls-set-page-property').click()
  await fillPagePropertyMenu(page, 'mood', 'good')
  const row = journal.locator('.ls-page-property-row:has([data-property="mood"])')
  await expect(row).toContainText('good')
  await expect(journal.locator('.pre-block')).toHaveCount(0)

  // a click outside of the menu closes it, also in here
  await journal.locator('.ls-add-page-property').click()
  await expect(menu(page)).toHaveCount(1)
  await row.locator('a[data-property="mood"]').click()
  await expect(menu(page)).toHaveCount(1)
  await expect(menu(page).locator('a[data-property="mood"]')).toBeVisible()
  await page.keyboard.press('Escape')
  await expect(menu(page)).toHaveCount(0)

  await journal.locator('a.journal-title').click()
  await expect(page.locator('.ls-page-title .page-title')).toBeVisible()
  await expect(value(page, 'mood')).toHaveText('good')

  // leave the journal as it was
  await panel(page).locator('a[data-property="mood"]').click()
  await menu(page).locator('a[title="Remove property"]').click()
  await expect(panel(page)).toHaveCount(0)
  await block.escapeEditing()
})
