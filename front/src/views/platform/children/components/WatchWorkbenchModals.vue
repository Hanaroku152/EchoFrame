<script setup>
/* global defineProps, defineEmits, defineExpose */
import { ref } from "vue";

defineProps({
  clearChatOpen: { type: Boolean, default: false },
  stopOpen: { type: Boolean, default: false },
  saving: { type: Boolean, default: false },
  undoingActive: { type: Boolean, default: false },
  chatCount: { type: Number, default: 0 },
  pendingCount: { type: Number, default: 0 },
  totalPendingCount: { type: Number, default: 0 },
  videoTitle: { type: String, default: "" },
  clearChatPreviewItems: { type: Array, default: () => [] },
  clearChatActionLimit: { type: Number, default: 0 },
  clearChatError: { type: String, default: "" },
  stopWatchError: { type: String, default: "" },
  retractOpen: { type: Boolean, default: false },
  retractError: { type: String, default: "" },
  retractReplyText: { type: String, default: "" },
  retractRecipient: { type: String, default: "" },
});

const emit = defineEmits([
  "close-clear-chat",
  "confirm-clear-chat",
  "close-stop",
  "confirm-stop",
  "close-retract",
  "confirm-retract",
]);

const clearChatCardRef = ref(null);
const clearChatCancelBtnRef = ref(null);
const stopCardRef = ref(null);
const stopCancelBtnRef = ref(null);
const retractCardRef = ref(null);
const retractCancelBtnRef = ref(null);
let clearChatPointerInside = false;
let stopPointerInside = false;
let retractPointerInside = false;

function chatPreviewExcerpt(text) {
  const raw = String(text ?? "").trim();
  if (!raw) return "原评论已删除";
  return raw.length <= 100 ? raw : `${raw.slice(0, 100)}…`;
}

function onClearChatPointerDown(event) {
  clearChatPointerInside = event.target !== event.currentTarget;
}

function onClearChatOverlayClick(event) {
  const startedInside = clearChatPointerInside;
  clearChatPointerInside = false;
  if (!startedInside && event.target === event.currentTarget) {
    emit("close-clear-chat");
  }
}

function onStopPointerDown(event) {
  stopPointerInside = event.target !== event.currentTarget;
}

function onStopOverlayClick(event) {
  const startedInside = stopPointerInside;
  stopPointerInside = false;
  if (!startedInside && event.target === event.currentTarget) {
    emit("close-stop");
  }
}

function onRetractPointerDown(event) {
  retractPointerInside = event.target !== event.currentTarget;
}

function onRetractOverlayClick(event) {
  const startedInside = retractPointerInside;
  retractPointerInside = false;
  if (!startedInside && event.target === event.currentTarget) emit("close-retract");
}

defineExpose({
  clearChatCardRef,
  clearChatCancelBtnRef,
  stopCardRef,
  stopCancelBtnRef,
  retractCardRef,
  retractCancelBtnRef,
  focusClearChatCancel: () => clearChatCancelBtnRef.value?.focus?.(),
  focusStopCancel: () => stopCancelBtnRef.value?.focus?.(),
  focusRetractCancel: () => retractCancelBtnRef.value?.focus?.(),
});
</script>

