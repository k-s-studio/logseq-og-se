import fs from 'fs'
import path from 'path'
import { expect } from '@playwright/test'
import { Page } from 'playwright'
import { test } from './fixtures'
import { modKey, randomLowerString, searchAndJumpToPage } from './utils'

const bar = (page: Page) => page.locator('#search-in-page')
const findInput = (page: Page) => page.locator('#search-in-page-input')
const replaceInput = (page: Page) => page.locator('#replace-in-page-input')
const count = (page: Page) => page.locator('#search-in-page-count')
const button = (page: Page, title: string) => bar(page).locator(`button[title="${title}"]`)
const blocks = (page: Page) => page.locator('#main-content-container .page-blocks-inner .ls-block')
const blockWith = (page: Page, text: string) =>
  page.locator('#main-content-container .page-blocks-inner .block-content', { hasText: text }).first()

const newName = (prefix: string) => `${prefix} ${randomLowerString(8)}`

const readFile = (graphDir: string, file: string) => fs.readFileSync(path.join(graphDir, file), 'utf8')
const fileIs = (graphDir: string, name: string, content: string) =>
  expect.poll(() => readFile(graphDir, `pages/${name}.md`), { timeout: 10000 }).toBe(content)

const writeFile = async (page: Page, graphDir: string, name: string, content: string, file = `pages/${name}.md`) => {
  fs.mkdirSync(path.dirname(path.join(graphDir, file)), { recursive: true })
  fs.writeFileSync(path.join(graphDir, file), content)
  await expect.poll(() => page.evaluate(async (name) =>
    !!(await (window as any).logseq.api.get_page(name))?.file, name), { timeout: 20000 }).toBe(true)
}

// Writes a file next to the app and opens its page
const openFile = async (page: Page, graphDir: string, name: string, content: string) => {
  await writeFile(page, graphDir, name, content)
  await searchAndJumpToPage(page, name)
  await expect(page.locator(`.page-title [data-ref="${name}"]`)).toBeVisible()
}

const openReplace = async (page: Page, find: string, replacement?: string) => {
  await page.keyboard.press(modKey + '+h')
  await expect(replaceInput(page)).toBeVisible()
  await findInput(page).fill(find)
  if (replacement !== undefined) await replaceInput(page).fill(replacement)
}

const closeBar = async (page: Page) => {
  await page.keyboard.press('Escape')
  await expect(bar(page)).toHaveCount(0)
}

// The text that is highlighted as the current match, and whether it is on the screen
const highlighted = (page: Page) => page.evaluate(() => {
  const range = [...((CSS as any).highlights.get('find-in-page-current') || [])][0] as Range | undefined
  if (!range) return null
  const rect = range.getBoundingClientRect()
  const view = document.getElementById('main-content-container')!.getBoundingClientRect()
  return {
    text: range.toString(),
    block: range.startContainer.parentElement!.closest('.block-content')!.textContent,
    visible: rect.height > 0 && rect.top >= view.top && rect.bottom <= view.bottom
  }
})

// The text of every match that is highlighted
const allHighlighted = (page: Page) => page.evaluate(() =>
  [...((CSS as any).highlights.get('find-in-page-match') || [])].map((range) => range.toString()))

// All specs of a shard share one window
test.afterEach(async ({ page }) => {
  if (await bar(page).count()) await closeBar(page)
  await page.evaluate(() => { window.location.hash = '#/' })
  await expect(page.locator('#journals')).toBeVisible()
})

