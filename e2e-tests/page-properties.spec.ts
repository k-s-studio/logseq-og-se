import fs from 'fs'
import path from 'path'
import { expect } from '@playwright/test'
import { test } from './fixtures'
import { createPage, randomLowerString, searchAndJumpToPage } from './utils'
import { setPageProperty } from './util/page'

const readPage = (graphDir: string, name: string) => {
  const file = path.join(graphDir, 'pages', name + '.md')
  return fs.existsSync(file) ? fs.readFileSync(file, 'utf8') : ''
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
  await expect(page.locator('.page-properties')).toContainText('some tag')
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
  await expect(page.locator('.page-properties')).toContainText('some tag')
  expect(readPage(graphDir, name)).toBe(old)

  await page.click('.ls-block:has-text("hello") .block-content >> nth=-1')
  await block.mustFill('hello again')
  await block.escapeEditing()
  await expect.poll(() => readPage(graphDir, name), { timeout: 10000 })
    .toBe('---\ntags: [some tag, other]\nauthor:\n---\n\n- hello again')
})
