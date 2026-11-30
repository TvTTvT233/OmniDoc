<template>
  <section class="panel" aria-label="案例会话">
    <h2>案例材料用途</h2>
    <div class="inline">
      <select aria-label="打开案例会话" :value="session" :disabled="busy" @change="select($event.target.value)">
        <option value="" disabled>选择会话</option>
        <option v-for="(id, index) in sessions" :key="id" :value="id">会话 {{ sessions.length-index }} · {{ id.slice(0,8) }}</option>
      </select>
      <button :disabled="busy" @click="run(create)">新建案例会话</button>
    </div>
    <form v-if="session" class="inline" @submit.prevent="run(ask)">
      <label>询问材料用途<input v-model.trim="question" required /></label>
      <button :disabled="busy">提问</button>
    </form>
    <p v-if="error" role="alert">{{ error }}</p>
    <p v-if="answer" style="white-space:pre-line">{{ answer }}</p>
    <p v-if="session && !facts.length && !busy && !error">当前没有已确认的材料用途。</p>
    <div v-for="(fact,i) in facts" :key="fact.assignmentId || i" class="inline">
      <template v-if="fact.state === 'CONFIRMED'">
        <span>{{ fact.name }} → {{ fact.requirement }} · {{ fact.confirmedBy }} · {{ fact.confirmedAt }}</span>
        <button @click="run(() => evidence(fact))">打开依据</button>
      </template>
      <span v-else>{{ reasons[fact.state] }}</span>
    </div>
    <button @click="$emit('confirm')">确认材料用途</button>
  </section>
</template>

<script setup>
import { ref, onMounted, onBeforeUnmount } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { reviewM0Api as api, reviewError } from '../../api/reviewM0'
const props = defineProps({ caseId: { type: String, required: true } })
defineEmits(['confirm'])
const route = useRoute(), router = useRouter()
const sessions = ref([]), session = ref(''), facts = ref([]), answer = ref(''), error = ref(''), busy = ref(false)
const question = ref('哪些材料已被我确认为哪项要求的依据？')
const reasons = { WITHDRAWN: '来源已撤回，请关联当前材料并重新确认。', RECONFIRM: '来源或要求已变化，请重新确认。', UNAVAILABLE: '依据不可访问。', UNVERIFIED: '来源状态待核验。' }
let active = true
onBeforeUnmount(() => { active = false })
async function run(action) {
  if (busy.value) return
  busy.value = true
  error.value = ''
  try { await action() } catch (e) { facts.value = []; answer.value = ''; error.value = reviewError(e).message }
  finally { busy.value = false }
}
async function open(id) {
  if (!active) return
  answer.value = ''
  facts.value = []
  session.value = id
  await router.replace({ query: { ...route.query, session: id } })
  facts.value = await api.facts(props.caseId, id)
}
function select(id) { run(() => open(id)) }
async function create() {
  const { conversationId } = await api.createSession(props.caseId)
  sessions.value.unshift(conversationId)
  await open(conversationId)
}
async function ask() {
  const result = await api.ask(session.value, question.value)
  if (result.status !== 'success') throw Error('CASE_ANSWER_UNAVAILABLE')
  answer.value = result.answer
  facts.value = result.facts
}
async function evidence(fact) {
  const { blob, name } = await api.download(props.caseId, fact.materialId, session.value, fact.assignmentId)
  if (!active) return
  const url = URL.createObjectURL(blob), link = document.createElement('a')
  link.href = url
  link.download = name
  link.click()
  setTimeout(() => URL.revokeObjectURL(url), 1000)
}
onMounted(() => run(async () => {
  sessions.value = await api.sessions(props.caseId)
  const id = sessions.value.includes(route.query.session) ? route.query.session : sessions.value[0]
  if (id) await open(id)
}))
</script>
