<script setup>
/* global defineProps, defineEmits */
import { computed } from "vue";
import { formatWatchTime } from "@/api/commentWatch";
import {
  avatarChar,
  draftSourceLabel,
  historySourceLabel,
  historyStateBadge,
  manualReasonTags,
} from "../commentWatchLabels";

const props = defineProps({
  queue: { type: String, required: true },
  item: { type: Object, required: true },
  replyText: { type: String, default: "" },
  selected: { type: Boolean, default: false },
  edited: { type: Boolean, default: false },
  expanded: { type: Boolean, default: false },
  saving: { type: Boolean, default: false },
  undoingActive: { type: Boolean, default: false },
  canSendReply: { type: Boolean, default: false },
});

const emit = defineEmits([
  "toggle-select",
  "toggle-expand",
  "archive",
  "input",
  "dismiss",
  "submit",
  "retract",
]);

const authorName = computed(() => props.item.authorNickname || "用户");
const isLongPlayerReply = computed(() => String(props.item.playerReplyText || "").length > 80);
const playerReplyDisplay = computed(() => {
  const full = String(props.item.playerReplyText || "");
  return full.length <= 80 || props.expanded ? full : `${full.slice(0, 80)}…`;
});
const isInvalidDraftSelection = computed(
  () => props.queue === "draft" && props.selected && (!props.replyText.trim() || props.replyText.length > 500)
);
const submitDisabled = computed(
  () =>
    Boolean(props.item.playerReplied) ||
    props.saving ||
    props.undoingActive ||
    !props.canSendReply ||
    !props.replyText.trim() ||
    props.replyText.length > 500
);
</script>

