<script setup>
/* global defineProps */
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from "vue";
import { useRouter } from "vue-router";
import { useUserStore } from "@/store/user";
import {
  approveCommentWatchItem,
  archiveWatchItem,
  batchApproveCommentWatch,
  batchDismissCommentWatch,
  batchUndoCommentWatch,
  extractRequestError,
  fetchCommentWatchDelivery,
  fetchVideoCommentWatch,
  formatRemainingHours,
  isAbortError,
  isImeComposing,
  lockBodyScroll,
  notifyCommentWatchUpdated,
  parseWatchDateMs,
  retryCommentWatchItem,
  retractCommentWatchItem,
  setVideoCommentWatchEnabled,
  stopVideoCommentWatch,
  subscribeCommentWatchUpdates,
  trapDialogTabKey,
  unlockBodyScroll,
} from "@/api/commentWatch";
import {
  HISTORY_FILTERS,
  QUEUE_TABS,
  formatSkipSummary,
} from "./commentWatchLabels";
import WatchCommentRow from "./components/WatchCommentRow.vue";
import WatchWorkbenchModals from "./components/WatchWorkbenchModals.vue";
import WatchToastStack from "./components/WatchToastStack.vue";
import WatchVideoTuningDrawer from "./components/WatchVideoTuningDrawer.vue";

const props = defineProps({ videoId: { type: String, required: true } });
const router = useRouter();
const user = useUserStore();

const VALID_QUEUE_IDS = new Set(["failed", "manual", "draft", "history"]);
function readRouteTab() {
  const raw = String(router?.currentRoute?.value?.query?.tab || "").trim().toLowerCase();
  return VALID_QUEUE_IDS.has(raw) ? raw : "auto";
}

const data = ref(null);
const loading = ref(false);
const saving = ref(false);
const loadError = ref("");
const actionError = ref("");

const requestedTab = ref(readRouteTab());
const activeQueue = ref(requestedTab.value === "auto" ? "manual" : requestedTab.value);
const loadedQueue = ref("");
const loadedHistoryFilter = ref("all");
const page = ref(1);
const hidePlayerReplied = ref(false);
const historyFilter = ref("all");

const edits = reactive({});
const selectedManualIds = reactive(new Set());
const selectedDraftIds = reactive(new Set());
const uncheckOverrideIds = reactive(new Set());
const expandedReplyIds = reactive(new Set());

const batchConfirmOpen = ref(false);
const batchConfirmWrapRef = ref(null);
const batchConfirmTriggerRef = ref(null);
const batchConfirmCancelBtnRef = ref(null);
const clearChatModalOpen = ref(false);
const clearChatError = ref("");
const stopModalOpen = ref(false);
const stopWatchError = ref("");
const retractModalOpen = ref(false);
const retractError = ref("");
const retractTarget = ref(null);
const modalsRef = ref(null);
const tuningDrawerRef = ref(null);
const drawerOpen = ref(false);
const queueBtnRefs = ref([]);

let clearChatTriggerEl = null;
let stopModalTriggerEl = null;
let retractModalTriggerEl = null;
let consecutivePollFailures = 0;
let pollStoppedForAuth = false;
let pollSkipRemaining = 0;

const topActionsRef = ref(null);
let bodyScrollLocked = false;

function syncBodyScrollLock(shouldLock) {
  if (shouldLock && !bodyScrollLocked) {
    lockBodyScroll();
    bodyScrollLocked = true;
  } else if (!shouldLock && bodyScrollLocked) {
    unlockBodyScroll();
    bodyScrollLocked = false;
  }
}

const nowMs = ref(Date.now());
const closedBatchKeys = reactive(new Set());
const undoingKeys = reactive(new Set());
const dismissUndoToasts = ref([]);
const receiptToasts = ref([]);
const errorToasts = ref([]);
const receiptToastTimers = new Map();
const livePoliteAnnouncement = ref("");
const toastStackCompRef = ref(null);

let session = null;
let loadSeq = 0;
let pollTimer = null;
let tickTimer = null;
let hadActiveServerBatches = false;
let pendingDeliveryPollUntil = 0;
let lastHourMinuteTick = Date.now();
let unsubscribeWatch = null;

const counts = computed(() => ({
  failed: Number(data.value?.counts?.failed) || 0,
  manual: Number(data.value?.counts?.manual) || 0,
  draft: Number(data.value?.counts?.draft) || 0,
  history: Number(data.value?.counts?.history) || 0,
  pending: Number(data.value?.counts?.pending) || 0,
  chat: Number(data.value?.counts?.chat) || 0,
  playerReplied: Number(data.value?.counts?.playerReplied) || 0,
}));

const totalPendingCount = computed(
  () => counts.value.failed + counts.value.manual + counts.value.draft
);

const canSendReply = computed(
  () => Boolean(data.value?.published) && data.value?.state !== "STOPPED"
);

const items = computed(() => {
  if (!Array.isArray(data.value?.items)) return [];
  if (loadedQueue.value && loadedQueue.value !== activeQueue.value) return [];
  if (activeQueue.value === "history" && loadedHistoryFilter.value !== historyFilter.value) {
    return [];
  }
  return data.value.items;
});

const selectableManualItems = computed(() =>
  activeQueue.value === "manual" ? items.value.filter((it) => !it.playerReplied) : []
);

const clearChatPreviewItems = computed(() =>
  activeQueue.value === "manual" && counts.value.chat <= 200
    ? items.value.filter((it) => it.primaryReason === "CHAT" && !it.playerReplied)
    : []
);

const clearChatActionLimit = computed(() => Math.min(counts.value.chat, 200));

const nextPendingQueueTarget = computed(() => {
  if (activeQueue.value !== "failed" && counts.value.failed > 0) {
    return { id: "failed", label: `查看发送失败 (${counts.value.failed})` };
  }
  if (activeQueue.value !== "manual" && counts.value.manual > 0) {
    return { id: "manual", label: `前往需人工 (${counts.value.manual})` };
  }
  if (activeQueue.value !== "draft" && counts.value.draft > 0) {
    return { id: "draft", label: `前往 AI 待确认 (${counts.value.draft})` };
  }
  return null;
});

const selectableDraftItems = computed(() =>
  activeQueue.value === "draft" ? items.value.filter((it) => !it.playerReplied) : []
);

const selectedManualCount = computed(() => {
  let cnt = 0;
  for (const it of selectableManualItems.value) {
    if (selectedManualIds.has(String(it.commentId))) cnt += 1;
  }
  return cnt;
});

const isAllManualSelected = computed(
  () =>
    selectableManualItems.value.length > 0 &&
    selectedManualCount.value === selectableManualItems.value.length
);

const isManualIndeterminate = computed(
  () =>
    selectedManualCount.value > 0 &&
    selectedManualCount.value < selectableManualItems.value.length
);

const selectedDraftRows = computed(() =>
  selectableDraftItems.value.filter((it) => selectedDraftIds.has(String(it.commentId)))
);

const selectedDraftCount = computed(() => selectedDraftRows.value.length);

const isAllDraftsSelected = computed(
  () =>
    selectableDraftItems.value.length > 0 &&
    selectedDraftCount.value === selectableDraftItems.value.length
);

const isDraftIndeterminate = computed(
  () =>
    selectedDraftCount.value > 0 &&
    selectedDraftCount.value < selectableDraftItems.value.length
);

const selectedEditedDraftCount = computed(
  () => selectedDraftRows.value.filter((it) => isDraftEdited(it)).length
);

const hasInvalidSelectedDraft = computed(() =>
  selectedDraftRows.value.some((it) => {
    const text = replyFor(it).trim();
    return text.length === 0 || text.length > 500;
  })
);

const liveBatches = computed(() => {
  const raw = Array.isArray(data.value?.activeBatches) ? data.value.activeBatches : [];
  return raw
    .map((b, index) => {
      const endMs = parseWatchDateMs(b.graceEndsAt);
      const remainingSeconds = Number.isNaN(endMs)
        ? 0
        : Math.max(0, Math.ceil((endMs - nowMs.value) / 1000));
      return {
        batchKey: String(b.batchKey || `batch-${index}`),
        graceEndsAt: b.graceEndsAt,
        commentIds: Array.isArray(b.commentIds) ? b.commentIds.map(String) : [],
        count: Number(b.count) || (Array.isArray(b.commentIds) ? b.commentIds.length : 0),
        remainingSeconds,
        orderLabel: raw.length > 1 ? `第 ${index + 1} 批（${Number(b.count) || 0} 条）` : `本批 ${Number(b.count) || 0} 条回复`,
      };
    })
    .filter((b) => b.remainingSeconds > 0);
});

const visibleBatchToasts = computed(() =>
  liveBatches.value.filter((b) => !closedBatchKeys.has(b.batchKey))
);

const liveBatchCommentCount = computed(() =>
  liveBatches.value.reduce((sum, b) => sum + b.count, 0)
);

const liveDismissUndoToasts = computed(() =>
  dismissUndoToasts.value
    .map((t) => ({
      ...t,
      remainingSeconds: Math.max(0, Math.ceil((t.expiresAt - nowMs.value) / 1000)),
    }))
    .filter((t) => t.remainingSeconds > 0)
);

const statusPill = computed(() => {
  const st = data.value?.state;
  if (st === "ACTIVE") {
    return {
      cls: "tag-brand",
      text: `值守中 · ${formatRemainingHours(data.value?.endsAt, nowMs.value)}`,
    };
  }
  if (st === "PAUSED") {
    return { cls: "tag-gray", text: "已暂停值守" };
  }
  if (st === "STOPPED") {
    return { cls: "tag-gray", text: "已停止值守" };
  }
  if (st === "ENDED") {
    return { cls: "tag-gray", text: "72h 已结束" };
  }
  return { cls: "tag-gray", text: "未开启" };
});

const MAX_BIGINT_ID_STR = "9223372036854775807";
function isValidWatchVideoId(value) {
  const raw = String(value ?? "");
  if (!/^[1-9]\d{0,18}$/.test(raw)) return false;
  if (raw.length < MAX_BIGINT_ID_STR.length) return true;
  return raw <= MAX_BIGINT_ID_STR;
}

function resolveSmartTab(c) {
  if ((c?.failed || 0) > 0) return "failed";
  if ((c?.manual || 0) > 0) return "manual";
  if ((c?.draft || 0) > 0) return "draft";
  return "manual";
}

function replyFor(item) {
  const id = String(item.commentId);
  if (id in edits) {
    return edits[id];
  }
  return item.approvedText ?? item.draft ?? "";
}

function isDraftEdited(item) {
  const current = replyFor(item);
  const original = item.draft ?? "";
  return current !== original;
}

function isReplyExpanded(commentId) {
  return expandedReplyIds.has(String(commentId));
}

function toggleReplyExpand(commentId) {
  const id = String(commentId);
  if (expandedReplyIds.has(id)) expandedReplyIds.delete(id);
  else expandedReplyIds.add(id);
}

function onRowToggleSelect(item, checked) {
  if (activeQueue.value === "draft") onDraftCheckboxChange(item, checked);
  else onManualCheckboxChange(item, checked);
}

function onRowInput(item, value) {
  if (activeQueue.value === "draft") onDraftInput(item, value);
  else onTextEdit(item.commentId, value);
}

function onRowSubmit(item) {
  if (activeQueue.value === "failed") retryFailedItem(item);
  else sendSingleItem(item);
}

function clearPageSelections() {
  selectedManualIds.clear();
  selectedDraftIds.clear();
  uncheckOverrideIds.clear();
  batchConfirmOpen.value = false;
  clearChatModalOpen.value = false;
}

