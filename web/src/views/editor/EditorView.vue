<template>
  <!-- ================= 模式 A：全局沉浸式 AI 对话模式 (对标飞书 aily) ================= -->
  <div v-if="isChatMode" class="feishu-chat-layout">
    <!-- 左侧会话历史导航 -->
    <aside class="chat-sidebar">
      <div class="sidebar-top">
        <div class="brand-back" @click="$router.push('/dashboard')">
          <el-icon><ArrowLeft /></el-icon> 返回工作台
        </div>
        <el-button class="new-chat-btn" icon="Plus" plain @click="startNewChat">开启新话题</el-button>

        <div class="history-group">
          <div class="group-title">历史会话</div>
          <div class="history-item active">
            <el-icon><ChatLineRound /></el-icon>
            <span class="text">{{ chatTitle }}</span>
          </div>
        </div>
      </div>
      <div class="sidebar-bottom">
        <div class="user-profile">
          <el-avatar :size="30" style="background-color: #3370ff; font-weight: bold; color: white;">
            {{ currentUserName.charAt(0).toUpperCase() }}
          </el-avatar>
          <span class="username">{{ currentUserName }}</span>
        </div>
      </div>
    </aside>

    <!-- 主聊天区域 -->
    <main class="chat-main">
      <header class="chat-header">
        <div class="header-inner">
          <span class="title">{{ chatTitle }}</span>
          <div class="header-actions">
            <el-button icon="Share" link>分享</el-button>
            <el-button icon="MoreFilled" link></el-button>
          </div>
        </div>
      </header>

      <!-- 聊天内容滚动区 -->
      <div class="chat-scroll-area" ref="globalChatRef">
        <div class="chat-content-container">
          <div v-for="(msg, i) in chatHistory" :key="i" :class="['message-row', msg.role]">
            <div class="avatar-col" v-if="msg.role === 'ai'">
              <el-avatar :size="36" src="https://api.dicebear.com/7.x/avataaars/svg?seed=AIAssistant" class="ai-avatar" />
            </div>
            <div class="message-content-col">
              <div v-if="msg.role === 'user'" class="user-bubble preserve-format">{{ msg.text }}</div>
              <div v-else class="ai-structured-card">
                <div class="card-body preserve-format">{{ msg.text }}</div>

                <div v-if="msg.actionResult" class="agent-action-box" style="margin-top: 16px;">
                  <el-divider border-style="dashed" style="margin: 12px 0;" />
                  <div style="font-size: 13px; color: #8f959e; margin-bottom: 10px; display: flex; align-items: center; gap: 6px;">
                    <el-icon><Check /></el-icon> 任务执行成功
                  </div>

                  <div v-if="msg.actionResult.type === 'document-write'" class="doc-write-card"
                       style="display: flex; align-items: center; gap: 12px; background: #f4f9f4; padding: 12px 16px; border-radius: 8px;">
                    <el-icon size="28" color="#35a853"><Document /></el-icon>
                    <div>
                      <div style="font-weight: 600; font-size: 14px; color: #1f2329;">已写入当前文档</div>
                      <div style="font-size: 12px; color: #6b7280; margin-top: 4px;">{{ msg.actionResult.changeLog || 'AI 内容已应用，尚未保存' }}</div>
                    </div>
                  </div>

                  <div v-else class="file-card" @click="handleDownloadAgentFile(msg.actionResult)"
                       style="display: flex; align-items: center; gap: 12px; background: #f4f5f7; padding: 12px 16px; border-radius: 8px; cursor: pointer; transition: background 0.2s;">
                    <el-icon size="28" color="#3370ff"><Document /></el-icon>
                    <div>
                      <div style="font-weight: 600; font-size: 14px; color: #1f2329;">
                        {{ msg.actionResult.fileName || '生成的文档' }}
                      </div>
                      <div style="font-size: 12px; color: #8f959e; margin-top: 4px;">点击查看或下载</div>
                    </div>
                  </div>
                </div>

              </div>
            </div>
          </div>

          <!-- 思考中状态 -->
          <div v-if="isAiThinking" class="message-row ai">
            <div class="avatar-col"><el-avatar :size="36" src="https://api.dicebear.com/7.x/avataaars/svg?seed=AIAssistant" /></div>
            <div class="message-content-col">
              <div class="ai-structured-card thinking">
                <el-icon class="is-loading"><Loading /></el-icon> 正在执行：搜索知识库并生成分析...
              </div>
            </div>
          </div>
        </div>
      </div>

      <!-- 底部悬浮输入区 (支持 RAG 切换) -->
      <div class="chat-input-container">
        <div class="input-wrapper-inner" :class="{ 'is-focused': isInputFocused, 'rag-active': isRagMode }">
          <!-- 模式切换：气泡/书本图标 -->
          <el-tooltip :content="isRagMode ? '当前：基于云端文档库问答' : '当前：普通对话模式'" placement="top">
            <el-icon class="mode-icon" @click="isRagMode = !isRagMode">
              <Collection v-if="isRagMode" /><ChatDotRound v-else />
            </el-icon>
          </el-tooltip>

          <el-icon class="plus-icon"><Plus /></el-icon>
          <input
              v-model="userMsg"
              class="chat-input"
              placeholder="问问我关于工作的任何指令..."
              @keyup.enter="handleSend"
              @focus="isInputFocused = true"
              @blur="isInputFocused = false"
          />
          <div class="input-right">
            <el-icon class="mic-icon"><Microphone /></el-icon>
            <div class="send-btn-circle" :class="{ 'active': userMsg.length > 0 }" @click="handleSend">
              <el-icon size="20"><Top /></el-icon>
            </div>
          </div>
        </div>
        <div class="ai-hint">AI 可能生成错误内容，仅供参考</div>
      </div>
    </main>
  </div>

  <!-- ================= 模式 B：传统的文档阅读模式 (格式保护 + 悬浮球 + 优化侧边栏) ================= -->
  <div v-else class="editor-page">
    <header class="toolbar">
      <div class="left">
        <el-button icon="ArrowLeft" link @click="$router.push('/dashboard')"></el-button>
        <el-divider direction="vertical" />
        <span class="doc-title">{{ docName }}</span>
        <span class="save-status">{{ saveStatusText }}</span>
        <el-button circle icon="Clock" aria-label="查看版本历史" size="small" style="margin-left:10px;" @click="openHistoryDrawer"></el-button>
      </div>
      <div class="header-right">
        <el-button type="primary" size="small" round icon="Check" @click="handleManualSave" :loading="isSaving" :disabled="!canWrite">手动保存</el-button>
        <el-button size="small" round icon="Download" @click="handleDownload">下载最新版</el-button>
        <el-button type="primary" size="small" round icon="Share">协作</el-button>
        <el-avatar :size="30" style="background-color: #3370ff; font-weight: bold; color: white; margin-left:10px;">{{ currentUserName.charAt(0).toUpperCase() }}</el-avatar>
      </div>
    </header>

    <section v-if="reviewRequired" class="version-review" aria-label="核对文档版本">
      <strong>{{ reviewReason }}</strong>
      <p>草稿仍在下方编辑区。请对照服务器正文手动合并；确认后可再次保存。</p>
      <template v-if="latest">
        <label>服务器 V{{ latest.version }} · {{ latest.title }}
          <textarea readonly :value="latest.content" aria-label="服务器正文" />
        </label>
        <el-button @click="acceptReview">已核对，基于 V{{ latest.version }} 继续编辑</el-button>
      </template>
      <el-button @click="fetchLatest" :loading="checkingVersion">查看最新版</el-button>
      <el-button @click="copyDraft">复制我的草稿</el-button>
    </section>
    <div class="workspace">
      <aside class="left-sidebar">
        <div class="sidebar-section" v-if="textStats">
          <div class="section-title"><el-icon><DataLine /></el-icon> 文本分析</div>
          <div class="stats-grid">
            <div class="stat-item"><span class="num">{{ textStats.totalCharacters || 0 }}</span><span class="desc">字数</span></div>
            <div class="stat-item"><span class="num">{{ textStats.lines || 0 }}</span><span class="desc">段落</span></div>
            <div class="stat-item"><span class="num">{{ textStats.chineseCharacters || 0 }}</span><span class="desc">中文字符</span></div>
            <div class="stat-item"><span class="num">{{ textStats.punctuations || 0 }}</span><span class="desc">标点</span></div>
          </div>
        </div>

        <div class="sidebar-section" v-if="!isChatMode">
          <div class="section-title"><el-icon><Document /></el-icon> ✨ 智能摘要</div>
          <div class="summary-text preserve-format">{{ aiSummary }}</div>
          <span role="status">{{ summaryStatus }}</span>
          <el-button v-if="summaryRetry" @click="resumeSummary">继续上次摘要</el-button>
          <el-button :disabled="summaryBusy" @click="generateDocSummary(getBody(), true)">重新生成摘要</el-button>
          <div class="keywords-area" v-loading="keywordsLoading">
            <el-tag
                v-for="(tag, index) in keywords"
                :key="index"
                class="keyword-tag"
                size="small"
                round
                effect="light"
                :type="['', 'success', 'warning', 'danger', 'info'][index % 5]"
            ># {{ tag }}</el-tag>
          </div>
        </div>

        <div class="sidebar-section" style="margin-top: auto;"> <CollaboratePanel :save-draft="saveCollaborativeDraft" :poll-document="pollDocument" :documentId="docId" :userId="currentUserId" :userName="currentUserName" />
        </div>
      </aside>

      <main class="editor-main" v-loading="docLoading" @scroll="handleScroll">
        <div class="paper-container">
          <div ref="paper" class="paper preserve-format" :contenteditable="baseVersion !== null" v-html="docContent" @mouseup="handleTextSelection" @keyup="handleTextSelection" @input="handleInput"></div>
        </div>

        <transition name="el-zoom-in-center">
          <div v-if="showAiBall" class="ai-float-ball" :style="ballStyle">
            <div class="ball-inner" @mousedown.prevent>
              <div class="menu-opt" @click.stop="askAiWithContext('润色')"><el-icon><MagicStick /></el-icon> 润色</div>
              <el-divider direction="vertical" />
              <div class="menu-opt" @click.stop="askAiWithContext('纠错')"><el-icon><Aim /></el-icon> 纠错</div>
              <div class="ball-arrow"></div>
            </div>
          </div>
        </transition>
      </main>

      <aside class="ai-sidebar expanded-ai">
        <div class="ai-sidebar-top">
          <div class="ai-header">
            <span style="display: flex; align-items: center; gap: 6px;">
              <el-icon color="#409EFF" size="18"><MagicStick /></el-icon> OmniDoc 灵感助理
            </span>
            <el-select v-model="currentModel" size="small" placeholder="切换模型" style="width: 130px;" @change="handleModelChange">
              <el-option v-for="m in modelOptions" :key="m.code" :label="m.name" :value="m.code" />
            </el-select>
          </div>
        </div>

        <div class="chat-area" ref="sidebarChatRef">
          <div v-for="(msg, i) in chatHistory" :key="i" :class="['chat-bubble', msg.role]">
            <div class="preserve-format">{{ msg.text }}</div>

            <div v-if="msg.actionResult" class="agent-action-box" style="margin-top: 10px;">
              <el-divider border-style="dashed" style="margin: 8px 0;" />
              <div style="font-size: 12px; color: #8f959e; margin-bottom: 8px; display: flex; align-items: center; gap: 4px;">
                <el-icon><Check /></el-icon> 执行结果
              </div>
              <section v-if="msg.actionResult.type === 'selection-rewrite'" class="rewrite-preview" aria-label="选区改写建议">
                <strong>原文</strong><p>{{ msg.actionResult.original || '未定位选区' }}</p>
                <strong>改写建议</strong><p>{{ msg.actionResult.suggestion }}</p>
                <template v-if="msg.actionResult.state === 'conflict'">
                  <p role="status">原选区已变化，请在正文中重新选择要替换的文字。</p>
                  <el-button size="small" :disabled="!selectedText" @click="retargetRewrite(msg.actionResult)">使用当前选区</el-button>
                </template>
                <el-button v-if="msg.actionResult.state === 'preview'" size="small" type="primary" :disabled="!canWrite" @click="confirmRewrite(msg.actionResult)">应用改写</el-button>
                <el-button v-if="['preview','conflict'].includes(msg.actionResult.state)" size="small" @click="finishRewrite(msg.actionResult, 'discarded')">放弃建议</el-button>
                <span v-else role="status">{{ msg.actionResult.state === 'applied' ? '改写已应用' : '已放弃建议' }}</span>
              </section>
              <div v-else-if="msg.actionResult.type === 'document-write'" class="doc-write-card"
                   style="display: flex; align-items: center; gap: 10px; background: #f4f9f4; padding: 10px; border-radius: 6px;">
                <el-icon size="24" color="#35a853"><Document /></el-icon>
                <div>
                  <div style="font-weight: bold; font-size: 13px; color: #1f2329;">已写入当前文档</div>
                  <div style="font-size: 12px; color: #6b7280; margin-top: 2px;">{{ msg.actionResult.changeLog || 'AI 内容已应用，尚未保存' }}</div>
                </div>
              </div>
              <div v-else class="file-card" @click="handleDownloadAgentFile(msg.actionResult)"
                   style="display: flex; align-items: center; gap: 10px; background: #f4f5f7; padding: 10px; border-radius: 6px; cursor: pointer;">
                <el-icon size="24" color="#3370ff"><Document /></el-icon>
                <div>
                  <div style="font-weight: bold; font-size: 13px; color: #1f2329;">{{ msg.actionResult.fileName || '生成的文档' }}</div>
                  <div style="font-size: 12px; color: #8f959e; margin-top: 2px;">点击下载</div>
                </div>
              </div>
            </div>
          </div>
          <div v-if="isAiThinking" class="chat-bubble ai thinking">
            <el-icon class="is-loading"><Loading /></el-icon> AI 正在为您生成...
          </div>
        </div>

        <div class="input-area">
          <div class="selected-context" v-if="selectedText">已选：{{ selectedText.substring(0, 15) }}...</div>
          <div class="input-actions" style="margin-bottom: 8px; display: flex; justify-content: space-between; align-items: center;">
            <el-switch v-model="isRagMode" active-text="全局 RAG" size="small" />
            <el-button link size="small" type="primary" icon="Setting" @click="openRagSettings">知识分段</el-button>
          </div>
          <el-input v-model="userMsg" type="textarea" :rows="3" placeholder="下达任意指令，如生成PPT、润色、总结..." @keyup.enter.native="handleSend" resize="none" />
          <el-button type="primary" class="send-btn" :loading="isAiThinking" @click="handleSend" icon="Position">发送给 AI</el-button>
        </div>
      </aside>

      <el-drawer v-model="showHistory" title="文档历史版本" size="350px" direction="rtl">
        <el-timeline v-if="versionList.length > 0">
          <el-timeline-item v-for="ver in versionList" :key="ver.id" :timestamp="new Date(ver.createTime).toLocaleString()" placement="top">
            <el-card shadow="hover" class="version-card">
              <p>版本号：V{{ ver.versionNumber }}</p>
              <el-button size="small" type="primary" plain style="margin-top:10px" @click="handleRestore(ver.versionNumber)" :disabled="!canWrite">恢复此版本</el-button>
            </el-card>
          </el-timeline-item>
        </el-timeline>
        <el-empty v-else description="暂无历史记录" />
      </el-drawer>
    </div>
  </div>

  <!-- RAG 高级分段管理抽屉 -->
  <el-drawer v-model="ragDrawerVisible" title="🧠 RAG 知识切片管理" size="400px">
    <!-- 重新索引操作区 -->
    <div style="margin-bottom: 20px;">
      <h4 style="margin-bottom: 10px;">重新构建向量索引</h4>
      <div style="display: flex; gap: 10px;">
        <el-select v-model="selectedStrategy" size="small" style="flex: 1;">
          <el-option v-for="(name, key) in strategyMap" :key="key" :label="name" :value="key" />
        </el-select>
        <el-button type="primary" size="small" :loading="indexing" @click="doIndexDocument">执行分段</el-button>
      </div>
    </div>

    <el-divider />

    <!-- 当前分段预览区 -->
    <h4 style="margin-bottom: 10px; display: flex; justify-content: space-between;">
      <span>当前文档分段明细</span>
      <el-tag size="small" type="success">共 {{ segments.length }} 段</el-tag>
    </h4>
    <el-collapse v-if="segments.length > 0" accordion>
      <el-collapse-item v-for="(seg, idx) in segments" :key="idx" :title="`分片 #${idx + 1}`" :name="idx">
        <div style="font-size: 12px; color: #666; white-space: pre-wrap; background: #f5f7fa; padding: 8px; border-radius: 4px;">
          {{ seg.content }}
        </div>
      </el-collapse-item>
    </el-collapse>
    <el-empty v-else description="暂未获取到分段信息" :image-size="60" />
  </el-drawer>