<template>
  <div
    v-if="clearChatOpen"
    class="modal-overlay clear-chat-modal"
    role="dialog"
    aria-modal="true"
    aria-labelledby="clear-chat-modal-title"
    @pointerdown="onClearChatPointerDown"
    @click="onClearChatOverlayClick"
  >
    <div ref="clearChatCardRef" class="dialog-card" tabindex="-1">
      <div class="dialog-head">
        <div>
          <h2 id="clear-chat-modal-title" class="dialog-title">
            {{
              chatCount > 200
                ? `一键忽略最新 ${clearChatActionLimit} 条纯闲聊？`
                : `一键忽略这 ${clearChatActionLimit} 条纯闲聊？`
            }}
          </h2>
          <div class="dialog-sub">
            仅移入「已处理」归档，不会向观众公开发出回复
          </div>
        </div>
        <button
          type="button"
          class="btn btn-icon"
          aria-label="关闭窗口"
          title="关闭"
          :disabled="saving"
          @click="emit('close-clear-chat')"
        >
          <svg aria-hidden="true" viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2.2">
            <path d="M18 6 6 18M6 6l12 12" />
          </svg>
        </button>
      </div>
      <div class="dialog-body clear-chat-dialog-body">
        <div class="dialog-notice-box">
          <template v-if="chatCount > 200">
            本次将忽略最新 {{ clearChatActionLimit }} 条符合条件的闲聊（均被系统判定为无提问、无批评的纯闲聊），忽略后 <strong>10 秒内可通过右下角按钮一键撤销还原</strong>。
          </template>
          <template v-else>
            以下评论均被系统判定为无提问、无批评的纯闲聊，忽略后 <strong>10 秒内可通过右下角按钮一键撤销还原</strong>。
          </template>
        </div>
        <div v-if="clearChatError" class="conflict-box hard-red modal-inline-alert" role="alert">
          <span>{{ clearChatError }}</span>
        </div>
        <ul v-if="chatCount <= 200 && clearChatPreviewItems.length > 0" class="dialog-preview-list">
          <li
            v-for="chatItem in clearChatPreviewItems"
            :key="chatItem.commentId"
            class="dialog-preview-item"
          >
            <span class="tag tag-gray">闲聊</span>
            <span class="dialog-preview-text">
              <strong>{{ chatItem.authorNickname || "用户" }}：</strong>{{ chatPreviewExcerpt(chatItem.content) }}
            </span>
          </li>
        </ul>
        <div v-if="chatCount > clearChatPreviewItems.length || chatCount > 200" class="dialog-preview-more">
          {{
            chatCount > 200
              ? `当前共有 ${chatCount} 条纯闲聊，已隐藏当前页预览以避免展示非本次清理的分页内容；本次将忽略最新 200 条符合条件的闲聊，剩余 ${chatCount - 200} 条可在下一次继续清理。`
              : clearChatPreviewItems.length > 0
              ? `另有 ${chatCount - clearChatPreviewItems.length} 条纯闲聊位于其他分页，确认后将一并移入「已处理」。`
              : `共 ${chatCount} 条纯闲聊位于其他分页，确认后将一并移入「已处理」。`
          }}
        </div>
      </div>
      <div class="dialog-footer">
        <button
          ref="clearChatCancelBtnRef"
          type="button"
          class="btn"
          :disabled="saving"
          @click="emit('close-clear-chat')"
        >
          取消
        </button>
        <button
          type="button"
          class="btn btn-primary"
          :disabled="saving || undoingActive || chatCount === 0"
          @click="emit('confirm-clear-chat')"
        >
          {{
            chatCount > 200
              ? `确认忽略最新 ${clearChatActionLimit} 条`
              : `确认忽略这 ${clearChatActionLimit} 条`
          }}
        </button>
      </div>
    </div>
  </div>

  <div
    v-if="stopOpen"
    class="modal-overlay"
    role="dialog"
    aria-modal="true"
    aria-labelledby="stop-watch-modal-title"
    @pointerdown="onStopPointerDown"
    @click="onStopOverlayClick"
  >
    <div ref="stopCardRef" class="dialog-card" :class="{ danger: totalPendingCount > 0 }" tabindex="-1">
      <div class="dialog-head">
        <div>
          <h2 id="stop-watch-modal-title" class="dialog-title">
            {{
              totalPendingCount > 0
                ? `停止值守？当前仍有 ${totalPendingCount} 条未处理待办`
                : "确认停止评论值守？"
            }}
          </h2>
          <div v-if="videoTitle" class="dialog-sub">{{ videoTitle }}</div>
        </div>
        <button
          type="button"
          class="btn btn-icon"
          aria-label="关闭窗口"
          title="关闭"
          :disabled="saving"
          @click="emit('close-stop')"
        >
          <svg aria-hidden="true" viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2.2">
            <path d="M18 6 6 18M6 6l12 12" />
          </svg>
        </button>
      </div>
      <div class="dialog-body">
        <div class="dialog-notice-box" :class="{ amber: totalPendingCount > 0 }">
          <template v-if="totalPendingCount > 0">
            1. 立即停止后续新评论自动巡检；<br />
            2. 现有 <strong>{{ totalPendingCount }} 条待处理记录</strong> 完整保留，可继续处理，不会清零；<br />
            3. 10 秒倒计时中的批次仍可随时撤销。<template v-if="pendingCount > 0"><br />4. 另有 <strong>{{ pendingCount }} 条已抓取待分析评论</strong> 会暂停等待，重新开启值守后继续处理。</template>
          </template>
          <template v-else>
            停止后将不再巡检后续新评论；正在倒计时的已发送批次仍可按原倒计时撤销或发出。<template v-if="pendingCount > 0">另有 <strong>{{ pendingCount }} 条已抓取待分析评论</strong> 会暂停等待，重新开启值守后继续处理。</template>
          </template>
        </div>
        <div v-if="stopWatchError" class="conflict-box hard-red modal-inline-alert" role="alert">
          <span>{{ stopWatchError }}</span>
        </div>
      </div>
      <div class="dialog-footer">
        <button
          ref="stopCancelBtnRef"
          type="button"
          class="btn"
          :disabled="saving"
          @click="emit('close-stop')"
        >
          继续值守
        </button>
        <button
          type="button"
          class="btn btn-danger-outline"
          :disabled="saving || undoingActive"
          @click="emit('confirm-stop')"
        >
          确认停止值守
        </button>
      </div>
    </div>
  </div>
  <div
    v-if="retractOpen"
    class="modal-overlay"
    role="dialog"
    aria-modal="true"
    aria-labelledby="retract-reply-modal-title"
    @pointerdown="onRetractPointerDown"
    @click="onRetractOverlayClick"
  >
    <div ref="retractCardRef" class="dialog-card danger" tabindex="-1">
      <div class="dialog-head">
        <div>
          <h2 id="retract-reply-modal-title" class="dialog-title">撤回这条回复？</h2>
          <div v-if="retractRecipient" class="dialog-sub">回复给 {{ retractRecipient }}</div>
        </div>
        <button type="button" class="btn btn-icon" aria-label="关闭窗口" :disabled="saving" @click="emit('close-retract')">
          <svg aria-hidden="true" viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2.2"><path d="M18 6 6 18M6 6l12 12" /></svg>
        </button>
      </div>
      <div class="dialog-body">
        <div class="retract-reply-preview">{{ retractReplyText }}</div>
        这条回复和下方跟帖将被删除，无法恢复。观众的原评论和其他回复会保留。
        <div v-if="retractError" class="conflict-box hard-red modal-inline-alert" role="alert"><span>{{ retractError }}</span></div>
      </div>
      <div class="dialog-footer">
        <button ref="retractCancelBtnRef" type="button" class="btn" :disabled="saving" @click="emit('close-retract')">保留回复</button>
        <button type="button" class="btn btn-danger-outline" :disabled="saving || undoingActive" @click="emit('confirm-retract')">确认撤回</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.modal-overlay {
  position: fixed;
  inset: 0;
  background: rgba(15, 23, 42, 0.46);
  display: flex;
  align-items: center;
  justify-content: center;
  z-index: 1240;
  padding: 16px;
  overscroll-behavior: contain;
}
.dialog-card {
  width: 100%;
  max-width: 500px;
  max-height: calc(100dvh - 32px);
  display: flex;
  flex-direction: column;
  background: #ffffff;
  border: 1px solid var(--border-strong);
  border-radius: 10px;
  box-shadow: 0 20px 50px rgba(15, 23, 42, 0.22);
  overflow: hidden;
}
.dialog-card.danger { border: 2px solid #fca5a5; }
.dialog-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  padding: 16px 20px 12px;
  border-bottom: 1px solid #eef2f6;
}
.dialog-head > div { min-width: 0; }
.dialog-title { margin: 0; font-size: 16px; font-weight: 700; color: var(--text-main); }
.dialog-sub { margin-top: 2px; font-size: 12px; color: var(--text-muted); overflow-wrap: anywhere; }
.dialog-body {
  flex: 1;
  min-height: 0;
  padding: 14px 20px;
  overflow-y: auto;
  overscroll-behavior: contain;
  font-size: 13px;
  line-height: 1.55;
}
.clear-chat-dialog-body { max-height: 60vh; }
.dialog-notice-box {
  border-radius: 8px;
  padding: 10px 12px;
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  line-height: 1.6;
}
.dialog-notice-box.amber {
  background: var(--amber-soft);
  border-color: var(--amber-border);
  color: #78350f;
}
.retract-reply-preview { margin-bottom: 12px; padding: 12px 14px; border-radius: 10px; background: #f6f8fc; color: var(--text-main); overflow-wrap: anywhere; white-space: pre-wrap; }
.dialog-preview-list {
  margin: 10px 0 0;
  padding: 0;
  list-style: none;
  display: flex;
  flex-direction: column;
  gap: 6px;
}
.dialog-preview-item {
  background: #f8fafc;
  border: 1px solid #e2e8f0;
  border-radius: 6px;
  padding: 7px 10px;
  font-size: 12.5px;
  display: flex;
  align-items: baseline;
  gap: 8px;
}
.dialog-preview-text { min-width: 0; overflow-wrap: anywhere; }
.dialog-preview-more { margin-top: 8px; font-size: 12px; color: var(--text-sub); }
.modal-inline-alert { margin-top: 10px; }
.conflict-box {
  border-radius: 7px;
  padding: 8px 11px;
  font-size: 12px;
  line-height: 1.45;
  display: flex;
  align-items: flex-start;
  gap: 4px;
}
.conflict-box > span { min-width: 0; overflow-wrap: anywhere; flex: 1; }
.conflict-box.hard-red {
  background: var(--red-soft);
  border: 1px solid var(--red-border);
  color: #991b1b;
}
.dialog-footer {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  flex-wrap: wrap;
  gap: 8px;
  padding: 12px 20px 16px;
  border-top: 1px solid #eef2f6;
  background: #fafbfd;
}
.tag {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11px;
  font-weight: 500;
  padding: 2px 7px;
  border-radius: 4px;
  white-space: nowrap;
  border: 1px solid transparent;
}
.tag-gray { background: #eef1f5; color: var(--text-sub); border-color: #dce1ea; }
.btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  min-width: 28px;
  min-height: 30px;
  font: inherit;
  font-size: 13px;
  font-weight: 500;
  padding: 5px 12px;
  border-radius: 6px;
  border: 1px solid var(--border-strong);
  background: #ffffff;
  color: var(--text-main);
  cursor: pointer;
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
  box-sizing: border-box;
}
.btn:hover:not(:disabled) { background: #f5f7fa; border-color: #b7c0cf; }
.btn:disabled { opacity: 0.45; cursor: not-allowed; }
.btn-icon { width: 30px; height: 30px; min-width: 30px; min-height: 30px; padding: 0; }
.btn-primary { background: var(--brand); border-color: var(--brand); color: #ffffff; }
.btn-primary:hover:not(:disabled) { background: var(--brand-hover); border-color: var(--brand-hover); }
.btn-danger-outline { background: #ffffff; border-color: #f5a8a1; color: var(--red); }
.btn-danger-outline:hover:not(:disabled) { background: var(--red-soft); border-color: #ef867c; }
</style>