<template>
  <article
    class="comment-row"
    :class="{
      'grayed-out': queue !== 'history' && item.playerReplied,
      'edited-row': queue === 'draft' && !item.playerReplied && edited,
      'selected-row': (queue === 'manual' || queue === 'draft') && !item.playerReplied && selected,
    }"
  >
    <div class="comment-head">
      <div class="comment-author">
        <label v-if="queue === 'manual' || queue === 'draft'" class="cb-hit">
          <input
            type="checkbox"
            class="cb-modern"
            :aria-label="queue === 'draft' ? `选择 ${authorName} 的草稿` : `选择 ${authorName} 的评论`"
            :disabled="item.playerReplied || saving || undoingActive"
            :checked="!item.playerReplied && selected"
            @change="emit('toggle-select', item, $event.target.checked)"
          />
        </label>
        <span
          class="avatar-circle"
          :class="{
            'failed-avatar': queue === 'failed',
            'gray-avatar': queue === 'history' || ((queue === 'manual' || queue === 'draft') && item.playerReplied),
          }"
          aria-hidden="true"
        >
          {{ avatarChar(item.authorNickname) }}
        </span>
        <span class="comment-name" :title="authorName">{{ authorName }}</span>
        <time class="comment-time">{{ formatWatchTime(item.createdAt) }}</time>
      </div>

      <div class="comment-tags">
        <template v-if="queue === 'failed'">
          <span class="tag tag-red">发送失败</span>
          <span v-if="item.playerReplied" class="tag tag-green">播放页已回</span>
        </template>
        <template v-else-if="queue === 'manual'">
          <span
            v-for="rTag in manualReasonTags(item, true)"
            :key="rTag.key"
            class="tag"
            :class="rTag.cls"
            :title="rTag.title || undefined"
          >{{ rTag.text }}</span>
          <span v-if="item.playerReplied" class="tag tag-green">播放页已回</span>
        </template>
        <template v-else-if="queue === 'draft'">
          <span v-if="item.playerReplied" class="tag tag-green">播放页已回</span>
          <span v-if="!item.playerReplied && edited" class="tag tag-brand">已改字</span>
          <span class="tag" :class="draftSourceLabel(item).cls">{{ draftSourceLabel(item).text }}</span>
        </template>
        <template v-else>
          <span
            v-for="rTag in manualReasonTags(item, false)"
            :key="rTag.key"
            class="tag"
            :class="rTag.cls"
            :title="rTag.title || undefined"
          >{{ rTag.text }}</span>
          <span v-if="historySourceLabel(item)" class="tag tag-gray">{{ historySourceLabel(item) }}</span>
          <span class="tag" :class="historyStateBadge(item).cls">{{ historyStateBadge(item).text }}</span>
        </template>
      </div>
    </div>

    <p class="comment-body">{{ item.content ?? "原评论已删除" }}</p>

    <div v-if="queue !== 'history' && item.playerReplied" class="player-reply-box">
      <span class="player-reply-text">
        <strong>播放页已回{{ item.playerReplyAt ? `（${formatWatchTime(item.playerReplyAt)}）` : "" }}：</strong>{{ playerReplyDisplay }}
      </span>
      <div class="player-reply-actions">
        <button
          v-if="isLongPlayerReply"
          type="button"
          class="btn btn-icon-xs expand-reply-btn"
          :class="{ expanded }"
          :aria-expanded="expanded"
          :aria-label="expanded ? '收起完整回复' : '展开完整回复'"
          :title="expanded ? '收起完整回复' : '展开完整回复'"
          @click="emit('toggle-expand', item.commentId)"
        >
          <svg aria-hidden="true" viewBox="0 0 24 24" width="12" height="12" fill="none" stroke="currentColor" stroke-width="2.2">
            <path d="m6 9 6 6 6-6" />
          </svg>
        </button>
        <button
          type="button"
          class="btn btn-xs archive-replied-btn"
          :disabled="saving || undoingActive"
          :aria-label="`归档 ${authorName} 的已回评论`"
          title="移入已处理（播放页已回）"
          @click="emit('archive', item)"
        >
          归档
        </button>
      </div>
    </div>

    <div v-if="queue === 'failed'" class="fail-reason-strip">
      <span><strong>失败原因：</strong>{{ item.failReason || "发送请求失败，请修改或重试" }}</span>
    </div>

    <div v-if="queue !== 'history'" class="reply-inline-bar">
      <div class="reply-input-wrap">
        <input
          v-if="queue !== 'failed' && item.playerReplied"
          class="reply-input"
          :aria-label="`${authorName} 的评论播放页已回`"
          disabled
          value="播放页已回"
        />
        <template v-else>
          <input
            class="reply-input"
            :class="{ 'is-invalid': isInvalidDraftSelection }"
            :aria-invalid="isInvalidDraftSelection ? 'true' : undefined"
            maxlength="500"
            :disabled="saving || (queue === 'failed' && item.playerReplied)"
            :value="queue === 'failed' && item.playerReplied ? '播放页已回' : replyText"
            :aria-label="
              queue === 'failed'
                ? `修改回复 ${authorName} 的评论`
                : queue === 'manual'
                ? `回复 ${authorName} 的评论`
                : `编辑对 ${authorName} 的回复草稿`
            "
            :placeholder="
              queue === 'failed'
                ? '修改回复内容后重新发送'
                : queue === 'manual'
                ? '输入回复内容'
                : '编辑回复草稿'
            "
            @input="emit('input', item, $event.target.value)"
          />
          <span v-if="!item.playerReplied" class="char-counter-inline" aria-hidden="true">{{ replyText.length }}/500</span>
        </template>
      </div>
      <button
        type="button"
        class="btn btn-sm"
        :disabled="item.playerReplied || saving || undoingActive"
        @click="emit('dismiss', item)"
      >
        忽略
      </button>
      <button
        type="button"
        class="btn btn-primary btn-sm"
        :disabled="submitDisabled"
        @click="emit('submit', item)"
      >
        {{ queue === "failed" ? "重新发送" : "发送" }}
      </button>
    </div>

    <div
      v-else-if="
        (item.playerReplied && item.playerReplyText) ||
        ((item.state === 'SENT' || item.state === 'RETRACTED' || item.state === 'APPROVED') && item.approvedText)
      "
      class="history-reply-quote"
    >
      <span>{{
        item.state === 'RETRACTED' && item.approvedText
          ? '已撤回的值守回复：' + item.approvedText
          : item.state === 'SENT' && item.approvedText
          ? '值守回复：' + item.approvedText
          : item.playerReplied && item.playerReplyText
          ? `播放页回复：${item.playerReplyText}`
          : `回复内容：${item.approvedText}`
      }}</span>
      <button
        v-if="item.state === 'SENT' && item.replyId"
        type="button"
        class="btn btn-sm history-retract-btn"
        :disabled="saving || undoingActive"
        @click="emit('retract', item, $event)"
      >
        <svg aria-hidden="true" viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
          <path d="M9 4 3 10l6 6M4 10h10a7 7 0 0 1 7 7v2" />
        </svg>
        撤回回复
      </button>
    </div>
  </article>