</template>

<script setup>
import { ref, reactive, computed, markRaw, onMounted, nextTick } from 'vue'
import { captureSelection, resolveSelection, replaceSelection, suggestionText } from './selectionRewrite'
import { useRoute, useRouter } from 'vue-router'
import { fileApi } from '../../api/file'
import { userApi } from '../../api/user'
import { docApi } from '../../api/document'
import { decodeJwt } from '../../utils/jwt'
import { aiApi } from '../../api/ai'
import { agentApi } from '../../api/agent'
import request from '../../utils/request'
import CollaboratePanel from '../../collaboration/CollaboratePanel.vue'
import { ElMessage, ElMessageBox } from 'element-plus'
const route = useRoute(); const router = useRouter(); const docId = route.params.id


// ===== 状态定义 =====
const isChatMode = computed(() => docId === 'chat-mode')
const chatTitle = ref('新对话'); const isInputFocused = ref(false); const isSaving = ref(false); const saveStatusText = ref('已同步')
const docName = ref(sessionStorage.getItem('currentDocName') || '未命名文档'); const currentUserName = ref('User')
const currentUserId = ref(localStorage.getItem('userId') || '')
const docContent = ref(''); const docLoading = ref(false); const aiSummary = ref('')
const userMsg = ref(''); const isAiThinking = ref(false); const chatHistory = ref([]); const currentConvId = ref('')
const showAiBall = ref(false); const ballStyle = reactive({ top: '0px', left: '0px' }); const selectedText = ref('')
let selectedAnchor = null
const showHistory = ref(false); const versionList = ref([])
const dirty = ref(false)
let autoSaveAfterReview = true
let polling = false
const baseVersion = ref(null)
const latest = ref(null)
const reviewRequired = ref(false)
const reviewReason = ref('')
const checkingVersion = ref(false)
const canWrite = computed(() => baseVersion.value !== null && !isSaving.value && !reviewRequired.value)
const paper = ref(null)
const getBody = () => paper.value?.innerHTML ?? ''