function setQueueBtnRef(idx, el) {
  queueBtnRefs.value[idx] = el || null;
}

function clearReceiptToasts() {
  for (const timer of receiptToastTimers.values()) {
    clearTimeout(timer);
  }
  receiptToastTimers.clear();
  receiptToasts.value = [];
}

function focusIfUsable(el, fallback) {
  if (el && el.isConnected !== false && !el.disabled && typeof el.focus === "function") {
    el.focus();
    return true;
  }
  const fb = typeof fallback === "function" ? fallback() : fallback;
  if (fb && fb.isConnected !== false && !fb.disabled && typeof fb.focus === "function") {
    fb.focus();
    return true;
  }
  return false;
}

function activeQueueTabFallback() {
  const idx = QUEUE_TABS.findIndex((q) => q.id === activeQueue.value);
  const tabEl = idx >= 0 ? queueBtnRefs.value[idx] : queueBtnRefs.value[0];
  if (tabEl && tabEl.isConnected !== false && !tabEl.disabled) return tabEl;
  const topBtn = topActionsRef.value?.querySelector?.("button:not([disabled])");
  return topBtn || null;
}

function pushReceiptToast(text, kind = "receipt", delivery = null) {
  const id = `rcpt_${Date.now()}_${Math.random().toString(36).slice(2, 7)}`;
  receiptToasts.value.unshift({ id, text, kind, delivery });
  livePoliteAnnouncement.value = text;
  if (receiptToasts.value.length > 3) {
    const removed = receiptToasts.value.splice(3);
    for (const item of removed) {
      clearTimeout(receiptToastTimers.get(item.id));
      receiptToastTimers.delete(item.id);
    }
  }
  if (!delivery) scheduleReceiptClose(id);
}

function scheduleReceiptClose(id, delay = 4500) {
  clearTimeout(receiptToastTimers.get(id));
  const timer = setTimeout(() => {
    const active = typeof document !== "undefined" ? document.activeElement : null;
    const card = typeof document !== "undefined" ? document.querySelector(`[data-wb-receipt-id="${id}"]`) : null;
    const hadFocus = Boolean(card && active && (active === card || card.contains?.(active)));
    if (card?.querySelector(".receipt-retract") && (hadFocus || card.matches(":hover") || retractModalOpen.value)) {
      scheduleReceiptClose(id, 1500);
      return;
    }
    closeReceiptToast(id, undefined, hadFocus);
  }, delay);
  receiptToastTimers.set(id, timer);
}

function clearDeliveryReceipt(commentId) {
  for (const receipt of receiptToasts.value) {
    if (receipt.delivery?.commentId === String(commentId)) closeReceiptToast(receipt.id);
  }
}

function trackDelivery(item) {
  clearDeliveryReceipt(item.commentId);
  const name = item.authorNickname || "观众";
  pushReceiptToast(`正在回复 ${name}…`, "delivery", {
    commentId: String(item.commentId), authorNickname: name, state: "APPROVED",
    deadline: Date.now() + 90000, nextCheck: 0, interval: 1000,
  });
}

// 提交时服务端已经分配回复编号，只有查到 SENT 才能撤回。历史翻页不影响这条通知。
async function checkDelivery(current, receipt, now) {
  const delivery = receipt.delivery;
  if (delivery.state !== "APPROVED" || delivery.checking || now < delivery.nextCheck) return;
  const name = delivery.authorNickname;
  function finish(state, text) {
    delivery.state = state;
    receipt.text = text;
    livePoliteAnnouncement.value = text;
    scheduleReceiptClose(receipt.id, 12000);
  }
  if (now >= delivery.deadline) {
    finish("UNKNOWN", `尚未确认发给 ${name} 的回复，请查看「已处理」或「发送失败」`);
    return;
  }
  delivery.checking = true;
  try {
    const { data: result } = await fetchCommentWatchDelivery(current.videoId, delivery.commentId, {
      signal: current.controller.signal, authUserId: current.actor,
    });
    if (session !== current || !receiptToasts.value.includes(receipt) ||
        String(result?.commentId) !== delivery.commentId) return;
    if (result.state === "SENT" && result.replyId) {
      delivery.replyId = result.replyId;
      delivery.approvedText = result.approvedText;
      finish("SENT", `已回复 ${name}`);
    } else if (result.state === "FAILED") {
      finish("FAILED", `回复 ${name} 失败，请在「发送失败」中重试`);
    } else if (result.state === "RETRACTED") {
      finish("RETRACTED", `发给 ${name} 的回复已撤回`);
    } else if (result.state === "INVALID" || result.state === "DISMISSED") {
      finish(result.state, `未发出给 ${name} 的回复，请查看「已处理」`);
    }
  } catch (failure) {
    if (!isAbortError(failure) && session === current) receipt.text = `正在核对发给 ${name} 的回复…`;
  } finally {
    delivery.checking = false;
    delivery.nextCheck = now + delivery.interval;
    delivery.interval = Math.min(10000, delivery.interval * 2);
  }
}

function focusToastFallback() {
  if (drawerOpen.value) {
    tuningDrawerRef.value?.focusClose?.();
    return;
  }
  focusIfUsable(activeQueueTabFallback());
}

function restoreFocusAfterToastClose(event, forceRestore = false) {
  const triggerEl = event?.currentTarget || null;
  nextTick(() => {
    const active = typeof document !== "undefined" ? document.activeElement : null;
    if (!forceRestore && active && active !== document.body && active !== triggerEl) {
      return;
    }
    focusToastFallback();
  });
}

function closeReceiptToast(id, event, forceRestore = false) {
  clearTimeout(receiptToastTimers.get(id));
  receiptToastTimers.delete(id);
  receiptToasts.value = receiptToasts.value.filter((t) => t.id !== id);
  if (event || forceRestore) restoreFocusAfterToastClose(event, forceRestore);
}

function clearErrorToasts() {
  errorToasts.value = [];
}

function closeErrorToast(id, event) {
  const target = errorToasts.value.find((t) => t.id === id);
  errorToasts.value = errorToasts.value.filter((t) => t.id !== id);
  if (target && actionError.value === target.text) {
    actionError.value = "";
  }
  if (event) restoreFocusAfterToastClose(event);
}

function dismissActionErrorBanner() {
  const text = actionError.value;
  actionError.value = "";
  if (text) {
    errorToasts.value = errorToasts.value.filter((t) => t.text !== text);
  }
  nextTick(() => {
    focusToastFallback();
  });
}

function reportActionError(message) {
  const msg = String(message || "操作失败，请重试");
  actionError.value = msg;
  const id = `err_${Date.now()}_${Math.random().toString(36).slice(2, 7)}`;
  errorToasts.value = [
    { id, text: msg },
    ...errorToasts.value.filter((t) => t.text !== msg),
  ].slice(0, 3);
}

function pushDismissUndoToast(commentIds, labelCount, batchKey = "", graceEndsAt = null) {
  const ids = commentIds.map(String);
  if (!ids.length) return;
  const count = labelCount || ids.length;
  const parsedEnd = graceEndsAt ? Date.parse(graceEndsAt) : NaN;
  const id = `dundo_${Date.now()}_${Math.random().toString(36).slice(2, 7)}`;
  dismissUndoToasts.value.unshift({
    id,
    batchKey: batchKey ? String(batchKey) : "",
    commentIds: ids,
    count,
    expiresAt: Number.isFinite(parsedEnd) ? parsedEnd : Date.now() + 10000,
  });
  nowMs.value = Date.now();
  livePoliteAnnouncement.value = `已忽略 ${count} 条记录，10 秒内可撤销`;
}

function closeDismissUndoToast(id, event) {
  dismissUndoToasts.value = dismissUndoToasts.value.filter((t) => t.id !== id);
  if (event) restoreFocusAfterToastClose(event);
}

function closeBatchToast(batchKey, event) {
  closedBatchKeys.add(String(batchKey));
  if (event) restoreFocusAfterToastClose(event);
}

async function load(targetSession = session, quiet = false, notifyOnPollChange = false) {
  if (!targetSession) return;
  targetSession.loadController?.abort();
  const loadController = new AbortController();
  targetSession.loadController = loadController;
  const seq = ++loadSeq;
  const prevTotal = data.value ? totalPendingCount.value : null;
  const hasPendingViewSwitch =
    (requestedTab.value !== "auto" &&
      Boolean(loadedQueue.value) &&
      loadedQueue.value !== requestedTab.value) ||
    (requestedTab.value === "history" && loadedHistoryFilter.value !== historyFilter.value);
  const effectiveQuiet = quiet && !hasPendingViewSwitch;

  if (!effectiveQuiet) {
    loading.value = true;
    loadError.value = "";
  }

  try {
    const res = await fetchVideoCommentWatch(
      targetSession.videoId,
      {
        tab: requestedTab.value,
        page: page.value,
        hidePlayerReplied: hidePlayerReplied.value,
        historyFilter: historyFilter.value,
      },
      {
        signal: loadController.signal,
        authUserId: targetSession.actor,
      }
    );
    if (session !== targetSession || seq !== loadSeq) return;
    const payload = res?.data || null;
    if (payload && (!payload.items || payload.items.length === 0) && page.value > 1) {
      page.value = Math.max(1, page.value - 1);
      return load(targetSession, quiet, notifyOnPollChange);
    }
    const prevFocusedBatchKey =
      typeof document !== "undefined" &&
      toastStackCompRef.value?.containsElement?.(document.activeElement)
        ? document.activeElement?.closest?.("[data-wb-batch-id]")?.getAttribute?.("data-wb-batch-id") || ""
        : "";
    data.value = payload;
    nowMs.value = Date.now();
    if (payload) {
      const resolved =
        payload.activeTab ||
        (requestedTab.value !== "auto" ? requestedTab.value : resolveSmartTab(payload.counts));
      activeQueue.value = resolved;
      loadedQueue.value = resolved;
      loadedHistoryFilter.value = historyFilter.value;
      if (requestedTab.value === "auto") {
        requestedTab.value = resolved;
      }
      // Remove any selected IDs that became playerReplied or left current page
      const activePageIds = new Set(
        (payload.items || [])
          .filter((it) => !it.playerReplied)
          .map((it) => String(it.commentId))
      );
      for (const id of Array.from(selectedManualIds)) {
        if (!activePageIds.has(id)) selectedManualIds.delete(id);
      }
      for (const id of Array.from(selectedDraftIds)) {
        if (!activePageIds.has(id)) selectedDraftIds.delete(id);
      }
      const activeBatchKeys = new Set(
        (Array.isArray(payload.activeBatches) ? payload.activeBatches : []).map((b, idx) =>
          String(b.batchKey || `batch-${idx}`)
        )
      );
      for (const k of Array.from(closedBatchKeys)) {
        if (!activeBatchKeys.has(k)) closedBatchKeys.delete(k);
      }
      hadActiveServerBatches = liveBatches.value.length > 0;
      if (
        prevFocusedBatchKey &&
        !liveBatches.value.some((b) => String(b.batchKey) === prevFocusedBatchKey)
      ) {
        restoreFocusAfterToastClose(undefined, true);
      }
      if (selectedDraftCount.value === 0 || hasInvalidSelectedDraft.value || !canSendReply.value) {
        const hadFocusInsideBatch =
          batchConfirmOpen.value &&
          typeof document !== "undefined" &&
          batchConfirmWrapRef.value &&
          batchConfirmWrapRef.value.contains?.(document.activeElement);
        batchConfirmOpen.value = false;
        if (hadFocusInsideBatch) {
          nextTick(() => {
            focusToastFallback();
          });
        }
      }
      if (notifyOnPollChange && prevTotal !== null && totalPendingCount.value !== prevTotal) {
        emitWatchUpdate();
      }
    }
    loadError.value = "";
    consecutivePollFailures = 0;
    pollStoppedForAuth = false;
    pollSkipRemaining = 0;
  } catch (failure) {
    if (isAbortError(failure) || session !== targetSession || seq !== loadSeq) return;
    if (!effectiveQuiet) {
      loadError.value = extractRequestError(failure, "加载失败，请重试");
    } else {
      const status = Number(failure?.response?.status ?? failure?.status);
      if (status === 403 || status === 404) {
        pollStoppedForAuth = true;
        loadError.value = extractRequestError(failure, "同步失败，请刷新重试");
      } else {
        consecutivePollFailures += 1;
        pollSkipRemaining = Math.min(4, consecutivePollFailures);
        if (consecutivePollFailures >= 2) {
          reportActionError(extractRequestError(failure, "自动同步异常，稍后将重试"));
        }
      }
    }
  } finally {
    if (session === targetSession && seq === loadSeq) {
      loading.value = false;
    }
  }
}

