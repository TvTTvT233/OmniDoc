<template>
  <main class="review-page">
    <header class="review-header"><router-link to="/review-m0">← 材料预审</router-link></header>
    <h1>规则变更影响分析</h1>
    <p>在文档工作台分段保存两版通知，再逐条核对变化。</p>
    <fieldset class="panel controls" :disabled="busy">
      <label>通知 <select aria-label="通知" v-model="documentId" @change="selectDocument"><option value="">选择通知</option><option v-for="d in documents" :key="d.id" :value="d.id">{{ d.title }}</option></select></label>
      <label v-for="side in sides" :key="side.key">{{ side.label }}
        <select :aria-label="side.label" v-model="pair[side.key]"><option v-for="v in versions" :key="v" :value="v">v{{ v }}</option></select>
      </label>
      <button class="primary" :disabled="!pair.old || pair.new <= pair.old" @click="generate">生成候选差异</button>
    </fieldset>
    <details v-if="history.length" class="panel"><summary>此通知最近的分析</summary>
      <p v-for="h in history" :key="h.id"><router-link :to="{query:{analysis:h.id}}">v{{ h.oldVersion }} → v{{ h.newVersion }} · {{ h.confirmed ? '已确认' : '预览' }}</router-link></p>
    </details>
    <p v-if="error" class="notice error" role="alert">{{ error }}</p>
    <p v-if="busy" role="status">正在读取或保存…</p>
    <template v-if="analysis">
      <h2>{{ title }} · v{{ analysis.versions.oldVersion }} → v{{ analysis.versions.newVersion }}</h2>
      <div class="columns">
        <section v-for="side in sides" :key="side.key" class="panel"><h3>{{ side.label }}原文</h3>
          <div class="source"><p v-for="line in analysis.preview[side.key+'Lines']" :key="line.number" :id="side.key+'-'+line.number"
            :class="{selected: focus[side.key] === line.number}"><b>{{ line.number }}</b> {{ line.text }}</p></div>
        </section>
      </div>
      <h2>{{ confirmed ? '已确认的决定' : '逐条核对' }}</h2>
      <p v-if="!rows.length">两个版本没有候选差异。</p>
      <fieldset :disabled="busy" class="panel">
        <p v-if="!confirmed && rows.length">每条候选依据各使用一次。要拆分或重新对应，请调整两侧行号并添加配对，再为每一行选择决定。</p>
        <datalist v-for="side in sides" :key="side.key" :id="side.key+'-anchors'">
          <option v-for="line in candidates(side.key)" :key="line.number" :value="line.number">{{ line.text.slice(0,60) }}</option>
        </datalist>
        <div v-for="(row,i) in rows" :key="i" class="controls change">
          <label v-for="side in sides" :key="side.key">{{ side.label }}依据
            <input type="number" min="1" step="1" placeholder="无" :list="side.key+'-anchors'" :disabled="confirmed"
              :value="row[side.key+'Line']" @input="row[side.key+'Line'] = $event.target.value ? $event.target.valueAsNumber : null">
            <span>{{ excerpts[side.key].get(row[side.key+'Line']) }}</span>
          </label>
          <small>初始建议 · {{ proposalLabel(row) }}</small>
          <label>决定 <select aria-label="决定" v-model="row.kind" :disabled="confirmed"><option v-for="(name,k) in labels" :key="k" :value="k">{{ name }}</option></select></label>
          <button @click="locate(row)">查看依据</button><button v-if="!confirmed" @click="rows.splice(i,1)">移除此配对</button>
        </div>
        <button v-if="!confirmed" @click="rows.push({oldLine:null,newLine:null,kind:'UNCERTAIN'})">添加配对</button>
      </fieldset>
      <template v-if="!confirmed">
        <h2>案例适用范围</h2>
        <fieldset class="panel" :disabled="busy">
          <label>案例 <select aria-label="案例" v-model="caseId" @change="selectCase"><option value="">选择案例</option>
            <option v-for="c in view.cases" :key="c.caseId" :value="c.caseId">{{ c.title }} · {{ relations[c.relation] }}</option></select></label>
          <template v-if="selectedCase">
            <p>勾选此案例适用的旧版规则。本次保存将更新该案例的通知关联。</p>
            <label v-for="line in analysis.preview.oldLines" :key="line.number" class="scope"><input type="checkbox" v-model="boundLines" :value="line.number">{{ line.number }} · {{ line.text }}</label>
            <label class="scope"><input type="checkbox" v-model="includesAdditions">适用该通知新增条款</label>
            <button @click="bind">保存案例关联</button>
          </template>
        </fieldset>
        <button class="primary" :disabled="busy || rows.some(r=>r.kind==='UNCERTAIN')" @click="confirm">确认决定并查看影响</button>
      </template>
      <section v-else><h2>案例影响</h2>
        <p v-if="!confirmed.impacts.length">当前没有相关案例。</p>
        <article class="panel" v-for="item in confirmed.impacts" :key="item.caseId"><h3>{{ item.title }} · {{ statuses[item.status] }}</h3>
          <p v-if="item.scope">适用旧版行号 {{ item.scope.oldLines.join('、') || '无' }} · {{ item.scope.includesAdditions ? '含新增条款' : '排除新增条款' }}</p>
          <p v-if="item.status==='VERIFY_LINK'">缺少与本通知旧版本可核验的关联，请确认适用范围。</p>
          <p v-else-if="!item.reasons.length">已确认的适用范围内没有变更。</p>
          <button v-for="(r,i) in item.reasons" :key="i" @click="locate(r)">{{ labels[r.kind] }} · {{ evidenceLabel(r) }}</button>
          <router-link :to="'/review-m0/'+encodeURIComponent(item.caseId)">打开案例与复审 →</router-link>
        </article>
      </section>
    </template>
  </main>
