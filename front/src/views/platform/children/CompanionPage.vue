<template>
  <AgentWorkspace companion creator :deliveries="findings?.timeline" :older-deliveries="findings?.hasOlder"
    @open-delivery="openFindingFromChat" @older-deliveries="findings?.loadEarlier()" @show-chat="openTab('chat')" :class="{ panel: settings || editing || tab === 'todos' || tab === 'watching' }">
    <template #controls="{ newChat, busy: running, openMemory }">
      <button class="portrait" aria-label="Echo-Dots" :title="tab === 'todos' ? '返回对话' : '查看待办'" :aria-expanded="tab === 'todos'" @click="openTab(tab === 'todos' ? 'chat' : 'todos')">
        <span class="face"><img src="@/assets/companion.jpg" alt="" width="78" height="78"></span>
        <strong>Echo-Dots<small v-if="running">正在处理…</small></strong>
      </button>
      <div class="head-tools">
        <button aria-label="新对话" title="新对话" :disabled="running" @click="newChat"><EditPen /></button>
        <details ref="menu" class="secondary-menu">
          <summary aria-label="更多菜单" title="更多">•••</summary>
          <div class="secondary-menu-list">
            <button type="button" @click="openWatching">正在关注</button>
            <button type="button" :disabled="busy || !!error" @click="closeMenu(); start()">添加关注视频</button>
            <button v-if="openMemory" type="button" @click="closeMenu(); openMemory(menu)">管理个人记忆</button>
            <router-link :to="returnLocation" @click="closeMenu">返回{{ returnLabel }} ↗</router-link>
          </div>
        </details>
      </div>
    </template>
    <template #prefix>
      <button ref="add" type="button" class="add" aria-label="常用提问" :aria-expanded="ideas" title="添加视频或使用常用提问" @click="ideas = !ideas"><Plus /></button>
    </template>
    <template #dock="{ focusChat, suggestions, pick, occupied, openMemory }">
      <div v-if="ideas" class="ideas">
        <button :disabled="busy || !!error" @click="start()">添加关注视频</button>
        <button v-if="openMemory" type="button" @click="ideas = false; openMemory(add)">管理个人记忆</button>
        <button v-for="item in suggestions" :key="item.text" :disabled="occupied" @click="pick(item); openTab('chat',focusChat)">{{ item.title }}</button>
      </div>
    </template>
    <template #navigation="{ focusChat, openMemory }">
      <nav class="dock" aria-label="Echo-Dots 视图">
        <button aria-label="对话" title="对话" :aria-pressed="tab === 'chat'" @click="openTab('chat',focusChat)">
          <svg viewBox="0 0 24 24"><path d="M21.3 11.6c0 4.8-4.1 8.5-9.3 8.5-1.5 0-3-.3-4.2-.9L3 20.7l1.6-4.1a7.8 7.8 0 0 1-1.9-5C2.7 6.9 6.9 3.3 12 3.3s9.3 3.6 9.3 8.3Z"/></svg>对话
        </button>
        <button aria-label="待办" title="跨视频待办" :aria-pressed="tab === 'todos'" @click="openTab('todos')">
          <svg viewBox="0 0 24 24"><rect x="4" y="3" width="16" height="18" rx="4"/><path d="m8 12 3 3 5-7"/></svg>待办<span v-if="findings?.pendingCount" class="dock-badge">{{ findings.pendingCount }}</span>
        </button>
      </nav>
      <details class="secondary-menu secondary-menu--sidebar">
        <summary>更多</summary>
        <div class="secondary-menu-list">
          <button type="button" :aria-pressed="tab === 'watching'" @click="openWatching">正在关注</button>
          <button type="button" :disabled="busy || !!error" @click="start()">添加关注视频</button>
          <button v-if="openMemory" type="button" @click="openMemory($event.currentTarget)">管理个人记忆</button>
          <router-link :to="returnLocation">返回{{ returnLabel }} ↗</router-link>
        </div>
      </details>
    </template>
    <template #goal-draft="{ proposal, runId, sessionId }">
      <div v-if="receipt?.runId === runId" class="goal-receipt" role="status">
        <span>{{ receipt.text }}</span>
        <button v-if="receipt.goalId && !receipt.stopped" type="button" class="review-task review-task--danger" :disabled="busy"
          @click="stopCreatedGoal(receipt.goalId, runId)">停止</button>
      </div>
      <div v-else-if="dismissedProposals.has(runId)" class="goal-receipt" role="status">
        <span>已取消本次关注设置。</span>
      </div>
      <div v-else-if="classifyGoalProposal(proposal).kind === 'DIRECT_CREATE'" class="task-proposal">
        <span v-if="autoCreatingRunId === runId" role="status">正在创建关注任务…</span>
        <template v-else>
          <button type="button" class="review-task" :disabled="busy"
            @click="directCreateGoal(proposal, runId, sessionId)">直接关注视频 {{ proposal.video }}{{ proposal.objective ? '（重点：' + proposal.objective + '）' : '' }}</button>
          <button type="button" class="review-task review-task--muted" :disabled="busy"
            @click="start(proposal.video, runId, proposal.objective)">手动核对范围</button>
          <button type="button" class="review-task review-task--muted" :disabled="busy"
            @click="dismissProposal(runId)">取消</button>
        </template>
      </div>
      <div v-else-if="classifyGoalProposal(proposal).kind === 'CLARIFY_VIDEO'" class="task-proposal goal-clarify-card">
        <button v-for="vid in classifyGoalProposal(proposal).candidates" :key="vid" type="button" class="review-task" :disabled="busy"
          @click="directCreateGoal({ ...proposal, video: vid }, runId, sessionId)">关注视频 {{ vid }}</button>
        <button type="button" class="review-task" :disabled="busy"
          @click="start('', runId, proposal.objective)">选择要关注的视频</button>
        <button type="button" class="review-task review-task--muted" :disabled="busy"
          @click="dismissProposal(runId)">取消</button>
      </div>
      <button v-else-if="proposal.action === 'LIST'" type="button" class="review-task" @click="toggle">查看关注任务</button>
      <div v-else-if="operations[proposal.action]" class="task-proposal">
        <p>{{ operations[proposal.action].description }}</p>
        <button v-for="g in candidates(proposal)" :key="g.id" type="button" class="review-task" :disabled="busy"
          @click="confirmTask(g,proposal.action,runId)">{{ operations[proposal.action].label }} · {{ g.title }}（视频 {{ g.video }}）</button>
        <button v-if="!candidates(proposal).length" type="button" class="review-task" @click="toggle">没有匹配的任务，查看全部</button>
      </div>
    </template>
    <template #opening="{ busy: chatting, sessionId, sessionPending }">
    <section ref="home" class="companion" aria-label="Echo-Dots">
    <p v-if="error" role="alert">{{ error }} <button @click="refresh" :disabled="busy">刷新</button></p>
    <template v-if="!editing && !busy && !error">
      <CompanionFindings v-if="active.length" ref="findings" :session-id="sessionId" :mode="tab === 'todos' ? 'todos' : tab === 'watching' ? 'activity' : 'chat'" :goals="active" :chatting="chatting" @open-todos="openTab('todos')" />
      <p v-else-if="!settings" class="empty">{{ emptyMessage }}</p>
    </template>
    <div v-if="!editing && !busy && !error && (settings || !goals.length)" class="task-heading">
      <h2 v-if="settings">关注的视频</h2>
      <el-button type="primary" @click="start()">选择视频</el-button>
    </div>
    <form class="panel-card" v-if="editing" @submit.prevent="!sessionPending && create(sessionId)">
      <h2>想让我关注哪期视频？</h2>
      <label for="search-video">搜索我的视频</label>
      <input id="search-video" v-model="query" type="search" placeholder="按标题搜索" maxlength="120"
        @input="search" @keydown.enter.prevent="search" />
      <select v-model="video" aria-label="授权视频" required @change="consent = false">
        <option disabled value="">请选择视频</option>
        <option v-for="v in picker.items" :key="v.videoId" :value="String(v.videoId)">{{ v.title }}{{ picker.items.some(other => other !== v && other.title === v.title) ? " · " + v.videoId : "" }}</option>
      </select>
      <p role="status" v-if="picker.loading">正在读取视频…</p>
      <p v-else-if="picker.errorMessage" role="alert">{{ picker.errorMessage }}</p>
      <p v-else-if="!picker.items.length">没有找到视频，请更换关键词。</p>
      <el-button v-if="picker.hasMore" :disabled="picker.loading" @click="videos.fetchPage(query,true)">加载更多</el-button>
      <label for="goal-objective">希望重点关注什么？（可选）</label>
      <input id="goal-objective" maxlength="500" v-model="objective" placeholder="例如，新手在哪一步卡住了" @input="consent = false" />
      <p v-if="!accountConsented">首次启用说明：Echo-Dots 会继承当前账号权限并逐视频校验归属，读取所选视频的评论、父评论、弹幕原文片段及播放位置，连同关注重点发送给 {{ consentProvider }} 模型服务以归纳观众问题。公开回复或发布仍须你单独确认；暂停或撤销可阻止后续读取，已发送的数据无法收回。</p>
      <p v-else>将继承当前账号的跟进权限并校验该视频归属，无需重复签署或 30 天续签；公开回复或发布仍须单独确认。</p>
      <label v-if="draftRun"><input type="checkbox" v-model="automatic" @change="!accountConsented && (consent = false)" /> 同时开启自动检查，每 15 分钟检查一次</label>
      <label v-if="!accountConsented"><input type="checkbox" v-model="consent" required /> 我已知晓模型接收方（{{ consentProvider }}）和数据用途，确认首次启用</label>
      <div class="actions">
        <el-button native-type="submit" type="primary" :disabled="busy || sessionPending || (!accountConsented && !consent) || !video">开始关注</el-button>
        <el-button :disabled="busy" @click="close">取消</el-button>
      </div>
    </form>
    <p v-if="busy" role="status">正在更新…</p>
    <article class="panel-card" v-for="g in settings && !editing ? goals : []" :key="g.id">
      <div class="task-body">
        <h2>{{ g.title || '视频已不可用' }}</h2>
        <p>{{ g.state === 'ACTIVE' ? (isNativeExpiry(g.expiresUtc) ? '持续关注中' : '关注至 ' + expiry(g.expiresUtc)) : labels[g.state] }}</p>
        <form v-if="editingId === g.id" @submit.prevent="update({ version: g.version, objective: objective.trim() }, g.id)">
          <label for="edit-objective">关注重点</label>
          <input id="edit-objective" maxlength="500" v-model="objective" placeholder="留空则关注全部问题" />
          <p>关注重点会发送给 {{ consentProvider }}，保存后保留当前自动检查设置。</p>
          <button type="submit" :disabled="busy">保存重点</button>
          <button type="button" @click="editingId = ''">取消</button>
        </form>
        <p v-else-if="g.objective" style="overflow-wrap:anywhere">{{ g.objective }}</p>
        <form v-if="g.state === 'EXPIRED' && g.title" :key="g.version"
          @submit.prevent="update({ version: g.version, renewConsent: true }, g.id)">
          <p>续期 30 天，搭档将读取本视频的评论、父评论和弹幕，归纳观众遇到的问题。关注重点、反馈原文片段和弹幕位置将发给 DeepSeek，已发送的数据无法收回。仅限读取，自动检查需重新开启。</p>
          <label><input type="checkbox" required /> 我同意以上用途和范围</label>
          <button type="submit" :disabled="busy">重新授权</button>
        </form>
        <CompanionSchedule v-if="g.state === 'ACTIVE'" :key="g.version" :goal="g" />
        <p v-if="g.state === 'PAUSED'">恢复后如需自动检查，请重新开启。</p>
      </div>
      <div class="actions">
        <el-button v-if="['ACTIVE','PAUSED'].includes(g.state) && editingId !== g.id" :disabled="busy"
          @click="editingId = g.id; objective = g.objective || ''">修改重点</el-button>
        <el-button v-if="g.state === 'ACTIVE'" :disabled="busy" @click="change(g,'PAUSED')">暂停</el-button>
        <el-button v-if="g.state === 'PAUSED'" :disabled="busy" @click="change(g,'ACTIVE')">恢复</el-button>
        <el-button v-if="g.state !== 'REVOKED'" type="danger" plain :disabled="busy" @click="change(g,'REVOKED')">撤销授权</el-button>
      </div>
    </article>
  </section>
    </template>
  </AgentWorkspace>
