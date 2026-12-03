import { strict as assert } from 'node:assert'
import { test } from 'node:test'
import { chromium } from 'playwright-core'
import { preview } from 'vite'

// Run npm ci, npm run build, then CHROME_PATH=/path/to/chrome node --test tests/document-version.test.mjs.
// Real Chromium and production editor, with a controlled HTTP boundary for races and lost responses.
test('document editor preserves drafts across saves, conflicts, restore and uncertain outcomes', async t => {
  const server = await preview({ preview: { port: 0, host: '127.0.0.1' } })
  t.after(() => new Promise(resolve => server.httpServer.close(resolve)))
  const browser = await chromium.launch({
    executablePath: process.env.CHROME_PATH || undefined,
    channel: process.env.CHROME_PATH ? undefined : 'chrome'
  })
  t.after(() => browser.close())
  const context = await browser.newContext()
  await context.addInitScript(() => localStorage.setItem('accessToken', 'browser-test'))
  const base = 'http://127.0.0.1:' + server.httpServer.address().port
  let current = { id: '42', title: '会议', version: 3, content: '周三' }
  let delayNext
  let holdNextRead
  let dropResponse = false
  const writes = []
  await context.route('**/api/**', async route => {
    const req = route.request()
    const path = new URL(req.url()).pathname
    const reply = (data, status = 200) => route.fulfill({ status, json: { code: status, data } })
    if (path === '/api/documents/42' && req.method() === 'GET') {
      if (holdNextRead) {
        const wait = holdNextRead
        holdNextRead = null
        await wait
      }
      return reply(current)
    }
    if (path.endsWith('/versions')) return reply([{ id: '1', versionNumber: 1, createTime: Date.now() }])
    if (req.method() === 'PUT' || path.endsWith('/restore/1')) {
      const body = req.postDataJSON()
      writes.push({ path, body })
      if (delayNext) {
        const wait = delayNext
        delayNext = null
        await wait
      }
      if (body.baseVersion !== current.version) return reply({ errorCode: 'DOCUMENT_VERSION_CONFLICT', currentVersion: current.version }, 409)
      current = { ...current, version: current.version + 1, content: body.content ?? '初稿' }
      if (dropResponse) {
        dropResponse = false
        return route.abort('timedout')
      }
      return reply(current)
    }
    if (path.endsWith('/models')) return reply([])
    if (path.includes('/async/jobs/')) return reply({ status: 'success', result: { summary: '', keywords: [] } })
    if (path.includes('/async/')) return reply({ jobId: '1' })
    return reply({})
  })
  async function open() {
    const page = await context.newPage()
    await page.goto(base + '/editor/42')
    await page.locator('.paper[contenteditable=true]').waitFor()
    return page
  }
  const a = await open()
  const b = await open()
  const paper = page => page.locator('.paper')
  const save = page => page.getByRole('button', { name: '手动保存' })
  async function restore(page, confirm) {
    await page.getByRole('button', { name: '查看版本历史' }).click()
    await page.getByRole('button', { name: '恢复此版本' }).click()
    const box = page.locator('.el-message-box')
    await box.getByText(/当前未保存的修改将丢失/).waitFor()
    const buttons = box.locator('.el-message-box__btns button')
    await (confirm ? buttons.last() : buttons.first()).click()
  }

  await t.test('A08 guards duplicate saves and keeps input typed while saving', async () => {
    let release
    delayNext = new Promise(resolve => { release = resolve })
    await paper(a).fill('周四')
    const sent = a.waitForRequest(req => req.method() === 'PUT')
    await save(a).evaluate(button => { button.click(); button.click() })
    await sent
    await paper(a).fill('周四，补充议程')
    release()
    await a.getByText('已保存 V4', { exact: true }).waitFor()
    assert.equal(writes.length, 1)
    assert.deepEqual(writes[0].body, { baseVersion: 3, content: '周四' })
    assert.equal(await paper(a).innerText(), '周四，补充议程')
    assert.equal(await a.locator('.save-status').innerText(), '修改未保存')
  })
  await t.test('A01 stale save requires explicit review before submitting merged draft', async () => {
    await paper(b).fill('周三，301')
    await save(b).click()
    const accept = b.getByRole('button', { name: /已核对，基于 V4/ })
    await accept.waitFor()
    assert.equal(await b.getByLabel('服务器正文').inputValue(), '周四')
    assert.equal(await paper(b).innerText(), '周三，301')
    assert.equal(await save(b).isDisabled(), true)
    assert.equal(current.content, '周四')
    await paper(b).fill('周四，301')
    await accept.click()
    assert.equal(writes.length, 2)
    await save(b).click()
    await b.getByText('已保存 V5', { exact: true }).waitFor()
    assert.deepEqual(writes[2].body, { baseVersion: 4, content: '周四，301' })
  })
  await t.test('A04 stale restore and A08 cancel preserve the draft', async () => {
    await restore(a, false)
    assert.equal(writes.length, 3)
    assert.equal(await paper(a).innerText(), '周四，补充议程')
    await a.getByRole('button', { name: '恢复此版本' }).click()
    await a.locator('.el-message-box__btns button').last().click()
    await a.getByRole('button', { name: /已核对，基于 V5/ }).waitFor()
    assert.equal(writes[3].body.baseVersion, 4)
    assert.equal(await paper(a).innerText(), '周四，补充议程')
    assert.equal(current.content, '周四，301')
  })
  await t.test('A08 accepted restore and lost response use the confirmed server version', async () => {
    await restore(b, true)
    await b.getByText('已恢复为 V6', { exact: true }).waitFor()
    assert.equal(await paper(b).innerText(), '初稿')
    await paper(b).fill('恢复后编辑')
    dropResponse = true
    await save(b).click()
    await b.getByRole('button', { name: /已核对，基于 V7/ }).waitFor()
    assert.equal(await b.getByLabel('服务器正文').inputValue(), current.content)
    assert.equal(await paper(b).innerText(), current.content)
    assert.equal(writes.at(-1).body.baseVersion, 6)
    assert.equal(writes.length, 6)
  })
  await t.test('A13 collaboration preserves a dirty draft on polling and auto-saves with the reviewed version', async () => {
    const c = await open()
    await c.clock.install()
    let release
    holdNextRead = new Promise(resolve => { release = resolve })
    const poll = c.waitForRequest(req => req.method() === 'GET' && req.url().endsWith('/api/documents/42'))
    await c.getByRole('button', { name: '加入协作' }).click()
    await poll
    current = { ...current, version: 8, content: '他人更新' }
    await paper(c).fill('我的未保存草稿')
    release()
    const accept = c.getByRole('button', { name: /已核对，基于 V8/ })
    await accept.waitFor()
    assert.equal(await paper(c).innerText(), '我的未保存草稿')
    assert.equal(await save(c).isDisabled(), true)
    await accept.click()
    await c.clock.fastForward(1800)
    assert.equal(current.version, 8)
    await paper(c).fill('合并后的协作草稿')
    await c.getByText('已保存 V9', { exact: true }).waitFor()
    assert.deepEqual(writes.at(-1).body, { baseVersion: 8, content: '合并后的协作草稿' })
    await c.close()
  })
})