function switchQueueTab(tabId) {
  if (saving.value || undoingKeys.size > 0) return;
  if (!QUEUE_TABS.some((q) => q.id === tabId)) return;
  if (tabId === activeQueue.value && requestedTab.value === tabId && !loadError.value) {
    return;
  }
  requestedTab.value = tabId;
  activeQueue.value = tabId;
  page.value = 1;
  consecutivePollFailures = 0;
  pollStoppedForAuth = false;
  pollSkipRemaining = 0;
  clearPageSelections();
  load(session);
}

function onQueueKeydown(event, index) {
  let nextIdx = null;
  if (event.key === "ArrowRight") {
    nextIdx = (index + 1) % QUEUE_TABS.length;
  } else if (event.key === "ArrowLeft") {
    nextIdx = (index - 1 + QUEUE_TABS.length) % QUEUE_TABS.length;
  } else if (event.key === "Home") {
    nextIdx = 0;
  } else if (event.key === "End") {
    nextIdx = QUEUE_TABS.length - 1;
  }
  if (nextIdx === null) return;
  event.preventDefault();
  const nextTab = QUEUE_TABS[nextIdx];
  const btnEl = queueBtnRefs.value[nextIdx];
  if (btnEl && typeof btnEl.focus === "function") {
    btnEl.focus();
  }
  switchQueueTab(nextTab.id);
}

async function toggleHidePlayerReplied() {
  if (loading.value || saving.value || undoingKeys.size > 0) return;
  const triggerEl = typeof document !== "undefined" ? document.activeElement : null;
  const prevHide = hidePlayerReplied.value;
  const prevPage = page.value;
  const targetSession = session;
  hidePlayerReplied.value = !prevHide;
  page.value = 1;
  clearPageSelections();
  await load(targetSession);
  if (loadError.value && session === targetSession) {
    hidePlayerReplied.value = prevHide;
    page.value = prevPage;
  }
  if (session === targetSession && typeof document !== "undefined" && document.activeElement === document.body) {
    nextTick(() => {
      if (triggerEl && !triggerEl.disabled && document.contains?.(triggerEl)) {
        triggerEl.focus?.();
      } else {
        const idx = QUEUE_TABS.findIndex((q) => q.id === activeQueue.value);
        (idx >= 0 ? queueBtnRefs.value[idx] : queueBtnRefs.value[0])?.focus?.();
      }
    });
  }
}

function selectHistoryFilter(filterId) {
  if (saving.value || undoingKeys.size > 0) return;
  if (historyFilter.value === filterId && !loadError.value) return;
  historyFilter.value = filterId;
  page.value = 1;
  load(session);
}

async function changePage(delta) {
  const next = page.value + delta;
  if (next < 1 || (delta > 0 && !data.value?.hasMore) || loading.value || saving.value) return;
  const prevPage = page.value;
  page.value = next;
  clearPageSelections();
  await load(session);
  if (loadError.value && session) {
    page.value = prevPage;
  }
}

function onTextEdit(commentId, value) {
  edits[String(commentId)] = value;
}

function onDraftInput(item, value) {
  const id = String(item.commentId);
  edits[id] = value;
  if (!item.playerReplied && !uncheckOverrideIds.has(id)) {
    selectedDraftIds.add(id);
  }
}

function onDraftCheckboxChange(item, checked) {
  const id = String(item.commentId);
  if (item.playerReplied) return;
  if (checked) {
    selectedDraftIds.add(id);
    uncheckOverrideIds.delete(id);
  } else {
    selectedDraftIds.delete(id);
    if (isDraftEdited(item)) {
      uncheckOverrideIds.add(id);
    }
  }
  if (selectedDraftIds.size === 0) {
    batchConfirmOpen.value = false;
  }
}

function toggleSelectAllDrafts(checked) {
  uncheckOverrideIds.clear();
  selectedDraftIds.clear();
  if (checked) {
    for (const it of selectableDraftItems.value) {
      selectedDraftIds.add(String(it.commentId));
    }
  } else {
    batchConfirmOpen.value = false;
  }
}

function onManualCheckboxChange(item, checked) {
  const id = String(item.commentId);
  if (item.playerReplied) return;
  if (checked) selectedManualIds.add(id);
  else selectedManualIds.delete(id);
}

function toggleSelectAllManual(checked) {
  selectedManualIds.clear();
  if (checked) {
    for (const it of selectableManualItems.value) {
      selectedManualIds.add(String(it.commentId));
    }
  }
}

function goBackToWatchCenter() {
  router?.push({ path: "/platform/comment", query: { tab: "watch" } });
}

function goBackToCommentPortal() {
  router?.push("/platform/comment");
}

async function enableOrResumeWatch() {
  if (!session || saving.value || undoingKeys.size > 0) return;
  const current = session;
  saving.value = true;
  actionError.value = "";
  try {
    await setVideoCommentWatchEnabled(current.videoId, true, {
      signal: current.controller.signal,
      authUserId: current.actor,
    });
    if (session !== current) return;
    pushReceiptToast("已开启 72 小时评论值守");
    clearErrorToasts();
    emitWatchUpdate();
    await load(current);
  } catch (failure) {
    if (!isAbortError(failure) && session === current) {
      reportActionError(extractRequestError(failure, "开启值守失败，请重试"));
      emitWatchUpdate();
      await load(current, true);
    }
  } finally {
    if (session === current) {
      saving.value = false;
      if (typeof document !== "undefined" && document.activeElement === document.body) {
        nextTick(() => {
          const topBtns = topActionsRef.value?.querySelectorAll?.("button:not([disabled])");
          const fallbackBtn =
            topBtns && topBtns.length > 0 ? topBtns[topBtns.length - 1] : queueBtnRefs.value[0];
          fallbackBtn?.focus?.();
        });
      }
    }
  }
}

async function openClearChatModal(event) {
  if (counts.value.chat === 0 || saving.value || undoingKeys.size > 0) return;
  clearChatTriggerEl = event?.currentTarget || (typeof document !== "undefined" ? document.activeElement : null);
  clearChatError.value = "";
  clearChatModalOpen.value = true;
  await nextTick();
  modalsRef.value?.focusClearChatCancel?.();
}

function closeClearChatModal() {
  if (saving.value) return;
  clearChatModalOpen.value = false;
  clearChatError.value = "";
  const target = clearChatTriggerEl;
  clearChatTriggerEl = null;
  nextTick(() => {
    focusIfUsable(target, activeQueueTabFallback);
  });
}

async function confirmClearChat() {
  if (!session || saving.value || undoingKeys.size > 0) return;
  const current = session;
  saving.value = true;
  clearChatError.value = "";
  actionError.value = "";
  let clearFailed = false;
  let clearSucceeded = false;
  try {
    const res = await batchDismissCommentWatch(
      current.videoId,
      { dismissChatAll: true },
      {
        signal: current.controller.signal,
        authUserId: current.actor,
      }
    );
    if (session !== current) return;
    const dismissedIds = Array.isArray(res?.data?.dismissedIds)
      ? res.data.dismissedIds.map(String)
      : [];
    const count = Number(res?.data?.dismissedCount) || dismissedIds.length;
    selectedManualIds.clear();
    clearChatModalOpen.value = false;
    clearChatTriggerEl = null;
    clearErrorToasts();
    clearSucceeded = true;
    if (dismissedIds.length > 0) {
      const batchKey = res?.data?.batchKey || res?.data?.graceEndsAt || "";
      const graceEndsAt = res?.data?.graceEndsAt || null;
      pushDismissUndoToast(dismissedIds, count, batchKey, graceEndsAt);
    }
    emitWatchUpdate();
    await load(current);
  } catch (failure) {
    if (!isAbortError(failure) && session === current) {
      clearFailed = true;
      const msg = extractRequestError(failure, "清理闲聊失败，请重试");
      clearChatError.value = msg;
      emitWatchUpdate();
      await load(current, true);
    }
  } finally {
    if (session === current) {
      saving.value = false;
      if (clearSucceeded) {
        nextTick(() => {
          focusIfUsable(queueBtnRefs.value[1], activeQueueTabFallback);
        });
      } else if (
        clearFailed &&
        clearChatModalOpen.value &&
        typeof document !== "undefined" &&
        document.activeElement === document.body
      ) {
        nextTick(() => {
          modalsRef.value?.focusClearChatCancel?.();
        });
      }
    }
  }
}

async function openStopWatchModal(event) {
  if (saving.value || undoingKeys.size > 0) return;
  stopModalTriggerEl = event?.currentTarget || (typeof document !== "undefined" ? document.activeElement : null);
  stopWatchError.value = "";
  stopModalOpen.value = true;
  await nextTick();
  modalsRef.value?.focusStopCancel?.();
}

function closeStopWatchModal() {
  if (saving.value) return;
  stopModalOpen.value = false;
  stopWatchError.value = "";
  const target = stopModalTriggerEl;
  stopModalTriggerEl = null;
  nextTick(() => {
    focusIfUsable(target, activeQueueTabFallback);
  });
}

async function openRetractModal(item, event) {
  if (!session || saving.value || undoingKeys.size > 0 || item?.state !== "SENT" || !item.replyId) return;
  retractModalTriggerEl = event?.currentTarget || (typeof document !== "undefined" ? document.activeElement : null);
  retractTarget.value = item;
  retractError.value = "";
  retractModalOpen.value = true;
  await nextTick();
  modalsRef.value?.focusRetractCancel?.();
}

function closeRetractModal() {
  if (saving.value) return;
  retractModalOpen.value = false;
  retractError.value = "";
  retractTarget.value = null;
  const target = retractModalTriggerEl;
  retractModalTriggerEl = null;
  nextTick(() => focusIfUsable(target, activeQueueTabFallback));
}

async function confirmRetractReply() {
  if (!session || saving.value || undoingKeys.size > 0 || !retractTarget.value) return;
  const current = session;
  const item = retractTarget.value;
  saving.value = true;
  retractError.value = "";
  let succeeded = false;
  try {
    await retractCommentWatchItem(current.videoId, item.commentId, {
      signal: current.controller.signal,
      authUserId: current.actor,
    });
    if (session !== current) return;
    retractModalOpen.value = false;
    retractTarget.value = null;
    retractModalTriggerEl = null;
    clearDeliveryReceipt(item.commentId);
    const historyItem = items.value.find((row) => String(row.commentId) === String(item.commentId));
    if (historyItem?.state === "SENT") historyItem.state = "RETRACTED";
    pushReceiptToast("已撤回回复，观众原评论已保留");
    emitWatchUpdate();
    await load(current);
    succeeded = true;
  } catch (failure) {
    if (!isAbortError(failure) && session === current) {
      retractError.value = extractRequestError(failure, "撤回失败，请重试");
      emitWatchUpdate();
    }
  } finally {
    if (session === current) {
      saving.value = false;
      if (succeeded) nextTick(() => focusIfUsable(null, activeQueueTabFallback));
      else if (retractModalOpen.value && typeof document !== "undefined" && document.activeElement === document.body) {
        nextTick(() => modalsRef.value?.focusRetractCancel?.());
      }
    }
  }
}

