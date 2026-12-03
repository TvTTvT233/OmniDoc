import assert from 'node:assert/strict'
import { execFileSync } from 'node:child_process'
import { ok, request, testToken } from './local-http.mjs'

// Deliberately restricted to the disposable local integration schema.
const mysql = stmt => execFileSync('docker', [
  'exec','-i','-e','MYSQL_PWD','od-qa-db','mysql','-uroot','-N','-B','integrated'
], { input:stmt, encoding:'utf8' }).trim()
const document = await ok('POST','',{title:'before',category:'验收'})
assert.match(document.id,/^[a-zA-Z0-9_-]+$/)
const path = '/' + document.id
const current = () => ok('GET',path)
const versions = () => ok('GET',path+'/versions')
const before = await current()
for (const phase of ['BEFORE','AFTER']) {
  const name = 'qa_fail_' + phase.toLowerCase()
  mysql(`CREATE TRIGGER ${name} ${phase} INSERT ON document_version FOR EACH ROW
    BEGIN
      IF NEW.document_id='${document.id}' THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT='QA injected snapshot failure';
      END IF;
    END`.replace('CREATE TRIGGER','DELIMITER //\nCREATE TRIGGER')+'//\nDELIMITER ;\n')
  try {
    const failed = await request('PUT',path,{baseVersion:1,title:'after',content:'after'})
    assert.ok(failed.status >= 400 || failed.code !== 200)
    const version = await current()
    assert.deepEqual([version.version,version.title,version.content],[before.version,before.title,before.content])
    assert.equal((await versions()).length,1)
    assert.equal(mysql(`SELECT CONCAT(version,':',title) FROM document WHERE id='${document.id}'`),'1:before')
  } finally {
    mysql('DROP TRIGGER '+name)
  }
}
console.log('A05 passed: both BEFORE INSERT and AFTER INSERT faults rolled back in MySQL')

await ok('PUT',path,{baseVersion:1,title:'pair-2',content:'pair-2'})
const updates = async () => {
  for (let base=2;base<24;base++) {
    const value='pair-'+(base+1)
    await ok('PUT',path,{baseVersion:base,title:value,content:value})
  }
}
const reads = async () => {
  for (let i=0;i<30;i++) {
    const version = await current()
    assert.deepEqual([version.title,version.content],Array(2).fill('pair-'+version.version))
  }
}
await Promise.all([updates(), reads(), reads()])
const list = await ok('GET','/user/101')
assert.ok(list.some(item => item.id===document.id))
assert.ok((await ok('GET','/search?keyword=pair-24')).some(item=>item.id===document.id))
assert.equal((await request('GET',path+'/storage')).status,410)
console.log('A13 coherent reads, list/search, retired storage endpoint passed')

const fileUrl = 'http://127.0.0.1:28082/api/files'
const original = 'Original file content for import QA.'
const form = new FormData()
form.set('file',new Blob([original],{type:'text/plain'}),'qa-import.txt')
const headers = { Authorization:'Bearer '+testToken(101) }
const uploaded = await fetch(fileUrl+'/upload',{method:'POST',headers,body:form}).then(r=>r.json())
assert.equal(uploaded.code,200,JSON.stringify(uploaded))
const fileId = uploaded.data.fileId
const download = async () => {
  const res = await fetch(fileUrl+'/download/'+fileId,{headers})
  assert.equal(res.status,200)
  assert.equal(await res.text(),original)
}
await download()
const imported = await ok('POST','',{title:'导入',fileId})
assert.equal(imported.importStatus,'SUCCESS')
assert.equal(imported.content.trim(),original)
const failedImport = await ok('POST','',{title:'无法导入',fileId:'qa-missing-file'})
assert.equal(failedImport.importStatus,'FAILED')
await ok('DELETE','/'+imported.id)
await download()
console.log('A09 original file upload/download, import status and deletion isolation passed')
