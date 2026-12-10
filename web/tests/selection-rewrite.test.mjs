import assert from 'node:assert/strict'
import { test } from 'node:test'
import { chromium } from 'playwright-core'
import { preview } from 'vite'

// Build the web app first. The HTTP fixture holds the Agent job result until released.
test('editor selection rewrites', async t => {
  const server = await preview({ preview: { host: '127.0.0.1', port: 0 } })
  const browser = await chromium.launch(process.env.CHROME_PATH
    ? { executablePath: process.env.CHROME_PATH } : { channel: 'chrome' })
  t.after(async () => {
    await browser.close()
    await new Promise(resolve => server.httpServer.close(resolve))
  })

  async function setup(t, body, content = '建议文本') {
    const page = await browser.newPage()
    page.setDefaultTimeout(8000)
    let release, submitted, saved
    const pending = new Promise(resolve => { release = resolve })
    t.after(async () => { release(); await page.close() })
    await page.addInitScript(() => localStorage.setItem('accessToken', 'test'))
    await page.route('**/api/**', async route => {
      const req = route.request()
      const path = new URL(req.url()).pathname
      let data = {}
      if (path === '/api/documents/42') {
        if (req.method() === 'PUT') saved = req.postDataJSON()
        data = { title: '编辑测试', version: saved ? 2 : 1, content: saved?.content ?? body }
      } else if (path.endsWith('/async/agent/execute')) {
        submitted = req.postDataJSON().context
        data = { jobId: 'rewrite' }
      } else if (path.endsWith('/async/jobs/rewrite')) {
        await pending
        data = { status: 'success', result: { answer: '完成',
          toolResults: [{ status: 'success', toolName: 'document-write', data: {
            requiresFrontendWrite: true, content, writeMode: 'replace-selection',
            selectionText: submitted.selectedText
          } }] } }
      } else if (path.includes('/async/jobs/')) data = { status: 'success', result: { keywords: [], summary: '摘要' } }
      else if (path.includes('/async/')) data = { jobId: 'other' }
      else if (path.endsWith('/models')) data = []
      await route.fulfill({ json: { code: 200, data } })
    })
    await page.goto('http://127.0.0.1:' + server.httpServer.address().port + '/editor/42')
    const paper = page.locator('.paper[contenteditable=true]')
    await paper.waitFor()
    const card = page.getByRole('region', { name: '选区改写建议' })
    const button = name => page.getByRole('button', { name, exact: true })
    async function select(paragraph, start, end) {
      await paper.locator('p').nth(paragraph).evaluate((block, offsets) => {
        const walker = document.createTreeWalker(block, NodeFilter.SHOW_TEXT)
        const range = document.createRange()
        let node, at = 0, started = false
        while ((node = walker.nextNode())) {
          const next = at + node.length
          if (!started && offsets[0] < next) {
            range.setStart(node, offsets[0] - at)
            started = true
          }
          if (started && offsets[1] <= next) {
            range.setEnd(node, offsets[1] - at)
            break
          }
          at = next
        }
        const selection = window.getSelection()
        selection.removeAllRanges()
        selection.addRange(range)
        block.dispatchEvent(new MouseEvent('mouseup', { bubbles: true }))
      }, [start, end])
    }
    async function request(text) {
      const polling = page.waitForRequest(req => req.url().endsWith('/async/jobs/rewrite'))
      await page.locator('.menu-opt').filter({ hasText: '润色' }).click()
      await polling
      assert.equal(submitted.selectedText, text)
      assert.equal(submitted.writeMode, 'replace-selection')
    }
    async function edit(index, text) {
      await paper.locator('p').nth(index).evaluate((p, value) => {
        p.textContent = value
        p.dispatchEvent(new Event('input', { bubbles: true }))
      }, text)
    }
    const html = () => paper.innerHTML()
    return { page, card, paper, button, select, request, release, edit, html, saved: () => saved }
  }

  await t.test('duplicate sentences: preview, then replace only the second occurrence and save', async t => {
    const body = '<p>相同原句</p><p>相同原句</p>'
    const e = await setup(t, body)
    await e.select(1, 0, 4)
    await e.request('相同原句')
    e.release()
    await e.card.waitFor()
    assert.equal(await e.html(), body)
    await e.button('应用改写').click()
    const expected = '<p>相同原句</p><p>建议文本</p>'
    assert.equal(await e.html(), expected)
    await e.button('手动保存').click()
    await e.page.getByText('已保存 V2', { exact: true }).waitFor()
    assert.deepEqual(e.saved(), { baseVersion: 1, content: expected })
  })
  await t.test('selection spanning a bold run preserves surrounding markup', async t => {
    const e = await setup(t, '<p><i>前</i>甲<b>乙丙</b>丁<em>后</em></p>', '新<字>')
    await e.select(0, 1, 5)
    await e.request('甲乙丙丁')
    e.release()
    await e.button('应用改写').click()
    assert.equal(await e.html(), '<p><i>前</i>新&lt;字&gt;<em>后</em></p>')
  })
  await t.test('unrelated edits and a moved UI selection during the request survive', async t => {
    const e = await setup(t, '<p>草案</p><p>目标</p>')
    await e.select(1, 0, 2)
    await e.request('目标')
    await e.edit(0, '用户的新稿')
    await e.select(0, 0, 2)
    e.release()
    await e.button('应用改写').click()
    assert.equal(await e.html(), '<p>用户的新稿</p><p>建议文本</p>')
  })
  await t.test('changed target: retain draft and suggestion, require reselect and confirmation', async t => {
    const e = await setup(t, '<p>原句</p><p>原句</p>')
    await e.select(1, 0, 2)
    await e.request('原句')
    await e.edit(1, '人工修订')
    e.release()
    await e.button('使用当前选区').waitFor()
    assert.equal(await e.html(), '<p>原句</p><p>人工修订</p>')
    assert.ok((await e.card.innerText()).includes('建议文本'))
    await e.select(1, 0, 4)
    await e.button('使用当前选区').click()
    assert.equal(await e.html(), '<p>原句</p><p>人工修订</p>')
    await e.button('应用改写').click()
    assert.equal(await e.html(), '<p>原句</p><p>建议文本</p>')
  })
  await t.test('edit after preview is rechecked at confirmation; discard preserves the draft', async t => {
    const e = await setup(t, '<p>原句</p>')
    await e.select(0, 0, 2)
    await e.request('原句')
    e.release()
    await e.button('应用改写').waitFor()
    await e.edit(0, '新稿')
    await e.button('应用改写').click()
    await e.button('使用当前选区').waitFor()
    await e.button('放弃建议').click()
    assert.equal(await e.html(), '<p>新稿</p>')
  })
  await t.test('formatting edited inside the pending range is kept even if the words still match', async t => {
    const e = await setup(t, '<p>甲<b>乙</b>丙</p>')
    await e.select(0, 0, 3)
    await e.request('甲乙丙')
    await e.paper.locator('b').evaluate(b => {
      const em = document.createElement('em')
      em.textContent = b.textContent
      b.replaceWith(em)
    })
    e.release()
    await e.button('使用当前选区').waitFor()
    assert.equal(await e.html(), '<p>甲<em>乙</em>丙</p>')
  })
})