async function confirmStopWatch() {
  if (!session || saving.value || undoingKeys.size > 0) return;
  const current = session;
  saving.value = true;
  stopWatchError.value = "";
  actionError.value = "";
  let stopFailed = false;
  let stopSucceeded = false;
  try {
    const res = await stopVideoCommentWatch(current.videoId, {
      signal: current.controller.signal,
      authUserId: current.actor,
    });
    if (session !== current) return;
    stopModalOpen.value = false;
    stopModalTriggerEl = null;
    if (data.value) {
      data.value = {
        ...data.value,
        state: res?.data?.state || "PAUSED",
      };
    }
    clearErrorToasts();
    stopSucceeded = true;
    pushReceiptToast("已停止后续新评论巡检，当前已抓取待办仍可继续处理");
    emitWatchUpdate();
    await load(current);
  } catch (failure) {
    if (!isAbortError(failure) && session === current) {
      stopFailed = true;
      const msg = extractRequestError(failure, "停止值守失败，请重试");
      stopWatchError.value = msg;
      emitWatchUpdate();
      await load(current, true);
    }
  } finally {
    if (session === current) {
      saving.value = false;
      if (stopSucceeded) {
        nextTick(() => {
          const topBtns = topActionsRef.value?.querySelectorAll?.("button:not([disabled])");
          const fallbackBtn =
            topBtns && topBtns.length > 0 ? topBtns[topBtns.length - 1] : activeQueueTabFallback();
          fallbackBtn?.focus?.();
        });
      } else if (
        stopFailed &&
        stopModalOpen.value &&
        typeof document !== "undefined" &&
        document.activeElement === document.body
      ) {
        nextTick(() => {
          modalsRef.value?.focusStopCancel?.();
        });
      }
    }
  }
}

async function sendSingleItem(item) {
  if (!session || saving.value || undoingKeys.size > 0 || item.playerReplied) return;
  const text = replyFor(item).trim();
  if (!text || text.length > 500) return;
  const current = session;
  const cid = String(item.commentId);
  saving.value = true;
  actionError.value = "";
  let shouldRestoreFocus = false;
  try {
    await approveCommentWatchItem(current.videoId, cid, text, {
      signal: current.controller.signal,
      authUserId: current.actor,
    });
    if (session !== current) return;
    delete edits[cid];
    selectedManualIds.delete(cid);
    selectedDraftIds.delete(cid);
    uncheckOverrideIds.delete(cid);
    trackDelivery(item);
    pendingDeliveryPollUntil = Date.now() + 90000;
    emitWatchUpdate();
    await load(current);
    clearErrorToasts();
    shouldRestoreFocus = true;
  } catch (failure) {
    if (!isAbortError(failure) && session === current) {
      reportActionError(extractRequestError(failure, "发送失败，请重试"));
      emitWatchUpdate();
      await load(current, true);
    }
  } finally {
    if (session === current) {
      saving.value = false;
      if (shouldRestoreFocus) {
        nextTick(() => {
          if (typeof document !== "undefined" && document.activeElement === document.body) {
            focusIfUsable(activeQueueTabFallback());
          }
        });
      }
    }
  }
}

async function retryFailedItem(item) {
  if (!session || saving.value || undoingKeys.size > 0 || item.playerReplied) return;
  const text = replyFor(item).trim();
  if (!text || text.length > 500) return;
  const current = session;
  const cid = String(item.commentId);
  saving.value = true;
  actionError.value = "";
  let shouldRestoreFocus = false;
  try {
    await retryCommentWatchItem(current.videoId, cid, text, {
      signal: current.controller.signal,
      authUserId: current.actor,
    });
    if (session !== current) return;
    delete edits[cid];
    trackDelivery(item);
    pendingDeliveryPollUntil = Date.now() + 90000;
    emitWatchUpdate();
    await load(current);
    clearErrorToasts();
    shouldRestoreFocus = true;
  } catch (failure) {
    if (!isAbortError(failure) && session === current) {
      reportActionError(extractRequestError(failure, "重新发送失败，请重试"));
      emitWatchUpdate();
      await load(current, true);
    }
  } finally {
    if (session === current) {
      saving.value = false;
      if (shouldRestoreFocus) {
        nextTick(() => {
          if (typeof document !== "undefined" && document.activeElement === document.body) {
            focusIfUsable(activeQueueTabFallback());
          }
        });
      }
    }
  }
}

async function dismissSingleItem(item) {
  if (!session || saving.value || undoingKeys.size > 0) return;
  const current = session;
  const cid = String(item.commentId);
  saving.value = true;
  actionError.value = "";
  let shouldRestoreFocus = false;
  try {
    const res = await batchDismissCommentWatch(current.videoId, [cid], {
      signal: current.controller.signal,
      authUserId: current.actor,
    });
    if (session !== current) return;
    selectedManualIds.delete(cid);
    selectedDraftIds.delete(cid);
    const dismissedIds = Array.isArray(res?.data?.dismissedIds) && res.data.dismissedIds.length
      ? res.data.dismissedIds.map(String)
      : [cid];
    const batchKey = res?.data?.batchKey || res?.data?.graceEndsAt || "";
    const graceEndsAt = res?.data?.graceEndsAt || null;
    pushDismissUndoToast(dismissedIds, Number(res?.data?.dismissedCount) || dismissedIds.length, batchKey, graceEndsAt);
    emitWatchUpdate();
    await load(current);
    clearErrorToasts();
    shouldRestoreFocus = true;
  } catch (failure) {
    if (!isAbortError(failure) && session === current) {
      reportActionError(extractRequestError(failure, "忽略失败，请重试"));
      emitWatchUpdate();
      await load(current, true);
    }
  } finally {
    if (session === current) {
      saving.value = false;
      if (shouldRestoreFocus) {
        nextTick(() => {
          if (typeof document !== "undefined" && document.activeElement === document.body) {
            focusIfUsable(activeQueueTabFallback());
          }
        });
      }
    }
  }
}

async function archivePlayerRepliedItem(item) {
  if (!session || saving.value || undoingKeys.size > 0) return;
  const current = session;
  const cid = String(item.commentId);
  saving.value = true;
  actionError.value = "";
  let shouldRestoreFocus = false;
  try {
    await archiveWatchItem(current.videoId, cid, {
      signal: current.controller.signal,
      authUserId: current.actor,
    });
    if (session !== current) return;
    delete edits[cid];
    selectedManualIds.delete(cid);
    selectedDraftIds.delete(cid);
    uncheckOverrideIds.delete(cid);
    pushReceiptToast("已移入已处理（播放页已回）");
    emitWatchUpdate();
    await load(current);
    clearErrorToasts();
    shouldRestoreFocus = true;
  } catch (failure) {
    if (!isAbortError(failure) && session === current) {
      reportActionError(extractRequestError(failure, "归档失败，请重试"));
      emitWatchUpdate();
      await load(current, true);
    }
  } finally {
    if (session === current) {
      saving.value = false;
      if (shouldRestoreFocus) {
        nextTick(() => {
          if (typeof document !== "undefined" && document.activeElement === document.body) {
            focusIfUsable(activeQueueTabFallback());
          }
        });
      }
    }
  }
}

async function batchDismissSelected(mode) {
  if (!session || saving.value || undoingKeys.size > 0) return;
  const ids =
    mode === "manual"
      ? selectableManualItems.value
          .filter((it) => selectedManualIds.has(String(it.commentId)))
          .map((it) => String(it.commentId))
      : selectedDraftRows.value.map((it) => String(it.commentId));
  if (!ids.length) return;

  const current = session;
  saving.value = true;
  actionError.value = "";
  batchConfirmOpen.value = false;
  let shouldRestoreFocus = false;
  try {
    const res = await batchDismissCommentWatch(current.videoId, ids, {
      signal: current.controller.signal,
      authUserId: current.actor,
    });
    if (session !== current) return;
    const dismissedIds = Array.isArray(res?.data?.dismissedIds)
      ? res.data.dismissedIds.map(String)
      : ids;
    const count = Number(res?.data?.dismissedCount) || dismissedIds.length;
    if (mode === "manual") selectedManualIds.clear();
    else {
      selectedDraftIds.clear();
      uncheckOverrideIds.clear();
    }
    clearErrorToasts();
    if (dismissedIds.length > 0) {
      const batchKey = res?.data?.batchKey || res?.data?.graceEndsAt || "";
      const graceEndsAt = res?.data?.graceEndsAt || null;
      pushDismissUndoToast(dismissedIds, count, batchKey, graceEndsAt);
    }
    emitWatchUpdate();
    await load(current);
    shouldRestoreFocus = true;
  } catch (failure) {
    if (!isAbortError(failure) && session === current) {
      reportActionError(extractRequestError(failure, "批量忽略失败，请重试"));
      emitWatchUpdate();
      await load(current, true);
    }
  } finally {
    if (session === current) {
      saving.value = false;
      if (shouldRestoreFocus) {
        nextTick(() => {
          if (typeof document !== "undefined" && (!document.activeElement || document.activeElement === document.body)) {
            focusToastFallback();
          }
        });
      }
    }
  }
}

function toggleBatchConfirmPopover() {
  if (
    selectedDraftCount.value === 0 ||
    saving.value ||
    undoingKeys.size > 0 ||
    !canSendReply.value ||
    hasInvalidSelectedDraft.value
  ) {
    return;
  }
  batchConfirmOpen.value = !batchConfirmOpen.value;
  if (batchConfirmOpen.value) {
    nextTick(() => {
      batchConfirmCancelBtnRef.value?.focus?.();
    });
  }
}

function closeBatchConfirmPopover({ restoreFocus = false } = {}) {
  if (!batchConfirmOpen.value) return;
  batchConfirmOpen.value = false;
  if (restoreFocus) {
    nextTick(() => {
      batchConfirmTriggerRef.value?.focus?.();
    });
  }
}