const keywords = ref([]); const keywordsLoading = ref(false); const isRagMode = ref(false)
const textStats = ref(null)
// RAG 分段管理逻辑
const ragDrawerVisible = ref(false)
const strategyMap = ref({ 'AUTO': '智能自动分段' }) // 默认保底数据
const selectedStrategy = ref('AUTO')
const segments = ref([])
const indexing = ref(false)
const currentModel = ref('qwen3.6-plus') // 默认模型
const modelOptions = ref([])

// 获取可用模型列表
const fetchModels = async () => {
  try {
    const res = await aiApi.getModels()
    console.log('所有模型:', JSON.stringify(res.data, null, 2))
    modelOptions.value = res.data

    // 默认用 GLM-5
    currentModel.value = 'glm-5'

  } catch {
    modelOptions.value = [
      { code: 'glm-5', name: '智谱GLM-5', available: true },
      { code: 'qwen3.6-plus', name: '通义千问 Plus', available: true },
    ]
    currentModel.value = 'glm-5'
  }
}

// ===== 1. 加载文档与初始化 AI =====
const loadDocData = async () => {
  const uid = localStorage.getItem('userId') || '1'
  currentUserId.value = uid
  userApi.getUserInfo(uid).then(r => currentUserName.value = r.data.username || 'aa').catch(()=>{})

  // 初始化 AI 对话
  aiApi.startChat(uid).then(res => currentConvId.value = res.data).catch(() => console.warn('AI 会话开启失败'))

  if (isChatMode.value) {
    const task = sessionStorage.getItem('global_ai_task')
    if (task) {
      chatTitle.value = task.length > 10 ? task.substring(0, 10) + '...' : task
      userMsg.value = task; sessionStorage.removeItem('global_ai_task'); setTimeout(() => handleSend(), 500)
    } else { chatHistory.value.push({ role: 'ai', text: 'Hi！我是 OmniDoc 智能伙伴，今天需要我帮你完成什么工作？' }) }
    return
  }

  chatHistory.value.push({ role: 'ai', text: '你好！我是接入了大语言模型的助手。你可以向我提问，或选中文本进行润色。' })
  docLoading.value = true
  try {
    const docRes = await docApi.getDocDetail(docId)
    const data = docRes.data || docRes
    if (!Number.isSafeInteger(data.version) || data.version < 1) throw new Error('无有效版本号')
    baseVersion.value = data.version
    docName.value = data.title; aiSummary.value = data.summary; docContent.value = data.content || ''

    // 如果文档有内容，并行去请求“文本分析(字数统计)”接口
    if (data.content && data.content.length > 5) {
      // 获取纯文本用于分析 (剥离可能存在的 HTML 标签)
      const plainText = data.content.replace(/<[^>]+>/g, '')

      aiApi.analyzeText(plainText).then(res => {
        // 将后端的 TextAnalyzeVO 数据赋给前端变量
        textStats.value = res.data
      }).catch(e => {
        console.warn('文本分析接口调用失败', e)
        // Mock
        textStats.value = {
          totalCharacters: plainText.length,
          lines: plainText.split('\n').filter(line => line.trim() !== '').length,
          chineseCharacters: Math.floor(plainText.length * 0.8),
          punctuations: Math.floor(plainText.length * 0.15)
        }
      })
    }

    // 并行拉取关键词 (不阻塞 A4 纸显示)
    if (data.content && data.content.length > 5) {
      keywordsLoading.value = true
      aiApi.extractKeywords(data.content).then(res => {
        keywords.value = res.data.keywords.map(k => k.word)
      }).finally(() => { keywordsLoading.value = false })
    }
  } catch (e) {
    docContent.value = `<div style="text-align:center;color:red;padding:100px;">读取文档失败</div>`
  } finally { docLoading.value = false }
}

// 首次加载
onMounted(() => {
  fetchModels()
  loadDocData().then(() => {
    const paperElement = document.querySelector('.paper')
    if (paperElement) {
      const content = paperElement.innerHTML
      // 带上默认模型提取关键词和摘要
      refreshKeywords(content)
      if (summaryIntent) resumeSummary()
      else generateDocSummary(content)
    }
  })
})

// 改造关键词提取函数
const refreshKeywords = async (content) => {
  if (!content || content.length < 5) return
  keywordsLoading.value = true
  try {
    // 💡剥离 A4 纸容器中的 HTML 标签，只传纯文本给 AI，防止标签干扰
    const plainText = content.replace(/<[^>]+>/g, '').trim()

    // 调用接口时，把当前选中的模型作为第三个参数（或者根据你后端的 DTO/Query 结构传参）
    const res = await aiApi.extractKeywords(plainText, 5, currentModel.value)

    if (res?.data?.keywords) {
      keywords.value = res.data.keywords.map(k => k.word)
    } else if (Array.isArray(res?.data)) {
      keywords.value = res.data
    }
  } catch (e) {
    console.error('关键词提取失败，使用 Mock 兜底', e)
    keywords.value = ['AI分析', '智能协作', '办公规范']
  } finally {
    keywordsLoading.value = false
  }
}

const summaryOwner = decodeJwt(localStorage.getItem('accessToken') || '')?.userId || currentUserId.value
const summaryStorage = `summary.v1.${summaryOwner}.${docId}`
const summaryStatus = ref('')
const summaryBusy = ref(false)
const summaryRetry = ref(false)
let summaryIntent
let activeSummary
try { summaryIntent = JSON.parse(sessionStorage.getItem(summaryStorage)) } catch { /* unavailable storage */ }

function persistSummary() {
  try {
    if (summaryIntent) sessionStorage.setItem(summaryStorage, JSON.stringify(summaryIntent))
    else sessionStorage.removeItem(summaryStorage)
  } catch { /* In-memory recovery remains available. */ }
}