</template>

<style scoped>
.comment-row { padding: 14px 18px; border-bottom: 1px solid #eef0f4; }
.comment-row:last-child { border-bottom: 0; }
.comment-row.edited-row { background: #fffdfb; }
.comment-row.selected-row { background: #fdf7f4; }
.comment-row.grayed-out { background: #f5f6f8; color: #6b7280; }
.comment-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; margin-bottom: 6px; flex-wrap: wrap; }
.comment-author { display: flex; align-items: center; gap: 8px; min-width: 0; }
.cb-hit { display: inline-flex; align-items: center; justify-content: center; width: 24px; height: 24px; border-radius: 5px; cursor: pointer; flex-shrink: 0; }
.cb-modern {
  appearance: none;
  width: 16px;
  height: 16px;
  margin: 0;
  border-radius: 5px;
  background-color: #ffffff;
  border: 1.5px solid #8592a6;
  cursor: pointer;
  flex-shrink: 0;
  background-repeat: no-repeat;
  background-position: center;
  background-size: 11px 11px;
}
.cb-modern:hover:not(:disabled):not(:checked) { border-color: var(--brand); background-color: var(--brand-soft); }
.cb-modern:checked { background-color: var(--brand); border-color: var(--brand); background-image: var(--icon-cb-check); }
.cb-modern:disabled { opacity: 0.45; cursor: not-allowed; }
.avatar-circle {
  width: 24px;
  height: 24px;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-weight: 600;
  font-size: 11px;
  background: var(--brand-soft);
  color: var(--brand-soft-text);
  border: 1px solid var(--brand-border);
  flex-shrink: 0;
}
.avatar-circle.failed-avatar { background: var(--red-soft); color: #b91c1c; border-color: var(--red-border); }
.avatar-circle.gray-avatar { background: #e5e7eb; color: #4b5563; border-color: #d1d5db; }
.comment-name { font-weight: 600; color: var(--text-main); font-size: 13px; max-width: 240px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.comment-row.grayed-out .comment-name { color: #4b5563; }
.comment-time { font-size: 11px; color: var(--text-muted); font-variant-numeric: tabular-nums; white-space: nowrap; }
.comment-tags { display: flex; align-items: center; gap: 5px; flex-wrap: wrap; }
.comment-body { font-size: 14px; color: #111318; margin: 0 0 9px; line-height: 1.5; white-space: pre-wrap; overflow-wrap: anywhere; }
.comment-row.grayed-out .comment-body { color: #6b7280; }
.fail-reason-strip { display: flex; align-items: center; justify-content: space-between; flex-wrap: wrap; gap: 10px; padding: 6px 10px; margin-bottom: 8px; border-radius: 6px; background: var(--red-soft); border: 1px solid var(--red-border); font-size: 12px; color: #991b1b; }
.fail-reason-strip > span { min-width: 0; overflow-wrap: anywhere; }
.player-reply-box { background: #e5e7eb; border-radius: 6px; padding: 7px 10px; font-size: 12px; color: #374151; margin-bottom: 8px; display: flex; align-items: flex-start; justify-content: space-between; gap: 8px; overflow-wrap: anywhere; }
.player-reply-text { flex: 1; min-width: 0; }
.player-reply-actions { display: inline-flex; align-items: center; gap: 6px; flex-shrink: 0; }
.expand-reply-btn svg { transition: transform 0.15s ease; }
.expand-reply-btn.expanded svg { transform: rotate(180deg); }
.reply-inline-bar { display: flex; align-items: center; gap: 8px; }
.reply-input-wrap { position: relative; flex: 1; min-width: 0; }
.reply-input { width: 100%; border: 1px solid var(--border-strong); border-radius: 6px; padding: 6px 56px 6px 10px; font: inherit; font-size: 13px; color: var(--text-main); background: #ffffff; box-sizing: border-box; }
.reply-input:focus { border-color: var(--brand); }
.reply-input:focus-visible { outline: 2px solid var(--brand); outline-offset: 2px; border-color: var(--brand); }
.reply-input.is-invalid { border-color: var(--red); background: #fffafa; }
.reply-input:disabled { background: #e9ebef; color: #5c6472; cursor: not-allowed; }
.char-counter-inline { position: absolute; right: 9px; top: 50%; transform: translateY(-50%); font-size: 11px; color: var(--text-muted); font-variant-numeric: tabular-nums; }
.history-reply-quote { margin-top: 6px; padding: 6px 10px; border-radius: 6px; background: #f8fafc; border: 1px solid #e2e8f0; font-size: 12.5px; color: var(--text-sub); overflow-wrap: anywhere; display: flex; align-items: center; justify-content: space-between; gap: 8px; flex-wrap: wrap; }
.history-reply-quote > span { min-width: 0; flex: 1 1 220px; }
.btn.history-retract-btn { flex: none; margin-left: auto; border-color: #b7d0ff; color: #1852cd; min-height: 34px; border-radius: 8px; }
.btn.history-retract-btn:hover:not(:disabled) { background: #eaf2ff; border-color: #2261eb; }
.tag { display: inline-flex; align-items: center; gap: 4px; font-size: 11px; font-weight: 500; padding: 2px 7px; border-radius: 4px; white-space: nowrap; border: 1px solid transparent; }
.tag-red { background: var(--red-soft); color: var(--red); border-color: var(--red-border); }
.tag-amber { background: var(--amber-soft); color: var(--amber); border-color: var(--amber-border); }
.tag-green { background: var(--green-soft); color: var(--green); border-color: var(--green-border); }
.tag-gray { background: #eef1f5; color: var(--text-sub); border-color: #dce1ea; }
.tag-brand { background: var(--brand-soft); color: var(--brand-soft-text); border-color: var(--brand-border); font-variant-numeric: tabular-nums; }
.btn { display: inline-flex; align-items: center; justify-content: center; gap: 5px; min-width: 28px; min-height: 30px; font: inherit; font-size: 13px; font-weight: 500; padding: 5px 12px; border-radius: 6px; border: 1px solid var(--border-strong); background: #ffffff; color: var(--text-main); cursor: pointer; white-space: nowrap; font-variant-numeric: tabular-nums; box-sizing: border-box; }
.btn:hover:not(:disabled) { background: #f5f7fa; border-color: #b7c0cf; }
.btn:disabled { opacity: 0.45; cursor: not-allowed; }
.btn-sm { min-height: 28px; padding: 4px 10px; font-size: 12px; }
.btn-xs { min-width: 24px; min-height: 24px; padding: 0 8px; font-size: 11.5px; }
.btn-icon-xs { width: 24px; height: 24px; min-width: 24px; min-height: 24px; padding: 0; font-size: 13px; line-height: 1; flex-shrink: 0; }
.btn-primary { background: var(--brand); border-color: var(--brand); color: #ffffff; }
.btn-primary:hover:not(:disabled) { background: var(--brand-hover); border-color: var(--brand-hover); }
@media (max-width: 699px) {
  .reply-inline-bar { flex-wrap: wrap; justify-content: flex-end; }
  .reply-input-wrap { flex: 1 1 100%; }
}
@media (prefers-reduced-motion: reduce) {
  .expand-reply-btn svg { transition: none; }
}
</style>
