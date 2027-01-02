<template>
  <section ref="draftRoot" class="creator-draft" aria-label="作者互动草稿">
    <header><strong>{{ kindLabel }}预览</strong><span>{{ stateLabel }}</span></header>
    <p class="draft-hint">请逐条核对内容{{ draft?.kind === 'DANMAKU' ? '和时间点' : '' }}，确认后以作者身份发送。</p>
    <p v-if="draft?.kind === 'DANMAKU'" class="draft-hint">时间点由模型建议，请跳转视频核对后再发送。</p>
    <p v-if="loading" role="status">正在读取草稿…</p>
    <template v-if="draft">
      <div class="draft-meta">视频 {{ draft.videoId }}<template v-if="displayTitle"> · {{ displayTitle }}</template><template v-if="authorName"> · 作者：{{ authorName }}</template></div>
      <div class="draft-selection"><span>已选 {{ selected.length }} / {{ items.length }} 条</span><button v-if="!locked" type="button" class="text-button" @click="toggleAll">{{ selected.length === items.length ? '取消全选' : '全选' }}</button></div>
      <div v-for="(item, index) in items" :key="item.id" class="draft-item">
        <label class="draft-item-heading"><input v-model="item.selected" type="checkbox" :disabled="locked" /> 第 {{ index + 1 }} 条 <span>{{ item.text.length }} / {{ draft.kind === 'COMMENT' ? 500 : 80 }}</span></label>
        <textarea v-model="item.text" :maxlength="draft.kind === 'COMMENT' ? 500 : 80" :disabled="locked" :aria-label="`第${index + 1}条${kindLabel}`" rows="2" @input="resizeText($event.target)" />
        <div v-if="draft.kind === 'DANMAKU'" class="draft-time"><label>播放时间（秒）<input v-model.number="item.seconds" type="number" min="0" step="0.001" :disabled="locked" :aria-label="`第${index + 1}条弹幕的播放时间`" /></label><button v-if="onVideo" type="button" class="text-button" @click="seek(item)">跳转查看</button><button v-if="onVideo && !locked" type="button" class="text-button" @click="useCurrentTime(item)">使用当前时间</button></div>
      </div>
      <div v-if="draft.state !== 'PUBLISHED' && draft.state !== 'CANCELLED'" class="draft-actions">
        <span>已选 {{ selected.length }} 条</span>
        <div class="draft-action-buttons">
          <button v-if="draft.state === 'DRAFT'" type="button" class="secondary-button" :disabled="publishing || loading" @click="cancelDraft">取消草稿</button>
          <button v-if="canRetry" type="button" class="secondary-button" :disabled="publishing || loading || !selected.length" @click="retryPublish">确认按原编号重发</button>
          <button type="button" :disabled="publishing || loading || !selected.length" @click="publish">{{ publishing ? '正在发送…' : draft.state === 'PUBLISHING' ? '查询发送结果' : `确认发送 ${selected.length} 条${kindLabel}` }}</button>
        </div>
      </div>
      <p v-if="draft.state === 'PUBLISHING'" class="draft-hint">发送结果尚未确认。内容已锁定，查询只会核对结果，不会自动重发。{{ canRetry ? '已核对业务端暂无该批记录；确认未重复或未删除后，可手动按原编号重发。' : '' }}</p>
      <p v-if="draft.state === 'PUBLISHED'" class="draft-hint">回执已确认发送，问题是否改善需结合后续反馈核对。</p>
      <p v-if="draft.state === 'CANCELLED'" class="draft-hint">该草稿已取消，不会对外发送。</p>
    </template>
    <p v-if="error" role="alert">{{ error }}</p>
    <button v-if="!draft && !loading" type="button" @click="load">重新读取草稿</button>
  </section>
</template>