function generateDocSummary(content, regenerate = false) {
  const text = content?.replace(/<[^>]+>/g, '').trim()
  if (!text) return
  if (activeSummary && regenerate) return activeSummary
  if (!regenerate && summaryIntent?.content === text && summaryIntent.model === currentModel.value) {
    return resumeSummary()
  }
  const key = Array.from(crypto.getRandomValues(new Uint8Array(16)), n => n.toString(16).padStart(2, '0')).join('')
  summaryIntent = {key, content: text, maxLength: 200, model: currentModel.value}
  activeSummary = null
  persistSummary()
  return resumeSummary()
}

function resumeSummary() {
  if (activeSummary || !summaryIntent) return activeSummary
  const intent = summaryIntent
  summaryBusy.value = true
  summaryRetry.value = false
  summaryStatus.value = '正在生成摘要'
  activeSummary = (async () => {
    try {
      if (!intent.jobId) {
        const reply = await aiApi.submitSummary(intent)
        if (!reply.data?.jobId) throw new Error('未收到作业编号')
        intent.jobId = reply.data.jobId
        if (intent !== summaryIntent) return
        persistSummary()
      }
      const result = await aiApi.pollSummary(intent.jobId)
      if (intent !== summaryIntent) return
      aiSummary.value = result.summary
      summaryStatus.value = ''
      summaryIntent = null
      persistSummary()
    } catch (error) {
      if (intent !== summaryIntent) return
      const code = error.response?.status
      if (code === 409 || code === 400 || error.terminal) {
        summaryStatus.value = code === 409 ? '摘要请求键冲突，请重新生成' : error.message
        summaryIntent = null
        persistSummary()
      } else {
        summaryStatus.value = intent.jobId ? '查询中断，可继续查询' : '提交结果未知，可重试上次请求'
        summaryRetry.value = true
      }
    } finally {
      if (!summaryIntent || intent === summaryIntent) {
        activeSummary = null
        summaryBusy.value = false
      }
    }
  })()
  return activeSummary
}

// 当用户手动切换模型时，立刻重新触发当前文档的摘要和关键词刷新
const handleModelChange = () => {
  const paperElement = document.querySelector('.paper')
  if (paperElement) {
    const content = paperElement.innerHTML
    refreshKeywords(content)
    generateDocSummary(content)
  }
}

// ===== 2. 交互逻辑 =====
const handleSend = async () => {
  if (!userMsg.value.trim() || isAiThinking.value) return

  const q = userMsg.value
  const pendingSelectedText = selectedText.value
  const requestAnchor = selectedAnchor
  const frontendWriteIntent = shouldWriteToCurrentDocument(q, pendingSelectedText)
  const frontendWriteMode = inferFrontendWriteMode(q, pendingSelectedText)
  const frontendDeleteIntent = shouldDeleteCurrentDocument(q)
  const shouldSendCurrentDocumentId = frontendWriteIntent || frontendDeleteIntent

  if (frontendDeleteIntent) {
    if (!docId || isChatMode.value) {
      ElMessage.warning('当前没有可删除的文档')
      return
    }

    try {
      await ElMessageBox.confirm(
        `确定要永久删除「${docName.value || '当前文档'}」吗？删除后不会进入回收站，也无法通过回收站恢复。`,
        '确认永久删除文档',
        {
          confirmButtonText: '确认永久删除',
          cancelButtonText: '取消',
          type: 'warning',
          distinguishCancelAndClose: true,
          confirmButtonClass: 'el-button--danger'
        }
      )
    } catch {
      ElMessage.info('已取消删除')
      return
    }
  }

  chatHistory.value.push({ role: 'user', text: q })
  userMsg.value = ''
  isAiThinking.value = true
  clearSelection()
  scrollToBottom()

  if (isChatMode.value && chatTitle.value === '新对话') {
    chatTitle.value = q.substring(0, 10) + '...'
  }

  try {
    const contextText = document.querySelector('.paper')?.innerText || ''
    let finalPrompt = q

    if (!isChatMode.value && contextText.trim().length > 0) {
      if (isRagMode.value) {
        finalPrompt = `【系统指令：用户开启了云端知识库查询。如果下面提供的局部文档无法回答，请务必调用 rag-search 工具去检索全量知识库】\n\n【当前正在阅览的文档片段】\n${contextText.substring(0, 2000)}\n\n【用户指令】\n${q}`
      } else {
        finalPrompt = `【系统指令：请主要基于以下正在编辑的文档内容执行用户的指令，例如总结、润色、纠错或生成PPT等】\n\n【当前文档内容】\n${contextText.substring(0, 3000)}\n\n【用户指令】\n${q}`
      }
    }

    const res = await agentApi.executeTask({
      task: (frontendWriteIntent || frontendDeleteIntent) ? q : finalPrompt,
      model: currentModel.value,
      conversationId: currentConvId.value || 'default_conv',
      context: {
        documentId: shouldSendCurrentDocumentId ? docId : undefined,
        frontendDocumentWrite: frontendWriteIntent,
        frontendDeleteConfirmed: frontendDeleteIntent,
        documentContent: contextText.substring(0, 3000),
        selectedText: pendingSelectedText,
        writeMode: frontendWriteMode,
        ragEnabled: isRagMode.value
      }
    })

    const agentResult = res.data
    const answerText = agentResult.answer || agentResult.text || "任务已完成！"

    isAiThinking.value = false

    const writeResult = applyFrontendWriteFromToolResults(agentResult.toolResults, requestAnchor)
    const fileResult = parseToolResults(agentResult.toolResults)

    chatHistory.value.push({
      role: 'ai',
      text: answerText,
      actionResult: writeResult || fileResult,
      toolCalls: agentResult.toolResults || []
    })

    if (frontendDeleteIntent && hasDeletedCurrentDocument(agentResult.toolResults)) {
      ElMessage.success('文档已永久删除，即将返回工作台')
      setTimeout(() => router.push('/dashboard'), 600)
    }

    scrollToBottom()

  } catch (error) {
    console.error("AI 交互失败", error)
    isAiThinking.value = false

    const lowerQ = q.toLowerCase()
    let mockReply = "网络或模型未响应，这是本地兜底回复：建议在此处增加更多量化指标以提升专业度。"

    if (lowerQ.includes('纠错') || lowerQ.includes('错别字')) {
      mockReply = `【智能纠错】\n发现 1 处拼写错误：\n- ❌ "严尽" 应修改为 ✅ "严禁"。`
    } else if (lowerQ.includes('润色')) {
      mockReply = `【智能润色】建议修改为："为了杜绝安全隐患，严禁私拉乱接电线。"`
    } else if (lowerQ.includes('总结') || lowerQ.includes('摘要')) {
      mockReply = `【文档摘要】本文档强调了办公用电安全，要求离开时关闭电源，严禁私拉电线。`
    }

    chatHistory.value.push({ role: 'ai', text: mockReply })
    scrollToBottom()
  }
}


const shouldWriteToCurrentDocument = (message, selection = '') => {
  if (isChatMode.value) return false
  const text = message || ''
  if (selection && /润色|纠错|改写|优化|替换|修改/.test(text)) return true
  return /写入|写进|写到|输出到文档|插入|追加|添加到|放到文档|生成到文档|生成在文档|保存到文档|应用到文档|更新文档|替换选中|替换这段|改到文档|直接生成在文档/.test(text)
}

const shouldDeleteCurrentDocument = (message) => {
  if (isChatMode.value) return false
  const text = (message || '').trim().toLowerCase()
  if (!text) return false

  const hasDeleteIntent = /删除|删掉|移除|清除|delete|remove/.test(text)
  const hasDocumentTarget = /当前文档|这个文档|该文档|本文档|文档|文件|current document|this document|current file/.test(text)
  const contentOnlyTarget = /选中|这段|段落|内容|文字|selection|paragraph|text/.test(text)

  return hasDeleteIntent && (hasDocumentTarget || (!contentOnlyTarget && text.length <= 16))
}

const hasDeletedCurrentDocument = (toolResults) => {
  return Array.isArray(toolResults) && toolResults.some(tr => {
    const data = tr?.data || {}
    return tr?.toolName === 'file-delete' && tr.status !== 'error' && data.status === 'deleted'
  })
}

const inferFrontendWriteMode = (message, selection = '') => {
  const text = message || ''
  if (selection) return 'replace-selection'
  if (/覆盖|替换全文|重写全文|改写全文|更新全文|修改全文/.test(text)) return 'overwrite'
  if (/插入|追加|添加|续写|写入|写进|写到|输出到文档|生成到文档|生成在文档|放到文档|保存到文档|直接生成在文档/.test(text)) return 'append'
  return 'append'
}

