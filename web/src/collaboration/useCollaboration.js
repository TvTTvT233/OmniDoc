import { ref } from 'vue'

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

export function useCollaboration(saveDraft, pollDocument) {
  const onlineUsers = ref([])
  const remoteCursors = ref([])
  const isConnected = ref(false)
  const isCollaborating = ref(false)
  const connectionError = ref('')
  const lastSyncTime = ref(0)

  let paperElement = null
  let pollTimer = null
  let autoSaveTimer = null
  let inputHandler = null
  let compositionHandler = null
  let isComposing = false
  let composeData = ''
  let isDisposed = false

  async function autoSave() {
    if (!paperElement || !isCollaborating.value || isDisposed) return
    if (await saveDraft()) lastSyncTime.value = Date.now()
  }

  function scheduleAutoSave() {
    if (autoSaveTimer) clearTimeout(autoSaveTimer)
    autoSaveTimer = setTimeout(autoSave, 1500)
  }

  async function pollChanges() {
    if (!isCollaborating.value || isDisposed) return
    try {
      if (await pollDocument(() => !isDisposed)) lastSyncTime.value = Date.now()
    } catch (error) {
      console.warn('[Collaboration] 同步失败', error)
    }
  }

  function setupPaperListeners() {
    if (isDisposed) return
    paperElement = document.querySelector('.paper')
    if (!paperElement) {
      setTimeout(setupPaperListeners, 500)
      return
    }


    inputHandler = () => {
      if (isComposing || isDisposed) return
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

  function startPolling() {
    pollTimer = setInterval(pollChanges, 2000)
  }

  function stopPolling() {
    if (pollTimer) {
      clearInterval(pollTimer)
      pollTimer = null
    }
    if (autoSaveTimer) {
      clearTimeout(autoSaveTimer)
      autoSaveTimer = null
    }
  }

  function disconnect() {
    isDisposed = true
    stopPolling()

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
    try {
      setupPaperListeners()
      startPolling()
      isConnected.value = true
      isCollaborating.value = true
      connectionError.value = ''
      lastSyncTime.value = Date.now()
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
