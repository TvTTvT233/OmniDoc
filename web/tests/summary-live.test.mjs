import assert from 'node:assert/strict'
import {test} from 'node:test'
import {chromium} from 'playwright-core'
import {preview} from 'vite'

test('editor resumes the same submission after response loss and poll timeout', {
  skip: !process.env.QA_SUMMARY_TAG
}, async t => {
  const tag = process.env.QA_SUMMARY_TAG
  const server = await preview({preview: {host: '127.0.0.1', port: 0}})
  t.after(() => new Promise(resolve => server.httpServer.close(resolve)))
  const browser = await chromium.launch({channel: 'chrome'})
  t.after(() => browser.close())
  const page = await browser.newPage()
  await page.addInitScript(token => {
    localStorage.setItem('accessToken', token)
    localStorage.setItem('userId', '1')
  }, process.env.QA_TOKEN)
  const submits = []
  const polls = []
  let injectTimeout = true
  let injectConflict = false
  let conflictStatus
  await page.route('**/api/**', async route => {
    const request = route.request()
    const url = new URL(request.url())
    if (url.pathname.endsWith('/async/summarize')) {
      const upstream = 'http://127.0.0.1:34803' + url.pathname + url.search
      if (injectConflict) {
        const response = await route.fetch({url: upstream,
          headers: {...request.headers(), 'idempotency-key': submits[0].key},
          postData: {...request.postDataJSON(), content: tag + ' changed'}
        })
        conflictStatus = response.status()
        return route.fulfill({response})
      }
      const response = await route.fetch({url: upstream})
      const job = (await response.json()).data.jobId
      submits.push({job, key: request.headers()['idempotency-key'], input: request.postDataJSON()})
      if (submits.length === 1) return route.abort('connectionreset')
      return route.fulfill({response})
    }
    const id = url.pathname.split('/').pop()
    if (url.pathname.includes('/async/jobs/') && id.startsWith('sum-')) {
      polls.push(id)
      if (injectTimeout) {
        injectTimeout = false
        await page.evaluate(() => { const now = Date.now.bind(Date); Date.now = () => now() + 301000 })
        return route.fulfill({json:{code:200,data:{status:'queued'}}})
      }
      const response = await route.fetch({url:'http://127.0.0.1:34803' + url.pathname})
      return route.fulfill({response})
    }
    let data = {}
    if (url.pathname.endsWith('/models')) data = []
    if (url.pathname === '/api/documents/' + tag) data = {title:'Fixture', content:tag, version:1}
    if (url.pathname.includes('/async/jobs/')) data = {status:'success',result:{keywords:[]}}
    else if (url.pathname.includes('/async/')) data = {jobId:'fixture-keywords'}
    return route.fulfill({json:{code:200,data}})
  })
  await page.goto('http://127.0.0.1:' + server.httpServer.address().port + '/editor/' + tag)
  const resume = page.getByRole('button',{name:'继续上次摘要'})
  await resume.waitFor()
  await resume.evaluate(el => {el.click(); el.click()})
  await page.getByText('查询中断，可继续查询').waitFor()
  assert.equal(submits.length,2)
  assert.deepEqual(submits[0],submits[1])
  await page.reload()
  await page.getByText('generated-1',{exact:true}).waitFor()
  assert.equal(submits.length,2)
  assert.deepEqual(new Set(polls),new Set([submits[0].job]))
  await page.getByRole('button',{name:'重新生成摘要'}).evaluate(el => {el.click(); el.click()})
  await page.getByText('generated-2',{exact:true}).waitFor()
  assert.equal(submits.length,3)
  assert.notEqual(submits[2].key,submits[0].key)
  assert.notEqual(submits[2].job,submits[0].job)
  injectConflict = true
  await page.getByRole('button',{name:'重新生成摘要'}).click()
  await page.getByText('摘要请求键冲突，请重新生成').waitFor()
  assert.equal(conflictStatus,409)
  t.diagnostic(JSON.stringify({submits,polls,conflictStatus}))
})
