<template>
  <section class="feed" :aria-busy="busy || working" :inert="busy || working || undefined">
    <p v-if="error" role="alert">{{ error }} <button @click="load()" :disabled="busy">刷新</button></p>
    <button v-if="isChat && collapsed" class="summary" @click="$emit('open-todos')">
      <span v-if="busy || incomplete">{{ headline }}</span>
      <span v-else>查看待办 · {{ pending.length }} 条待处理</span> <span v-if="ready.length"> · 有新回访</span> ›
    </button>
    <template v-else-if="!isActivity">
    <div class="bar">
      <h2 aria-live="polite">{{ isTodos ? (pending.length ? '待办 · ' + pending.length + ' 条' : '暂时没有待办') : headline }}</h2>
      <button v-if="others.length && isTodos" class="quiet" :aria-expanded="showOthers" @click="showOthers = !showOthers">
        {{ showOthers ? '收起已处理' : '已处理 ' + others.length }}
      </button>
      <button v-else-if="isChat && remainingPending > 0" class="quiet" @click="$emit('open-todos')">
        另有 {{ remainingPending }} 条待办 ›
      </button>
    </div>

    <p v-if="undo" class="outcome" role="status">{{ responses[undo.response] }} · {{ undo.title }}
      <button @click="respond(undo.goal,undo.id,'OPEN')">撤销</button>
    </p>
    <article v-for="{ id, item, goal, data, key } in visible" :key="key" :class="{ lead: key === first?.key }">
      <div class="line">
        <span class="meta"><svg viewBox="0 0 24 24" aria-hidden="true"><path d="M20 13a4 4 0 0 1-4 4h-6l-6 4V7a4 4 0 0 1 4-4h8a4 4 0 0 1 4 4zM8 8h8m-8 4h5"/></svg><b v-if="item.unread">新提醒</b><b v-else-if="item.verifyOnly && item.response === 'OPEN'">待核实</b>
          <b v-else-if="item.response && item.response !== 'OPEN'">{{ responses[item.response] }}</b>{{ goal.title }}</span>
        <details v-if="item.response && !busy" class="options">
          <summary :aria-label="item.title + ' 的更多操作'">•••</summary>
          <div>
            <template v-if="item.response === 'OPEN'">
              <button @click="respond(goal,id,'DONE',item.title)">已处理</button>
              <button @click="respond(goal,id,'INACCURATE',item.title)">不准确</button>
              <button @click="respond(goal,id,'MUTED',item.title)">别再提醒</button>
            </template>
            <button v-else @click="respond(goal,id,'OPEN')">恢复待办</button>
          </div>
        </details>
      </div>
      <button class="finding" :aria-expanded="opened === key" @click="expand(goal,id,key,item)">{{ item.title }}</button>
      <p v-if="key === (opened || first?.key) && counts && formatSourceCounts(counts)" class="counts">
        <span v-if="counts.incomplete">本次核实</span>
        <span>{{ formatSourceCounts(counts) }}</span>
      </p>
      <template v-if="!opened && key === first?.key && preview">
        <blockquote>
          <router-link v-if="preview.playbackMs != null" :to="'/video/' + goal.video + '?t=' + Math.floor(preview.playbackMs/1000)">{{ timestamp(preview.playbackMs) }} 附近</router-link>
          “{{ preview.text }}”
        </blockquote>
      </template>
      <div v-if="item.response === 'OPEN' && (key === first?.key || opened === key)" class="actions">
        <button class="primary" :disabled="chatting || working || busy || (opened === key && action === 'NOTE' && !!note)" @click="checkFinding(goal,id,key,item)">帮我查一下</button>
        <button v-if="opened !== key" @click="expand(goal,id,key,item)">看原话</button>
        <button v-else @click="expand(goal,id,key,item)">收起</button>
      </div>
      <div v-if="opened === key" class="quotes" aria-live="polite">
        <p v-if="item.note">修改项 · {{ item.note }}</p>
        <CompanionFollowup v-if="item.note && item.response === 'DONE' && (data.followupEnabled || (data.followups?.[id] && data.followups[id] !== 'PREVIOUS'))"
          :goal="goal" :goals="goals" :finding="id" :state="data.followups?.[id]"
          @updated="data.followups[id] = $event" />
          <p v-if="detailError" role="alert">原话暂时无法核对，请重新展开。</p>
          <p v-else-if="!detail">正在核对原话…</p>
          <template v-else>
            <details v-if="detail.actions?.length" class="history">
              <summary>最近处理 · {{ actionLabel(detail.actions[0]) }}</summary>
              <router-link v-for="entry in detail.actions" :key="entry.runId"
                :to="{ name: route.name === 'Companion' ? 'Companion' : 'AgentWorkspace', query: { runId: entry.runId, videoId: goal.video } }">
                {{ actionLabel(entry) }} · 查看对话
              </router-link>
            </details>
            <p v-if="detail.incomplete">只显示本次核实的依据，最多 12 条。已删除或变更的内容不计入。</p>
            <p v-if="!detail.quotes.length">原依据已失效，请重新检查。</p>
            <template v-else>
              <blockquote v-for="(quote,i) in detail.quotes" :key="i">
                <router-link v-if="quote.playbackMs != null" :to="'/video/' + goal.video + '?t=' + Math.floor(quote.playbackMs/1000)">
                  {{ timestamp(quote.playbackMs) }} 附近
                </router-link>
                <span v-else>{{ quote.source === 'COMMENT' ? '评论' : '弹幕' }}</span>
                {{ quote.text }}
              </blockquote>
              <router-link :to="'/video/' + goal.video">回看视频</router-link>
              <div v-if="item.response === 'OPEN' && !working" class="actions">
                  <el-button size="small" type="primary" :aria-expanded="handling" @click="handling = !handling">处理</el-button>
              </div>
              <form v-if="handling && item.response === 'OPEN'" @submit.prevent="handle(goal,id)">
                <select v-model="action" :disabled="working" aria-label="处理方式" @change="requestId = ''">
                  <option value="CHECK">查证原因</option>
                  <option value="NOTE">只记修改项</option>
                  <option value="COMMENT">起草作者评论</option>
                  <option value="DANMAKU">起草作者弹幕</option>
                </select>
                <textarea v-if="action === 'NOTE'" v-model.trim="note" rows="2" maxlength="500" required aria-label="修改项" placeholder="下次要改什么？" />
                <p v-else>我会在原对话中核对问题和原话。发送前会请你确认。</p>
                <el-button native-type="submit" type="primary" size="small" :loading="working" :disabled="action === 'NOTE' ? !note : chatting">
                  {{ action === 'NOTE' ? '保存修改项' : '进入助手' }}
                </el-button>
                <p v-if="actionError" role="alert">{{ actionError }}</p>
              </form>
            </template>
          </template>
        </div>
      </article>
    <button v-if="isChat && remainingPending > 0" class="quiet" @click="$emit('open-todos')">
      另有 {{ remainingPending }} 条待办 ›
    </button>
    <template v-if="!showOthers">
      <CompanionFollowup v-for="entry in ready.slice(0,1)" :key="entry.key" :goal="entry.goal" :goals="goals" :finding="entry.id"
        :title="entry.item.title" state="READY" @dismiss="dismissed.add(entry.key)" />
    </template>
    </template>
    <h3 v-if="isActivity">检查记录</h3>
    <div :class="{ 'panel-card': isActivity }">
    <div v-if="isActivity || (!collapsed && (!last || error || message))" class="tools">
      <select v-if="goals.length > 1" v-model="selected" aria-label="选择视频" :disabled="busy">
        <option v-for="g in goals" :key="g.id" :value="g.id">{{ g.title }}{{ goals.some(other => other.id !== g.id && other.title === g.title) ? " · " + g.video : "" }}</option>
      </select>
      <span v-else>{{ goal.title }}</span>
      <button :disabled="busy || working || (last?.outcome === 'DEFERRED' && sameDay)" @click="load(true)">
        {{ retry.has(goal.id) ? '核对检查结果' : last?.outcome === 'MORE' ? '继续检查' : '立即检查' }}
      </button>
    </div>
    <p v-if="data && message && (isActivity || !collapsed)" role="status">{{ message }}</p>
    <ol v-if="isActivity && last" class="timeline">
      <li v-for="item in data.activity" :key="item.started">
        <time>{{ localTime(item.started) }}</time>
        <strong>{{ labels[item.outcome] }}</strong>
        <span v-if="!['FAILED','RUNNING'].includes(item.outcome)">看过 {{ item.scanned }} 条反馈</span>
        <span v-if="item.commentThrough != null || item.danmakuThrough != null">
          评论{{ coverage(item.commentThrough) }} · 弹幕{{ coverage(item.danmakuThrough) }}
        </span>
      </li>
    </ol>
    </div>
  </section>