async function confirmBatchApprove() {
  if (!session || saving.value || undoingKeys.size > 0 || selectedDraftCount.value === 0 || !canSendReply.value) return;
  const payloadItems = selectedDraftRows.value.map((it) => ({
    commentId: String(it.commentId),
    text: replyFor(it).trim(),
  }));
  if (payloadItems.some((p) => !p.text || p.text.length > 500)) return;

  const current = session;
  batchConfirmOpen.value = false;
  saving.value = true;
  actionError.value = "";
  let shouldRestoreFocus = false;
  try {
    const res = await batchApproveCommentWatch(current.videoId, payloadItems, {
      signal: current.controller.signal,
      authUserId: current.actor,
    });
    if (session !== current) return;
    clearErrorToasts();
    const result = res?.data || {};
    for (const p of payloadItems) {
      delete edits[p.commentId];
      selectedDraftIds.delete(p.commentId);
      uncheckOverrideIds.delete(p.commentId);
    }
    const skipped = Array.isArray(result.skippedItems) ? result.skippedItems : [];
    if (skipped.length > 0) {
      pushReceiptToast(
        `已排队 ${Number(result.queuedCount) || 0} 条，跳过 ${skipped.length} 条${formatSkipSummary(skipped)}`
      );
    } else if (Number(result.queuedCount) > 0) {
      livePoliteAnnouncement.value = `已排队 ${Number(result.queuedCount)} 条回复，10 秒内可撤销`;
    }
    if (
      Number(result.queuedCount) > 0 &&
      result.graceEndsAt &&
      Array.isArray(result.queuedIds) &&
      result.queuedIds.length > 0 &&
      data.value
    ) {
      const batchKey = String(result.graceEndsAt);
      const existing = Array.isArray(data.value.activeBatches) ? data.value.activeBatches : [];
      if (!existing.some((b) => String(b.batchKey) === batchKey)) {
        data.value = {
          ...data.value,
          activeBatches: [
            ...existing,
            {
              batchKey,
              graceEndsAt: result.graceEndsAt,
              commentIds: result.queuedIds.map(String),
              count: Number(result.queuedCount),
            },
          ],
        };
        nowMs.value = Date.now();
        hadActiveServerBatches = liveBatches.value.length > 0;
      }
    }
    if (Number(result.queuedCount) > 0) {
      pendingDeliveryPollUntil = Date.now() + 90000;
    }
    emitWatchUpdate();
    await load(current);
    shouldRestoreFocus = true;
  } catch (failure) {
    if (!isAbortError(failure) && session === current) {
      reportActionError(extractRequestError(failure, "批量发送失败，请重试"));
      emitWatchUpdate();
      await load(current, true);
      shouldRestoreFocus = true;
    }
  } finally {
    if (session === current) {
      saving.value = false;
      if (shouldRestoreFocus) {
        nextTick(() => {
          if (typeof document !== "undefined" && (!document.activeElement || document.activeElement === document.body)) {
            focusToastFallback();
          }
        });
      }
    }
  }
}

async function undoApproveBatch(batch) {
  if (!session || !batch || saving.value || undoingKeys.has(batch.batchKey)) return;
  const current = session;
  undoingKeys.add(batch.batchKey);
  actionError.value = "";
  let shouldRestoreFocus = false;
  try {
    const res = await batchUndoCommentWatch(
      current.videoId,
      {
        commentIds: batch.commentIds,
        opType: "approve",
        batchKey: batch.batchKey,
      },
      {
        signal: current.controller.signal,
        authUserId: current.actor,
      }
    );
    if (session !== current) return;
    clearErrorToasts();
    closedBatchKeys.delete(batch.batchKey);
    const reverted = Number(res?.data?.revertedCount) || 0;
    const alreadySent = Number(res?.data?.alreadySentCount) || 0;
    const skippedUndo = Number(res?.data?.skippedCount) || 0;
    if (alreadySent > 0 || skippedUndo > 0) {
      const extras = [];
      if (alreadySent > 0) extras.push(`${alreadySent} 条已发出`);
      if (skippedUndo > 0) extras.push(`${skippedUndo} 条已进入发送重试或无法撤销`);
      pushReceiptToast(`已撤销发送 ${reverted} 条，另有 ${extras.join("、")}`);
    } else if (reverted === 0) {
      pushReceiptToast("该批次已无可撤销的记录");
    } else {
      pushReceiptToast(`已撤销发送 ${reverted} 条回复，修改内容已保留`);
    }
    emitWatchUpdate();
    await load(current);
    shouldRestoreFocus = true;
  } catch (failure) {
    if (!isAbortError(failure) && session === current) {
      reportActionError(extractRequestError(failure, "撤销发送失败，请重试"));
      emitWatchUpdate();
      await load(current, true);
    }
  } finally {
    if (session === current) {
      undoingKeys.delete(batch.batchKey);
      if (shouldRestoreFocus) {
        nextTick(() => {
          if (typeof document !== "undefined" && (!document.activeElement || document.activeElement === document.body)) {
            focusToastFallback();
          }
        });
      }
    }
  }
}

async function undoDismissToast(toast) {
  if (!session || !toast || saving.value || undoingKeys.has(toast.id)) return;
  const current = session;
  undoingKeys.add(toast.id);
  actionError.value = "";
  let shouldRestoreFocus = false;
  try {
    const res = await batchUndoCommentWatch(
      current.videoId,
      {
        commentIds: toast.commentIds,
        opType: "dismiss",
        batchKey: toast.batchKey,
      },
      {
        signal: current.controller.signal,
        authUserId: current.actor,
      }
    );
    if (session !== current) return;
    clearErrorToasts();
    closeDismissUndoToast(toast.id);
    const reverted = Number(res?.data?.revertedCount) || 0;
    const skipped = Number(res?.data?.skippedCount) || 0;
    if (skipped > 0) {
      pushReceiptToast(
        reverted > 0
          ? `已撤销忽略，${reverted} 条已还原，另有 ${skipped} 条已删除或状态已变更`
          : `未能还原：${skipped} 条原评论已删除或状态已变更`
      );
    } else if (reverted === 0) {
      pushReceiptToast("该批忽略记录已无可还原的条目");
    } else {
      pushReceiptToast(`已撤销忽略，${reverted} 条记录已还原到原队列`);
    }
    emitWatchUpdate();
    await load(current);
    shouldRestoreFocus = true;
  } catch (failure) {
    if (!isAbortError(failure) && session === current) {
      reportActionError(extractRequestError(failure, "撤销忽略失败，请重试"));
      emitWatchUpdate();
      await load(current, true);
    }
  } finally {
    if (session === current) {
      undoingKeys.delete(toast.id);
      if (shouldRestoreFocus) {
        nextTick(() => {
          if (typeof document !== "undefined" && (!document.activeElement || document.activeElement === document.body)) {
            focusToastFallback();
          }
        });
      }
    }
  }
}

let selfEmittingWatchUpdate = false;
function emitWatchUpdate() {
  selfEmittingWatchUpdate = true;
  try {
    notifyCommentWatchUpdated();
  } finally {
    selfEmittingWatchUpdate = false;
  }
}

function handleDocumentPointerDown(event) {
  if (
    batchConfirmOpen.value &&
    batchConfirmWrapRef.value &&
    !batchConfirmWrapRef.value.contains(event.target)
  ) {
    batchConfirmOpen.value = false;
  }
}

function handleDocumentFocusIn(event) {
  if (
    batchConfirmOpen.value &&
    !saving.value &&
    batchConfirmWrapRef.value &&
    !batchConfirmWrapRef.value.contains(event.target)
  ) {
    batchConfirmOpen.value = false;
  }
}

const hasVisibleToasts = computed(
  () =>
    visibleBatchToasts.value.length > 0 ||
    liveDismissUndoToasts.value.length > 0 ||
    errorToasts.value.length > 0 ||
    receiptToasts.value.length > 0
);

function openFineTuneDrawer(event) {
  if (!session || saving.value || undoingKeys.size > 0) return;
  tuningDrawerRef.value?.open?.(event);
}

function goAccountSettings() {
  router?.push({ path: "/platform/comment-watch/settings", query: { from: "watch" } });
}

function onDrawerSaved() {
  pushReceiptToast("单视频微调已保存，仅对保存后新巡检评论生效");
  selfEmittingWatchUpdate = true;
  try {
    notifyCommentWatchUpdated("videoConfig");
  } finally {
    selfEmittingWatchUpdate = false;
  }
}

function handleDocumentKeydown(event) {
  if (event.defaultPrevented || isImeComposing(event)) return;
  if (drawerOpen.value && tuningDrawerRef.value?.handleKeydown?.(event)) {
    return;
  }
  if (event.key === "Tab") {
    if (clearChatModalOpen.value) {
      trapDialogTabKey(modalsRef.value?.clearChatCardRef, event);
    } else if (stopModalOpen.value) {
      trapDialogTabKey(modalsRef.value?.stopCardRef, event);
    } else if (retractModalOpen.value) {
      trapDialogTabKey(modalsRef.value?.retractCardRef, event);
    }
    return;
  }
  if (event.key === "Escape") {
    if (batchConfirmOpen.value) {
      event.preventDefault();
      closeBatchConfirmPopover({ restoreFocus: true });
    } else if (clearChatModalOpen.value && !saving.value) {
      event.preventDefault();
      closeClearChatModal();
    } else if (stopModalOpen.value && !saving.value) {
      event.preventDefault();
      closeStopWatchModal();
    } else if (retractModalOpen.value && !saving.value) {
      event.preventDefault();
      closeRetractModal();
    }
  }
}

function handleVisibilityChange() {
  if (typeof document !== "undefined" && !document.hidden && session) {
    if (!loading.value && !saving.value && undoingKeys.size === 0) {
      nowMs.value = Date.now();
      load(session, true, true);
    }
    if (drawerOpen.value) {
      tuningDrawerRef.value?.syncFromExternal?.("queue");
    }
  }
}

watch(
  [() => props.videoId, () => user.isLogin, () => user.user?.userId],
  ([videoId, loggedIn, actor]) => {
    clearReceiptToasts();
    livePoliteAnnouncement.value = "";
    if (!isValidWatchVideoId(videoId)) {
      session?.controller.abort();
      session?.loadController?.abort();
      session = null;
      data.value = null;
      clearChatModalOpen.value = false;
      clearChatError.value = "";
      clearChatTriggerEl = null;
      stopModalOpen.value = false;
      stopWatchError.value = "";
      stopModalTriggerEl = null;
      retractModalOpen.value = false;
      retractError.value = "";
      retractTarget.value = null;
      retractModalTriggerEl = null;
      drawerOpen.value = false;
      tuningDrawerRef.value?.resetForSwitch?.();
      router?.replace?.({ path: "/platform/comment", query: { tab: "watch" } })?.catch?.(() => {});
      return;
    }
    session?.controller.abort();
    session?.loadController?.abort();
    data.value = null;
    loading.value = false;
    saving.value = false;
    loadError.value = "";
    actionError.value = "";
    const initialTab = readRouteTab();
    requestedTab.value = initialTab;
    activeQueue.value = initialTab === "auto" ? "manual" : initialTab;
    loadedQueue.value = "";
    loadedHistoryFilter.value = "all";
    page.value = 1;
    hidePlayerReplied.value = false;
    historyFilter.value = "all";
    clearChatModalOpen.value = false;
    clearChatError.value = "";
    clearChatTriggerEl = null;
    stopModalOpen.value = false;
    stopWatchError.value = "";
    stopModalTriggerEl = null;
    retractModalOpen.value = false;
    retractError.value = "";
    retractTarget.value = null;
    retractModalTriggerEl = null;
    drawerOpen.value = false;
    tuningDrawerRef.value?.resetForSwitch?.();
    hadActiveServerBatches = false;
    pendingDeliveryPollUntil = 0;
    consecutivePollFailures = 0;
    pollStoppedForAuth = false;
    pollSkipRemaining = 0;
    clearPageSelections();
    expandedReplyIds.clear();
    closedBatchKeys.clear();
    undoingKeys.clear();
    dismissUndoToasts.value = [];
    clearErrorToasts();
    for (const k of Object.keys(edits)) delete edits[k];

    session = loggedIn
      ? {
          videoId: String(videoId),
          actor,
          controller: new AbortController(),
          loadController: null,
        }
      : null;
    load(session);
  },
  { immediate: true }
);

watch(
  () => clearChatModalOpen.value || stopModalOpen.value || retractModalOpen.value || drawerOpen.value,
  (open) => {
    syncBodyScrollLock(open);
  }
);