<script setup>
/* global defineProps */
import { computed, ref, watch, nextTick, onMounted, onBeforeUnmount } from 'vue'
import { getCreatorDraft, confirmCreatorDraft, cancelCreatorDraft, retryCreatorDraft } from '@/api/agent'
import { useUserStore } from '@/store/user'
import { useAssistantStore } from '@/store/assistant'
import { useRoute } from 'vue-router'
import { canExplicitRetryDraft, isStaleDraftUpdate, restoreDraftItems } from '@/agent/draft-selection.mjs'
const props = defineProps({ runId: { type: String, required: true }, videoTitle: { type: String, default: '' } })
const user = useUserStore()
const assistant = useAssistantStore()
const route = useRoute()
const draft = ref(null), items = ref([]), loading = ref(false), publishing = ref(false), error = ref(''), receiptChecked = ref(false)
const draftRoot = ref(null)
let controller, epoch = 0
let resizeObserver, lastWidth = 0
const kindLabel = computed(() => draft.value?.kind === 'DANMAKU' ? '弹幕' : '评论')
const stateLabel = computed(() => ({ DRAFT: '尚未发送', PUBLISHING: '待确认发送结果', PUBLISHED: '已发送', CANCELLED: '已取消' })[draft.value?.state] || '')
const locked = computed(() => publishing.value || draft.value?.state !== 'DRAFT')
const canRetry = computed(() => canExplicitRetryDraft(draft.value, receiptChecked.value, error.value))
const selected = computed(() => items.value.filter(item => item.selected).map(item => ({ id: item.id, text: item.text, playbackMs: draft.value?.kind === 'DANMAKU' ? Math.round(Number(item.seconds) * 1000) : null })))
const onVideo = computed(() => draft.value && String(route.params.videoId || '') === String(draft.value.videoId) && assistant.page?.videoId === String(draft.value.videoId))
const displayTitle = computed(() => props.videoTitle || (onVideo.value ? assistant.page?.title : '') || '')
const authorName = computed(() => draft.value && String(user.user.userId) === String(draft.value.userId) ? (user.user.nickname || '') : '')
function toggleAll() { const next = selected.value.length !== items.value.length; items.value.forEach(item => { item.selected = next }) }
function seek(item) { const seconds = Number(item.seconds); if (onVideo.value && Number.isFinite(seconds) && seconds >= 0) assistant.seekRequest = { videoId: String(draft.value.videoId), seconds } }
function useCurrentTime(item) { const time = assistant.page?.playbackMs; if (onVideo.value && Number.isFinite(time) && time >= 0) item.seconds = time / 1000 }
function stop() { epoch++; controller?.abort(); controller = null }
function resizeText(element) { if (!element) return; element.style.height = 'auto'; element.style.height = `${element.scrollHeight + 2}px` }
function apply(next) {
  if (next && isStaleDraftUpdate(next, draft.value)) return
  const restored = restoreDraftItems(next, draft.value, items.value)
  draft.value = next
  items.value = restored
  if (!next || next.state !== 'PUBLISHING') receiptChecked.value = false
  nextTick(() => draftRoot.value?.querySelectorAll('textarea').forEach(resizeText))
}
async function load(manualCheck = false) {
  stop(); const current = epoch; controller = new AbortController(); loading.value = true; error.value = ''
  try {
    const next = await getCreatorDraft(props.runId, controller.signal)
    if (current === epoch) {
      apply(next)
      if (manualCheck && next?.state === 'PUBLISHING') receiptChecked.value = true
    }
  }
  catch (e) {
    if (current === epoch && e.name !== 'AbortError') {
      error.value = e.message
      receiptChecked.value = false
    }
  }
  finally { if (current === epoch) loading.value = false }
}
async function cancelDraft() {
  if (publishing.value || loading.value || draft.value?.state !== 'DRAFT') return
  if (!window.confirm('确认取消这份未发送的' + kindLabel.value + '草稿？取消后不会对外发送。')) return
  const { videoId, version } = draft.value
  stop(); const current = epoch; controller = new AbortController(); publishing.value = true; error.value = ''
  try { const next = await cancelCreatorDraft(props.runId, controller.signal, videoId, version); if (current === epoch) apply(next) }
  catch (e) { if (current === epoch && e.name !== 'AbortError') error.value = e.message }
  finally { if (current === epoch) publishing.value = false }
}
async function retryPublish() {
  if (publishing.value || loading.value || !canRetry.value || !selected.value.length) return
  const { videoId, version } = draft.value
  const payload = selected.value
  const preview = payload.map(item => (item.playbackMs == null ? '' : item.playbackMs / 1000 + ' 秒 · ') + item.text).join('\n')
  if (!window.confirm('再次确认：已核实视频 ' + videoId + ' 尚未收到或手动删除该批' + kindLabel.value + '，现在沿用原编号和冻结内容重发？\n\n' + preview)) return
  stop(); const current = epoch; controller = new AbortController(); publishing.value = true; error.value = ''; receiptChecked.value = false
  try { const next = await retryCreatorDraft(props.runId, payload, controller.signal, videoId, version); if (current === epoch) apply(next) }
  catch (e) {
    if (current !== epoch || e.name === 'AbortError') return
    error.value = e.message
    try { const next = await getCreatorDraft(props.runId, controller.signal); if (current === epoch) apply(next) }
    catch { /* Keep frozen state and show error. */ }
  } finally { if (current === epoch) publishing.value = false }
}
async function publish() {
  if (publishing.value || !selected.value.length) return
  if (draft.value?.state === 'PUBLISHING') return load(true)
  const { videoId, version } = draft.value
  const payload = selected.value
  const preview = payload.map(item => (item.playbackMs == null ? '' : item.playbackMs/1000 + ' 秒 · ') + item.text).join('\n')
  if (!window.confirm('确认以作者身份公开发送至视频 ' + videoId + '？\n' + kindLabel.value + '\n\n' + preview)) return
  stop(); const current = epoch; controller = new AbortController(); publishing.value = true; error.value = ''; receiptChecked.value = false
  try { const next = await confirmCreatorDraft(props.runId, payload, controller.signal, videoId, version); if (current === epoch) { apply(next) } }
  catch (e) {
    if (current !== epoch || e.name === 'AbortError') return
    error.value = e.message
    // A timeout may occur after publication. Read the frozen server payload before enabling any further action.
    try { const next = await getCreatorDraft(props.runId, controller.signal); if (current === epoch) { apply(next) } }
    catch { if (current === epoch && draft.value) apply({ ...draft.value, state: 'PUBLISHING', items: payload }) }
  } finally { if (current === epoch) publishing.value = false }
}
watch(() => [props.runId, user.user.token], () => { apply(null); publishing.value = false; receiptChecked.value = false; load() }, { immediate: true })
onMounted(() => {
  if (typeof ResizeObserver === 'undefined') return
  resizeObserver = new ResizeObserver(entries => { const width = entries[0]?.contentRect.width; if (width && width !== lastWidth) { lastWidth = width; draftRoot.value?.querySelectorAll('textarea').forEach(resizeText) } })
  if (draftRoot.value) resizeObserver.observe(draftRoot.value)
})
onBeforeUnmount(() => { stop(); resizeObserver?.disconnect() })
</script>

