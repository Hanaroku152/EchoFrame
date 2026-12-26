<script setup>
/* global defineProps, defineEmits */
import { mediaUrl } from "@/lib/media";
import { formatDurationLabel, formatRemainingHours } from "@/api/commentWatch";
import { watchStateTag } from "../commentWatchLabels";

defineProps({
  loading: { type: Boolean, default: false },
  error: { type: String, default: "" },
  watchAvailable: { type: Boolean, default: true },
  summary: { type: Object, required: true },
  sortedWatchVideos: { type: Array, default: () => [] },
  brokenCovers: { type: Object, default: () => ({}) },
});

const emit = defineEmits(["switch-all", "open-video", "cover-error"]);

function watchCardStatusTag(video) {
  if (video.watchState === "ACTIVE") {
    return {
      cls: "tag-brand",
      text: `值守中 · ${formatRemainingHours(video.watchEndsAt)}`,
    };
  }
  return watchStateTag(video.watchState);
}

function pendingTotal(video) {
  return (video.failedCount || 0) + (video.manualCount || 0) + (video.draftCount || 0);
}

function ctaLabel(video) {
  if (video.failedCount > 0 || video.manualCount > 0) return "去处理";
  if (video.draftCount > 0) return "去确认";
  return "查看记录";
}

function ctaClass(video) {
  if (video.failedCount > 0 || video.manualCount > 0) return "btn-primary";
  if (video.draftCount > 0) return "btn-soft-brand";
  return "";
}
</script>

<template>
  <div id="portal-panel-watch" role="tabpanel" aria-labelledby="portal-tab-watch">
    <div v-if="loading && !sortedWatchVideos.length" class="portal-card empty-state-box" role="status">
      <div class="empty-state-title">正在加载值守列表…</div>
    </div>

    <div v-else-if="!error && !watchAvailable" class="portal-card empty-state-box">
      <div class="empty-state-title">此站点尚未启用评论值守</div>
      <button type="button" class="btn btn-sm" @click="emit('switch-all')">
        返回全部评论
      </button>
    </div>

    <div v-else-if="!error && !sortedWatchVideos.length" class="portal-card empty-state-box">
      <div class="empty-state-title">暂无开启值守或待处理评论的视频</div>
      <router-link to="/platform/manuscripts" class="btn btn-primary btn-sm link-btn">
        <span>前往稿件管理</span>
      </router-link>
    </div>

    <template v-else-if="sortedWatchVideos.length">
      <header class="watch-queue-header">
        <div class="watch-queue-title-group">
          <h2 class="watch-queue-title">值守队列</h2>
          <span class="watch-queue-meta">值守中 {{ summary.activeVideoCount }} · 待清 {{ summary.totalPendingCount }}</span>
        </div>
        <span class="watch-queue-sort">按紧急度排序</span>
      </header>
      <div class="video-queue-list" :class="{ 'is-refreshing': loading }">
        <article
          v-for="v in sortedWatchVideos"
          :key="v.videoId"
          class="video-queue-card"
          @click="emit('open-video', v.videoId, pendingTotal(v) === 0 ? 'history' : '')"
        >
          <div class="vq-cover-box">
            <img
              v-if="v.coverUrl && !brokenCovers[v.coverUrl]"
              :src="mediaUrl(v.coverUrl, 320)"
              alt=""
              loading="lazy"
              @error="emit('cover-error', v.coverUrl)"
            />
            <div v-else class="vq-cover-placeholder" aria-hidden="true">
              <svg viewBox="0 0 24 24" width="24" height="24" fill="none" stroke="currentColor" stroke-width="1.8">
                <polygon points="8 5 19 12 8 19 8 5" />
              </svg>
            </div>
            <span v-if="v.durationSeconds > 0" class="vq-duration">{{
              formatDurationLabel(v.durationSeconds)
            }}</span>
          </div>

          <div class="vq-main">
            <h2 class="vq-title" :title="v.title">{{ v.title }}</h2>
            <div class="vq-meta">
              <span class="tag" :class="watchCardStatusTag(v).cls">{{
                watchCardStatusTag(v).text
              }}</span>
            </div>
          </div>

          <div class="vq-badges">
            <span v-if="v.failedCount > 0" class="count-pill tag-red">失败 {{ v.failedCount }}</span>
            <span v-if="v.manualCount > 0" class="count-pill tag-amber">需人工 {{ v.manualCount }}</span>
            <span v-if="v.draftCount > 0" class="count-pill tag-green">待确认 {{ v.draftCount }}</span>
            <span v-if="pendingTotal(v) === 0" class="count-pill tag-gray">已清空</span>
            <button
              type="button"
              class="btn btn-sm"
              :aria-label="`${ctaLabel(v)}：${v.title || '未命名视频'}`"
              :class="ctaClass(v)"
              @click.stop="emit('open-video', v.videoId, pendingTotal(v) === 0 ? 'history' : '')"
            >
              <span>{{ ctaLabel(v) }}</span>
              <svg aria-hidden="true" viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2">
                <path d="M5 12h14m-6-6 6 6-6 6" />
              </svg>
            </button>
          </div>
        </article>
      </div>
    </template>
  </div>