const applyFrontendWriteFromToolResults = (toolResults, requestAnchor) => {
  if (!paper.value || !Array.isArray(toolResults) || isChatMode.value) return null

  const target = toolResults.find(tr => {
    const d = tr?.data || {}
    return tr.status !== 'error' && (d.requiresFrontendWrite || d.result === 'frontend-document-write')
  })
  if (!target) return null

  const data = target.data || {}
  if (!data.content) return null
  if (requestAnchor || data.writeMode === 'replace-selection') {
    const suggestion = suggestionText(data)
    if (!suggestion.trim()) return null
    const located = resolveSelection(paper.value, requestAnchor)
    return {
      type: 'selection-rewrite', anchor: located ? requestAnchor : null,
      original: requestAnchor?.original || data.selectionText || '', suggestion,
      state: located ? 'preview' : 'conflict'
    }
  }
  const applied = applyFrontendDocumentWrite(data)
  if (!applied) return null

  return {
    type: 'document-write',
    changeLog: data.changeLog || 'AI 内容已应用，尚未保存',
    writeMode: data.writeMode || 'append',
    insertAfterText: data.insertAfterText || '',
    contentLength: data.contentLength || 0
  }
}

const applyFrontendDocumentWrite = (data) => {
  const paperElement = paper.value
  if (!paperElement || !data?.content) return false

  const contentHtml = data.contentFormat === 'html'
      ? data.content
      : textToEditorHtml(data.content)
  const mode = data.writeMode || 'append'
  const insertAfterText = data.insertAfterText || ''

  if (mode === 'overwrite') {
    paperElement.innerHTML = contentHtml
  } else if (insertAfterText && insertHtmlAfterAnchor(paperElement, insertAfterText, contentHtml)) {
    // 已按 Agent 返回的文档锚点完成局部插入。
  } else {
    appendHtmlToPaper(paperElement, contentHtml)
  }

  docContent.value = paperElement.innerHTML
  paperElement.dispatchEvent(new Event('input', { bubbles: true }))
  saveStatusText.value = 'AI 已写入，修改未保存'
  refreshKeywords(paperElement.innerHTML)
  generateDocSummary(paperElement.innerHTML)
  ElMessage.success('AI 内容已写入当前文档，保存后才会同步到云端')
  return true
}

const appendHtmlToPaper = (paperElement, html) => {
  const separator = paperElement.innerText.trim() ? '<p><br></p>' : ''
  paperElement.insertAdjacentHTML('beforeend', `${separator}${html}`)
}

const insertHtmlAfterAnchor = (root, anchorText, html) => {
  const normalizedAnchor = normalizeTextForSearch(anchorText)
  if (!normalizedAnchor) return false

  const blocks = Array.from(root.querySelectorAll('p, div, li, h1, h2, h3, h4, h5, h6'))
  for (const block of blocks) {
    const blockText = normalizeTextForSearch(block.innerText || block.textContent || '')
    if (blockText && (blockText.includes(normalizedAnchor) || (blockText.length >= 8 && normalizedAnchor.includes(blockText)))) {
      block.insertAdjacentHTML('afterend', html)
      return true
    }
  }

  const walker = document.createTreeWalker(root, window.NodeFilter.SHOW_TEXT)
  let node
  while ((node = walker.nextNode())) {
    const nodeText = normalizeTextForSearch(node.nodeValue || '')
    if (!nodeText || (!nodeText.includes(normalizedAnchor) && !(nodeText.length >= 8 && normalizedAnchor.includes(nodeText)))) continue

    const container = findBlockContainer(node, root)
    if (container) {
      container.insertAdjacentHTML('afterend', html)
      return true
    }

    const temp = document.createElement('div')
    temp.innerHTML = html
    const fragment = document.createDocumentFragment()
    while (temp.firstChild) fragment.appendChild(temp.firstChild)
    const range = document.createRange()
    range.setStartAfter(node)
    range.insertNode(fragment)
    return true
  }
  return false
}

const findBlockContainer = (node, root) => {
  const blockTags = new Set(['P', 'DIV', 'LI', 'H1', 'H2', 'H3', 'H4', 'H5', 'H6'])
  let current = node.parentElement
  while (current && current !== root) {
    if (blockTags.has(current.tagName)) return current
    current = current.parentElement
  }
  return null
}

const finishRewrite = (proposal, state) => {
  proposal.state = state
  proposal.anchor = null
}

const retargetRewrite = proposal => {
  if (proposal.state !== 'conflict' || !resolveSelection(paper.value, selectedAnchor)) {
    ElMessage.warning('请重新选中正文中的文字')
    return
  }
  proposal.anchor = selectedAnchor
  proposal.original = selectedAnchor.original
  proposal.state = 'preview'
  clearSelection()
}

const confirmRewrite = proposal => {
  if (!canWrite.value || proposal.state !== 'preview') return
  const range = resolveSelection(paper.value, proposal.anchor)
  if (!range) {
    finishRewrite(proposal, 'conflict')
    return
  }
  replaceSelection(range, proposal.suggestion)
  finishRewrite(proposal, 'applied')
  paper.value.dispatchEvent(new Event('input', { bubbles: true }))
  refreshKeywords(getBody())
  generateDocSummary(getBody())
}

const textToEditorHtml = (text) => {
  return normalizeAiDocumentText(text)
      .split(/\n{2,}/)
      .map(block => `<p>${escapeHtml(block).replace(/\n/g, '<br>')}</p>`)
      .join('')
}