test('the row for replacing is collapsed until it is toggled', async ({ page, graphDir }) => {
  await openFile(page, graphDir, newName('toggle'), '- one')
  await page.keyboard.press(modKey + '+f')
  await expect(findInput(page)).toBeFocused()
  await expect(replaceInput(page)).toHaveCount(0)

  await button(page, 'Toggle Replace').click()
  await expect(replaceInput(page)).toBeVisible()
  await button(page, 'Toggle Replace').click()
  await expect(replaceInput(page)).toHaveCount(0)

  // opens the row of a bar that is open already, and then goes to its input
  await page.keyboard.press(modKey + '+h')
  await expect(replaceInput(page)).toBeVisible()
  await page.keyboard.press(modKey + '+h')
  await expect(replaceInput(page)).toBeFocused()
  await closeBar(page)

  await page.keyboard.press(modKey + '+h')
  await expect(replaceInput(page)).toBeVisible()
  await expect(findInput(page)).toBeFocused()
  await closeBar(page)
  await page.keyboard.press(modKey + '+f')
  await expect(findInput(page)).toBeVisible()
  await expect(replaceInput(page)).toHaveCount(0)
})

test('the search with the row collapsed is that of Electron', async ({ page, graphDir }) => {
  await openFile(page, graphDir, newName('native'), '- needle [needle](http://needle.example)\n- other')
  await page.keyboard.press(modKey + '+f')
  await findInput(page).pressSequentially('needle')
  // only what is rendered, the target of the link is not
  await expect(count(page)).toHaveText('1/2')
  expect(await highlighted(page)).toBeNull()
  await page.keyboard.press('Enter')
  await expect(count(page)).toHaveText('2/2')

  // expanding it searches the source, collapsing it the page again
  await button(page, 'Toggle Replace').click()
  await expect(count(page)).toHaveText('1/3')
  await expect.poll(async () => (await highlighted(page))?.text).toBe('needle')
  await button(page, 'Toggle Replace').click()
  await expect(count(page)).toHaveText(/^\d\/2$/)
  expect(await highlighted(page)).toBeNull()
  expect(await allHighlighted(page)).toEqual([])
  await expect(findInput(page)).toHaveValue('needle')
})

test('replace one match after the other', async ({ page, graphDir }) => {
  const name = newName('replace one')
  await openFile(page, graphDir, name, '- cat Cat\n- dog cat')
  await openReplace(page, 'cat', 'cats')
  await expect(count(page)).toHaveText('1/3')
  await expect.poll(() => highlighted(page)).toEqual({ text: 'cat', block: 'cat Cat', visible: true })

  await replaceInput(page).press('Enter')
  await expect(blocks(page).nth(0)).toHaveText('cats Cat')
  // the next one, not the one in what has been inserted
  await expect(count(page)).toHaveText('2/3')
  await expect.poll(() => highlighted(page)).toEqual({ text: 'Cat', block: 'cats Cat', visible: true })
  await expect(replaceInput(page)).toBeFocused()

  await button(page, 'Match case').click()
  await expect(count(page)).toHaveText('2/2')
  await button(page, 'Replace').click()
  await expect(blocks(page).nth(1)).toHaveText('dog cats')
  await fileIs(graphDir, name, '- cats Cat\n- dog cats')

  await page.keyboard.press(modKey + '+z')
  await expect(blocks(page).nth(1)).toHaveText('dog cat')
  await expect(blocks(page).nth(0)).toHaveText('cats Cat')
  await page.keyboard.press(modKey + '+z')
  await expect(blocks(page).nth(0)).toHaveText('cat Cat')
  await expect(count(page)).toHaveText(/^\d\/2$/)
  await fileIs(graphDir, name, '- cat Cat\n- dog cat')
})

test('previous and next match', async ({ page, graphDir }) => {
  await openFile(page, graphDir, newName('navigate'), '- a1 x\n- a2 x\n- a3 x')
  await openReplace(page, 'x')
  await expect(count(page)).toHaveText('1/3')
  await findInput(page).press('Enter')
  await expect(count(page)).toHaveText('2/3')
  await expect.poll(async () => (await highlighted(page))?.block).toBe('a2 x')
  await findInput(page).press('Shift+Enter')
  await findInput(page).press('Shift+Enter')
  await expect(count(page)).toHaveText('3/3')
  await button(page, 'Next result').click()
  await expect(count(page)).toHaveText('1/3')
  await button(page, 'Previous result').click()
  await expect(count(page)).toHaveText('3/3')
  await expect(blocks(page).nth(2)).toHaveText('a3 x')
})