</template>

<script setup>
import { useRoute } from 'vue-router'
import { Plus, EditPen } from '@element-plus/icons-vue'
import AgentWorkspace from '@/views/agent/AgentWorkspace.vue'
import { nextTick, computed, onBeforeUnmount, reactive, ref, watch } from 'vue'
import CompanionFindings from './CompanionFindings.vue'
import CompanionSchedule from './CompanionSchedule.vue'
import { enableGoalSchedule, stopScheduledGoal } from '@/agent/echo-goal-proposal.mjs'
import { agentUser, companionConsent, companionGoals, companionSchedule, getMyVideos } from '@/api/agent'
import { createVideoPickerSearch } from '@/agent/video-picker.mjs'
import { buildReturnLocation } from '@/agent/drawer-handoff.mjs'
import {
  buildDirectGoalPayload,
  classifyGoalProposal,
  formatGoalReceipt,
  isNativeExpiry,
  needsConsentConfirmation,
} from '@/agent/echo-goal-proposal.mjs'
import { useAssistantStore } from '@/store/assistant'

function expiry(utc) {
  const date = new Date(utc.replace(' ', 'T').slice(0,19) + 'Z')
  return date.toLocaleString('zh-CN', { dateStyle: 'medium', timeStyle: 'short' })
}
const labels = { PAUSED: '已暂停', REVOKED: '已撤销', EXPIRED: '授权已到期', UNAVAILABLE: '不可用' }
const findings = ref(null)
const goals = ref([]), busy = ref(false), error = ref(''), editing = ref(false)
const consentStatus = ref(null)
const accountConsented = computed(() => !needsConsentConfirmation(consentStatus.value))
const consentProvider = computed(() => consentStatus.value?.provider || 'DeepSeek')
const settings = ref(false), home = ref(null)
const active = computed(() => goals.value.filter(g => g.state === 'ACTIVE'))
const assistant = useAssistantStore()
const menu = ref(null)
const returnLocation = computed(() => buildReturnLocation(assistant.returnTo, String(route.query.videoId || '')))
const returnLabel = computed(() => (assistant.returnTo?.videoId || route.query.videoId ? '视频' : '网站'))
function closeMenu() { if (menu.value) menu.value.open = false }
function openWatching() {
  closeMenu()
  tab.value = 'watching'
  settings.value = true
  close()
  nextTick(() => home.value?.scrollIntoView({ block: 'start' }))
}
function openFindingFromChat(row) {
  assistant.selectedFinding = row?.finding || null
  tab.value = 'todos'
  settings.value = false
  close()
  nextTick(() => findings.value?.openDelivery(row))
}
const emptyMessage = computed(() => {
  if (!goals.value.length) return '我是 Echo-Dots，想先看哪期视频的反馈？'
  if (goals.value.some(g => g.state === 'EXPIRED')) return '授权已到期，检查已停止。请到「正在关注」中重新授权。'
  if (goals.value.some(g => g.state === 'PAUSED')) return '检查已暂停，可在「正在关注」中恢复。'
  return '暂时没有可检查的视频。请到「正在关注」中查看状态。'
})
const tab = ref('chat')
const add = ref(null)
const ideas = ref(false)
const route = useRoute()
watch(() => route.query.runId, () => {
  settings.value = false
  close()
  tab.value = 'chat'
})
function openTab(name, focusChat) {
  closeMenu()
  settings.value = false
  close()
  tab.value = name
  nextTick(() => name === 'chat' && focusChat ? focusChat() : home.value?.scrollIntoView({block:'start'}))
}
function toggle() {
  if (settings.value && !editing.value) openTab('chat')
  else openWatching()
}
const draftRun = ref(''), automatic = ref(false), receipt = ref(null)
const autoCreatingRunId = ref('')
const dismissedProposals = ref(new Set())
function dismissProposal(runId) {
  const next = new Set(dismissedProposals.value)
  next.add(runId)
  dismissedProposals.value = next
}
async function directCreateGoal(proposal, runId, sessionId) {
  if (busy.value) return
  if (!accountConsented.value) {
    start(proposal.video, runId, proposal.objective || '')
    return
  }
  const payload = buildDirectGoalPayload({
    video: proposal.video,
    objective: proposal.objective,
    sessionId,
    runId,
    consent: false,
  })
  if (!payload) return
  autoCreatingRunId.value = runId
  controller = new AbortController()
  const { signal } = controller
  busy.value = true
  error.value = ''
  try {
    const res = await companionGoals(payload, null, signal)
    if (signal.aborted) return
    const goalId = await res.json()
    if (!goalId) throw new Error()
    const active = await enableGoalSchedule(goalId, signal, companionSchedule)
    if (signal.aborted) return
    const data = await companionGoals(null, null, signal)
    if (signal.aborted) return
    goals.value = data
    const created = data.find(g => String(g.id) === String(goalId))
    if (!created || created.state !== 'ACTIVE') throw new Error()
    receipt.value = {
      runId,
      goalId: created?.id || goalId || '',
      stopped: false,
      text: active ? formatGoalReceipt({ video: payload.video, title: created?.title || '', objective: payload.objective }) : '已创建关注，自动检查状态未确认，请在任务中核对。',
    }
  } catch {
    if (!signal.aborted) {
      error.value = '未能直接创建关注，请核对视频归属或重试。'
    }
  } finally {
    if (!signal.aborted) {
      busy.value = false
      autoCreatingRunId.value = ''
    }
  }
}
async function stopCreatedGoal(goalId, runId) {
  const target = goals.value.find(g => String(g.id) === String(goalId))
  if (!target || busy.value) return
  await update({ version: target.version, state: 'PAUSED' }, target.id)
  if (goals.value.some(g => g.id === target.id && g.state === 'PAUSED')) {
    receipt.value = { runId, goalId: target.id, stopped: true, text: `已停止关注《${target.title || '视频 ' + target.video}》。` }
  }
}
const operations = {
  PAUSED: { from: 'ACTIVE', label: '确认暂停', description: '暂停后停止读取新反馈，已有发现仍保留。' },
  ACTIVE: { from: 'PAUSED', label: '确认恢复', description: '恢复后可以手动检查，自动检查需另行开启。' },
  REVOKED: { label: '撤销授权', description: '撤销后停止读取，重新关注需再次授权。' },
  ENABLE: { from: 'ACTIVE', label: '确认开启', description: '每 15 分钟检查评论和弹幕，离线时也会继续。原文片段和播放位置将发送给 DeepSeek。' },
  DISABLE: { from: 'ACTIVE', label: '确认关闭', description: '关闭自动检查，保留手动检查权限。' }
}
function candidates({ action, video }) {
  const from = operations[action].from
  return goals.value.filter(g => (!video || g.video === video) && (from ? g.state === from : g.state !== 'REVOKED'))
}
async function confirmTask(goal, action, runId) {
  if (busy.value || (action === 'REVOKED' && !window.confirm('撤销后无法恢复，需要重新授权。确认撤销？'))) return
  if (action === 'ENABLE' || action === 'DISABLE') {
    busy.value = true
    controller = new AbortController()
    const { signal } = controller
    try {
      const enabled = action === 'ENABLE'
      const result = await companionSchedule(goal,signal,enabled)
      if (result.state !== (enabled ? 'ACTIVE' : 'OFF')) throw new Error()
      receipt.value = { runId, text: '《' + goal.title + '》已' + (enabled ? '开启' : '关闭') + '自动检查。' }
    } catch {
      if (!signal.aborted) error.value = '没有确认自动检查状态，请在任务里核对。'
    } finally { if (!signal.aborted) busy.value = false }
  } else {
    await update({ version: goal.version, state: action },goal.id)
    if (goals.value.some(g => g.id === goal.id && g.state === action))
      receipt.value = { runId, text: '《' + goal.title + '》' + (labels[action] || '已恢复') + '。' }
  }
}
const objective = ref(''), editingId = ref('')
const query = ref(''), video = ref(''), consent = ref(false)
const picker = reactive({ items: [] })
const videos = createVideoPickerSearch(picker, getMyVideos)
let controller, timer, pendingGoal

