<script setup>
/* global defineProps, defineEmits, defineExpose */
import { ref } from "vue";

defineProps({
  target: { type: Object, default: null },
  deleting: { type: Boolean, default: false },
  error: { type: String, default: "" },
});

const emit = defineEmits(["close", "confirm"]);

const cardRef = ref(null);
const cancelBtnRef = ref(null);
let pointerInside = false;

function excerptText(text) {
  const raw = String(text ?? "").trim();
  return raw.length <= 120 ? raw : `${raw.slice(0, 120)}…`;
}

function onPointerDown(event) {
  pointerInside = event.target !== event.currentTarget;
}

function onOverlayClick(event) {
  const startedInside = pointerInside;
  pointerInside = false;
  if (!startedInside && event.target === event.currentTarget) {
    emit("close");
  }
}

defineExpose({
  cardRef,
  cancelBtnRef,
  focusCancel: () => cancelBtnRef.value?.focus?.(),
});
</script>

<template>
  <div
    v-if="target"
    class="modal-overlay"
    role="dialog"
    aria-modal="true"
    aria-labelledby="del-comment-modal-title"
    @pointerdown="onPointerDown"
    @click="onOverlayClick"
  >
    <div ref="cardRef" class="dialog-card danger" tabindex="-1">
      <div class="dialog-head">
        <div>
          <h2 id="del-comment-modal-title" class="dialog-title">确认删除这条观众评论？</h2>
        </div>
        <button
          type="button"
          class="btn btn-icon"
          aria-label="关闭窗口"
          title="关闭"
          :disabled="deleting"
          @click="emit('close')"
        >
          <svg aria-hidden="true" viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2.2">
            <path d="M18 6 6 18M6 6l12 12" />
          </svg>
        </button>
      </div>
      <div class="dialog-body">
        <div class="dialog-notice-box danger">
          <strong>{{ target.nickname }}：</strong>{{ excerptText(target.content) }}
        </div>
        <div v-if="error" class="dialog-inline-error" role="alert">
          {{ error }}
        </div>
      </div>
      <div class="dialog-footer">
        <button
          ref="cancelBtnRef"
          type="button"
          class="btn"
          :disabled="deleting"
          @click="emit('close')"
        >
          取消
        </button>
        <button
          type="button"
          class="btn btn-danger-outline"
          :disabled="deleting"
          @click="emit('confirm')"
        >
          {{ deleting ? "删除中…" : "确认删除" }}
        </button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.modal-overlay {
  position: fixed;
  inset: 0;
  background: rgba(15, 23, 42, 0.45);
  display: flex;
  align-items: center;
  justify-content: center;
  z-index: 1200;
  padding: 16px;
  overscroll-behavior: contain;
}
.dialog-card {
  width: 100%;
  max-width: 480px;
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
.dialog-head { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 16px 20px 12px; border-bottom: 1px solid #eef2f6; }
.dialog-title { margin: 0; font-size: 16px; font-weight: 700; color: #991b1b; }
.dialog-body { flex: 1; min-height: 0; padding: 14px 20px; overflow-y: auto; overscroll-behavior: contain; font-size: 13px; line-height: 1.55; }
.dialog-notice-box { border-radius: 8px; padding: 10px 12px; background: #f8fafc; border: 1px solid #e2e8f0; overflow-wrap: anywhere; }
.dialog-notice-box.danger { background: var(--red-soft); border-color: var(--red-border); color: #7f1d1d; }
.dialog-inline-error { margin-top: 10px; border-radius: 6px; padding: 8px 10px; background: var(--red-soft); border: 1px solid #f5a8a1; color: #991b1b; font-size: 12.5px; overflow-wrap: anywhere; }
.dialog-footer { display: flex; align-items: center; justify-content: flex-end; flex-wrap: wrap; gap: 8px; padding: 12px 20px 16px; border-top: 1px solid #eef2f6; background: #fafbfd; }
.btn { display: inline-flex; align-items: center; justify-content: center; gap: 5px; min-width: 28px; min-height: 30px; font: inherit; font-size: 13px; font-weight: 500; padding: 5px 12px; border-radius: 6px; border: 1px solid var(--border-strong); background: #ffffff; color: var(--text-main); cursor: pointer; white-space: nowrap; box-sizing: border-box; }
.btn:hover:not(:disabled) { background: #f5f7fa; border-color: #b7c0cf; }
.btn:disabled { opacity: 0.45; cursor: not-allowed; }
.btn-icon { width: 30px; height: 30px; min-width: 30px; min-height: 30px; padding: 0; }
.btn-danger-outline { background: #ffffff; border-color: #f5a8a1; color: var(--red); }
.btn-danger-outline:hover:not(:disabled) { background: var(--red-soft); border-color: #ef867c; }
</style>
