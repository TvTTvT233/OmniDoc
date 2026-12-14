import { beforeEach, afterEach, describe, expect, it, vi } from 'vitest'

const mocks = vi.hoisted(() => ({ read: vi.fn() }))
vi.mock('../api/document', () => ({ docApi: { getDocDetail: mocks.read } }))

import {
  useCollaboration,
  FALLBACK_POLL_INTERVAL_MS,
  SSE_CLEAN_RECONNECT_DELAY_MS
} from './useCollaboration'

function createSseStream() {
  const encoder = new TextEncoder()
  let controllerRef = null
  const stream = new ReadableStream({
    start(controller) {
      controllerRef = controller
    }
  })
  return {
    response: {
      ok: true,
      status: 200,
      body: stream
    },
    pushEvent(eventType, payload) {
      const frame = `event: ${eventType}\ndata: ${JSON.stringify(payload)}\n\n`
      controllerRef.enqueue(encoder.encode(frame))
    },
    pushRawChunk(text) {
      controllerRef.enqueue(encoder.encode(text))
    },
    close() {
      controllerRef.close()
    }
  }
}

let collaboration

beforeEach(() => {
  vi.useFakeTimers()
  vi.resetAllMocks()
  localStorage.clear()
  document.body.innerHTML = '<div class="paper"><p>original</p></div>'
  mocks.read.mockResolvedValue({ data: { content: '<p>original</p>', version: 1 } })
})

afterEach(() => {
  collaboration?.stopCollaboration()
  collaboration = null
  vi.useRealTimers()
  vi.unstubAllGlobals()
  localStorage.clear()
  document.body.innerHTML = ''
})

