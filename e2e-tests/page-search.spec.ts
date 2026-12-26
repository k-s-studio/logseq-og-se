import * as fs from 'fs'
import * as path from 'path'
import { expect, Page } from '@playwright/test'
import { test } from './fixtures'
import { Block } from './types'
import { modKey, createRandomPage, newInnerBlock, randomString, lastBlock, enterNextBlock } from './utils'
import { searchPage, closeSearchBox } from './util/search-modal'
import { setPageProperty } from './util/page'

/***
 * Test alias features
 * Test search referring features
 * Consider diacritics
 ***/

let hotkeyOpenLink = modKey + '+o'
let hotkeyBack = modKey + '+['

// TEMPORARY diagnostics, see the commit message. Everything is printed as `PROBE <label> <json>`.
const PROBE_ROUNDS = 10

function probeLog(label: string, data: any) {
  console.log(`PROBE ${label} ${JSON.stringify(data)}`)
}

// Keeps a timeline of the blocks on the screen inside the page, so that nothing in between is missed
async function installProbe(page: Page) {
  await page.evaluate(() => {
    const w = window as any
    if (w.__probe) return
    const node = (e: any) => e ? `${e.tagName}#${e.id}.${String(e.className?.baseVal ?? e.className)}`.slice(0, 110) : null
    const blocks = () => [...document.querySelectorAll('.page-blocks-inner .ls-block')] as any[]
    const where = (e: any) => e.closest('.tippy-popper, .tippy-wrapper') ? 'preview'
      : e.closest('#right-sidebar') ? 'right-sidebar' : e.closest('#main-content-container') ? 'main' : 'other'
    const brief = () => blocks().map(b =>
      [b.getAttribute('blockid'), where(b), b.querySelector('textarea') ? 'editing' : '',
        (b.querySelector('textarea')?.value ?? b.innerText).slice(0, 60)])
    const full = () => {
      const hovered = document.querySelectorAll(':hover')
      return {
        now: Date.now(),
        hash: decodeURIComponent(location.hash),
        title: (document.querySelector('.page-title') as any)?.innerText,
        rightSidebar: document.querySelector('#right-sidebar')?.className,
        theme: document.querySelector('.theme-inner')?.className,
        window: [innerWidth, innerHeight],
        hovered: node(hovered[hovered.length - 1]),
        active: node(document.activeElement),
        textareas: [...document.querySelectorAll('textarea')].map((t: any) => [t.id, t.value.slice(0, 60)]),
        poppers: [...document.querySelectorAll('.tippy-popper')].map((e: any) => e.innerText.slice(0, 80)),
        containers: [...document.querySelectorAll('.page-blocks-inner')].map(e => ({
          where: where(e), blocks: e.querySelectorAll('.ls-block').length, content: node(e.firstElementChild),
        })),
        blocks: blocks().map(b => {
          const ancestors: any[] = []
          for (let e = b.parentElement; e && e.id !== 'root'; e = e.parentElement) {
            if (e.id || e.className) ancestors.push(node(e))
          }
          return {
            id: b.getAttribute('blockid'), domId: b.id, className: b.className, where: where(b),
            visible: b.getBoundingClientRect().height > 0, editing: !!b.querySelector('textarea'),
            text: (b.querySelector('textarea')?.value ?? b.innerText).slice(0, 120), ancestors,
          }
        }),
      }
    }
    w.__probe = { brief, full, timeline: [] }
    let last = ''
    new MutationObserver(() => {
      const ids = JSON.stringify(blocks().map(b => [b.getAttribute('blockid'), where(b)]))
      if (ids !== last) {
        last = ids
        w.__probe.timeline.push([Date.now(), decodeURIComponent(location.hash).slice(0, 80), brief()])
      }
    }).observe(document.body, { childList: true, subtree: true })
  })
}