watch(
  () => router?.currentRoute?.value?.query?.tab,
  () => {
    if (!session) return;
    if (data.value && !data.value.available) return;
    const nextTab = readRouteTab();
    if (nextTab !== "auto" && (nextTab !== activeQueue.value || requestedTab.value !== nextTab)) {
      switchQueueTab(nextTab);
    }
  }
);

onMounted(() => {
  unsubscribeWatch = subscribeCommentWatchUpdates((topic) => {
    if (selfEmittingWatchUpdate) return;
    if (session && !loading.value && !saving.value && undoingKeys.size === 0) {
      load(session, true, false);
    }
    if (drawerOpen.value) {
      tuningDrawerRef.value?.syncFromExternal?.(
        typeof topic === "string" ? topic : topic?.topic || ""
      );
    }
  });
  if (typeof document !== "undefined") {
    document.addEventListener("pointerdown", handleDocumentPointerDown);
    document.addEventListener("mousedown", handleDocumentPointerDown);
    document.addEventListener("focusin", handleDocumentFocusIn);
    document.addEventListener("keydown", handleDocumentKeydown);
    document.addEventListener("visibilitychange", handleVisibilityChange);
  }
  tickTimer = setInterval(() => {
    const now = Date.now();
    const visible = typeof document === "undefined" || !document.hidden;
    if (visible && session) {
      for (const receipt of receiptToasts.value) {
        if (receipt.delivery) checkDelivery(session, receipt, now);
      }
    }
    const hasCountdowns =
      hadActiveServerBatches || liveBatches.value.length > 0 || dismissUndoToasts.value.length > 0;
    const activeBeforeTick = typeof document !== "undefined" ? document.activeElement : null;
    const focusedBatchKeyBeforeTick =
      activeBeforeTick && toastStackCompRef.value?.containsElement?.(activeBeforeTick)
        ? activeBeforeTick.closest?.("[data-wb-batch-id]")?.getAttribute?.("data-wb-batch-id") || ""
        : "";
    if (visible && (hasCountdowns || now - lastHourMinuteTick >= 60000)) {
      nowMs.value = now;
      lastHourMinuteTick = now;
    }
    let batchFocusRestored = false;
    if (
      focusedBatchKeyBeforeTick &&
      !liveBatches.value.some((b) => String(b.batchKey) === focusedBatchKeyBeforeTick)
    ) {
      batchFocusRestored = true;
      restoreFocusAfterToastClose(undefined, true);
    }
    const expiredDismiss = dismissUndoToasts.value.filter((t) => t.expiresAt <= now);
    if (expiredDismiss.length > 0) {
      const active = typeof document !== "undefined" ? document.activeElement : null;
      const hadFocusInExpired = Boolean(
        active &&
        expiredDismiss.some((t) => {
          const card = document.querySelector(`[data-wb-dismiss-id="${t.id}"]`);
          return card && (active === card || card.contains?.(active));
        })
      );
      dismissUndoToasts.value = dismissUndoToasts.value.filter((t) => t.expiresAt > now);
      if (hadFocusInExpired) {
        restoreFocusAfterToastClose(undefined, true);
      }
    }
    if (
      hadActiveServerBatches &&
      liveBatches.value.length === 0 &&
      session &&
      !saving.value &&
      !loading.value &&
      undoingKeys.size === 0
    ) {
      const active = typeof document !== "undefined" ? document.activeElement : null;
      const hadFocusInBatch = Boolean(
        !batchFocusRestored &&
        active &&
        toastStackCompRef.value?.containsElement?.(active) &&
        active.closest?.("[data-wb-batch-id]")
      );
      hadActiveServerBatches = false;
      if (hadFocusInBatch) {
        restoreFocusAfterToastClose(undefined, true);
      }
      emitWatchUpdate();
      load(session, true, true);
    }
  }, 1000);
  pollTimer = setInterval(() => {
    if (pollStoppedForAuth) return;
    if (pollSkipRemaining > 0) {
      pollSkipRemaining -= 1;
      return;
    }
    if (
      session &&
      !saving.value &&
      !loading.value &&
      undoingKeys.size === 0 &&
      (typeof document === "undefined" || !document.hidden) &&
      (data.value?.state === "ACTIVE" ||
        liveBatches.value.length > 0 ||
        items.value.some((it) => it.state === "APPROVED") ||
        Date.now() < pendingDeliveryPollUntil)
    ) {
      load(session, true, true);
    }
  }, 10000);
});

onBeforeUnmount(() => {
  loadSeq += 1;
  session?.controller.abort();
  session?.loadController?.abort();
  session = null;
  pendingDeliveryPollUntil = 0;
  queueBtnRefs.value = [];
  clearInterval(pollTimer);
  clearInterval(tickTimer);
  unsubscribeWatch?.();
  clearReceiptToasts();
  syncBodyScrollLock(false);
  if (typeof document !== "undefined") {
    document.removeEventListener("pointerdown", handleDocumentPointerDown);
    document.removeEventListener("mousedown", handleDocumentPointerDown);
    document.removeEventListener("focusin", handleDocumentFocusIn);
    document.removeEventListener("keydown", handleDocumentKeydown);
    document.removeEventListener("visibilitychange", handleVisibilityChange);
  }
});
</script>