const normalizeAiDocumentText = (text) => {
  return String(text || '')
      .replace(/\r\n/g, '\n')
      .replace(/\r/g, '\n')
      .replace(/^```[a-zA-Z]*\s*/g, '')
      .replace(/\s*```$/g, '')
      .replace(/^\s{0,3}#{1,6}\s*/gm, '')
      .replace(/^\s*>\s?/gm, '')
      .replace(/^\s*[-*+]\s+/gm, '')
      .replace(/\*\*([^*\n]+)\*\*/g, '$1')
      .replace(/__([^_\n]+)__/g, '$1')
      .replace(/`([^`\n]+)`/g, '$1')
      .replace(/\$([^$\n]{1,200})\$/g, '$1')
      .replace(/\$/g, '')
      .replace(/\\mathbb\{C\}/g, 'C')
      .replace(/\\mathbb\{Q\}/g, 'Q')
      .replace(/\\mathbb\{R\}/g, 'R')
      .replace(/\\mathbb\{Z\}/g, 'Z')
      .replace(/\\mathbb\{N\}/g, 'N')
      .replace(/\\in/g, '∈')
      .replace(/\\sum/g, '∑')
      .replace(/\\cdot/g, '·')
      .replace(/\\times/g, '×')
      .replace(/\\leq/g, '≤')
      .replace(/\\geq/g, '≥')
      .replace(/\\neq/g, '≠')
      .replace(/\\mid/g, '|')
      .replace(/\\[()[\]]/g, '')
      .replace(/[ \t]+$/gm, '')
      .replace(/\n{3,}/g, '\n\n')
      .trim()
}

const normalizeTextForSearch = (text) => {
  return normalizeAiDocumentText(text)
      .replace(/[：:，,。；;、（）()【】[\]\s]/g, '')
      .toLowerCase()
}

const escapeHtml = (value) => {
  return String(value || '')
      .replace(/&/g, '&amp;')
      .replace(/</g, '&lt;')
      .replace(/>/g, '&gt;')
      .replace(/"/g, '&quot;')
      .replace(/'/g, '&#39;')
}

// 解析 toolResults，提取文件信息
const parseToolResults = (toolResults) => {
  if (!toolResults || !Array.isArray(toolResults)) return null

  for (const tr of toolResults) {
    if (tr.status === 'error') continue
    const d = tr.data || {}
    if (d.requiresFrontendWrite || d.result === 'frontend-document-write') continue

    // PPT
    if (tr.toolName?.includes('ppt') || d.htmlContent || d.filePath?.endsWith('.html')) {
      return {
        type: 'ppt',
        title: d.title || 'PPT演示文稿',
        htmlContent: d.htmlContent || null,
        filePath: d.filePath || null,
        fileName: d.fileName || null,
        url: d.url || d.downloadUrl || null
      }
    }

    // Word
    if (d.fileName?.endsWith('.docx') || d.objectName?.endsWith('.docx')) {
      return {
        type: 'doc',
        fileName: d.fileName || d.objectName,
        objectName: d.objectName || d.fileName,
        bucketName: 'omnidoc',
        url: d.url || d.downloadUrl || null
      }
    }

    // 通用文件
    if (d.fileName || d.url) {
      return {
        type: 'file',
        fileName: d.fileName,
        url: d.url || d.downloadUrl
      }
    }
  }

  return null
}

const typeEffect = (text) => {
  isAiThinking.value = false; const aiMsg = reactive({ role: 'ai', text: '' }); chatHistory.value.push(aiMsg)
  let i = 0; const t = setInterval(() => { if(i < text.length) { aiMsg.text += text.charAt(i); i++; scrollToBottom() } else clearInterval(t) }, 30)
}

// ===== 3. 手动保存与恢复逻辑 =====
const fetchLatest = async () => {
  if (checkingVersion.value) return
  checkingVersion.value = true
  latest.value = null
  try {
    const { data } = await docApi.getDocDetail(docId)
    if (!Number.isSafeInteger(data.version) || data.version < 1) throw new Error()
    latest.value = data
  } catch {
    ElMessage.warning('暂时无法读取最新版。请保留草稿，稍后重试。')
  } finally {
    checkingVersion.value = false
  }
}

const acceptReview = () => {
  if (!latest.value || checkingVersion.value) return
  baseVersion.value = latest.value.version
  // 编辑器没有修改标题的入口。下次保存只提交用户编辑的正文。
  docName.value = latest.value.title
  reviewRequired.value = false
  latest.value = null
  dirty.value = true
  autoSaveAfterReview = false
  saveStatusText.value = '已核对版本，草稿未保存'
}

const copyDraft = async () => {
  try {
    await navigator.clipboard.writeText(docName.value + '\n' + getBody())
    ElMessage.success('草稿已复制')
  } catch {
    ElMessage.warning('浏览器无法复制，请在编辑区手动复制草稿。')
  }
}

const handleWriteError = async error => {
  const status = error.response?.status
  if (status === 409 || !error.response || status >= 500) {
    reviewReason.value = status === 409 ? '文档已被更新' : '保存结果待核对'
    saveStatusText.value = reviewReason.value
    reviewRequired.value = true
    showHistory.value = false
    await fetchLatest()
  } else {
    saveStatusText.value = '修改未保存'
    ElMessage.error(error.response?.data?.message || '请求失败，草稿已保留')
  }
}

const handleManualSave = async () => {
  if (isChatMode.value || !canWrite.value) return
  const content = getBody()
  if (new TextEncoder().encode(content).length > 1024 * 1024) {
    ElMessage.warning('正文超过 1 MiB，请缩减后保存。')
    return
  }
  isSaving.value = true
  saveStatusText.value = '正在保存…'
  try {
    const { data } = await docApi.updateDoc(docId, { baseVersion: baseVersion.value, content })
    if (data?.version !== baseVersion.value + 1) throw new Error('保存响应缺少新版本')
    baseVersion.value = data.version
    docName.value = data.title
    aiSummary.value = data.summary
    dirty.value = getBody() !== content
    saveStatusText.value = dirty.value ? '修改未保存' : '已同步'
    ElMessage.success('已保存 V' + data.version)
    return true
  } catch (error) {
    await handleWriteError(error)
  } finally {
    isSaving.value = false
  }
}

const saveCollaborativeDraft = () => autoSaveAfterReview && dirty.value && canWrite.value && handleManualSave()

const pollDocument = async stillActive => {
  if (polling || !canWrite.value) return false
  polling = true
  const requestedVersion = baseVersion.value
  try {
    const { data } = await docApi.getDocDetail(docId)
    if (!stillActive() || !canWrite.value || baseVersion.value !== requestedVersion ||
        !Number.isSafeInteger(data.version) || data.version <= requestedVersion) return false
    if (dirty.value) {
      latest.value = data
      reviewReason.value = '协作文档已更新'
      saveStatusText.value = '草稿待核对'
      reviewRequired.value = true
      return false
    }
    baseVersion.value = data.version
    docName.value = data.title
    aiSummary.value = data.summary
    docContent.value = data.content ?? ''
    if (paper.value) paper.value.innerHTML = docContent.value
    return true
  } finally {
    polling = false
  }
}

const handleRestore = async verNum => {
  if (!canWrite.value) return
  isSaving.value = true
  try {
    await ElMessageBox.confirm('确定要恢复到 V' + verNum + ' 吗？当前未保存的修改将丢失。', '恢复文档版本')
  } catch {
    isSaving.value = false
    return
  }
  const previousBody = getBody()
  try {
    const { data } = await docApi.restoreVersion(docId, verNum, baseVersion.value)
    if (data?.version !== baseVersion.value + 1) throw new Error('恢复响应缺少新版本')
    showHistory.value = false
    if (getBody() !== previousBody) {
      reviewRequired.value = true
      latest.value = data
      reviewReason.value = '恢复已完成，请核对刚输入的草稿'
      saveStatusText.value = '草稿未保存'
    } else {
      baseVersion.value = data.version
      docName.value = data.title
      aiSummary.value = data.summary
      docContent.value = data.content ?? ''
      // 原始响应内容可能与上次相同，此时 Vue 不会更新已手动编辑的 DOM。
      if (paper.value) paper.value.innerHTML = docContent.value
      dirty.value = false
      saveStatusText.value = '已同步'
    }
    ElMessage.success('已恢复为 V' + data.version)
  } catch (error) {
    await handleWriteError(error)
  } finally {
    isSaving.value = false
  }
}

const handleDownload = () => {
  try {
    // 获取 A4 纸里的纯文本（innerText 会自动保留换行和空格）
    const latestText = document.querySelector('.paper').innerText

    // 包装成 Word 认得的格式，并强制要求保留空白符
    const wordHtml = `
      <html xmlns:o='urn:schemas-microsoft-com:office:office' xmlns:w='urn:schemas-microsoft-com:office:office:word' xmlns='http://www.w3.org/TR/REC-html40'>
      <head><meta charset='utf-8'></head>
      <body style="font-family: sans-serif;">
        <pre style="white-space: pre-wrap; word-break: break-all;">${latestText}</pre>
      </body>
      </html>`

    const blob = new Blob([wordHtml], { type: 'application/msword' })
    const url = window.URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.setAttribute('download', `[最新]_${docName.value}.doc`)
    document.body.appendChild(link); link.click(); document.body.removeChild(link)
    window.URL.revokeObjectURL(url)

    ElMessage.success('导出成功')
  } catch (e) { ElMessage.error('下载失败') }
}

const handleTextSelection = () => {
  const anchor = captureSelection(paper.value, window.getSelection())
  if (anchor) {
    selectedAnchor = markRaw(anchor)
    selectedText.value = anchor.original
    const r = anchor.range.getBoundingClientRect()
    ballStyle.top = `${r.top - 55}px`; ballStyle.left = `${r.left + r.width / 2}px`; showAiBall.value = true
  } else { clearSelection() }
}

const downloadBlob = (blob, fileName) => {
  const url = URL.createObjectURL(blob)
  const a = document.createElement('a')
  a.href = url
  a.download = fileName
  document.body.appendChild(a)
  a.click()
  document.body.removeChild(a)
  URL.revokeObjectURL(url)
}

const downloadSkillFile = async (params, fileName = 'download') => {
  const blob = await request.get('/skills/file/download', {
    params,
    responseType: 'blob'
  })
  downloadBlob(blob, fileName)
}

const handleDownloadAgentFile = (actionResult) => {
  if (!actionResult) return

  // 优先用后端直接给的 URL
  if (actionResult.url) {
    window.open(actionResult.url, '_blank')
    return
  }

  // PPT 类型
  if (actionResult.type === 'ppt') {
    if (actionResult.htmlContent) {
      // 在这里给它包上一层完整的 HTML 模板
      const fullHtml = `
<!DOCTYPE html>
<html>
<head>
    <meta charset="utf-8">
    <title>${actionResult.title || 'PPT'}</title>
    <style>
        /* 强制给 PPT 内容加点样式，你可以根据需要调整 */
        body { font-family: 'Microsoft YaHei', sans-serif; background: #f0f0f0; padding: 50px; }
        .slide { background: white; padding: 40px; margin-bottom: 20px; border-radius: 8px; box-shadow: 0 2px 10px rgba(0,0,0,0.1); }
        h1 { color: #3370ff; }
        p { line-height: 1.6; color: #333; }
        /* 清洗掉 Markdown 留下的多余符号 */
        pre { background: #f8f8f8; padding: 10px; border-radius: 4px; }
    </style>
</head>
<body>
    ${actionResult.htmlContent}
</body>
</html>`;
      const blob = new Blob([fullHtml], { type: 'text/html' })
      downloadBlob(blob, `${actionResult.title || 'PPT'}.html`)
    } else if (actionResult.fileName) {
      downloadSkillFile({ objectName: actionResult.fileName }, actionResult.fileName)
          .catch(() => ElMessage.error('下载失败'))
    }
    return
  }

  // Word 类型
  if (actionResult.type === 'doc') {
    const objectName = actionResult.objectName || actionResult.fileName
    if (objectName) {
      downloadSkillFile({ bucket: 'omnidoc', objectName }, objectName)
          .catch(() => ElMessage.error('下载失败'))
    } else {
      ElMessage.warning('无法获取文件名')
    }
    return
  }

  // 通用文件
  if (actionResult.fileName) {
    ElMessage.success(`正在下载：${actionResult.fileName}`)
    downloadSkillFile({ objectName: actionResult.fileName }, actionResult.fileName)
        .catch(() => ElMessage.error('下载失败'))
  } else {
    ElMessage.info('该任务没有返回可下载的文件')
  }
}

const openRagSettings = async () => {
  ragDrawerVisible.value = true
  // 拉取后端支持的策略列表 (如果后端接口没好，就用我们自己的假数据)
  try {
    const res = await aiApi.getSegmentStrategies()
    if (res.data) strategyMap.value = res.data

    // 拉取当前文档的分段列表
    const segRes = await aiApi.getDocumentSegments(docId)
    if (segRes.data) segments.value = segRes.data
  } catch (e) {
    console.warn('获取分段策略失败，使用本地配置')
    strategyMap.value = {
      'FIXED_LENGTH': '固定长度 (1000字符/10%重叠)',
      'CHAPTER': '智能按章节分段',
      'SEMANTIC': '语义分割 (句子级别)'
    }
  }
}

// 执行高级索引
const doIndexDocument = async () => {
  // 获取 A4 纸里最新的纯文本内容
  const content = document.querySelector('.paper').innerText || '无内容'
  if (content.length < 10) return ElMessage.warning('文档内容过少，无法分段')

  indexing.value = true
  try {
    // 提交给后端的 /index/segment 接口
    await aiApi.indexWithSegment(docId, content, selectedStrategy.value)
    ElMessage.success('向量化重构完成！')

    // 重新拉取展示分段结果
    const segRes = await aiApi.getDocumentSegments(docId)
    segments.value = segRes.data || []
  } catch (e) {
    ElMessage.error('分段策略执行失败')
    // Mock 演示效果
    segments.value = [
      { content: content.substring(0, 500) + '...' },
      { content: content.substring(500, 1000) + '...' }
    ]
  } finally {
    indexing.value = false
  }
}


const askAiWithContext = (type) => {
  userMsg.value = type === '纠错' ? `纠错并分析原因："${selectedText.value}"` : `润色使表达更专业："${selectedText.value}"`
  showAiBall.value = false;
  handleSend()
}
const handleScroll = () => { if(showAiBall.value) showAiBall.value = false }
const clearSelection = () => { selectedAnchor = null; selectedText.value = ''; showAiBall.value = false }
const handleInput = () => {
  autoSaveAfterReview = !reviewRequired.value
  dirty.value = true
  saveStatusText.value = '修改未保存'
}
const openHistoryDrawer = async () => { const res = await docApi.getVersions(docId); versionList.value = res.data; showHistory.value = true }
const startNewChat = () => { chatHistory.value = []; chatTitle.value = '新对话' }
const scrollToBottom = () => { nextTick(() => {
  const c = isChatMode.value ? document.querySelector('.chat-scroll-area') : document.querySelector('.chat-area'); if(c) c.scrollTop = c.scrollHeight
}) }
</script>


<style scoped>
/* ==================== 全局格式保护 ==================== */
.preserve-format {
  white-space: pre-wrap !important;
  word-break: break-word;
  text-align: left;
}

/* ==================== 模式 A：飞书全局对话样式 ==================== */
.feishu-chat-layout {
  height: 100vh;
  width: 100vw;
  display: flex;
  background: #fff;
  overflow: hidden; /* 防止出现外层滚动条 */
}

/* 聊天侧边栏 (固定宽度，上下分布) */
.chat-sidebar {
  width: 260px;
  flex-shrink: 0; /* 绝对不被压缩 */
  background: #f9fafb;
  border-right: 1px solid #ebeef5;
  display: flex;
  flex-direction: column;
  justify-content: space-between;
}
.sidebar-top { padding: 24px 20px; }
.brand-back { display: flex; align-items: center; gap: 8px; color: #5c5f66; font-size: 14px; cursor: pointer; margin-bottom: 30px; font-weight: 500;}
.brand-back:hover { color: #3370ff; }
.new-chat-btn { width: 100%; border-radius: 8px; margin-bottom: 30px; font-weight: 600; height: 36px; }
.group-title { font-size: 12px; color: #8f959e; margin-bottom: 12px; padding-left: 4px; }
.history-item { padding: 12px 16px; border-radius: 8px; display: flex; align-items: center; gap: 10px; font-size: 14px; background: #e1eaff; color: #3370ff; cursor: pointer; font-weight: 500; }
.history-item .text { white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }

/* 侧边栏底部用户 */
.sidebar-bottom { padding: 20px; border-top: 1px solid #ebeef5; }
.user-profile { display: flex; align-items: center; gap: 12px; }
.user-profile .username { font-size: 14px; font-weight: 500; color: #1f2329; }

/* 主聊天区 (占据剩余空间) */
.chat-main {
  flex: 1;
  display: flex;
  flex-direction: column;
  position: relative;
  background: #fff;
  min-width: 0; /* 防止内容过长撑破 Flex 布局 */
}
.chat-header { height: 64px; display: flex; justify-content: center; border-bottom: 1px solid #f0f0f0; flex-shrink: 0;}
.header-inner { width: 100%; max-width: 900px; display: flex; justify-content: space-between; align-items: center; padding: 0 24px; }
.chat-header .title { font-size: 16px; font-weight: 600; color: #1f2329; }

/* 聊天滚动区 */
.chat-scroll-area {
  flex: 1;
  overflow-y: auto;
  padding: 40px 0 160px 0; /* 底部留出巨大空间给输入框 */
  display: flex;
  justify-content: center;
}
.chat-content-container { width: 100%; max-width: 850px; padding: 0 24px; display: flex; flex-direction: column; }

.message-row { display: flex; gap: 16px; margin-bottom: 32px; }
.message-row.user { flex-direction: row-reverse; }
.message-content-col { max-width: 80%; }

.user-bubble { background: #3370ff; color: #fff; padding: 14px 20px; border-radius: 16px 4px 16px 16px; font-size: 15px; line-height: 1.6; box-shadow: 0 4px 12px rgba(51, 112, 255, 0.2); }
.ai-structured-card { background: #fff; border: 1px solid #dee0e3; border-radius: 4px 16px 16px 16px; padding: 24px; box-shadow: 0 6px 18px rgba(0,0,0,0.04); transition: all 0.3s; }
.ai-structured-card:hover { border-color: #3370ff; box-shadow: 0 8px 24px rgba(51, 112, 255, 0.08); }
.ai-card-content { font-size: 15px; color: #1f2329; line-height: 1.8; font-family: inherit; margin: 0; }
.ai-structured-card.thinking { color: #8f959e; font-style: italic; display: flex; align-items: center; gap: 10px; padding: 16px 24px; }

/* 底部居中悬浮输入框 */
.chat-input-container {
  position: absolute;
  bottom: 0; left: 0; width: 100%;
  display: flex; flex-direction: column; align-items: center;
  padding: 24px 0 32px 0;
  background: linear-gradient(to top, #fff 80%, rgba(255,255,255,0));
}
.input-wrapper-inner {
  width: 100%; max-width: 800px; height: 60px; background: #fff; border-radius: 30px;
  box-shadow: 0 6px 24px rgba(31,35,41,0.08); display: flex; align-items: center; padding: 0 10px 0 24px;
  border: 1px solid #dee0e3; transition: all 0.3s;
}
.input-wrapper-inner.is-focused { border-color: #3370ff; box-shadow: 0 8px 32px rgba(51,112,255,0.15); }
.chat-input { flex: 1; border: none; outline: none; font-size: 16px; color: #1f2329; background: transparent; }
.input-right { display: flex; align-items: center; gap: 15px; }
.send-btn-circle {
  width: 44px; height: 44px; border-radius: 50%; background: #f2f3f5; color: #fff;
  display: flex; justify-content: center; align-items: center; cursor: pointer; transition: 0.3s;
}
.send-btn-circle.active { background: #3370ff; }
.ai-hint { font-size: 12px; color: #bbbfc4; margin-top: 16px; }


/* ==================== 模式 B：文档阅读模式样式 (保持不变) ==================== */
.editor-page { height: 100vh; display: flex; flex-direction: column; background: #f5f6f7; }
.toolbar { height: 56px; background: #fff; border-bottom: 1px solid #dee0e3; display: flex; align-items: center; padding: 0 24px; justify-content: space-between; flex-shrink: 0;}
.workspace { flex: 1; display: flex; overflow: hidden; position: relative; }
.editor-main { flex: 1; overflow-y: auto; display: flex; justify-content: center; padding: 50px 0; background: #f0f2f5; position: relative; }
.version-review { padding: 12px 24px; background: #fff7e8; overflow: auto; max-height: 36vh; }
.version-review p { margin: 4px 0; }
.version-review textarea { display: block; box-sizing: border-box; width: 100%; min-height: 56px; margin: 4px 0 8px; }
.paper-container { position: relative; }
.paper { width: 780px; min-height: 1100px; background: #fff; padding: 80px 100px; box-shadow: 0 4px 16px rgba(0,0,0,0.06); outline: none; line-height: 1.8; font-size: 16px; color: #1f2329; }

.ai-sidebar { width: 360px; background: #fff; border-left: 1px solid #dee0e3; display: flex; flex-direction: column; height: 100%; flex-shrink: 0;}
.ai-sidebar-top { flex-shrink: 0; }
.ai-header {
  padding: 12px 20px;
  font-weight: 600;
  border-bottom: 1px solid #f0f0f0;
  color: #1f2329;
  display: flex; /* 变成 flex 布局 */
  align-items: center;
  justify-content: space-between;
}
.chat-area { flex-grow: 1; padding: 20px; overflow-y: auto; background: #fafbfc; display: flex; flex-direction: column; }
.chat-bubble { max-width: 90%; padding: 12px 16px; border-radius: 14px; margin-bottom: 16px; font-size: 14px; box-shadow: 0 2px 8px rgba(0,0,0,0.04); }
.chat-bubble.ai { background: #fff; border: 1px solid #dee0e3; align-self: flex-start; border-bottom-left-radius: 2px;}
.rewrite-preview p { white-space: pre-wrap; overflow-wrap: anywhere; margin: 4px 0 12px; }
.chat-bubble.user { background: #3370ff; color: #fff; align-self: flex-end; margin-left: auto; border-bottom-right-radius: 2px;}
.summary-box { background: #fff; padding: 18px; border-radius: 12px; border: 1px solid #e1eaff; border-left: 5px solid #3370ff; margin: 15px; box-shadow: 0 4px 12px rgba(51,112,255,0.06); }
.input-area { flex-shrink: 0; padding: 20px; border-top: 1px solid #f0f0f0; background: #fff; }
.send-btn { width: 100%; margin-top: 12px; height: 42px; font-weight: 600; letter-spacing: 1px;}

.ai-float-ball { position: fixed; z-index: 9999; transform: translateX(-50%); cursor: pointer; filter: drop-shadow(0 4px 12px rgba(51, 112, 255, 0.4)); }
.ball-inner {background: #3370ff;color: #fff;padding: 0 12px;border-radius: 8px;display: flex;align-items: center;height: 36px;font-size: 13px;font-weight: 600;}
.ball-inner:after { content:''; position: absolute; bottom: -6px; left: 50%; transform: translateX(-50%); border-left: 6px solid transparent; border-right: 6px solid transparent; border-top: 6px solid #3370ff; }
.menu-opt {padding: 0 8px;cursor: pointer;display: flex;align-items: center;gap: 4px;transition: opacity 0.2s;}
/* 🚨 文本分析看板样式 */
.stats-box {
  padding: 16px 20px 0 20px;
  background: #fff;
}
.stats-grid {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  background: #f8f9fa;
  border-radius: 8px;
  padding: 12px 0;
  border: 1px solid #ebeef5;
}
.stat-item {
  display: flex;
  flex-direction: column;
  align-items: center;
  border-right: 1px solid #ebeef5;
}
.stat-item:last-child {
  border-right: none;
}
.stat-item .num {
  font-size: 15px;
  font-weight: 700;
  color: #3370ff;
  font-family: monospace; /* 让数字更整齐 */
}
.stat-item .desc {
  font-size: 11px;
  color: #8f959e;
  margin-top: 4px;
}

/* 1. 左侧文档信息栏 (260px) */
.left-sidebar {
  width: 260px;
  background: #f9fafb;
  border-right: 1px solid #dee0e3;
  display: flex;
  flex-direction: column;
  flex-shrink: 0;
  padding: 20px;
  overflow-y: auto;
}
.sidebar-section {
  margin-bottom: 30px;
}
.section-title {
  font-size: 14px;
  font-weight: 600;
  color: #1f2329;
  margin-bottom: 16px;
  display: flex;
  align-items: center;
  gap: 6px;
}

/* 文本分析微调 */
.stats-grid {
  display: grid;
  grid-template-columns: repeat(2, 1fr); /* 变成 2x2 网格更适合左侧窄栏 */
  gap: 12px;
}
.stat-item {
  background: #fff;
  border: 1px solid #ebeef5;
  border-radius: 8px;
  padding: 12px;
  display: flex;
  flex-direction: column;
  align-items: center;
  box-shadow: 0 2px 4px rgba(0,0,0,0.02);
}
.stat-item .num { font-size: 18px; font-weight: bold; color: #3370ff; font-family: monospace;}
.stat-item .desc { font-size: 11px; color: #8f959e; margin-top: 4px;}

/* 摘要区域 */
.summary-text {
  font-size: 13px;
  color: #646a73;
  line-height: 1.6;
  background: #fff;
  padding: 12px;
  border-radius: 8px;
  border: 1px solid #ebeef5;
}

.keywords-area {
  margin-top: 12px;
  display: flex;
  flex-wrap: wrap;        /* 确保开启换行 */
  align-items: flex-start; /* 保证行对齐 */
  gap: 8px;
  width: 100%;           /* 确保容器占满父级宽度 */
  overflow: visible;     /* 必须开启可见，防止溢出触发滚动 */
}

/* 确保每个 Tag 不会因为太长而挤压别人 */
.keyword-tag {
  white-space: normal !important; /* 强制 Tag 内部内容可以处理换行 */
  height: auto !important;        /* 让高度随内容自动适配 */
  min-height: 24px;               /* 保持一定高度 */
}

/* 协作卡片 */
.collab-card {
  background: #fff;
  border: 1px solid #e1eaff;
  border-radius: 8px;
  padding: 16px;
}
.status-dot {
  display: inline-block;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  margin-right: 6px;
}
.status-dot.online { background-color: #52c41a; box-shadow: 0 0 4px #52c41a; }

/* 2. 右侧 AI 助手栏 (拓宽到 380px) */
.expanded-ai {
  width: 380px !important; /* 加宽！让对话框更大 */
}
.chat-area {
  flex-grow: 1;
  padding: 20px;
  overflow-y: auto;
  background: #f4f5f7; /* 纯净灰底，突出气泡 */
}
.chat-bubble {
  max-width: 90%;
  padding: 14px 18px; /* 加大气泡内边距 */
  border-radius: 12px;
  margin-bottom: 20px;
  font-size: 14px;
  line-height: 1.6;
  box-shadow: 0 2px 8px rgba(0,0,0,0.04);
}
.selected-context {
  font-size: 12px;
  color: #3370ff;
  background: #e1eaff;
  padding: 6px 12px;
  border-radius: 4px;
  margin-bottom: 12px;
  display: inline-block;
}
</style>
