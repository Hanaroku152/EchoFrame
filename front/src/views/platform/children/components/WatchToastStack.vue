<script setup>
/* global defineProps, defineEmits, defineExpose */
import { ref } from "vue";

defineProps({
  livePoliteAnnouncement: { type: String, default: "" },
  errorToasts: { type: Array, default: () => [] },
  visibleBatchToasts: { type: Array, default: () => [] },
  liveDismissUndoToasts: { type: Array, default: () => [] },
  receiptToasts: { type: Array, default: () => [] },
  saving: { type: Boolean, default: false },
  undoingKeys: { type: Object, required: true },
  drawerShifted: { type: Boolean, default: false },
});

const emit = defineEmits([
  "close-error",
  "undo-approve",
  "close-batch",
  "undo-dismiss",
  "close-dismiss",
  "close-receipt",
  "retract",
]);

const toastStackRef = ref(null);

defineExpose({
  toastStackRef,
  containsElement: (el) => Boolean(el && toastStackRef.value?.contains?.(el)),
});
</script>

<template>
  <div class="visually-hidden" role="status" aria-live="polite">
    {{ livePoliteAnnouncement }}
  </div>

  <div
    v-if="
      visibleBatchToasts.length ||
      liveDismissUndoToasts.length ||
      errorToasts.length ||
      receiptToasts.length
    "
    ref="toastStackRef"
    class="wb-toast-stack"
    :class="{ 'drawer-shifted': drawerShifted }"
    role="region"
    aria-label="操作反馈与撤回通知"
  >
    <div v-for="eToast in errorToasts" :key="eToast.id" class="toast-card toast-error">
      <div class="toast-row-inner">
        <span class="toast-msg">{{ eToast.text }}</span>
        <button
          type="button"
          class="btn btn-icon-xs toast-error-close"
          aria-label="关闭错误提示"
          title="关闭"
          @click="emit('close-error', eToast.id, $event)"
        >
          ×
        </button>
      </div>
    </div>

    <div
      v-for="batch in visibleBatchToasts"
      :key="batch.batchKey"
      :data-wb-batch-id="batch.batchKey"
      class="toast-card toast-undo"
    >
      <div class="toast-row-inner">
        <span class="toast-msg">
          <strong>{{ batch.orderLabel }}</strong>将在
          <strong aria-live="off">{{ batch.remainingSeconds }} 秒</strong>后发出
        </span>
        <div class="toast-actions">
          <button
            type="button"
            class="btn btn-sm"
            :disabled="saving || undoingKeys.has(batch.batchKey)"
            @click="emit('undo-approve', batch)"
          >
            撤销发送
          </button>
          <button
            type="button"
            class="btn btn-icon-xs"
            aria-label="关闭通知"
            title="关闭"
            @click="emit('close-batch', batch.batchKey, $event)"
          >
            ×
          </button>
        </div>
      </div>
    </div>

    <div
      v-for="dToast in liveDismissUndoToasts"
      :key="dToast.id"
      :data-wb-dismiss-id="dToast.id"
      class="toast-card toast-undo"
    >
      <div class="toast-row-inner">
        <span class="toast-msg">
          已忽略 <strong>{{ dToast.count }}</strong> 条记录，<strong aria-live="off">{{ dToast.remainingSeconds }} 秒</strong>内可撤销
        </span>
        <div class="toast-actions">
          <button
            type="button"
            class="btn btn-sm"
            :disabled="saving || undoingKeys.has(dToast.id)"
            @click="emit('undo-dismiss', dToast)"
          >
            撤销
          </button>
          <button
            type="button"
            class="btn btn-icon-xs"
            aria-label="关闭通知"
            title="关闭"
            @click="emit('close-dismiss', dToast.id, $event)"
          >
            ×
          </button>
        </div>
      </div>
    </div>

    <div
      v-for="rToast in receiptToasts"
      :key="rToast.id"
      :data-wb-receipt-id="rToast.id"
      class="toast-card toast-receipt"
      :class="{ 'toast-delivery': rToast.delivery }"
    >
      <div class="toast-row-inner">
        <span class="toast-msg">{{ rToast.text }}</span>
        <button
          v-if="rToast.delivery?.state === 'SENT' && rToast.delivery.replyId"
          type="button"
          class="btn receipt-retract"
          :disabled="saving || undoingKeys.size > 0"
          @click="emit('retract', rToast.delivery, $event)"
        >
          <svg aria-hidden="true" viewBox="0 0 24 24" width="16" height="16" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
            <path d="M9 4 3 10l6 6M4 10h10a7 7 0 0 1 7 7v2" />
          </svg>
          撤回回复
        </button>
        <button
          type="button"
          class="btn btn-icon-xs"
          aria-label="关闭通知"
          title="关闭"
          @click="emit('close-receipt', rToast.id, $event)"
        >
          ×
        </button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.visually-hidden {
  position: absolute;
  width: 1px;
  height: 1px;
  padding: 0;
  margin: -1px;
  overflow: hidden;
  clip: rect(0, 0, 0, 0);
  white-space: nowrap;
  border: 0;
}
.wb-toast-stack {
  position: fixed;
  right: 24px;
  bottom: 24px;
  z-index: 1100;
  display: flex;
  flex-direction: column;
  gap: 10px;
  width: 440px;
  max-width: calc(100vw - 32px);
  pointer-events: none;
  transition: transform 150ms ease;
}
.wb-toast-stack.drawer-shifted {
  transform: translateX(-540px);
  z-index: 1210;
}
@media (max-width: 1080px) {
  .wb-toast-stack.drawer-shifted {
    transform: none;
    top: auto;
    bottom: 16px;
    left: 16px;
    right: 16px;
    width: auto;
  }
}
.toast-card {
  pointer-events: auto;
  border-radius: 9px;
  padding: 10px 13px;
  box-shadow: 0 10px 26px rgba(15, 23, 42, 0.16);
  font-size: 12.5px;
}
.toast-card.toast-error { background: var(--red-soft); border: 1px solid #f87171; color: #991b1b; }
.toast-error-close { border-color: #fca5a5; color: #991b1b; }
.toast-error-close:hover:not(:disabled) { background: #fee2e2; border-color: #f87171; }
.toast-card.toast-undo { background: #fffbeb; border: 1px solid #f59e0b; color: #78350f; }
.toast-card.toast-receipt { background: #f0fdf4; border: 1px solid #86efac; color: #14532d; }
.toast-card.toast-delivery { background: #fff; border-color: #d6e3fa; color: var(--text-main); font-size: 14px; border-radius: 12px; }
.toast-delivery .toast-msg { flex: 1; }
.toast-delivery .receipt-retract { flex: none; border-color: transparent; background: #2261eb; color: white; min-height: 34px; border-radius: 8px; }
.toast-delivery .receipt-retract:hover:not(:disabled) { border-color: transparent; background: #154fce; }
.toast-row-inner { display: flex; align-items: center; justify-content: space-between; gap: 10px; }
.toast-msg { min-width: 0; overflow-wrap: anywhere; font-variant-numeric: tabular-nums; line-height: 1.45; }
.toast-actions { display: flex; align-items: center; gap: 6px; flex-shrink: 0; }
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
.btn-sm { min-height: 28px; padding: 4px 10px; font-size: 12px; }
.btn-icon-xs { width: 24px; height: 24px; min-width: 24px; min-height: 24px; padding: 0; font-size: 13px; line-height: 1; flex-shrink: 0; }
@media (max-width: 699px) {
  .wb-toast-stack { right: 16px; bottom: 16px; }
}
@media (prefers-reduced-motion: reduce) {
  .wb-toast-stack { transition: none; }
}
</style>