</template>

<script setup>
/* global defineProps, defineEmits, defineExpose */
import { timestamp } from '@/agent/delivery-timeline.mjs'
import {
  RESPONSE_LABELS,
  applyFindingResponse,
  buildChatDeliveries,
  collectFindings,
  formatSourceCounts,
  partitionFindings,
  selectPrimaryCard,
} from '@/agent/echo-todos.mjs'
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import CompanionFollowup from './CompanionFollowup.vue'
import { useRoute, useRouter } from 'vue-router'
import { companionCheck, companionGoals, companionInbox, handleFinding } from '@/api/agent'

function actionLabel({ action, status, draftState }) {
  const kind = { CHECK: '查证', COMMENT: '作者评论', DANMAKU: '作者弹幕' }[action]
  const draft = { DRAFT: '草稿待确认', PUBLISHING: '发送结果待核对', PUBLISHED: '已发送' }[draftState]
  const result = { SUCCEEDED: action === 'CHECK' ? '已完成' : '未生成草稿', NEEDS_INPUT: '待补充', FAILED: '未完成', CANCELLED: '已取消', WAITING_OPERATION: '待确认' }[status]
  return kind + ' · ' + (draft || result || '进行中')
}
const labels = { AUTO_LIMIT: '自动检查额度已用完，仍可手动检查', FAILED: '检查失败，请重试', RUNNING: '正在检查', MORE: '还有反馈待核对', DEFERRED: '今天的检查次数已用完，明天继续', DONE: '检查完成' }
const props = defineProps({ goals: { type: Array, required: true }, chatting: Boolean, activity: Boolean, mode: { type: String, default: '' }, sessionId: String })
const emit = defineEmits(['open-todos', 'finding-updated'])
const isActivity = computed(() => props.mode === 'activity' || (!props.mode && props.activity))
const isTodos = computed(() => props.mode === 'todos')
const isChat = computed(() => !isActivity.value && !isTodos.value)
const selected = ref(props.goals[0].id)
const goal = computed(() => props.goals.find(g => g.id === selected.value) || props.goals[0])
const summaries = ref(new Map())
const data = computed(() => summaries.value.get(goal.value.id))
const preview = ref(null), undo = ref(null)
const dismissed = ref(new Set())
function previewQuote({ quotes, comments, danmaku, incomplete }) {
  const quote = quotes.find(q => q.playbackMs != null) || quotes[0]
  return quote && { ...quote, comments, danmaku, incomplete }
}
const detail = ref(null), opened = ref(''), detailError = ref(false)
const counts = computed(() => opened.value ? detail.value : preview.value)
const busy = ref(false), retry = new Map(), error = ref('')
const router = useRouter()
const route = useRoute()
const collapsed = ref(false)
watch(() => route.query.runId, id => { collapsed.value = !!id }, { immediate: true })
const handling = ref(false), action = ref('CHECK'), requestId = ref(''), note = ref(''), actionError = ref(''), working = ref(false)
const session = new AbortController()
let lookup, timer
const responses = RESPONSE_LABELS
const showOthers = ref(false)
const entries = computed(() => collectFindings(props.goals, summaries.value))
const partitioned = computed(() => partitionFindings(entries.value, dismissed.value))
const pending = computed(() => partitioned.value.pending)
const others = computed(() => partitioned.value.handled)
const ready = computed(() => partitioned.value.readyFollowups)
const pendingCount = computed(() => pending.value.length)
const highlighted = ref('')
const primary = computed(() => selectPrimaryCard(pending.value, highlighted.value))
const first = computed(() => primary.value.lead)
const remainingPending = computed(() => primary.value.remainingCount)
const visible = computed(() => [
  ...(isTodos.value ? pending.value : first.value ? [first.value] : []),
  ...(showOthers.value ? others.value : [])
])
const timeline = computed(() => isActivity.value || !props.sessionId ? [] : buildChatDeliveries(entries.value, props.sessionId))
const hasOlder = computed(() => !isActivity.value && props.goals.some(g => {
  const result = summaries.value.get(g.id)
  return result?.sessionId === props.sessionId && !!result?.before
}))
async function loadEarlier() {
  if (busy.value || working.value) return
  busy.value = true
  try {
    for (const g of props.goals) {
      const result = summaries.value.get(g.id)
      if (!result?.before || result.sessionId !== props.sessionId) continue
      const page = await companionInbox(g,session.signal,null,{timeline:true,before:result.before})
      if (page.sessionId !== result.sessionId) throw new Error()
      result.deliveries.push(...page.deliveries)
      result.before = page.before
      result.inbox = page.items
    }
  } catch {
    summaries.value.clear()
    detail.value = preview.value = null
    error.value = '暂时无法读取更早的提醒，请刷新。'
  } finally { busy.value = false }
}
async function openDelivery(row) {
  const entry = entries.value.find(e => e.key === row.finding)
  if (!entry || busy.value || working.value) return
  highlighted.value = entry.key
  collapsed.value = false
  showOthers.value = entry.item.response !== 'OPEN'
  await nextTick()
  await expand(entry.goal,entry.id,entry.key,entry.item,true)
  document.querySelector('.feed .finding[aria-expanded="true"]')?.scrollIntoView({ block: 'center' })
}
defineExpose({ timeline, hasOlder, pendingCount, loadEarlier, openDelivery })
watch(() => props.sessionId, () => {
  lookup?.abort()
  opened.value = highlighted.value = ''
  detail.value = preview.value = undo.value = null
  if (timeline.value.length) collapsed.value = true
})
const incomplete = computed(() => error.value || props.goals.some(g => {
  const summary = summaries.value.get(g.id)
  const latest = summary?.activity[0]
  return summary?.automaticPaused || (latest && latest.outcome !== 'DONE')
}))
const headline = computed(() => busy.value ? '正在核对反馈…' : pending.value.length
  ? (incomplete.value ? '已发现 ' + pending.value.length + ' 个问题，部分视频尚未核对' : '有 ' + pending.value.length + ' 个问题值得看看。')
  : incomplete.value ? '部分视频尚未核对' : !last.value ? '等待首次检查' : ready.value.length ? '你上次的修改有回访结果了。' : '暂时没有需要处理的问题。')