<template>
  <section class="watch-workbench">
    <div class="wb-breadcrumb-bar">
      <div class="wb-title-wrap">
        <button
          type="button"
          class="btn btn-icon"
          aria-label="返回 AI 值守中心"
          title="返回 AI 值守中心"
          @click="goBackToWatchCenter"
        >
          <svg aria-hidden="true" viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2">
            <path d="M19 12H5m7-7-7 7 7 7" />
          </svg>
        </button>
        <h1 class="wb-video-title" :title="data?.videoTitle || undefined">
          {{ data?.videoTitle || "评论值守" }}
        </h1>
        <span v-if="data?.available" class="tag" :class="statusPill.cls">{{
          statusPill.text
        }}</span>
      </div>

      <div v-if="data?.available && data.published" ref="topActionsRef" class="wb-top-actions">
        <button
          type="button"
          class="btn btn-soft-brand btn-sm"
          :disabled="loading || saving || undoingKeys.size > 0"
          aria-haspopup="dialog"
          :aria-expanded="drawerOpen"
          aria-controls="fine-tune-drawer-panel"
          @click="openFineTuneDrawer($event)"
        >
          <svg
            aria-hidden="true"
            viewBox="0 0 24 24"
            width="13"
            height="13"
            fill="none"
            stroke="currentColor"
            stroke-width="2"
            stroke-linecap="round"
            stroke-linejoin="round"
          >
            <path d="M4 21v-7M4 10V3M12 21v-9M12 8V3M20 21v-5M20 12V3M1 14h6M9 8h6M17 16h6" />
          </svg>
          <span>微调</span>
        </button>
        <button
          v-if="data.state === 'ACTIVE'"
          type="button"
          class="btn btn-sm"
          :disabled="saving || loading || undoingKeys.size > 0"
          @click="openStopWatchModal($event)"
        >
          停止值守
        </button>
        <button
          v-else-if="data.state === 'PAUSED' || data.state === 'ENDED' || data.state === 'STOPPED'"
          type="button"
          class="btn btn-primary btn-sm"
          :disabled="saving || loading || undoingKeys.size > 0"
          @click="enableOrResumeWatch"
        >
          重新开启
        </button>
        <button
          v-else
          type="button"
          class="btn btn-primary btn-sm"
          :disabled="saving || loading || undoingKeys.size > 0"
          @click="enableOrResumeWatch"
        >
          开启值守
        </button>
      </div>
    </div>

    <div v-if="loadError" class="wb-error-banner" role="alert">
      <span>{{ loadError }}</span>
      <button type="button" class="btn btn-sm" :disabled="loading" @click="load(session)">重试</button>
    </div>

    <div v-if="actionError" class="wb-error-banner" role="alert">
      <span>{{ actionError }}</span>
      <button type="button" class="btn btn-sm" @click="dismissActionErrorBanner">关闭</button>
    </div>

    <div v-if="!user.isLogin" class="wb-loading-box wb-state-box" role="alert">
      <p class="wb-state-msg">当前未登录，请先登录后查看评论值守工作台。</p>
      <router-link to="/" class="btn btn-primary btn-sm wb-state-link">返回首页</router-link>
    </div>

    <div v-else-if="loading && !data" class="wb-loading-box" role="status">
      正在加载值守工作台…
    </div>

    <div v-else-if="data && !data.available" class="wb-unavailable-box wb-state-box">
      <p class="wb-state-msg">此站点尚未启用评论值守。</p>
      <button type="button" class="btn btn-sm" @click="goBackToCommentPortal">返回评论管理</button>
    </div>

    <div v-else-if="data?.available" class="wb-shell">
      <div class="wb-command-bar" role="toolbar" aria-label="评论值守队列与操作">
        <div class="wb-queue-group">
          <div class="queue-segmented" role="group" aria-label="评论处理队列">
            <button
              v-for="(q, idx) in QUEUE_TABS"
              :key="q.id"
              :ref="(el) => setQueueBtnRef(idx, el)"
              type="button"
              class="queue-btn"
              :aria-pressed="activeQueue === q.id"
              :disabled="saving || undoingKeys.size > 0"
              @click="switchQueueTab(q.id)"
              @keydown="onQueueKeydown($event, idx)"
            >
              <span class="q-dot" :class="q.dotClass" aria-hidden="true" />
              <span>{{ q.label }}</span>
              <span class="q-count" :class="q.dotClass">{{ counts[q.countKey] }}</span>
            </button>
          </div>
          <span v-if="activeQueue !== 'history' && counts.playerReplied > 0" class="tag tag-green wb-replied-pill">
            另有 {{ counts.playerReplied }} 条播放页已回
          </span>
        </div>

        <div v-if="activeQueue === 'failed'" class="wb-cmd-group">
          <span class="wb-failed-note">仅支持单条修改重发或忽略（不含批量发送）</span>
          <span role="separator" aria-orientation="vertical" class="wb-toolbar-sep" />
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-soft-brand': hidePlayerReplied }"
            :aria-pressed="hidePlayerReplied"
            :disabled="loading || saving || undoingKeys.size > 0"
            @click="toggleHidePlayerReplied"
          >
            {{ hidePlayerReplied ? "显示已回" : "隐藏已回" }}
          </button>
        </div>

        <div v-else-if="activeQueue === 'manual'" class="wb-cmd-group">
          <label class="cb-label">
            <input
              type="checkbox"
              class="cb-modern"
              :checked="isAllManualSelected"
              :indeterminate.prop="isManualIndeterminate"
              :disabled="selectableManualItems.length === 0 || saving || undoingKeys.size > 0"
              @change="toggleSelectAllManual($event.target.checked)"
            />
            <span>全选本页</span>
          </label>
          <button
            type="button"
            class="btn btn-sm"
            :disabled="selectedManualCount === 0 || saving || undoingKeys.size > 0"
            @click="batchDismissSelected('manual')"
          >
            忽略 ({{ selectedManualCount }})
          </button>
          <button
            type="button"
            class="btn btn-amber-outline btn-sm"
            :disabled="counts.chat === 0 || saving || undoingKeys.size > 0"
            @click="openClearChatModal($event)"
          >
            清闲聊 ({{ counts.chat }})
          </button>
          <span role="separator" aria-orientation="vertical" class="wb-toolbar-sep" />
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-soft-brand': hidePlayerReplied }"
            :aria-pressed="hidePlayerReplied"
            :disabled="loading || saving || undoingKeys.size > 0"
            @click="toggleHidePlayerReplied"
          >
            {{ hidePlayerReplied ? "显示已回" : "隐藏已回" }}
          </button>
        </div>

        <div v-else-if="activeQueue === 'draft'" class="wb-cmd-group">
          <label class="cb-label">
            <input
              type="checkbox"
              class="cb-modern"
              :checked="isAllDraftsSelected"
              :indeterminate.prop="isDraftIndeterminate"
              :disabled="selectableDraftItems.length === 0 || saving || undoingKeys.size > 0"
              @change="toggleSelectAllDrafts($event.target.checked)"
            />
            <span>全选本页</span>
          </label>
          <span class="tag tag-brand">{{ selectedDraftCount }} / 20</span>
          <span role="separator" aria-orientation="vertical" class="wb-toolbar-sep" />
          <button
            type="button"
            class="btn btn-sm"
            :disabled="selectedDraftCount === 0 || saving || undoingKeys.size > 0"
            @click="batchDismissSelected('draft')"
          >
            忽略 ({{ selectedDraftCount }})
          </button>

          <div ref="batchConfirmWrapRef" class="confirm-popover-anchor">
            <button
              ref="batchConfirmTriggerRef"
              type="button"
              class="btn btn-primary btn-sm"
              :disabled="
                selectedDraftCount === 0 ||
                saving ||
                undoingKeys.size > 0 ||
                !canSendReply ||
                hasInvalidSelectedDraft
              "
              aria-haspopup="dialog"
              aria-controls="batch-confirm-popover"
              :aria-expanded="batchConfirmOpen"
              :title="hasInvalidSelectedDraft ? '请先补全或精简所选空白/超长回复' : undefined"
              @click="toggleBatchConfirmPopover"
            >
              批量发送 ({{ selectedDraftCount }})
            </button>

            <div
              v-if="batchConfirmOpen"
              id="batch-confirm-popover"
              class="confirm-popover"
              role="dialog"
              aria-label="批量发送确认"
            >
              <div class="confirm-pop-title">
                确认发出 {{ selectedDraftCount }} 条回复？
              </div>
              <div class="confirm-pop-desc">
                含已修改 <strong>{{ selectedEditedDraftCount }}</strong> 条，10 秒内可撤销发送
              </div>
              <div class="confirm-pop-actions">
                <button
                  ref="batchConfirmCancelBtnRef"
                  type="button"
                  class="btn btn-sm"
                  @click="closeBatchConfirmPopover({ restoreFocus: true })"
                >
                  取消
                </button>
                <button
                  type="button"
                  class="btn btn-primary btn-sm"
                  :disabled="saving || undoingKeys.size > 0 || selectedDraftCount === 0 || !canSendReply || hasInvalidSelectedDraft"
                  @click="confirmBatchApprove"
                >
                  确认发送
                </button>
              </div>
            </div>
          </div>
          <span role="separator" aria-orientation="vertical" class="wb-toolbar-sep" />
          <button
            type="button"
            class="btn btn-sm"
            :class="{ 'btn-soft-brand': hidePlayerReplied }"
            :aria-pressed="hidePlayerReplied"
            :disabled="loading || saving || undoingKeys.size > 0"
            @click="toggleHidePlayerReplied"
          >
            {{ hidePlayerReplied ? "显示已回" : "隐藏已回" }}
          </button>
        </div>

        <div v-else-if="activeQueue === 'history'" class="wb-cmd-group">
          <div class="history-subfilter-bar" role="group" aria-label="已处理子状态筛选">
            <button
              v-for="f in HISTORY_FILTERS"
              :key="f.id"
              type="button"
              class="seg-btn"
              :class="{ active: historyFilter === f.id }"
              :aria-pressed="historyFilter === f.id"
              :disabled="saving || undoingKeys.size > 0"
              @click="selectHistoryFilter(f.id)"
            >
              {{
                f.id === "pending_send" && liveBatchCommentCount > 0
                  ? `待发送 (${liveBatchCommentCount})`
                  : f.label
              }}
            </button>
          </div>
        </div>
      </div>

      <div v-if="!data.published" class="stopped-banner-strip">
        <span>该视频当前未处于已发布状态，暂不可发送回复。</span>
      </div>
      <div v-else-if="data.state === 'PAUSED'" class="stopped-banner-strip">
        <span>已手动停止后续新评论巡检；当前未处理待办仍可在各队列中继续处理完毕。</span>
        <button
          type="button"
          class="btn btn-sm"
          :disabled="saving || loading || undoingKeys.size > 0"
          @click="enableOrResumeWatch"
        >
          重新开启值守
        </button>
      </div>
      <div v-else-if="data.state === 'NONE' || data.state === 'STOPPED'" class="stopped-banner-strip">
        <span>当前未开启新评论自动巡检，开启后将自动收集接下来 72 小时的新评论。</span>
        <button
          type="button"
          class="btn btn-sm"
          :disabled="saving || loading || undoingKeys.size > 0"
          @click="enableOrResumeWatch"
        >
          开启值守
        </button>
      </div>

      <div class="wb-feed-stage" :aria-busy="loading ? 'true' : 'false'">
        <div
          v-if="
            activeQueue === 'history' &&
            liveBatches.length > 0 &&
            (historyFilter === 'all' || historyFilter === 'pending_send')
          "
          class="history-grace-banner"
        >
          <div class="history-grace-heading">10 秒倒计时发帖队列</div>
          <div
            v-for="batch in liveBatches"
            :key="batch.batchKey"
            class="history-grace-row"
          >
            <span>
              <strong>{{ batch.orderLabel }}</strong> · 将在
              <strong>{{ batch.remainingSeconds }} 秒</strong> 后发出
            </span>
            <button
              type="button"
              class="btn btn-sm"
              :disabled="saving || undoingKeys.has(batch.batchKey)"
              @click="undoApproveBatch(batch)"
            >
              撤销发送
            </button>
          </div>
        </div>

        <div v-if="loading && !items.length" class="empty-state-box" role="status">
          <div class="empty-state-title">正在加载队列记录…</div>
        </div>

        <div
          v-else-if="
            !loadError &&
            !items.length &&
            !(activeQueue === 'history' && historyFilter === 'pending_send' && liveBatches.length > 0)
          "
          class="empty-state-box"
        >
          <div class="empty-state-title">
            {{
              activeQueue === "failed"
                ? hidePlayerReplied
                  ? "已隐藏播放页已回复记录，当前无剩余发送失败记录"
                  : "当前没有发送失败的记录"
                : activeQueue === "manual"
                ? hidePlayerReplied
                  ? "已隐藏播放页已回复记录，当前无剩余需人工评论"
                  : "需人工队列已全部处理完毕"
                : activeQueue === "draft"
                ? hidePlayerReplied
                  ? "已隐藏播放页已回复记录，当前无剩余待确认草稿"
                  : "当前没有待确认的草稿"
                : "该分类下暂无已处理记录"
            }}
          </div>
          <div class="empty-state-actions">
            <button
              v-if="(activeQueue === 'failed' || activeQueue === 'manual' || activeQueue === 'draft') && hidePlayerReplied"
              type="button"
              class="btn btn-sm"
              :disabled="loading || saving || undoingKeys.size > 0"
              @click="toggleHidePlayerReplied"
            >
              显示已回
            </button>
            <button
              v-else-if="activeQueue === 'history' && historyFilter !== 'all'"
              type="button"
              class="btn btn-sm"
              @click="selectHistoryFilter('all')"
            >
              查看全部已处理
            </button>
            <button
              v-else-if="nextPendingQueueTarget"
              type="button"
              class="btn btn-sm"
              @click="switchQueueTab(nextPendingQueueTarget.id)"
            >
              {{ nextPendingQueueTarget.label }}
            </button>
          </div>
        </div>

        <template v-else-if="items.length">
          <WatchCommentRow
            v-for="item in items"
            :key="`${activeQueue}:${item.commentId}`"
            :queue="activeQueue"
            :item="item"
            :reply-text="replyFor(item)"
            :selected="
              activeQueue === 'draft'
                ? selectedDraftIds.has(String(item.commentId))
                : activeQueue === 'manual'
                ? selectedManualIds.has(String(item.commentId))
                : false
            "
            :edited="activeQueue === 'draft' && isDraftEdited(item)"
            :expanded="isReplyExpanded(item.commentId)"
            :saving="saving"
            :undoing-active="undoingKeys.size > 0"
            :can-send-reply="canSendReply"
            @toggle-select="onRowToggleSelect"
            @toggle-expand="toggleReplyExpand"
            @archive="archivePlayerRepliedItem"
            @input="onRowInput"
            @dismiss="dismissSingleItem"
            @submit="onRowSubmit"
            @retract="openRetractModal"
          />
        </template>
      </div>

      <footer v-if="page > 1 || data.hasMore" class="wb-pagination">
        <button
          type="button"
          class="btn btn-sm"
          :disabled="loading || saving || page <= 1"
          @click="changePage(-1)"
        >
          上一页
        </button>
        <span class="wb-page-num">第 {{ page }} 页</span>
        <button
          type="button"
          class="btn btn-sm"
          :disabled="loading || saving || !data.hasMore"
          @click="changePage(1)"
        >
          下一页
        </button>
      </footer>
    </div>

    <WatchWorkbenchModals
      ref="modalsRef"
      :clear-chat-open="clearChatModalOpen"
      :stop-open="stopModalOpen"
      :saving="saving"
      :undoing-active="undoingKeys.size > 0"
      :chat-count="counts.chat"
      :pending-count="counts.pending"
      :total-pending-count="totalPendingCount"
      :video-title="data?.videoTitle || ''"
      :clear-chat-preview-items="clearChatPreviewItems"
      :clear-chat-action-limit="clearChatActionLimit"
      :clear-chat-error="clearChatError"
      :stop-watch-error="stopWatchError"
      :retract-open="retractModalOpen"
      :retract-error="retractError"
      :retract-reply-text="retractTarget?.approvedText || ''"
      :retract-recipient="retractTarget?.authorNickname || ''"
      @close-clear-chat="closeClearChatModal"
      @confirm-clear-chat="confirmClearChat"
      @close-stop="closeStopWatchModal"
      @confirm-stop="confirmStopWatch"
      @close-retract="closeRetractModal"
      @confirm-retract="confirmRetractReply"
    />

    <WatchVideoTuningDrawer
      ref="tuningDrawerRef"
      :video-id="String(videoId)"
      :video-title="data?.videoTitle || ''"
      :auth-user-id="user.user?.userId"
      :has-toasts="hasVisibleToasts"
      @update:open="(v) => { drawerOpen = v; }"
      @saved="onDrawerSaved"
      @toast="pushReceiptToast"
      @open-settings="goAccountSettings"
    />

    <WatchToastStack
      ref="toastStackCompRef"
      :live-polite-announcement="livePoliteAnnouncement"
      :error-toasts="errorToasts"
      :visible-batch-toasts="visibleBatchToasts"
      :live-dismiss-undo-toasts="liveDismissUndoToasts"
      :receipt-toasts="receiptToasts"
      :saving="saving"
      :undoing-keys="undoingKeys"
      :drawer-shifted="drawerOpen && !clearChatModalOpen && !stopModalOpen"
      @close-error="closeErrorToast"
      @undo-approve="undoApproveBatch"
      @close-batch="closeBatchToast"
      @undo-dismiss="undoDismissToast"
      @close-dismiss="closeDismissUndoToast"
      @close-receipt="closeReceiptToast"
      @retract="openRetractModal"
    />
  </section>
</template>