async function probeStorage(page: Page, graphDir: string, names: string[]) {
  const db = await page.evaluate(async (names) => {
    const api = (window as any).logseq.api
    const result: any = {}
    for (const name of names) {
      try {
        const tree = await api.get_page_blocks_tree(name)
        result[name] = (tree || []).map((b: any) =>
          ({ uuid: b.uuid, content: b.content, preBlock: b['preBlock?'], children: b.children?.length }))
      } catch (e) {
        result[name] = String(e)
      }
    }
    return result
  }, names)
  const dir = path.join(graphDir, 'pages')
  const files = (fs.existsSync(dir) ? fs.readdirSync(dir) : [])
    .filter(file => names.some(name => file.normalize('NFC').startsWith(name.normalize('NFC'))))
    .map(file => ({
      file, mtime: fs.statSync(path.join(dir, file)).mtimeMs, content: fs.readFileSync(path.join(dir, file), 'utf8'),
    }))
  return { now: Date.now(), db, files }
}

test('Search page and blocks (diacritics)', async ({ page, block, graphDir }) => {
  test.setTimeout(240000)
  await installProbe(page)
  const counts: number[] = []

  // The first round is the original test, in the original order and at the original pace.
  // The next ones only repeat it, within this test to keep the shards as they are.
  for (let round = 0; round < PROBE_ROUNDS; round++) {
    const rand = randomString(20)
    const target = 'Einführung in die Allgemeine Sprachwissenschaft' + rand
    const steps: any[] = []
    const step = async (name: string) => steps.push([name, Date.now(),
      await page.evaluate(() => (window as any).__probe.brief())])

    await page.evaluate(() => { (window as any).__probe.timeline.length = 0 })
    await step('start')

    // diacritic opening test
    const first = await createRandomPage(page)
    await step('first page created')

    await block.mustType('[[' + target + ']] diacritic-block-1', { delay: 10 })
    await step('first page typed')
    await page.waitForTimeout(500)
    await page.keyboard.press(hotkeyOpenLink, { delay: 10 })
    await step('link opened')
    await page.waitForTimeout(500)

    const pageTitle = page.locator('.page-title').first()
    expect(await pageTitle.innerText()).toEqual(target)

    await page.waitForTimeout(500)
    await step('before typing')

    // build target Page with diacritics
    await block.activeEditing(0)
    await block.mustType('Diacritic title test content', { delay: 10 })

    // this is what `block.enterNext()` counts
    const count = await page.locator('.page-blocks-inner .ls-block').count()
    counts.push(count)
    await step('typed')

    if (count !== 1) {
      probeLog(`round ${round} count=${count} BEFORE-ENTER`, await page.evaluate(() => (window as any).__probe.full()))
      probeLog(`round ${round} STORAGE-BEFORE-ENTER`, await probeStorage(page, graphDir, [first, target]))
      for (let i = 1; i <= 10; i++) {
        await page.waitForTimeout(100)
        probeLog(`round ${round} +${i * 100}ms`, await page.evaluate(() => (window as any).__probe.brief()))
      }
      await page.screenshot({ path: `e2e-dump/probe-round-${round}.png` })
    }

    await page.press('textarea >> nth=0', 'Enter')
    await page.waitForTimeout(300)
    await step('enter pressed')

    if (count !== 1) {
      probeLog(`round ${round} AFTER-ENTER`, await page.evaluate(() => (window as any).__probe.full()))
      await page.waitForTimeout(3000) // enough for the file to be written and noticed by the watcher
      probeLog(`round ${round} STORAGE-AFTER-ENTER`, await probeStorage(page, graphDir, [first, target]))
      await step('3s later')
    }
    // the first round as well, to have a normal one to compare with
    if (count !== 1 || round === 0) {
      probeLog(`round ${round} count=${count} STEPS`, steps)
      probeLog(`round ${round} count=${count} TIMELINE`,
        await page.evaluate(() => (window as any).__probe.timeline))
    }

    if (count === 1) {
      await block.mustType('[[' + target + ']] diacritic-block-2', { delay: 10 })
    }
    await page.keyboard.press(hotkeyBack)

    if (round === 0) {
      // check if diacritics are indexed
      await searchPage(page, target)
    }
    await closeSearchBox(page)
  }
  probeLog('SUMMARY counts per round', counts)
})

