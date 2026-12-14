import { ref, nextTick } from 'vue'
import { docApi } from '../api/document'
import { STORAGE_KEYS } from '../constants'

export const AUTO_SAVE_DEBOUNCE_MS = 1500
export const FALLBACK_POLL_INTERVAL_MS = 30000
export const SSE_CLEAN_RECONNECT_DELAY_MS = 100
export const SSE_ERROR_RECONNECT_BASE_MS = 2000
export const SSE_ERROR_RECONNECT_MAX_MS = 15000

const USER_COLORS = [
  '#3370ff', '#f56c6c', '#67c23a', '#e6a23c', '#909399',
  '#b37feb', '#36cfc9', '#ff85c0', '#597ef7', '#ffc53d'
]

let colorIndex = 0
const userColorMap = {}

function getUserColor(userId) {
  if (!userColorMap[userId]) {
    userColorMap[userId] = USER_COLORS[colorIndex % USER_COLORS.length]
    colorIndex++
  }
  return userColorMap[userId]
}

export function useCollaboration(documentId, userId, userName, documentState = {}) {
  const onlineUsers = ref([])
  const remoteCursors = ref([])
  const isConnected = ref(false)
  const isCollaborating = ref(false)
  const connectionError = ref('')
  const lastSyncTime = ref(0)

  let paperElement = null
  let isRemoteChange = false
  let pollTimer = null
  let autoSaveTimer = null
  let reconnectTimer = null
  let paperRetryTimer = null
  let sseAbortController = null
  let hasEstablishedSse = false
  let sseStoppedPermanently = false
  let reconnectAttempt = 0
  let isPolling = false
  let pendingPoll = false
  let lastAutoSaveAt = 0
  let lastKnownContent = ''
  let lastSavedContent = ''
  let lastKnownVersion = null
  let inputHandler = null
  let compositionHandler = null
  let isComposing = false
  let composeData = ''
  let isDisposed = false

  function resolveAccessToken() {
    if (typeof documentState.getAccessToken === 'function') {
      return documentState.getAccessToken()
    }
    if (typeof localStorage !== 'undefined') {
      return localStorage.getItem(STORAGE_KEYS.ACCESS_TOKEN)
    }
    return null
  }

  function buildAuthHeaders(extra = {}) {
    const headers = { ...extra }
    const token = resolveAccessToken()
    if (token) {
      headers.Authorization = `Bearer ${token}`
    }
    return headers
  }

  async function autoSave() {
    if (!paperElement || !isCollaborating.value || isDisposed) return
    const content = paperElement.innerHTML
    if (content === lastSavedContent) return

    try {
      // The editor owns the saved version and CAS guard for both manual and automatic saves.
      const saved = await documentState.saveDocument?.(content)
      if (saved !== true) throw new Error('自动保存未完成，草稿已保留；请检查编辑器保存状态。')
      lastSavedContent = content
      lastKnownContent = content
      lastAutoSaveAt = Date.now()
      lastSyncTime.value = lastAutoSaveAt
      connectionError.value = ''
    } catch (e) {
      connectionError.value = e.message || '自动保存失败，草稿已保留。'
    }
  }

  function scheduleAutoSave() {
    if (autoSaveTimer) clearTimeout(autoSaveTimer)
    autoSaveTimer = setTimeout(autoSave, AUTO_SAVE_DEBOUNCE_MS)
  }

  async function pollChanges() {
    if (!isCollaborating.value || isDisposed) return
    if (isPolling) {
      pendingPoll = true
      return
    }
    isPolling = true
    try {
      const response = await docApi.getDocDetail(documentId)
      if (isDisposed || !isCollaborating.value) return
      const docData = response?.data
      if (!Number.isInteger(docData?.version) || typeof docData.content !== 'string') {
        throw new Error('远端文档版本未知，未替换正文。')
      }
      const remoteContent = docData.content

      if (remoteContent !== lastKnownContent || docData.version !== lastKnownVersion) {
        if (documentState.acceptRemoteDocument?.(docData) !== true) {
          connectionError.value = '远端同步暂停，本地草稿已保留；请检查文档版本。'
          return
        }
        lastKnownVersion = docData.version
        // The editor applies the declared content format and updates its version/draft together.
        // Never independently inject a raw PLAIN_TEXT response into innerHTML here.
        isRemoteChange = true
        await nextTick()
        lastKnownContent = remoteContent
        lastSavedContent = paperElement?.innerHTML || ''
        lastSyncTime.value = Date.now()
        isRemoteChange = false
        connectionError.value = ''
      }
    } catch {
      if (!isDisposed && isCollaborating.value) {
        connectionError.value = '读取协作文档失败，现有正文未替换。'
      }
    } finally {
      isPolling = false
      if (pendingPoll && !isDisposed && isCollaborating.value) {
        pendingPoll = false
        await pollChanges()
      }
    }
  }

  function updateOnlineUsers(list) {
    if (!Array.isArray(list)) return
    onlineUsers.value = list
      .filter(item => item && item.userId != null)
      .map(item => {
        const uid = String(item.userId)
        return {
          userId: uid,
          userName: item.userName || `User-${uid}`,
          color: getUserColor(uid)
        }
      })
  }

  async function handleSseEvent(payload, fallbackEventName) {
    if (isDisposed || !isCollaborating.value || !payload || typeof payload !== 'object') return
    isConnected.value = true

    if (Array.isArray(payload.onlineUsers)) {
      updateOnlineUsers(payload.onlineUsers)
    }

    const eventType = payload.eventType || fallbackEventName
    if (eventType === 'CONNECTED') {
      if (Number.isInteger(payload.version)) {
        if (lastKnownVersion === null) {
          lastKnownVersion = payload.version
        } else if (payload.version > lastKnownVersion) {
          await pollChanges()
        }
      }
      return
    }

    if (eventType === 'VERSION_UPDATED') {
      if (Number.isInteger(payload.version)) {
        if (lastKnownVersion !== null && payload.version <= lastKnownVersion) {
          return
        }
        if (
          String(payload.updatedBy) === String(userId) &&
          lastAutoSaveAt > 0 &&
          Date.now() - lastAutoSaveAt < 5000 &&
          paperElement &&
          paperElement.innerHTML !== lastSavedContent
        ) {
          lastKnownVersion = payload.version
          return
        }
      }
      await pollChanges()
      return
    }

    if (eventType === 'DOCUMENT_DELETED') {
      sseStoppedPermanently = true
      isConnected.value = false
      stopTimers()
      if (sseAbortController) {
        sseAbortController.abort()
        sseAbortController = null
      }
      connectionError.value = '当前文档已被删除，实时协作已停止。'
    }
  }

  async function processSseBlock(rawBlock) {
    if (!rawBlock || !rawBlock.trim()) return
    const lines = rawBlock.split('\n')
    let eventName = ''
    const dataLines = []

    for (const line of lines) {
      if (!line || line.startsWith(':')) continue
      if (line.startsWith('event:')) {
        eventName = line.slice(6).trim()
      } else if (line.startsWith('data:')) {
        dataLines.push(line.slice(5).trimStart())
      }
    }

    if (dataLines.length === 0) return
    try {
      const parsed = JSON.parse(dataLines.join('\n'))
      await handleSseEvent(parsed, eventName)
    } catch {
      // Ignore malformed non-JSON SSE frames without disrupting active editing.
    }
  }

  function scheduleSseReconnect(cleanStreamEnd) {
    if (isDisposed || !isCollaborating.value || sseStoppedPermanently) return
    if (reconnectTimer) clearTimeout(reconnectTimer)

    const delay = cleanStreamEnd
      ? SSE_CLEAN_RECONNECT_DELAY_MS
      : Math.min(SSE_ERROR_RECONNECT_BASE_MS * Math.pow(2, reconnectAttempt++), SSE_ERROR_RECONNECT_MAX_MS)

    reconnectTimer = setTimeout(() => {
      reconnectTimer = null
      void connectSseStream()
    }, delay)
  }

  async function connectSseStream() {
    if (isDisposed || !isCollaborating.value || sseStoppedPermanently) return
    if (typeof fetch !== 'function') return

    if (sseAbortController) {
      sseAbortController.abort()
    }
    const controller = new AbortController()
    sseAbortController = controller

    let streamOpened = false
    try {
      const response = await fetch(`/api/documents/${encodeURIComponent(documentId)}/events`, {
        method: 'GET',
        headers: buildAuthHeaders({ Accept: 'text/event-stream' }),
        signal: controller.signal
      })

      if (isDisposed || !isCollaborating.value || controller.signal.aborted) return

      if (!response) {
        scheduleSseReconnect(false)
        return
      }

      if (response.status === 401 || response.status === 403 || response.status === 404) {
        sseStoppedPermanently = true
        isConnected.value = false
        if (response.status === 401) {
          connectionError.value = '登录状态已失效，实时协作连接已停止。'
        } else if (response.status === 403) {
          connectionError.value = '无权订阅该文档的协作通知。'
        } else {
          connectionError.value = '文档不存在或已删除，协作连接已停止。'
        }
        return
      }

      if (!response.ok || !response.body || typeof response.body.getReader !== 'function') {
        scheduleSseReconnect(false)
        return
      }

      streamOpened = true
      hasEstablishedSse = true
      reconnectAttempt = 0
      isConnected.value = true

      const reader = response.body.getReader()
      const decoder = new TextDecoder('utf-8')
      let buffer = ''

      while (!isDisposed && isCollaborating.value && !controller.signal.aborted) {
        const { done, value } = await reader.read()
        if (done) {
          buffer += decoder.decode()
          const finalNormalized = buffer.replace(/\r\n/g, '\n').replace(/\r/g, '\n')
          if (finalNormalized.trim()) {
            for (const block of finalNormalized.split('\n\n')) {
              await processSseBlock(block)
            }
          }
          break
        }

        buffer += decoder.decode(value, { stream: true })
        let trailingCr = ''
        if (buffer.endsWith('\r')) {
          trailingCr = '\r'
          buffer = buffer.slice(0, -1)
        }
        let working = buffer.replace(/\r\n/g, '\n').replace(/\r/g, '\n')
        let boundary = working.indexOf('\n\n')
        while (boundary !== -1) {
          const rawBlock = working.slice(0, boundary)
          working = working.slice(boundary + 2)
          await processSseBlock(rawBlock)
          if (isDisposed || !isCollaborating.value || controller.signal.aborted) return
          boundary = working.indexOf('\n\n')
        }
        buffer = working + trailingCr
      }

      if (!isDisposed && isCollaborating.value && !controller.signal.aborted && !sseStoppedPermanently) {
        // Seamless automatic reconnect across 60s gateway idle/response timeout cycles.
        scheduleSseReconnect(true)
      }
    } catch (err) {
      if (isDisposed || !isCollaborating.value || controller.signal.aborted || err?.name === 'AbortError') {
        return
      }
      scheduleSseReconnect(streamOpened)
    }
  }

  function setupPaperListeners() {
    paperElement = document.querySelector('.paper')
    if (!paperElement) {
      if (!isDisposed) {
        paperRetryTimer = setTimeout(setupPaperListeners, 500)
      }
      return
    }

    lastKnownContent = paperElement.innerHTML || ''
    lastSavedContent = lastKnownContent

    inputHandler = () => {
      if (isRemoteChange || isComposing || isDisposed) return
      scheduleAutoSave()
    }

    compositionHandler = {
      start: () => { isComposing = true },
      end: (e) => {
        isComposing = false
        composeData = e.data || ''
        if (composeData && paperElement && !isDisposed) {
          scheduleAutoSave()
        }
      }
    }

    paperElement.addEventListener('input', inputHandler)
    paperElement.addEventListener('compositionstart', compositionHandler.start)
    paperElement.addEventListener('compositionend', compositionHandler.end)
  }

  function startFallbackPolling() {
    if (pollTimer) clearInterval(pollTimer)
    pollTimer = setInterval(pollChanges, FALLBACK_POLL_INTERVAL_MS)
  }

  function stopTimers() {
    if (pollTimer) {
      clearInterval(pollTimer)
      pollTimer = null
    }
    if (autoSaveTimer) {
      clearTimeout(autoSaveTimer)
      autoSaveTimer = null
    }
    if (reconnectTimer) {
      clearTimeout(reconnectTimer)
      reconnectTimer = null
    }
    if (paperRetryTimer) {
      clearTimeout(paperRetryTimer)
      paperRetryTimer = null
    }
  }

  function notifyLeaveBestEffort() {
    if (!hasEstablishedSse || typeof fetch !== 'function' || !documentId) return
    const token = resolveAccessToken()
    if (!token) return
    try {
      const promise = fetch(`/api/documents/${encodeURIComponent(documentId)}/events/leave`, {
        method: 'POST',
        headers: { Authorization: `Bearer ${token}` },
        keepalive: true
      })
      if (promise && typeof promise.catch === 'function') {
        promise.catch(() => {})
      }
    } catch {
      // Best-effort presence cleanup; Redis ZSet TTL guarantees eventual expiration.
    }
  }

  function disconnect() {
    isDisposed = true
    stopTimers()

    if (sseAbortController) {
      sseAbortController.abort()
      sseAbortController = null
    }
    notifyLeaveBestEffort()
    hasEstablishedSse = false

    if (paperElement) {
      if (inputHandler) {
        paperElement.removeEventListener('input', inputHandler)
      }
      if (compositionHandler) {
        paperElement.removeEventListener('compositionstart', compositionHandler.start)
        paperElement.removeEventListener('compositionend', compositionHandler.end)
      }
    }

    isConnected.value = false
    isCollaborating.value = false
    onlineUsers.value = []
    remoteCursors.value = []
  }

  async function startCollaboration() {
    if (isCollaborating.value) return
    isDisposed = false
    sseStoppedPermanently = false
    reconnectAttempt = 0
    try {
      setupPaperListeners()
      isConnected.value = true
      isCollaborating.value = true
      connectionError.value = ''
      lastSyncTime.value = Date.now()
      startFallbackPolling()
      void connectSseStream()
    } catch (e) {
      connectionError.value = e.message || '启动失败'
      console.error('[Collaboration] 启动失败', e)
    }
  }

  function stopCollaboration() {
    disconnect()
  }

  return {
    onlineUsers,
    remoteCursors,
    isConnected,
    isCollaborating,
    connectionError,
    lastSyncTime,
    startCollaboration,
    stopCollaboration,
    getUserColor
  }
}
