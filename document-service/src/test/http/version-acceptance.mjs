import assert from 'node:assert/strict'
import { request, ok } from './local-http.mjs'

const doc = await ok('POST', '', { title: '会议', category: '项目', tags: ['甲'] })
const path = '/' + doc.id
const save = (version, content, user) => request('PUT', path, { baseVersion: version, content }, user)
const get = () => ok('GET', path)
const history = () => ok('GET', path + '/versions')
const ordered = versions => versions.map(v => [v.versionNumber, v.content])
if (process.argv.includes('--baseline')) {
  await ok('PUT', path, { content: '周三，地点待定' })
  const opened = (await get()).version
  const a = await save(opened, '周四，地点待定')
  const b = await save(opened, '周三，301室')
  const latest = await get(), versions = await history()
  assert.equal(a.code, 200)
  assert.equal(b.code, 200)
  assert.equal(latest.content, '周三，301室')
  assert.equal(versions.filter(v => v.versionNumber === 1).length, 2)
  console.log(JSON.stringify({baseline:true,id:doc.id, opened, responses:[a.status,b.status],current:latest.content,version:latest.version,history:ordered(versions)}))
} else {
  assert.equal(doc.version,1)
  assert.equal(doc.content,'')
  await ok('PUT', path, { baseVersion:1, content:'B' })
  await ok('PUT', path, { baseVersion:2, content:'C' })
  const conflict = await save(2,'旧草稿')
  assert.equal(conflict.status,409)
  assert.deepEqual(conflict.data,{ baseVersion:2, currentVersion:3, errorCode:'DOCUMENT_VERSION_CONFLICT' })
  const recovered = await ok('POST',path+'/restore/1',{baseVersion:3})
  assert.equal(recovered.version,4)
  const [restored] = await history()
  assert.equal(restored.restoredFromVersion,1)
  assert.equal(String(restored.createdBy),'101')
  assert.deepEqual(ordered(await history()),[[4,''],[3,'C'],[2,'B'],[1,'']])
  assert.equal((await request('POST',path+'/restore/1',{baseVersion:3})).status,409)
  console.log('A01 / A03 / stale restore passed: ' + doc.id)

  await ok('POST',path+'/collaborators/102?role=editor')
  let version = 4
  const rounds = 50
  for (let i=0;i<rounds;i++) {
    const inputs = ['winner-A-'+i, 'winner-B-'+i]
    const results = await Promise.all([save(version,inputs[0]), save(version,inputs[1],102)])
    assert.deepEqual(results.map(r=>r.status).sort(),[200,409])
    const winner = results.findIndex(r=>r.status===200)
    const stored = await get()
    assert.equal(stored.version,++version)
    assert.equal(stored.content,inputs[winner])
  }
  assert.equal((await history()).length, version)
  console.log('A02 passed: 50 pairs of simultaneous client requests')
  const race = await Promise.all([save(version,'concurrent'), request('POST',path+'/restore/2',{baseVersion:version},102)])
  assert.deepEqual(race.map(r=>r.status).sort(),[200,409])
  assert.equal((await get()).content,race[0].status===200?'concurrent':'B')
  version++
  console.log('A04 concurrent save/restore passed')

  await ok('POST',path+'/collaborators/103?role=viewer')
  for (const [user,status] of [[103,403],[104,403],[0,401]]) {
    const denied = await save(version,'no',user)
    assert.equal(denied.status,status)
    assert.equal(denied.data?.currentVersion,undefined)
  }
  for (const baseVersion of [undefined,0,-1,'bad']) {
    assert.equal((await request('PUT',path,{baseVersion,content:'no'})).status,400)
  }
  assert.equal((await request('POST',path+'/restore/99999',{baseVersion:version})).status,404)
  const rich = '<p>周四 📚</p>'
  await ok('PUT',path,{baseVersion:version++,content:rich})
  const metadata = await ok('PUT',path,{baseVersion:version++,title:'已改标题'})
  assert.equal(metadata.content,rich)
  assert.equal(metadata.category,'项目')
  assert.deepEqual(metadata.tags,['甲'])
  await ok('PUT',path,{baseVersion:version++,content:''})
  const limit = 1024*1024
  const large = '字'.repeat(Math.floor(limit/3))+'a'.repeat(limit%3)
  assert.equal(Buffer.byteLength(large),limit)
  assert.equal((await save(version,large)).status,200)
  version++
  assert.equal((await save(version,large+'a')).status,413)
  const untouched = await get()
  assert.equal(untouched.version,version)
  assert.equal(untouched.content,large)
  assert.equal((await history()).length,version)
  await ok('DELETE',path)
  assert.equal((await save(version,'no')).status,404)
  console.log('A06 / A07 passed')
}