function search() {
  consent.value = false
  video.value = ''
  videos.reset()
  clearTimeout(timer)
  timer = setTimeout(() => videos.fetchPage(query.value), 250)
}
function start(target, runId, focus = '') {
  editingId.value = ''
  objective.value = focus
  draftRun.value = runId || ''
  automatic.value = Boolean(runId)
  ideas.value = false
  tab.value = 'create'
  nextTick(() => home.value?.scrollIntoView({block:'start'}))
  editing.value = true
  query.value = ''
  consent.value = false
  video.value = ''
  clearTimeout(timer)
  videos.fetchPage('').then(() => {
    if (editing.value && draftRun.value === runId && !query.value && !video.value && target && picker.items.some(v => String(v.videoId) === target)) video.value = target
  })
}
function close() {
  editingId.value = ''
  ideas.value = false
  clearTimeout(timer)
  videos.cancel()
  draftRun.value = ''
  editing.value = false
  if (tab.value === 'create') tab.value = settings.value ? 'watching' : 'chat'
}
async function update(body, id) {
  if (busy.value) return
  controller = new AbortController()
  const { signal } = controller
  busy.value = true
  error.value = ''
  try {
    if (body) {
      const runId = draftRun.value
      const schedule = automatic.value
      const stopping = ['PAUSED', 'REVOKED'].includes(body.state)
      const activeGoal = stopping && goals.value.find(g => g.id === id && g.state === 'ACTIVE')
      const result = activeGoal
        ? await stopScheduledGoal(activeGoal, body, signal, companionSchedule, companionGoals)
        : await companionGoals(body, id, signal)
      if (signal.aborted) return
      if (body.video !== undefined) {
        if (body.consent) consentStatus.value = { ...(consentStatus.value || {}), consented: true, provider: consentProvider.value }
        if (runId) {
          let text = '已关注视频 ' + body.video + '，可在任务中手动检查。'
          if (schedule) {
            text = await enableGoalSchedule(await result.json(), signal, companionSchedule)
              ? '已关注视频 ' + body.video + '，每 15 分钟自动检查一次。'
              : '已创建关注，自动检查状态未确认，请在任务中核对。'
          }
          if (signal.aborted) return
          receipt.value = { runId, text }
        }
        pendingGoal = null
      }
      close()
    }
    const [data, status] = await Promise.all([
      companionGoals(null, null, signal),
      companionConsent(null, signal).catch(() => consentStatus.value),
    ])
    if (!signal.aborted) {
      goals.value = data
      if (status) consentStatus.value = status
      if (body?.video !== undefined) { settings.value = false; tab.value = 'chat' }
    }
  } catch {
    if (!signal.aborted) {
      if (body?.video !== undefined && pendingGoal) {
        error.value = '暂时无法确认是否已关注，请重试。'
        return
      }
      goals.value = []
      close()
      error.value = '没有确认关注状态，请刷新后再看。'
    }
  } finally {
    if (!signal.aborted) busy.value = false
  }
}
function create(sessionId) {
  if ((!accountConsented.value && !consent.value) || !video.value || busy.value) return
  const source = sessionId || null
  const needConsent = !accountConsented.value
  if (pendingGoal?.video !== video.value || pendingGoal.sessionId !== source || pendingGoal.objective !== (objective.value.trim() || undefined) || (draftRun.value && pendingGoal.request !== draftRun.value))
    pendingGoal = { video: video.value, objective: objective.value.trim() || undefined, consent: needConsent, sessionId: source, request: draftRun.value || crypto.randomUUID() }
  update(pendingGoal)
}
function change(goal, state) {
  if (state === 'REVOKED' && !window.confirm('撤销后无法恢复，需要重新授权。确认撤销？')) return
  update({ version: goal.version, state }, goal.id)
}
function refresh() { update() }
function reset() {
  receipt.value = null
  pendingGoal = null
  consentStatus.value = null
  controller?.abort()
  settings.value = false
  close()
  busy.value = false
  goals.value = []
}
watch(() => agentUser().token, token => { reset(); if (token) refresh() }, { immediate: true })
onBeforeUnmount(reset)
</script>