</template>

<style scoped>
.portal-card { background: #ffffff; border: 1px solid var(--border); border-radius: 10px; }
.empty-state-box { padding: 40px 20px; text-align: center; color: var(--text-sub); display: flex; flex-direction: column; align-items: center; gap: 12px; }
.empty-state-title { font-size: 14px; font-weight: 600; color: var(--text-main); }
.watch-queue-header { display: flex; align-items: center; justify-content: space-between; gap: 12px; margin-bottom: 10px; flex-wrap: wrap; }
.watch-queue-title-group { display: flex; align-items: baseline; gap: 10px; flex-wrap: wrap; }
.watch-queue-title { margin: 0; font-size: 14px; font-weight: 700; color: var(--text-main); }
.watch-queue-meta, .watch-queue-sort { font-size: 12px; color: var(--text-sub); font-variant-numeric: tabular-nums; }
.video-queue-list { display: flex; flex-direction: column; gap: 10px; }
.video-queue-list.is-refreshing { opacity: 0.72; transition: opacity 150ms ease; }
.video-queue-card { background: #ffffff; border: 1px solid var(--border); border-radius: 10px; padding: 12px 16px; display: grid; grid-template-columns: 140px minmax(0, 1fr) auto; align-items: center; gap: 16px; cursor: pointer; }
.video-queue-card:hover { border-color: #c5cedc; box-shadow: 0 2px 8px rgba(15, 23, 42, 0.05); }
.vq-cover-box { position: relative; width: 140px; height: 78px; border-radius: 6px; overflow: hidden; border: 1px solid #e3e7ed; background: #334155; flex-shrink: 0; }
.vq-cover-box img { width: 100%; height: 100%; object-fit: cover; }
.vq-cover-placeholder { width: 100%; height: 100%; display: flex; align-items: center; justify-content: center; color: rgba(255, 255, 255, 0.85); }
.vq-duration { position: absolute; left: 6px; bottom: 6px; background: rgba(15, 23, 42, 0.68); color: #ffffff; font-size: 11px; padding: 1px 6px; border-radius: 4px; font-variant-numeric: tabular-nums; }
.vq-main { min-width: 0; }
.vq-title { font-size: 15px; font-weight: 600; color: var(--text-main); margin: 0 0 6px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.vq-meta { display: flex; align-items: center; gap: 8px; }
.vq-badges { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; justify-content: flex-end; }
.count-pill { display: inline-flex; align-items: center; padding: 5px 10px; border-radius: 6px; font-size: 12px; font-weight: 600; font-variant-numeric: tabular-nums; border: 1px solid transparent; }
.tag { display: inline-flex; align-items: center; gap: 4px; font-size: 11px; font-weight: 500; padding: 2px 7px; border-radius: 4px; white-space: nowrap; border: 1px solid transparent; }
.tag-red { background: var(--red-soft); color: var(--red); border-color: var(--red-border); }
.tag-amber { background: var(--amber-soft); color: var(--amber); border-color: var(--amber-border); }
.tag-green { background: var(--green-soft); color: var(--green); border-color: var(--green-border); }
.tag-gray { background: #eef1f5; color: var(--text-sub); border-color: #dce1ea; }
.tag-brand { background: var(--brand-soft); color: var(--brand-soft-text); border-color: var(--brand-border); }
.btn { display: inline-flex; align-items: center; justify-content: center; gap: 5px; min-width: 28px; min-height: 30px; font: inherit; font-size: 13px; font-weight: 500; padding: 5px 12px; border-radius: 6px; border: 1px solid var(--border-strong); background: #ffffff; color: var(--text-main); cursor: pointer; white-space: nowrap; text-decoration: none; box-sizing: border-box; }
.btn:hover:not(:disabled) { background: #f5f7fa; border-color: #b7c0cf; }
.btn-sm { min-height: 28px; padding: 4px 10px; font-size: 12px; }
.btn-primary { background: var(--brand); border-color: var(--brand); color: #ffffff; }
.btn-primary:hover:not(:disabled) { background: var(--brand-hover); border-color: var(--brand-hover); }
.btn-soft-brand { background: var(--brand-soft); border-color: var(--brand-border); color: var(--brand-soft-text); }
.btn-soft-brand:hover:not(:disabled) { background: #fae6de; border-color: #e6b8a6; }
@media (max-width: 980px) {
  .video-queue-card { grid-template-columns: 140px minmax(0, 1fr); align-items: start; }
  .vq-badges { grid-column: 1 / -1; justify-content: flex-start; }
}
@media (max-width: 799px) {
  .video-queue-card { grid-template-columns: 1fr; }
}
@media (prefers-reduced-motion: reduce) {
  .video-queue-list.is-refreshing { transition: none; }
}
</style>
