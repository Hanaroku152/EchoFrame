<template>
  <div class="review" :class="{ card: title }">
    <button v-if="title" class="summary" type="button" :aria-expanded="open" @click="open ? open = false : start()">
      <span>回访 · {{ title }}</span>
      <strong v-if="result?.state === 'READY' && result.trend !== 'SMALL'">{{ percent(result.before) }} → {{ percent(result.after) }}</strong>
      <span v-else>{{ open ? '收起' : '查看结果' }}</span>
    </button>
    <button v-else-if="!open" type="button" @click="start">{{ state === 'PREVIOUS' ? '重新安排回访' : state ? '查看回访' : '安排回访' }}</button>
    <template v-if="open">
      <strong>改动回访</strong>
      <p v-if="error" role="alert">{{ error }}</p>
      <template v-if="result">
        <p>{{ targetTitle }} · {{ result.source === 'COMMENT' ? '评论' : '弹幕' }}</p>
        <p>{{ result.offsetMs ? `发布后 ${offset}` : '发布时' }}起观察 {{ result.hours }} 小时</p>
        <template v-if="result.state === 'READY'">
          <div v-for="(side, i) in [result.before, result.after]" :key="i" class="side">
            <span>{{ i ? '新一期' : '原视频' }}</span>
            <span>{{ side.people }} / {{ side.total }} 人</span>
            <strong>{{ percent(side) }}</strong>
          </div>
          <p>同类问题人数 / 该来源反馈人数。两期均剔除明显刷屏，按观众去重。</p>
          <strong>{{ comparison }}</strong>
          <p>仅描述反馈变化，不能据此判断是否由改动引起。</p>
          <details>
            <summary>查看两期依据</summary>
            <div v-for="(side, i) in [result.before, result.after]" :key="i">
              <p>{{ i ? '新一期' : '原视频' }}</p>
              <p v-if="!side.evidence.length">没有匹配的原话。</p>
              <blockquote v-for="(quote, index) in side.evidence" :key="index">
                <router-link v-if="quote.playbackMs != null" :to="'/video/' + (i ? result.video : goal.video) + '?t=' + Math.floor(quote.playbackMs / 1000)">
                  {{ Math.floor(quote.playbackMs / 1000) }} 秒附近
                </router-link>
                {{ quote.text }}
              </blockquote>
            </div>
          </details>
        </template>
        <template v-else>
          <p role="status">{{ states[result.state] }}</p>
          <p v-if="waiting">观察至 {{ date(result.dueMs) }}，回访截止 {{ date(result.deadlineMs) }}。</p>
        </template>
      </template>
      <template v-if="(!state || state === 'PREVIOUS') && !result">
        <p v-if="state === 'PREVIOUS'">授权已变更或原回访未完成，不会自动继续。请核对修改项后重新安排。</p>
        <p v-if="!options.length">请先在任务里关注新一期视频。</p>
        <form v-else @submit.prevent="submit">
          <label>可比的新一期
            <select v-model="target" required>
              <option disabled value="">选择已发布的视频</option>
              <option v-for="g in options" :key="g.id" :value="g.id">{{ g.title }}{{ options.some(other => other.id !== g.id && other.title === g.title) ? " · " + g.video : "" }}</option>
            </select>
          </label>
          <label>改动实际生效时间（本地）
            <input v-model="effective" type="datetime-local" required />
          </label>
          <div class="fields">
            <label>反馈来源
              <select v-model="source"><option value="COMMENT">评论</option><option value="DANMAKU">弹幕</option></select>
            </label>
            <label>观察时长（小时）
              <input type="number" v-model.number="hours" min="1" max="168" required />
            </label>
          </div>
          <p>从改动生效与新一期发布中较晚的时间开始，两期按发布后相同时段核对。原视频的观察须在改动前结束。每项只回访一次。</p>
          <button :disabled="busy" type="submit">确认安排</button>
        </form>
      </template>
      <button v-if="waiting || (state && state !== 'PREVIOUS' && error)" type="button" :disabled="busy" @click="load()">刷新回访</button>
      <button v-if="title && result" class="ack" type="button" @click="emit('dismiss')">知道了</button>
      <span v-if="busy" role="status">正在核对…</span>
    </template>
  </div>
</template>