test('replace all on a page, and undo it in one step', async ({ page, graphDir }) => {
  const name = newName('replace all')
  const id = '63c0a1b2-0000-4000-8000-0000000000' + Math.floor(10 + Math.random() * 90)
  const content = (s: string) => `---
status: a.b
---

- ${s} axb
- TODO task ${s}
  id:: ${id}
  :LOGBOOK:
  CLOCK: [2026-01-01 Thu 10:00:00]--[2026-01-01 Thu 10:00:05] =>  00:00:05
  :END:
\t- child ${s} ${s}
- closed ${s}
  collapsed:: true
\t- hidden a.b
- [link](http://example.com/${s})
- ((${id}))`
  await openFile(page, graphDir, name, content('a.b'))

  await openReplace(page, 'a.b', '$& \\1')
  await expect(count(page)).toHaveText('1/6')
  await button(page, 'Replace all').click()
  await expect(count(page)).toHaveText('0/0')
  await expect(blocks(page).first()).toHaveText('$& \\1 axb')
  await fileIs(graphDir, name, content('$& \\1'))

  await page.keyboard.press(modKey + '+z')
  await expect(blocks(page).first()).toHaveText('a.b axb')
  await expect(count(page)).toHaveText('1/6')
  await fileIs(graphDir, name, content('a.b'))

  // neither the ids nor the names of hidden properties are found
  await findInput(page).fill('63c0a1b2')
  await expect(count(page)).toHaveText('0/0')
  await expect(button(page, 'Replace all')).toBeDisabled()
  await findInput(page).fill('')
  await expect(count(page)).toHaveCount(0)
  await replaceInput(page).press('Enter')

  // an empty replacement deletes
  await findInput(page).fill(' axb')
  await expect(count(page)).toHaveText('1/1')
  await replaceInput(page).fill('')
  await button(page, 'Replace all').click()
  await fileIs(graphDir, name, content('a.b').replace(' axb', ''))
})

test('pages that are linked by the replacement', async ({ page, graphDir }) => {
  const name = newName('links')
  const target = newName('target')
  await openFile(page, graphDir, name, '- [[old]]\n- a [[old]]\n- b')
  await openReplace(page, '[[old]]', `[[${target}]]`)
  await expect(count(page)).toHaveText('1/2')
  await button(page, 'Replace all').click()
  await expect(blocks(page).locator(`.page-ref[data-ref="${target}"]`).first()).toBeVisible()
  await expect(blocks(page).locator(`.page-ref[data-ref="${target}"]`)).toHaveCount(2)
  await fileIs(graphDir, name, `- [[${target}]]\n- a [[${target}]]\n- b`)
  await page.keyboard.press(modKey + '+z')
  await fileIs(graphDir, name, '- [[old]]\n- a [[old]]\n- b')
})

test('only the block that is zoomed into, and its descendants', async ({ page, graphDir }) => {
  const name = newName('zoom')
  await openFile(page, graphDir, name, '- foo before\n- foo root\n\t- foo child\n\t\t- foo grandchild\n- foo after')
  await blocks(page).nth(1).locator('.bullet-container').first().click()
  await expect(blocks(page)).toHaveCount(3)

  await openReplace(page, 'foo', 'bar')
  await expect(count(page)).toHaveText('1/3')
  await button(page, 'Replace all').click()
  await expect(count(page)).toHaveText('0/0')
  await fileIs(graphDir, name, '- foo before\n- bar root\n\t- bar child\n\t\t- bar grandchild\n- foo after')

  await page.keyboard.press(modKey + '+z')
  await expect(count(page)).toHaveText('1/3')
  await fileIs(graphDir, name, '- foo before\n- foo root\n\t- foo child\n\t\t- foo grandchild\n- foo after')

  // the matches follow when the bar stays open
  await page.evaluate(() => window.history.back())
  await expect(blocks(page)).toHaveCount(5)
  await expect(count(page)).toHaveText(/^\d\/5$/)
})