test('Search CJK', async ({ page, block }) => {
  const rand = randomString(20)

  // diacritic opening test
  await createRandomPage(page)

  await block.mustType('[[今日daytime进度条' + rand + ']] diacritic-block-1', { delay: 10 })
  await page.waitForTimeout(500)
  await page.keyboard.press(hotkeyOpenLink, { delay: 10 })
  await page.waitForTimeout(500)

  const pageTitle = page.locator('.page-title').first()
  expect(await pageTitle.innerText()).toEqual('今日daytime进度条' + rand)

  await page.waitForTimeout(500)

  // check if CJK are indexed
  const results = await searchPage(page, '进度')
  // await expect(results.length).toEqual(5) // 1 page + 1 block + 1 page content + new whiteboard
  await closeSearchBox(page)
})

async function alias_test(block: Block, page: Page, page_name: string, search_kws: string[]) {
  await createRandomPage(page)

  const rand = randomString(10)
  let target_name = page_name + ' target ' + rand
  let alias_name = page_name + ' alias ' + rand
  let alias_test_content_1 = randomString(20)
  let alias_test_content_2 = randomString(20)
  let alias_test_content_3 = randomString(20)

  await page.type('textarea >> nth=0', '[[' + target_name)
  await page.keyboard.press(hotkeyOpenLink)

  await lastBlock(page)

  // build target Page with alias
  // the target page will contains the content in
  //   alias_test_content_1,
  //   alias_test_content_2, and
  //   alias_test_content_3 sequentially, to validate the target page state
  await setPageProperty(page, 'alias', alias_name)
  await page.waitForTimeout(200)
  await block.activeEditing(1)
  await page.type('textarea >> nth=0', alias_test_content_1)
  await lastBlock(page)
  page.keyboard.press(hotkeyBack)

  await page.waitForNavigation()
  await block.escapeEditing()
  // create alias ref in origin Page
  await block.activeEditing(0)
  await block.enterNext()
  await page.type('textarea >> nth=0', '[[' + alias_name, { delay: 20 })
  await page.keyboard.press('Enter') // Enter for finishing selection
  await page.waitForTimeout(100)

  page.keyboard.press(hotkeyOpenLink)
  await page.waitForNavigation()
  await block.escapeEditing()

  // shortcut opening test
  await block.activeEditing(1)
  expect(await page.inputValue('textarea >> nth=0')).toBe(alias_test_content_1)

  await enterNextBlock(page)
  await page.type('textarea >> nth=0', alias_test_content_2)
  page.keyboard.press(hotkeyBack)

  await page.waitForNavigation()
  await block.escapeEditing()
  // pressing enter on alias opening test
  await block.activeEditing(1)
  await page.press('textarea >> nth=0', 'ArrowLeft')
  await page.press('textarea >> nth=0', 'ArrowLeft')
  await page.press('textarea >> nth=0', 'ArrowLeft')
  page.press('textarea >> nth=0', 'Enter')
  await page.waitForNavigation()
  await block.escapeEditing()
  await block.activeEditing(2)
  expect(await page.inputValue('textarea >> nth=0')).toBe(alias_test_content_2)
  await newInnerBlock(page)
  await page.type('textarea >> nth=0', alias_test_content_3)
  page.keyboard.press(hotkeyBack)

  await page.waitForNavigation()
  await block.escapeEditing()
  // clicking alias ref opening test
  await block.activeEditing(1)
  await block.enterNext()
  await page.waitForSelector('.page-blocks-inner .ls-block .page-ref >> nth=-1')
  await page.click('.page-blocks-inner .ls-block .page-ref >> nth=-1')
  await lastBlock(page)
  expect(await page.inputValue('textarea >> nth=0')).toBe(alias_test_content_3)

  // TODO: test alias from graph clicking

  // test alias from search
  for (let kw of search_kws) {
    let kw_name = kw + ' alias ' + rand

    const results = await searchPage(page, kw_name)

    // test search results
    expect(await results[0].innerText()).toContain(alias_name.normalize('NFKC'))

    // test search entering (page)
    page.keyboard.press("Enter")
    await page.waitForNavigation()
    await page.waitForSelector('.ls-block span.inline')

    // test search clicking (block)
    await searchPage(page, kw_name)
  }
}

test.skip('page diacritic alias', async ({ block, page }) => {
  await alias_test(block, page, "ü", ["ü", "ü", "Ü"])
})