</template>

<script setup>
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import request from '../../utils/request'
import { docApi } from '../../api/document'
import './reviewM0.css'

const route = useRoute(), router = useRouter()
const root = '/review-m0/impact/analyses'
const labels = {ADDED:'新增', REMOVED:'删除', MATERIAL:'实质变更', WORDING:'措辞调整', UNCERTAIN:'待裁决', REJECT:'驳回'}
const relations = {MATCH:'已关联本版本', UNKNOWN:'待关联', OTHER:'已关联其他通知', VERSION:'已关联其他版本'}
const statuses = {REVIEW:'待复核', RETAIN:'保留既有结论', VERIFY_LINK:'待确认'}
const sides = [{key:'old',label:'旧版'},{key:'new',label:'新版'}]
const documents = ref([]), versions = ref([]), pair = ref({}), documentId = ref('')
const view = ref(null), rows = ref([]), busy = ref(false), error = ref('')
const history = ref([])
const focus = ref({}), caseId = ref(''), boundLines = ref([]), includesAdditions = ref(false)
const analysis = computed(()=>view.value?.analysis), confirmed = computed(()=>analysis.value?.confirmed)
const title = computed(()=>documents.value.find(d=>d.id===analysis.value?.versions.documentId)?.title || '通知')
const selectedCase = computed(()=>view.value?.cases.find(c=>c.caseId===caseId.value))
const excerpts = computed(()=>Object.fromEntries(sides.map(({key})=>[key,new Map(
  (analysis.value?.preview[key+'Lines'] || []).map(line=>[line.number,line.text.slice(0,45)])
)])))
function candidates(side) {
  const lines = new Set(analysis.value.preview.changes.map(c=>c[side+'Line']))
  return analysis.value.preview[side+'Lines'].filter(l=>lines.has(l.number))
}
function proposalLabel(row) {
  const match = analysis.value.preview.changes.find(c=>c.oldLine===row.oldLine && c.newLine===row.newLine)
  return match ? labels[match.kind] : '人工重新配对'
}
function evidenceLabel(row) {
  return [row.oldLine && '旧版第 '+row.oldLine+' 行',row.newLine && '新版第 '+row.newLine+' 行'].filter(Boolean).join(' / ')
}
function locate(row) {
  focus.value = {old:row.oldLine,new:row.newLine}
  for (const {key} of sides) document.getElementById(key+'-'+focus.value[key])?.scrollIntoView({block:'nearest'})
}
async function run(action) {
  busy.value = true
  error.value = ''
  try { await action() } catch(e) { error.value = e.response?.data?.message || e.message }
  finally { busy.value = false }
}
function show(data) {
  view.value = data
  rows.value = (data.analysis.confirmed?.changes || data.analysis.preview.changes).map(c=>({...c}))
  caseId.value = ''
  focus.value = {}
}
async function read(id) {
  view.value = null
  if (id) {
    show((await request.get(root+'/'+encodeURIComponent(id))).data)
    await nextTick()
    if (route.query.old || route.query.new) locate({oldLine:Number(route.query.old),newLine:Number(route.query.new)})
  }
}
async function selectDocument() {
  history.value = []
  view.value = null
  if (route.query.analysis) await router.replace({query:{}})
  versions.value = []
  pair.value = {}
  if (!documentId.value) return
  await run(async()=>{
    const res = await docApi.getVersions(documentId.value)
    versions.value = res.data.filter(v=>v.verifiedVersion===v.versionNumber && v.canonicalText?.trim()).map(v=>v.versionNumber).sort((a,b)=>a-b)
    pair.value = {old:versions.value.at(-2),new:versions.value.at(-1)}
    history.value = (await request.get(root,{params:{documentId:documentId.value}})).data
    if (versions.value.length<2) error.value='此通知需要两个含正文的已保存版本。'
  })
}
function generate() {
  return run(async()=>{
    const res = await request.post(root,{documentId:documentId.value,oldVersion:pair.value.old,newVersion:pair.value.new})
    show(res.data)
    history.value = [{id:analysis.value.id, ...analysis.value.versions, confirmed:false}, ...history.value].slice(0,50)
    await router.push({query:{analysis:res.data.analysis.id}})
  })
}
function selectCase() {
  boundLines.value = [...(selectedCase.value?.scope?.oldLines || [])]
  includesAdditions.value = selectedCase.value?.scope?.includesAdditions || false
}
function bind() {
  return run(async()=>{
    const res = await request.put(root+'/'+analysis.value.id+'/dependencies/'+encodeURIComponent(caseId.value), {
      expectedRevision:analysis.value.revision, expectedBinding:selectedCase.value.revision,
      scope:{oldLines:boundLines.value,includesAdditions:includesAdditions.value}
    })
    view.value = res.data
    selectCase()
  })
}
function confirm() {
  return run(async()=>{
    const res = await request.post(root+'/'+analysis.value.id+'/confirm',{
      expectedRevision:analysis.value.revision, changes:rows.value
    })
    show(res.data)
    history.value = history.value.map(h=>h.id===analysis.value.id ? {...h,confirmed:true} : h)
  })
}
watch(()=>route.query.analysis, id=>{ if(id!==analysis.value?.id) run(()=>read(id)) })
onMounted(()=>run(async()=>{
  documents.value = (await docApi.getUserDocs(localStorage.getItem('userId'))).data
  await read(route.query.analysis)
}))
</script>
<style scoped>
.controls{display:flex;align-items:center;flex-wrap:wrap;gap:.8rem}
.columns{display:grid;grid-template-columns:repeat(2,minmax(0,1fr));gap:1rem}
.source{max-height:19rem;overflow:auto;overflow-wrap:anywhere}
.source p{white-space:pre-wrap;margin:.2rem 0;padding:.35rem}
.source b{color:#52657a;margin-right:.4rem}
.selected{background:#fff1b8}
.change input[type=number]{width:5rem}
.change label span{display:block;max-width:28ch;overflow-wrap:anywhere}
.change{padding:.8rem 0;border-bottom:1px solid #ddd}
select{max-width:100%;padding:.35rem}.scope{display:block;margin:.45rem 0}
article a{display:block;margin-top:.7rem}
@media(max-width:680px){.columns{grid-template-columns:1fr}}
</style>