describe('collaboration SSE stream, CAS saves, and truthful fallback states', () => {
  it('does not bypass the editor save callback or mark a failed save synced', async () => {
    const fetchMock = vi.fn().mockResolvedValue(undefined)
    vi.stubGlobal('fetch', fetchMock)
    const save = vi.fn().mockResolvedValue(false)

    collaboration = useCollaboration('doc', 'user', 'name', {
      saveDocument: save,
      acceptRemoteDocument: () => false
    })
    await collaboration.startCollaboration()
    const before = collaboration.lastSyncTime.value

    document.querySelector('.paper').innerHTML = '<p>draft</p>'
    document.querySelector('.paper').dispatchEvent(new Event('input'))
    await vi.advanceTimersByTimeAsync(1500)

    expect(save).toHaveBeenCalledWith('<p>draft</p>')
    // fetch is only used for GET /events SSE subscription, never for direct PUT document writes
    expect(fetchMock).not.toHaveBeenCalledWith(
      expect.anything(),
      expect.objectContaining({ method: 'PUT' })
    )
    expect(collaboration.lastSyncTime.value).toBe(before)
    expect(collaboration.connectionError.value).toContain('草稿已保留')
  })

  it('does not replace the body with an HTTP failure or a rejected remote revision during 30s fallback polling', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(undefined))
    mocks.read
      .mockRejectedValueOnce({ response: { status: 503 } })
      .mockResolvedValue({ data: { content: '<p>remote</p>', version: 2 } })
    const accept = vi.fn().mockReturnValue(false)

    collaboration = useCollaboration('doc', 'user', 'name', { acceptRemoteDocument: accept })
    await collaboration.startCollaboration()

    await vi.advanceTimersByTimeAsync(FALLBACK_POLL_INTERVAL_MS)
    expect(document.querySelector('.paper').textContent).toBe('original')
    expect(collaboration.connectionError.value).toContain('读取协作文档失败')

    await vi.advanceTimersByTimeAsync(FALLBACK_POLL_INTERVAL_MS)
    expect(accept).toHaveBeenCalledWith({ content: '<p>remote</p>', version: 2 })
    expect(document.querySelector('.paper').textContent).toBe('original')
    expect(collaboration.connectionError.value).toContain('本地草稿已保留')
  })

  it('subscribes to SSE with Authorization Bearer header and refreshes immediately on VERSION_UPDATED', async () => {
    localStorage.setItem('accessToken', 'tok-short')
    const sse = createSseStream()
    const fetchMock = vi.fn().mockResolvedValue(sse.response)
    vi.stubGlobal('fetch', fetchMock)

    mocks.read.mockResolvedValue({ data: { content: '<p>remote-v2</p>', version: 2 } })
    const accept = vi.fn((docData) => {
      document.querySelector('.paper').innerHTML = docData.content
      return true
    })

    collaboration = useCollaboration('doc-42', '1', 'alice', { acceptRemoteDocument: accept })
    await collaboration.startCollaboration()
    await vi.advanceTimersByTimeAsync(0)

    expect(fetchMock).toHaveBeenCalledTimes(1)
    const [requestUrl, requestInit] = fetchMock.mock.calls[0]
    expect(requestUrl).toBe('/api/documents/doc-42/events')
    expect(requestUrl).not.toContain('tok-short')
    expect(requestInit.method).toBe('GET')
    expect(requestInit.headers.Authorization).toBe('Bearer tok-short')

    // Initial CONNECTED event sets baseline version and online collaborators
    sse.pushEvent('CONNECTED', {
      documentId: 'doc-42',
      eventType: 'CONNECTED',
      version: 1,
      onlineUsers: [
        { userId: '1', userName: 'alice' },
        { userId: '2', userName: 'bob' }
      ],
      timestamp: 1000
    })
    await vi.advanceTimersByTimeAsync(0)
    expect(collaboration.onlineUsers.value).toHaveLength(2)
    expect(collaboration.onlineUsers.value.map(u => u.userName)).toEqual(['alice', 'bob'])
    expect(mocks.read).not.toHaveBeenCalled()

    // Remote collaborator commits version 2 -> SSE pushes VERSION_UPDATED (even split across chunks)
    const splitPayload = 'event: VERSION_UPDATED\ndata: {"documentId":"doc-42","eventType":"VERSION_UPDATED",'
    const splitTail = '"version":2,"updatedBy":"2","timestamp":2000}\n\n'
    sse.pushRawChunk(splitPayload)
    sse.pushRawChunk(splitTail)
    await vi.advanceTimersByTimeAsync(0)

    expect(mocks.read).toHaveBeenCalledWith('doc-42')
    expect(accept).toHaveBeenCalledWith({ content: '<p>remote-v2</p>', version: 2 })
    expect(document.querySelector('.paper').innerHTML).toBe('<p>remote-v2</p>')
    expect(collaboration.connectionError.value).toBe('')
  })

  it('auto-reconnects seamlessly when SSE stream closes at gateway timeout cycle and catches up missed versions', async () => {
    localStorage.setItem('accessToken', 'tok-short')
    const sseFirst = createSseStream()
    const sseSecond = createSseStream()
    const fetchMock = vi.fn()
      .mockResolvedValueOnce(sseFirst.response)
      .mockResolvedValueOnce(sseSecond.response)
    vi.stubGlobal('fetch', fetchMock)

    mocks.read.mockResolvedValue({ data: { content: '<p>caught-up-v3</p>', version: 3 } })
    const accept = vi.fn().mockReturnValue(true)

    collaboration = useCollaboration('doc-gw', '1', 'alice', { acceptRemoteDocument: accept })
    await collaboration.startCollaboration()
    await vi.advanceTimersByTimeAsync(0)

    sseFirst.pushEvent('CONNECTED', {
      documentId: 'doc-gw',
      eventType: 'CONNECTED',
      version: 1,
      onlineUsers: [{ userId: '1', userName: 'alice' }],
      timestamp: 1000
    })
    await vi.advanceTimersByTimeAsync(0)
    expect(fetchMock).toHaveBeenCalledTimes(1)

    // Gateway closes the 60s stream cleanly -> client seamlessly reconnects without error
    sseFirst.close()
    await vi.advanceTimersByTimeAsync(SSE_CLEAN_RECONNECT_DELAY_MS + 10)

    expect(fetchMock).toHaveBeenCalledTimes(2)
    expect(collaboration.connectionError.value).toBe('')

    // Reconnected stream reports version jumped to 3 during the brief reconnect gap -> immediately syncs
    sseSecond.pushEvent('CONNECTED', {
      documentId: 'doc-gw',
      eventType: 'CONNECTED',
      version: 3,
      onlineUsers: [{ userId: '1', userName: 'alice' }],
      timestamp: 2000
    })
    await vi.advanceTimersByTimeAsync(0)
    expect(mocks.read).toHaveBeenCalledWith('doc-gw')
    expect(accept).toHaveBeenCalledWith({ content: '<p>caught-up-v3</p>', version: 3 })
  })

  it('stops retrying and surfaces explicit error on 403 unauthorized document subscription', async () => {
    localStorage.setItem('accessToken', 'tok-short')
    const fetchMock = vi.fn().mockResolvedValue({ ok: false, status: 403 })
    vi.stubGlobal('fetch', fetchMock)

    collaboration = useCollaboration('doc-denied', '2', 'bob', { acceptRemoteDocument: () => true })
    await collaboration.startCollaboration()
    await vi.advanceTimersByTimeAsync(10000)

    expect(fetchMock).toHaveBeenCalledTimes(1)
    expect(collaboration.isConnected.value).toBe(false)
    expect(collaboration.connectionError.value).toContain('无权订阅')
  })
})