<style scoped>
.panel :deep(.workspace-content > :not(.companion)),
.panel :deep(.composer-wrap > :not(.dock)) {display:none;}
.task-proposal {display:flex;flex-wrap:wrap;gap:8px;align-items:center;}
.goal-receipt {display:flex;flex-wrap:wrap;gap:10px;align-items:center;padding:8px 12px;border-radius:14px;background:#f3f7fc;color:#141415;font-size:14px;}
.review-task {font:inherit;color:#126ac4;background:#eef6ff;border:0;border-radius:18px;padding:10px 16px;cursor:pointer;overflow-wrap:anywhere;}
.review-task--muted {background:#f2f3f5;color:#52565c;}
.review-task--danger {background:#fdeeee;color:#a12b2b;padding:6px 12px;}
.review-task:disabled {opacity:.55;cursor:default;}
.head-tools,.dock,.portrait strong {background:linear-gradient(#f6f6f7,#fff);border:1px solid #dedfe1;box-shadow:inset 0 1px 3px #00000006,0 3px 13px #00000006;}
.head-tools,.dock {display:flex;align-items:center;border-radius:40px;}
.head-tools {justify-self:end;}
.head-tools button,.dock button,.portrait,.add,.ideas button {border:0;color:#141415;cursor:pointer;font:inherit;display:flex;align-items:center;justify-content:center;}
.head-tools button,.dock button,.add {background:none;border-radius:32px;height:42px;width:42px;}
.add {width:30px;height:36px;flex-shrink:0;}
.head-tools svg,.add svg {width:22px;height:22px;}
.head-tools button:disabled,.dock button:disabled,.add:disabled,.ideas button:disabled {opacity:.45;cursor:default;}
.portrait {flex-direction:column;justify-self:center;padding:0;background:transparent;line-height:1.4;}
.face {border-radius:50%;width:78px;height:78px;overflow:hidden;box-shadow:0 2px 11px #452e1714;z-index:1;}
.portrait img {width:100%;height:100%;object-fit:cover;object-position:center top;transform:scale(1.34);transform-origin:50% 17%;}
.portrait strong {font-size:14px;letter-spacing:-.2px;display:flex;flex-direction:column;border-radius:16px;margin-top:-8px;padding:10px 13px 6px;font-weight:600;}
.portrait small {font-weight:400;font-size:15px;color:#62656b;}
.dock {margin:9px auto 0;padding:3px;max-width:300px;}
.dock button {flex:1;height:44px;gap:5px;font-size:14px;}
.dock-badge {display:inline-flex;align-items:center;justify-content:center;min-width:20px;height:20px;padding:0 6px;border-radius:10px;background:#0065d6;color:#fff;font-size:12px;font-weight:600;margin-left:4px;}
.secondary-menu {position:relative;}
.secondary-menu summary {list-style:none;cursor:pointer;padding:8px 12px;border-radius:12px;color:var(--workbench-muted);font-size:14px;}
.secondary-menu summary:hover {background:#ecedef;color:var(--workbench-ink);}
.secondary-menu-list {display:grid;gap:4px;min-width:148px;padding:6px;background:var(--workbench-raised,#fff);border:1px solid #dedfe1;border-radius:14px;box-shadow:0 6px 20px #171c2714;z-index:10;}
.head-tools .secondary-menu-list {position:absolute;right:0;top:100%;margin-top:6px;}
.secondary-menu-list button,.secondary-menu-list a {display:flex;align-items:center;width:100%;padding:8px 12px;border:0;border-radius:10px;background:none;color:#141415;font:inherit;font-size:14px;text-align:left;cursor:pointer;text-decoration:none;}
.secondary-menu-list button:hover,.secondary-menu-list a:hover {background:#ecedef;}
.secondary-menu--sidebar {margin:0 0 18px;}
.secondary-menu--sidebar .secondary-menu-list {position:static;box-shadow:none;margin-top:4px;}
.dock svg {width:19px;height:19px;fill:none;stroke:currentColor;stroke-width:1.8;stroke-linecap:round;stroke-linejoin:round;}
.head-tools button:hover,.dock button:hover,.dock button[aria-pressed=true],.add:hover {background:#ecedef;}
.ideas {display:flex;gap:6px;flex-wrap:wrap;justify-content:center;margin-top:10px;}
.ideas button {padding:8px 12px;border-radius:18px;background:#eceef1;color:#141415;font-size:13px;}
.companion {color:var(--workbench-ink);overflow-wrap:anywhere;line-height:1.55;margin:0 0 12px;}
@media(max-height:720px){.face{height:52px;width:52px;}.dock button{height:39px;}}
.panel .companion {max-width:640px;margin:0 auto;width:100%;}
.companion :deep(.panel-card) {background:white;border:1px solid #e6e8ec;border-radius:22px;box-shadow:0 3px 18px #171c2709;padding:22px 24px;box-sizing:border-box;margin-bottom:16px;}
.task-heading,.actions {display:flex;align-items:center;gap:12px;flex-wrap:wrap;}
.task-heading {justify-content:space-between;margin-bottom:18px;}
.task-heading h2 {font-size:22px;}
h2 {font-size:20px;font-weight:650;line-height:1.45;margin:0;}
p {font-size:16px;line-height:1.6;color:var(--workbench-muted);margin:6px 0;}
.task-body {margin-bottom:20px;}
form {display:grid;grid-template-columns:minmax(0,1fr);gap:12px;font-size:16px;}
select,input[type=search] {width:100%;box-sizing:border-box;background:var(--workbench-soft);color:inherit;font:inherit;border:1px solid transparent;padding:12px;border-radius:12px;}
@media(max-width:520px){.companion :deep(.panel-card){padding:16px;}}
[role=alert] { color: #a12b2b; }
.actions .el-button { margin:0; }
.companion :deep(.el-button) {border-radius:24px;font-size:16px;height:42px;padding:0 20px;}
.companion :deep(.el-button--primary) {background:#bceaff;border:0;color:#06496e;}
.companion :deep(.el-button--primary:hover:not(:disabled)) {background:#a4e1ff;}
.companion :deep(.el-button:disabled) {opacity:.55;}
.actions .el-button:not(.el-button--primary) {background:var(--workbench-soft);color:inherit;border:none;}
.actions .el-button--danger:not(.el-button--primary) {background:transparent;color:#ac3841;}
.actions .el-button:not(.el-button--primary):hover {background:#e8ebef;}
.empty {width:fit-content;border-radius:19px 19px 19px 5px;padding:11px 15px;background:#ebebee;color:inherit;font-size:16px;}
@media (min-width:960px) {
  .head-tools {display:none;}
  .face {width:62px;height:62px;}
  .portrait strong {flex-direction:row;gap:6px;align-items:center;font-size:17px;border-radius:22px;margin-top:3px;padding:3px 10px 3px 13px;background:white;box-shadow:none;}
  .portrait strong::after {content:"›";color:#83878b;}
  .dock {flex-direction:column;border:0;box-shadow:none;background:none;border-radius:0;margin:0 0 30px;padding:0;gap:1px;}
  .dock button {flex:none;width:100%;justify-content:flex-start;gap:12px;border-radius:12px;padding-inline:14px;}
  .dock button[aria-pressed=true] {background:#e8eeec;font-weight:500;}
  .panel :deep(.composer-wrap) {display:none;}
}
</style>
