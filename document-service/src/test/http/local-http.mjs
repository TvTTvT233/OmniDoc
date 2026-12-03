// Run against an isolated local HTTP service with disposable QA users and data.
import assert from 'node:assert/strict'
import { createHmac } from 'node:crypto'


const url = new URL(process.env.QA_DOCUMENT_URL ?? 'http://127.0.0.1:28084/api/documents')
if (!['127.0.0.1', 'localhost'].includes(url.hostname)) throw new Error('Use a local QA service')
const secret = process.env.OMNIDOC_JWT_SECRET
if (!secret) throw new Error('Set the isolated service signing secret')
const encode = value => Buffer.from(JSON.stringify(value)).toString('base64url')
export function testToken(userId) {
  const header = encode({ alg: 'HS256', typ: 'JWT' })
  const claims = encode({ userId, username: 'qa-' + userId, role: 'user', exp: Math.floor(Date.now()/1000) + 3600 })
  const payload = header + '.' + claims
  return payload + '.' + createHmac('sha256',secret).update(payload).digest('base64url')
}

export async function request(method, path, body, user = 101) {
  const headers = { 'Content-Type': 'application/json' }
  if (user) headers.Authorization = 'Bearer ' + testToken(user)
  const res = await fetch(url.href + path, { method, headers, body: JSON.stringify(body) })
  const raw = await res.text()
  return { status: res.status, ...(raw ? JSON.parse(raw) : {}) }
}
export async function ok(method, path, body, user) {
  const r = await request(method, path, body, user)
  assert.equal(r.status, 200, JSON.stringify(r).slice(0,450))
  assert.equal(r.code, 200, JSON.stringify(r).slice(0,450))
  return r.data
}