<style scoped>
.watch-workbench {
  --brand: #b45538;
  --brand-hover: #9f462b;
  --brand-soft: #fdf2ee;
  --brand-soft-text: #a84c31;
  --brand-border: #f0cfc3;
  --bg-command: #eef2f7;
  --bg-slot: #e2e7f0;
  --red: #c5221f;
  --red-soft: #fef2f2;
  --red-border: #fecaca;
  --amber: #92400e;
  --amber-soft: #fffbeb;
  --amber-border: #fde68a;
  --green: #15803d;
  --green-soft: #f0fdf4;
  --green-border: #bbf7d0;
  --border: #dfe4ec;
  --border-strong: #cdd4e0;
  --text-main: #181b20;
  --text-sub: #525965;
  --text-muted: #5c6472;
  --icon-cb-check: url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 24 24' fill='none' stroke='white' stroke-width='3.2' stroke-linecap='round' stroke-linejoin='round'%3E%3Cpath d='M20 6 9 17 4 12'/%3E%3C/svg%3E");
  --icon-cb-dash: url("data:image/svg+xml,%3Csvg xmlns='http://www.w3.org/2000/svg' viewBox='0 0 24 24' fill='none' stroke='white' stroke-width='3.6' stroke-linecap='round'%3E%3Cpath d='M5 12h14'/%3E%3C/svg%3E");
  padding: 6px 8px 32px;
  color: var(--text-main);
  box-sizing: border-box;
}

.wb-breadcrumb-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 2px 2px 12px;
}

.wb-title-wrap {
  display: flex;
  align-items: center;
  gap: 10px;
  min-width: 0;
}

.wb-video-title {
  margin: 0;
  font-size: 16px;
  font-weight: 600;
  color: var(--text-main);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.wb-top-actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.wb-error-banner {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 12px;
  padding: 10px 14px;
  margin-bottom: 12px;
  border-radius: 8px;
  background: var(--red-soft);
  border: 1px solid var(--red-border);
  color: #991b1b;
  font-size: 13px;
}

.wb-error-banner > span {
  min-width: 0;
  overflow-wrap: anywhere;
}

.wb-loading-box,
.wb-unavailable-box {
  padding: 36px 20px;
  text-align: center;
  color: var(--text-sub);
  background: #ffffff;
  border: 1px solid var(--border);
  border-radius: 10px;
}

.wb-state-box {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
}

.wb-state-msg {
  margin: 0;
  color: var(--text-main);
  font-size: 14px;
  font-weight: 500;
}

.wb-state-link {
  text-decoration: none;
}

.wb-shell {
  background: #ffffff;
  border: 1px solid #d5dce7;
  border-radius: 11px;
  box-shadow: 0 3px 12px rgba(15, 23, 42, 0.05);
  overflow: visible;
}

.wb-command-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  padding: 11px 16px;
  background: var(--bg-command);
  border-bottom: 1px solid #d5dce7;
  border-radius: 10px 10px 0 0;
  flex-wrap: wrap;
}

.wb-cmd-group {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.wb-failed-note {
  font-size: 12px;
  color: var(--text-sub);
}

.wb-toolbar-sep {
  display: inline-block;
  width: 1px;
  height: 20px;
  border-left: 1px solid #c6cfdd;
  margin: 0 2px;
}

@media (max-width: 900px) {
  .wb-toolbar-sep {
    display: none;
  }
}

.wb-queue-group {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.queue-segmented {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  padding: 3px;
  background: var(--bg-slot);
  border: 1px solid #cfd6e3;
  border-radius: 8px;
  flex-wrap: wrap;
}

.queue-btn {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-height: 30px;
  padding: 4px 10px;
  border-radius: 6px;
  border: 1px solid transparent;
  background: transparent;
  color: #464e5b;
  font: inherit;
  font-size: 12.5px;
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;
}

.queue-btn[aria-pressed="false"]:hover {
  background: rgba(255, 255, 255, 0.65);
  color: var(--text-main);
}

.queue-btn[aria-pressed="true"] {
  background: #ffffff;
  color: var(--text-main);
  font-weight: 700;
  border-color: #c2cad8;
  box-shadow: 0 1px 3px rgba(15, 23, 42, 0.1);
}

.q-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  flex-shrink: 0;
}

.q-dot.red {
  background: var(--red);
}
.q-dot.amber {
  background: #d97706;
}
.q-dot.green {
  background: #16a34a;
}
.q-dot.gray {
  background: #7f8794;
}

.q-count {
  font-size: 11px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
  padding: 0 6px;
  border-radius: 999px;
  line-height: 17px;
  background: rgba(15, 23, 42, 0.08);
  color: #4b5563;
}

.queue-btn[aria-pressed="true"] .q-count.red {
  background: var(--red-soft);
  color: var(--red);
}
.queue-btn[aria-pressed="true"] .q-count.amber {
  background: var(--amber-soft);
  color: var(--amber);
}
.queue-btn[aria-pressed="true"] .q-count.green {
  background: var(--green-soft);
  color: var(--green);
}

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

.cb-modern:hover:not(:disabled):not(:checked):not(:indeterminate) {
  border-color: var(--brand);
  background-color: var(--brand-soft);
}

.cb-modern:checked {
  background-color: var(--brand);
  border-color: var(--brand);
  background-image: var(--icon-cb-check);
}

.cb-modern:indeterminate {
  background-color: var(--brand);
  border-color: var(--brand);
  background-image: var(--icon-cb-dash);
}

.cb-modern:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.cb-label {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  min-height: 30px;
  padding: 0 8px 0 6px;
  border-radius: 6px;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-main);
  cursor: pointer;
  user-select: none;
}

.cb-label:hover {
  background: rgba(255, 255, 255, 0.72);
}

.cb-hit {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 24px;
  height: 24px;
  border-radius: 5px;
  cursor: pointer;
  flex-shrink: 0;
}

.confirm-popover-anchor {
  position: relative;
}

.confirm-popover {
  position: absolute;
  top: calc(100% + 8px);
  right: 0;
  width: 320px;
  max-width: calc(100vw - 32px);
  background: #ffffff;
  border: 1px solid #f59e0b;
  border-radius: 9px;
  box-shadow: 0 12px 30px rgba(15, 23, 42, 0.18);
  padding: 13px 14px;
  z-index: 90;
  box-sizing: border-box;
}

.confirm-pop-title {
  font-size: 13.5px;
  font-weight: 600;
  color: #9a3412;
  margin-bottom: 5px;
}

.confirm-pop-desc {
  font-size: 12.5px;
  color: #4b5563;
  margin-bottom: 11px;
  line-height: 1.5;
}

.confirm-pop-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
}

.history-subfilter-bar {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  background: #e2e7f0;
  padding: 2px;
  border-radius: 6px;
  border: 1px solid #cfd6e3;
  flex-wrap: wrap;
}

.seg-btn {
  border: 1px solid transparent;
  background: transparent;
  padding: 4px 10px;
  min-height: 24px;
  border-radius: 4px;
  font: inherit;
  font-size: 12px;
  color: var(--text-sub);
  cursor: pointer;
  white-space: nowrap;
}

.seg-btn:hover {
  background: rgba(255, 255, 255, 0.65);
  color: var(--text-main);
}

.seg-btn.active {
  background: #ffffff;
  color: var(--brand);
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.08);
}

.stopped-banner-strip {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  padding: 8px 16px;
  background: #fffbeb;
  border-bottom: 1px solid #fde68a;
  font-size: 12.5px;
  color: #78350f;
}

.stopped-banner-strip > span {
  min-width: 0;
  overflow-wrap: anywhere;
}

.wb-feed-stage {
  background: #ffffff;
  border-radius: 0 0 10px 10px;
}

.wb-feed-stage[aria-busy="true"] :deep(.comment-row) {
  opacity: 0.68;
  transition: opacity 150ms ease;
}

.history-grace-banner {
  margin: 12px 16px 4px;
  padding: 10px 13px;
  border-radius: 8px;
  background: #fff7ed;
  border: 1px solid #fed7aa;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.history-grace-heading {
  font-size: 12px;
  font-weight: 700;
  color: #9a3412;
}

.history-grace-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 10px;
  font-size: 12.5px;
  color: #7c2d12;
  font-variant-numeric: tabular-nums;
}

.wb-pagination {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 14px;
  padding: 12px 16px;
  border-top: 1px solid #eef0f4;
}

.wb-page-num {
  font-size: 12.5px;
  color: var(--text-sub);
  font-variant-numeric: tabular-nums;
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

.tag-red {
  background: var(--red-soft);
  color: var(--red);
  border-color: var(--red-border);
}
.tag-amber {
  background: var(--amber-soft);
  color: var(--amber);
  border-color: var(--amber-border);
}
.tag-green {
  background: var(--green-soft);
  color: var(--green);
  border-color: var(--green-border);
}
.tag-gray {
  background: #eef1f5;
  color: var(--text-sub);
  border-color: #dce1ea;
}
.tag-brand {
  background: var(--brand-soft);
  color: var(--brand-soft-text);
  border-color: var(--brand-border);
  font-variant-numeric: tabular-nums;
}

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

.btn:hover:not(:disabled) {
  background: #f5f7fa;
  border-color: #b7c0cf;
}

.btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.btn-sm {
  min-height: 28px;
  padding: 4px 10px;
  font-size: 12px;
}

.btn-icon {
  width: 30px;
  height: 30px;
  min-width: 30px;
  min-height: 30px;
  padding: 0;
}

.btn-icon-xs {
  width: 24px;
  height: 24px;
  min-width: 24px;
  min-height: 24px;
  padding: 0;
  font-size: 13px;
  line-height: 1;
  flex-shrink: 0;
}

.btn-primary {
  background: var(--brand);
  border-color: var(--brand);
  color: #ffffff;
}

.btn-primary:hover:not(:disabled) {
  background: var(--brand-hover);
  border-color: var(--brand-hover);
}

.btn-danger-outline {
  background: #ffffff;
  border-color: #f5a8a1;
  color: var(--red);
}

.btn-danger-outline:hover:not(:disabled) {
  background: var(--red-soft);
  border-color: #ef867c;
}

.btn-amber-outline {
  background: var(--amber-soft);
  border-color: #f5c26b;
  color: var(--amber);
}

.btn-amber-outline:hover:not(:disabled) {
  background: #fef3c7;
  border-color: #eab308;
}

.btn-soft-brand {
  background: var(--brand-soft);
  border-color: var(--brand-border);
  color: var(--brand-soft-text);
}

.btn-soft-brand:hover:not(:disabled) {
  background: #fae6de;
  border-color: #e6b8a6;
}

.btn-xs {
  min-width: 24px;
  min-height: 24px;
  padding: 0 8px;
  font-size: 11.5px;
}

.empty-state-box {
  padding: 38px 20px;
  text-align: center;
  color: var(--text-sub);
}

.empty-state-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-main);
}

.empty-state-actions {
  margin-top: 12px;
  display: flex;
  justify-content: center;
  gap: 8px;
}

@media (max-width: 900px) {
  .confirm-popover {
    position: fixed;
    left: 50%;
    right: auto;
    top: auto;
    bottom: 20px;
    transform: translateX(-50%);
    width: min(360px, calc(100vw - 24px));
    z-index: 1250;
  }
}

@media (max-width: 699px) {
  .watch-workbench {
    padding: 0 0 20px;
  }
  .wb-breadcrumb-bar {
    flex-wrap: wrap;
  }
  .wb-title-wrap {
    flex: 1 1 100%;
  }
  .wb-top-actions {
    margin-left: auto;
  }
}

@media (prefers-reduced-motion: reduce) {
  .wb-feed-stage[aria-busy="true"] :deep(.comment-row) {
    transition: none;
  }
}
</style>