test('a table that is zoomed into', async ({ page, graphDir }) => {
  const name = newName('table')
  const table = `- | 名稱 | 值 |
  | --- | --- |
  | 甲 | \`A\`、\`B\` |
  | 乙、丙 | \`C\`、\`D\`、\`E\` |`
  const content = (table: string) => `- 一、二、三\n${table}\n- 四、五\n\t- 六、七`
  await openFile(page, graphDir, name, content(table))
  await openReplace(page, '、', '/')
  await expect(count(page)).toHaveText('1/8')
  await expect.poll(() => allHighlighted(page)).toEqual(Array(8).fill('、'))
  await expect.poll(async () => (await highlighted(page))?.block).toBe('一、二、三')
  await closeBar(page)
  expect(await allHighlighted(page)).toEqual([])

  await blocks(page).nth(1).locator('.bullet-container').first().click()
  await expect(blocks(page)).toHaveCount(1)
  await openReplace(page, '、', '/')
  await expect(count(page)).toHaveText('1/4')
  await expect.poll(() => allHighlighted(page)).toEqual(Array(4).fill('、'))
  await expect.poll(async () => (await highlighted(page))?.text).toBe('、')
  // at the text itself, and not around the block
  expect(await page.evaluate(() =>
    [...(CSS as any).highlights.get('find-in-page-match')].map((range) =>
      range.startContainer.parentElement.closest('td')?.textContent)))
    .toEqual(['A、B', '乙、丙', 'C、D、E', 'C、D、E'])
  await expect(blocks(page).first().locator('.block-content-wrapper')).toHaveCSS('outline-style', 'none')

  await button(page, 'Replace all').click()
  await expect(count(page)).toHaveText('0/0')
  await expect(blocks(page).locator('td', { hasText: 'C/D/E' })).toBeVisible()
  await fileIs(graphDir, name, content(table.replaceAll('、', '/')))

  await page.keyboard.press(modKey + '+z')
  await expect(count(page)).toHaveText('1/4')
  await fileIs(graphDir, name, content(table))
})

test('a block that is being edited is saved first', async ({ page, block, graphDir }) => {
  const name = newName('editing')
  await openFile(page, graphDir, name, '- one\n- two')
  await blocks(page).nth(1).locator('.block-content').click()
  await expect(page.locator('.ls-block textarea')).toBeFocused()
  await page.keyboard.press('End')
  await page.keyboard.type(' two')
  await openReplace(page, 'two', 'three')
  await expect(count(page)).toHaveText('1/2')
  await button(page, 'Replace all').click()
  await expect(blocks(page).nth(1)).toHaveText('three three')
  await fileIs(graphDir, name, '- one\n- three three')

  // the editor opened below the bar
  await page.evaluate(async () => {
    const [, b] = await (window as any).logseq.api.get_current_page_blocks_tree()
    await (window as any).logseq.api.edit_block(b.uuid)
  })
  await expect(page.locator('.ls-block textarea')).toBeFocused()
  await page.keyboard.press('End')
  await page.keyboard.type(' two')
  await expect(count(page)).toHaveText('1/1')
  await page.keyboard.type(' two')
  await replaceInput(page).press('Enter')
  await expect(blocks(page).nth(1)).toHaveText('three three three two')
  await page.waitForTimeout(1000)
  await fileIs(graphDir, name, '- one\n- three three three two')
})

