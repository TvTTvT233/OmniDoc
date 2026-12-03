import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import path from 'node:path'
import { pathToFileURL } from 'node:url'
import { test } from 'node:test'
import { chromium } from 'playwright-core'
import { preview } from 'vite'

// Opt-in isolated integration environment. Build the UI and start the document service first.
// QA_DOCUMENT_URL=http://127.0.0.1:28184/api/documents, OMNIDOC_JWT_SECRET and MYSQL_PWD required.
test('two browser sessions resolve a conflict against the local document service and MySQL', {
  skip: !process.env.QA_DOCUMENT_URL
}, async t => {
  const backend = new URL(process.env.QA_DOCUMENT_URL)
  assert.ok(['127.0.0.1', 'localhost'].includes(backend.hostname))
  assert.equal(backend.pathname, '/api/documents')
  const helpers = process.env.QA_HTTP_HELPER
    ? pathToFileURL(path.resolve(process.env.QA_HTTP_HELPER))
    : new URL('../../document-service/src/test/http/local-http.mjs', import.meta.url)
  const { testToken, ok } = await import(helpers.href)
  const doc = await ok('POST', '', { title: 'browser edit conflict', category: 'browser-smoke' })
  assert.match(doc.id, /^[A-Za-z0-9_-]+$/)
  const resource = '/' + doc.id
  await ok('POST', resource + '/collaborators/102?role=editor')
  await ok('PUT', resource, { baseVersion: 1, content: '周三' })
  await ok('PUT', resource, { baseVersion: 2, content: '周三开会，地点待定' })

  const server = await preview({ preview: { host: '127.0.0.1', port: 0,
    proxy: { '/api/documents': { target: backend.origin, changeOrigin: true } }
  } })
  t.after(() => new Promise(resolve => server.httpServer.close(resolve)))
  const browser = await chromium.launch({ channel: process.env.CHROME_PATH ? undefined : 'chrome',
    executablePath: process.env.CHROME_PATH || undefined })
  t.after(() => browser.close())
  const writes = []
  async function open(userId) {
    const ctx = await browser.newContext()
    await ctx.addInitScript(({ userId, token }) => {
      localStorage.setItem('accessToken', token)
      localStorage.setItem('userId', String(userId))
    }, { userId, token: testToken(userId) })
    await ctx.route('**/api/**', async route => {
      const url = new URL(route.request().url())
      if (url.pathname.startsWith('/api/documents')) return route.continue()
      let data = {}
      if (url.pathname.endsWith('/models')) data = []
      else if (url.pathname.includes('/async/jobs/')) data = { status: 'success', result: { summary: '', keywords: [] } }
      else if (url.pathname.includes('/async/')) data = { jobId: 'unused-model' }
      return route.fulfill({ json: { code: 200, data } })
    })
    const page = await ctx.newPage()
    await page.goto('http://127.0.0.1:' + server.httpServer.address().port + '/editor/' + doc.id)
    await page.locator('.paper[contenteditable=true]').waitFor()
    assert.equal(await page.locator('.paper').innerText(), '周三开会，地点待定')
    return page
  }
  async function save(page) {
    const response = page.waitForResponse(res => res.request().method() === 'PUT' &&
      new URL(res.url()).pathname === '/api/documents' + resource)
    await page.getByRole('button', { name: '手动保存' }).click()
    const res = await response
    writes.push({ baseVersion: res.request().postDataJSON().baseVersion, status: res.status() })
    return res.json()
  }
  const a = await open(101)
  const b = await open(102)
  await a.locator('.paper').fill('周四开会，地点待定')
  assert.equal((await save(a)).data.version, 4)
  await b.locator('.paper').fill('周三开会，地点为301')
  const conflict = await save(b)
  assert.equal(conflict.data.errorCode, 'DOCUMENT_VERSION_CONFLICT')
  assert.equal(conflict.data.currentVersion, 4)
  const accept = b.getByRole('button', { name: /已核对，基于 V4/ })
  await accept.waitFor()
  assert.equal(await b.getByLabel('服务器正文').inputValue(), '周四开会，地点待定')
  assert.equal(await b.locator('.paper').innerText(), '周三开会，地点为301')
  const merged = '周四开会，地点为301'
  await b.locator('.paper').fill(merged)
  await accept.click()
  assert.equal((await save(b)).data.version, 5)
  assert.deepEqual(writes, [{baseVersion:3,status:200}, {baseVersion:3,status:409}, {baseVersion:4,status:200}])
  const final = await ok('GET', resource)
  assert.equal(final.version, 5)
  assert.equal(final.content, merged)
  const rows = execFileSync('docker', [
    'exec', '-i', '-e', 'MYSQL_PWD', 'od-qa-db', 'mysql', '-uroot', '-N', '-B', 'integrated'
  ], {input: `SELECT d.version, v.version_number, HEX(v.content) FROM document d
           JOIN document_version v ON v.document_id=d.id WHERE d.id='${doc.id}'
           ORDER BY v.version_number`, encoding:'utf8'}).trimEnd().split('\n')
  assert.equal(rows.length, 5)
  const decoded = rows.map(row => row.trimEnd().split('\t'))
  assert.deepEqual(decoded.map(row => Number(row[1])), [1, 2, 3, 4, 5])
  assert.equal(decoded[4][0], '5')
  assert.equal(Buffer.from(decoded[4][2], 'hex').toString(), merged)
  t.diagnostic(JSON.stringify({ documentId: doc.id, writes, history: [1,2,3,4,5], current: final.version, body: merged }))
})