<style scoped>
.creator-draft{margin-top:18px;padding:16px 16px 0;border:1px solid var(--workbench-border,#e7e3db);border-radius:12px;background:var(--workbench-raised,#faf9f5);color:var(--workbench-text,#292925)}.creator-draft header,.draft-actions,.draft-selection,.draft-item-heading,.draft-time{display:flex;align-items:center;gap:10px}.creator-draft header,.draft-selection,.draft-actions{justify-content:space-between}.creator-draft header span,.draft-hint,.draft-meta,.draft-selection,.draft-item-heading,.draft-time{font-size:12px;color:var(--workbench-muted,#77766f)}.draft-hint{line-height:1.5;margin:8px 0}.draft-meta{overflow-wrap:anywhere}.draft-selection{padding:10px 0;border-bottom:1px solid var(--workbench-border,#e7e3db)}.draft-item{display:grid;gap:7px;padding:10px 0;border-bottom:1px solid var(--workbench-border,#e7e3db)}.draft-item-heading span{margin-left:auto}.draft-item textarea{box-sizing:border-box;width:100%;min-height:54px;overflow-y:hidden;resize:none;padding:9px;border:1px solid #eae6dd;border-radius:8px;font:inherit;line-height:1.5;background:#f6f4ee;color:inherit;transition:border-color .15s,background .15s}.draft-item textarea:hover,.draft-item textarea:focus{border-color:#c8b8a9;background:#faf9f5;outline:none}.draft-time{flex-wrap:wrap}.draft-time input{width:76px;margin-left:6px;padding:5px;border:1px solid var(--workbench-border,#ddd);border-radius:6px;background:#f6f4ee;color:inherit}.draft-actions{position:sticky;bottom:0;margin:12px -16px 0;padding:12px 16px;background:var(--workbench-raised,#faf9f5);border-top:1px solid var(--workbench-border,#e7e3db);z-index:2}.draft-action-buttons{display:flex;align-items:center;gap:8px}.creator-draft button{cursor:pointer}.draft-actions button{padding:9px 15px;border:0;border-radius:8px;background:#c96442;color:#fff;font-weight:600}.draft-actions .secondary-button{background:var(--workbench-soft,#f0ede5);color:var(--workbench-text,#292925);font-weight:500}.creator-draft button:disabled{opacity:.5;cursor:default}.text-button{padding:3px 0;border:0;background:transparent;color:#ad573b}.creator-draft [role=alert]{color:#ab4c47;font-size:13px}
</style>