test('Enter that confirms a composition does not replace', async ({ page, graphDir }) => {
  const name = newName('ime')
  await openFile(page, graphDir, name, '- 臺北，臺北')
  await page.keyboard.press(modKey + '+h')
  await expect(findInput(page)).toBeFocused()

  const client = await page.context().newCDPSession(page)
  await client.send('Input.imeSetComposition', { text: '臺', selectionStart: 1, selectionEnd: 1 })
  await expect(findInput(page)).toHaveValue('臺')
  await page.waitForTimeout(500)
  await expect(count(page)).toHaveCount(0)
  await client.send('Input.insertText', { text: '臺北' })
  await expect(count(page)).toHaveText('1/2')

  await replaceInput(page).focus()
  await client.send('Input.imeSetComposition', { text: '台北', selectionStart: 2, selectionEnd: 2 })
  await replaceInput(page).evaluate((el) => {
    for (const init of [{ isComposing: true, keyCode: 13 }, { isComposing: false, keyCode: 229 }]) {
      el.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', bubbles: true, cancelable: true, ...init }))
    }
  })
  await client.send('Input.insertText', { text: '台北' })
  await client.detach()
  await expect(replaceInput(page)).toHaveValue('台北')
  await page.waitForTimeout(300)
  await expect(count(page)).toHaveText('1/2')
  await expect(blocks(page).first()).toHaveText('臺北，臺北')

  await replaceInput(page).press('Enter')
  await expect(blocks(page).first()).toHaveText('台北，臺北')
})

test('blocks that are not rendered yet, and text that never is', async ({ page, graphDir }) => {
  const name = newName('long')
  const lines = Array.from({ length: 300 }, (_, i) => `- line ${i}`)
  lines[1] = '- [link](http://needle.example)'
  lines[250] = '- line 250 needle'
  await openFile(page, graphDir, name, lines.join('\n'))
  await expect(blocks(page).first()).toBeVisible()
  expect(await blocks(page).count()).toBeLessThan(200)

  await openReplace(page, 'needle', 'pin')
  await expect(count(page)).toHaveText('1/2')
  // in the target of a link: the block is marked
  const link = blocks(page).nth(1).locator('.block-content-wrapper')
  await expect(link).toHaveCSS('outline-style', 'solid')
  expect(await highlighted(page)).toBeNull()
  expect(await allHighlighted(page)).toEqual([])

  await button(page, 'Next result').click()
  await expect(count(page)).toHaveText('2/2')
  await expect.poll(() => highlighted(page), { timeout: 10000 })
    .toEqual({ text: 'needle', block: 'line 250 needle', visible: true })
  await expect(link).toHaveCSS('outline-style', 'none')

  await button(page, 'Replace').click()
  await expect(blockWith(page, 'line 250')).toHaveText('line 250 pin')
  await expect(count(page)).toHaveText('1/1')
  await fileIs(graphDir, name, lines.join('\n').replace('250 needle', '250 pin'))
})

test('journals: only their own blocks', async ({ page, graphDir }) => {
  const name = newName('elsewhere')
  const word = 'w' + randomLowerString(8)
  await writeFile(page, graphDir, name, `- ${word} [[Jan 5th, 2020]]\n- ${word}`)
  const journals = ['2020_01_05', '2020_01_06'].map((day) => `journals/${day}.md`)
  const content = `- ${word}\n- {{embed [[${name}]]}}`
  await writeFile(page, graphDir, 'Jan 5th, 2020', content, journals[0])
  await writeFile(page, graphDir, 'Jan 6th, 2020', content, journals[1])
  await page.evaluate(() => { window.location.hash = '#/all-journals' })
  await expect(page.locator('#journals .journal-item').nth(1)).toBeVisible()

  await openReplace(page, word, 'x')
  await expect(count(page)).toHaveText('1/2')
  await findInput(page).press('Enter')
  await expect(count(page)).toHaveText('2/2')
  await expect.poll(async () => (await highlighted(page))?.visible, { timeout: 10000 }).toBe(true)
  await button(page, 'Replace all').click()
  await expect(count(page)).toHaveText('0/0')
  for (const journal of journals) {
    await expect.poll(() => readFile(graphDir, journal), { timeout: 10000 }).toBe(content.replace(word, 'x'))
  }
  expect(readFile(graphDir, `pages/${name}.md`)).toContain(`- ${word} [[`)

  await page.keyboard.press(modKey + '+z')
  await expect(count(page)).toHaveText(/^\d\/2$/)
  for (const journal of journals) {
    await expect.poll(() => readFile(graphDir, journal), { timeout: 10000 }).toBe(content)
    fs.rmSync(path.join(graphDir, journal))
  }
})