<script setup>
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { companionFollowup } from '@/api/agent'

const props = defineProps({ goal: Object, goals: Array, finding: String, state: String, title: String })
const emit = defineEmits(['updated','dismiss'])
const options = computed(() => props.goals.filter(g => g.video !== props.goal.video))
const open = ref(false), target = ref(''), effective = ref(''), source = ref('COMMENT'), hours = ref(24)
const busy = ref(false), error = ref(''), result = ref(null)
const controller = new AbortController()
const trends = { UP: '同类反馈占比上升', DOWN: '同类反馈占比下降', SAME: '同类反馈占比持平', SMALL: '至少一期不足 20 位反馈观众，样本不足，暂不判断趋势。' }
const comparison = computed(() => {
  const { trend, before, after } = result.value
  if (trend === 'UP' && after.people < before.people) return '反映问题的人数减少，但占比上升'
  if (trend === 'DOWN' && after.people > before.people) return '反映问题的人数增加，但占比下降'
  return trends[trend]
})
const states = {
  WAITING: '已安排，等待回访。', RUNNING: '正在核对两期反馈。', EMPTY: '至少一期没有有效反馈，无法比较。',
  CHANGED: '反馈或修改项已变化，原结果不再适用。', LIMIT: '反馈超出单次核对容量，未截取样本比较。',
  EXPIRED: '已超过回访时限，未得出结论。', FAILED: '未能核实两期反馈，请检查授权。'
}
const waiting = computed(() => ['WAITING', 'RUNNING'].includes(result.value?.state))
const targetTitle = computed(() => options.value.find(g => g.video === result.value.video)?.title || '视频 ' + result.value.video)
const offset = computed(() => {
  const minutes = Math.floor(result.value.offsetMs / 60000)
  return Math.floor(minutes / 60) + ' 小时 ' + minutes % 60 + ' 分'
})
const date = ms => new Date(ms).toLocaleString()
const percent = side => Number((100 * side.people / side.total).toFixed(2)) + '%'
onMounted(() => { if (props.title) load() })
function start() {
  open.value = true
  if (props.state && props.state !== 'PREVIOUS') load()
}
function submit() {
  const next = options.value.find(g => g.id === target.value)
  if (next) load({ next: next.id, nextVersion: next.version, source: source.value,
    effectiveMs: new Date(effective.value).getTime(), hours: hours.value })
}
async function load(plan) {
  if (busy.value) return
  error.value = ''
  busy.value = true
  result.value = null
  try {
    result.value = await companionFollowup(props.goal, props.finding, plan, controller.signal)
    emit('updated', result.value.state)
    if (result.value.state === 'PREVIOUS') result.value = null
  } catch {
    error.value = '无法核对回访，请检查两期授权、发布时间和观察时长。'
  } finally { busy.value = false }
}
onBeforeUnmount(() => controller.abort())
</script>

<style scoped>
.review { margin:12px 0; border-top:1px solid #dce4ed; padding-top:14px; font-size:14px; }
.fields,.side { display:flex; align-items:center; gap:10px; justify-content:space-between; }
.fields label { flex:1; min-width:0; }
.side { padding:9px 0; font-variant-numeric:tabular-nums; }
.side strong { min-width:4em; text-align:right; }
label { display:block; margin-top:10px; }
select,input { display:block; margin-top:5px; padding:7px; width:100%; min-width:0; box-sizing:border-box; border:1px solid #ccd5df; border-radius:6px; }
p,blockquote { margin:8px 0; line-height:1.6; color:#52627a; }
button,summary { background:none; border:none; padding:0; cursor:pointer; color:#255e95; }
[role=alert] { color:#a12b2b; }
.review.card {max-width:468px;box-sizing:border-box;background:var(--workbench-soft);padding:12px 16px;border-radius:13px;border:0;}
.card .summary {display:flex;gap:10px;justify-content:space-between;text-align:left;background:none;color:var(--workbench-ink);border:0;width:100%;padding:0;}
.summary span:last-child,.summary strong {white-space:nowrap;color:var(--workbench-muted);}
.summary span:first-child {min-width:0;overflow-wrap:anywhere;}
.card .ack {margin-top:12px;padding:8px 15px;border-radius:22px;color:white;background:#0064d5;}
</style>