const last = computed(() => data.value?.activity[0])
const sameDay = computed(() => last.value?.started.slice(0,10) === new Date().toISOString().slice(0,10))
const message = computed(() => {
  if (data.value?.automaticPaused) return '自动检查连续失败，已暂停。可在任务中重新开启。'
  if (!last.value) return '还没有检查过。点击「立即检查」查看评论和弹幕。'
  if (last.value.outcome !== 'DONE') return labels[last.value.outcome]
  if (Object.keys(data.value.inbox || {}).length || Object.keys(data.value.findings).length) return ''
  if (last.value.scanned > 0 && last.value.scanned < 3) return '本次只看到 ' + last.value.scanned + ' 条反馈，样本较少，先继续观察。'
  return last.value.scanned ? '本次检查暂未发现需要处理的问题。' : '暂时没有新反馈。'
})
function coverage(through) {
  if (through == null) return '未核对'
  return through === '0' ? '已读到末页' : '还需续查'
}
function localTime(started) {
  const date = new Date(started.replace(' ', 'T') + 'Z')
  return Number.isNaN(date.getTime()) ? started : date.toLocaleString('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })
}
async function load(check = false, change) {
  if (busy.value) return
  busy.value = true
  lookup?.abort()
  opened.value = ''
  undo.value = null
  detail.value = null
  preview.value = null
  error.value = ''
  const {signal} = session
  const target = goal.value
  const next = new Map()
  try {
    if (change) await companionInbox(change.goal, signal, change.id, { response: change.response })
    if (check) {
      if (!retry.has(target.id)) retry.set(target.id,crypto.randomUUID())
      await companionCheck(target, signal, { requestId: retry.get(target.id) })
      retry.delete(target.id)
    }
    // Refresh one video at a time. Only an explicit check may request inference.
    for (const g of props.goals) {
      if (signal.aborted) return
      try {
        const result = await companionCheck(g,signal)
        if (result.inboxEnabled) {
          const page = await companionInbox(g,signal,null,{timeline:true})
          if (page.sessionId) {
            result.inbox = page.items
            result.sessionId = page.sessionId
            result.deliveries = page.deliveries
            result.before = page.before
          } else result.inbox = page
        }
        if (!result.findings || !Array.isArray(result.activity)) throw new Error('反馈格式错误')
        next.set(g.id,result)
      } catch {
        error.value = '检查状态未确认，请刷新或在任务中核对授权。'
      }
    }
    summaries.value = next
    if (timeline.value.length) collapsed.value = true
    const lead = first.value
    if (lead && !collapsed.value && !signal.aborted) {
      try {
        lookup = new AbortController()
        const previewSignal = lookup.signal
        const evidence = await companionCheck(lead.goal,previewSignal,{finding:lead.id})
        if (!previewSignal.aborted && lead.key === first.value?.key) preview.value = previewQuote(evidence)
      } catch { /* Explicit expansion offers retry without marking a preview as read. */ }
    }
  } catch {
    summaries.value = new Map()
    error.value = '操作结果未确认，请刷新后核对。'
  } finally { busy.value = false }
}
async function respond(goal,id,response,title) {
  showOthers.value = false
  await load(false,{goal,id,response})
  applyFindingResponse(summaries.value, { goalId: goal.id, findingId: id, response })
  emit('finding-updated', { goalId: goal.id, findingId: id, response })
  if (title && summaries.value.get(goal.id)?.inbox?.[id]?.response === response) undo.value = {goal,id,response,title}
}
async function checkFinding(goal,id,key,item) {
  if (opened.value !== key || !detail.value?.quotes.length) await expand(goal,id,key,item,true)
  if (opened.value !== key || !detail.value?.quotes.length || props.chatting) return
  if (action.value !== 'CHECK') requestId.value = ''
  action.value = 'CHECK'
  handling.value = true
  await handle(goal,id)
}
async function handle(goal,id) {
  if (working.value || (action.value !== 'NOTE' && props.chatting)) return
  working.value = true
  actionError.value = ''
  const { signal } = lookup
  try {
    requestId.value ||= crypto.randomUUID()
    const runId = await handleFinding(goal, id, action.value, requestId.value, note.value, signal)
    if (signal.aborted) return
    if (runId) {
      await router.push({ name: route.name === 'Companion' ? 'Companion' : 'AgentWorkspace', query: { runId, videoId: goal.video } })
      handling.value = false
      opened.value = ''
      requestId.value = ''
    } else {
      applyFindingResponse(summaries.value, { goalId: goal.id, findingId: id, response: 'DONE', note: note.value })
      emit('finding-updated', { goalId: goal.id, findingId: id, response: 'DONE' })
      showOthers.value = true
      await load(false)
    }
  } catch {
    if (!signal.aborted) actionError.value = '处理结果未确认，请重试或刷新核对依据。'
  } finally { working.value = false }
}
async function expand(goal,id,key,item,force = false) {
  handling.value = false
  action.value = 'CHECK'
  requestId.value = actionError.value = ''
  note.value = item.note || ''
  lookup?.abort()
  opened.value = opened.value === key && !force ? '' : key
  detail.value = null
  detailError.value = false
  if (!opened.value) return
  if (key === first.value?.key) preview.value = null
  lookup = new AbortController()
  const { signal } = lookup
  try {
    const result = await companionCheck(goal, signal, { finding: id })
    if (signal.aborted) return
    if (item?.unread && result.quotes.length) {
      await companionInbox(goal, signal, id, { seen: item.unread })
      if (!signal.aborted) item.unread = 0
    }
    if (!signal.aborted) {
      detail.value = result
      if (key === first.value?.key) preview.value = previewQuote(result)
    }
  } catch { if (!signal.aborted) detailError.value = true }
}
async function checkAccess() {
  if (document.hidden || busy.value) return
  let current = []
  try { current = await companionGoals(null,null,session.signal) } catch { /* Hide quotes until access is confirmed. */ }
  if (session.signal.aborted) return
  for (const g of props.goals) {
    if (current.some(item => item.id === g.id && item.version === g.version && item.state === 'ACTIVE')) continue
    summaries.value.delete(g.id)
    lookup?.abort()
    detail.value = preview.value = undo.value = null
    opened.value = ''
    error.value = '暂时无法确认授权，请刷新后查看。'
  }
}
onMounted(() => {
  load()
  window.addEventListener('focus',checkAccess)
  timer = setInterval(() => {
    if (document.hidden) return
    if (props.chatting || opened.value || showOthers.value || working.value) checkAccess()
    else load()
  }, 15 * 60 * 1000)
})
onBeforeUnmount(() => {
  window.removeEventListener('focus',checkAccess)
  clearInterval(timer)
  session.abort()
  lookup?.abort()
})
</script>

<style scoped>
.feed {font-size:14px;color:var(--workbench-ink);}
button,select,textarea {font:inherit;color:inherit;}
button {background:none;border:0;cursor:pointer;border-radius:9px;padding:8px 12px;}
button:hover {background:var(--workbench-soft);}
button:disabled {opacity:.55;cursor:default;}
.bar,.line,.tools,.actions {display:flex;align-items:center;justify-content:space-between;gap:8px;}
.summary {background:var(--workbench-soft);color:var(--workbench-muted);border-radius:18px;font-size:13px;}
.bar {margin:0 0 5px;}
.outcome {font-size:14px;margin:6px 0;}
.outcome button {color:var(--workbench-accent);}
@media(min-width:840px){.bar {max-width:468px;}}
h2 {font-weight:400;margin:0;font-size:16px;border-radius:20px 20px 20px 5px;background:#ebebee;padding:10px 15px;line-height:1.45;}
article {background:var(--workbench-raised);border:1px solid #f0f0f1;border-radius:22px;padding:14px 16px;margin:4px 0 9px;max-width:468px;box-shadow:0 3px 18px #171c2709;}
.meta {display:flex;align-items:center;gap:6px;}
.meta svg {width:22px;height:22px;stroke:#191a1d;stroke-width:1.7;fill:none;stroke-linejoin:round;stroke-linecap:round;flex:none;}
.counts {display:flex;flex-wrap:wrap;gap:4px 10px;margin:8px 0 4px;}
.meta,.quiet,.tools,details,p {color:var(--workbench-muted);font-size:13px;}
b,a,[role=alert] {color:#075fc0;margin-right:9px;}
.finding {display:block;text-align:left;font-size:16px;font-weight:600;padding:5px 0;overflow-wrap:anywhere;max-width:100%;}
.lead .finding {font-size:17px;}
blockquote {background:var(--workbench-soft);border-radius:15px;padding:13px 15px;margin:10px 0;white-space:pre-wrap;font-size:15px;}
.actions {flex-wrap:wrap;justify-content:flex-start;margin-top:13px;}
.actions button {background:var(--workbench-soft);border-radius:22px;flex:1;font-size:15px;font-weight:500;padding:7px;}
.actions .primary {order:1;background:linear-gradient(110deg,#0065d6,#4252e8);color:white;}
.actions button:focus-visible,.options summary:focus-visible {outline:2px solid #0065d6;outline-offset:2px;}
h3 {font-size:22px;font-weight:650;line-height:42px;margin:0 0 18px;}
.panel-card .tools {margin:0;font-size:17px;color:var(--workbench-ink);font-weight:600;}
.panel-card .tools select {padding:9px 12px;background:var(--workbench-soft);border-radius:12px;max-width:70%;}
.panel-card .tools button {border-radius:24px;background:#bceaff;color:#06496e;font-size:16px;padding:9px 20px;}
.panel-card .tools button:hover:not(:disabled) {background:#a4e1ff;}
.panel-card p {font-size:16px;margin:18px 0 0;}
.timeline {list-style:none;margin:20px 0 0;padding:22px 0 0 6px;border-top:1px solid #e6e8ec;}
.timeline li {position:relative;display:grid;gap:5px 16px;font-size:17px;padding:0 0 24px 18px;border-left:1px solid #dce0e5;}
.timeline li:last-child {border-color:transparent;padding-bottom:0;}
.timeline li::before {content:"";position:absolute;left:-5px;top:8px;width:9px;height:9px;border-radius:50%;background:#959ca7;}
.timeline li:first-child::before {background:#0098db;}
.timeline time,.timeline span {color:var(--workbench-muted);font-size:15px;}
@media(min-width:960px) {
  .timeline li {grid-template-columns:1fr auto;}
  .timeline strong {font-weight:600;}
  .timeline time {grid-column:2;grid-row:1;}
  .timeline span {grid-column:1;}
}
.tools {margin:16px 0 4px;flex-wrap:wrap;}
.tools select {border:0;background:transparent;width:auto;max-width:65%;padding:5px;}
.history {margin:10px 0;}
.history a {display:block;padding:6px;}
summary {cursor:pointer;padding:6px 0;}
.options {position:relative;}
.options summary {list-style:none;padding:6px 9px;}
.options div {position:absolute;right:0;top:100%;z-index:2;display:grid;background:var(--workbench-raised);box-shadow:var(--workbench-whisper);padding:6px;border:1px solid var(--workbench-border);border-radius:14px;width:128px;}
textarea,form select {display:block;padding:8px;border:1px solid var(--workbench-border);background:var(--workbench-raised);border-radius:8px;margin:12px 0;width:100%;box-sizing:border-box;}
@media(max-width:520px){article{padding:12px 15px;}.lead .finding{font-size:17px;}}
@media (min-width:960px) {
  .bar,article {max-width:640px;}
  .bar h2 {background:none;color:var(--workbench-muted);padding:4px 0;}
  article {box-sizing:border-box;padding:20px 24px 22px;margin:12px 0;border-color:#e6e8ec;}
  .meta,.quiet,.summary,.counts,.options {font-size:15px;}
  .meta {gap:10px;}
  .meta b {margin-right:4px;white-space:nowrap;}
  .finding,.lead .finding {font-size:20px;font-weight:650;line-height:1.45;padding:10px 0 6px;}
  blockquote {font-size:16px;margin:14px 0;padding:14px 16px;line-height:1.6;}
  blockquote a {text-decoration:underline;text-underline-offset:3px;}
  .actions button {flex:none;padding:9px 20px;font-size:16px;}
  .actions .primary {background:#bceaff;color:#06496e;}
  .actions .primary:hover {background:#a4e1ff;}
  .actions button:not(.primary):hover {background:#e8ebef;}
  .actions {gap:12px;margin-top:20px;}
}
</style>
