<script setup>
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from "vue";
import { useRoute, useRouter } from "vue-router";
import { ElMessage } from "element-plus";
import { useUserStore } from "@/store/user";
import { mediaUrl } from "@/lib/media";
import {
  deleteCreatorFeedback,
  extractRequestError,
  fetchCommentWatchVideos,
  fetchCreatorFeedback,
  fetchCreatorVideos,
  formatWatchTime,
  isAbortError,
  isImeComposing,
  lockBodyScroll,
  notifyCommentWatchUpdated,
  replyCreatorComment,
  setVideoCommentWatchEnabled,
  subscribeCommentWatchUpdates,
  trapDialogTabKey,
  unlockBodyScroll,
} from "@/api/commentWatch";
import {
  avatarChar,
  commentWatchBadge as formatCommentWatchBadge,
  isVideoPublished,
  watchStateTag,
} from "./commentWatchLabels";
import WatchCenterPanel from "./components/WatchCenterPanel.vue";
import PortalDeleteModal from "./components/PortalDeleteModal.vue";

const route = useRoute();
const router = useRouter();
const users = useUserStore();

const activeTab = ref(route?.query?.tab === "watch" ? "watch" : "all");
const loading = ref(false);
const overviewLoaded = ref(false);
const watchAvailable = ref(true);
const error = ref("");
const actionBusy = ref(false);
const brokenCovers = reactive({});

const summary = ref({
  activeVideoCount: 0,
  totalPendingCount: 0,
  totalFailedCount: 0,
  totalManualCount: 0,
  totalDraftCount: 0,
});
const watchVideos = ref([]);
const creatorVideos = ref([]);

const selectedVideoId = ref("all");
const pickerOpen = ref(false);
const pickerWrapRef = ref(null);
const pickerTriggerRef = ref(null);
const pickerOptionRefs = ref([]);
const replyStatus = ref("all");
const searchInput = ref("");
const appliedKeyword = ref("");
const page = ref(1);
const hasMore = ref(false);
const comments = ref([]);

const quickReplyId = ref("");
const quickReplyText = ref("");
const quickReplyWrapRef = ref(null);
const quickReplyInputRef = ref(null);
let quickReplyTriggerEl = null;

const deleteTarget = ref(null);
const deleting = ref(false);
const deleteError = ref("");
const deleteModalRef = ref(null);
const tableScrollWrapRef = ref(null);
let deleteTriggerEl = null;
let bodyScrollLocked = false;

let loadController = null;
let mutationController = null;
let loadSeq = 0;
let unmounted = false;
let unsubscribeWatch = null;

const STATUS_FILTERS = [
  { id: "all", label: "全部" },
  { id: "unreplied", label: "未回复" },
  { id: "replied", label: "已回复" },
  { id: "draft", label: "AI 待确认" },
];

const visibleStatusFilters = computed(() =>
  !overviewLoaded.value || !watchAvailable.value
    ? STATUS_FILTERS.filter((st) => st.id !== "draft")
    : STATUS_FILTERS
);

const pendingBadgeText = computed(() => {
  const cnt = Number(summary.value?.totalPendingCount) || 0;
  if (cnt <= 0) return "";
  return cnt > 99 ? "99+" : String(cnt);
});

const showActiveReminder = computed(() => {
  const s = summary.value || {};
  return (Number(s.activeVideoCount) || 0) > 0 || (Number(s.totalPendingCount) || 0) > 0;
});

const hasActiveFilters = computed(
  () =>
    selectedVideoId.value !== "all" ||
    replyStatus.value !== "all" ||
    Boolean(appliedKeyword.value)
);

const pickerOptions = computed(() => {
  const map = new Map();
  for (const v of creatorVideos.value) {
    if (!v || v.videoId == null) continue;
    map.set(String(v.videoId), {
      videoId: String(v.videoId),
      title: v.title || "未命名视频",
      coverUrl: v.coverUrl || "",
      watchState: v.watchState || "NONE",
    });
  }
  for (const w of watchVideos.value) {
    if (!w || w.videoId == null) continue;
    const key = String(w.videoId);
    const existing = map.get(key);
    map.set(key, {
      videoId: key,
      title: w.title || existing?.title || "未命名视频",
      coverUrl: w.coverUrl || existing?.coverUrl || "",
      watchState: w.watchState || existing?.watchState || "NONE",
    });
  }
  for (const c of comments.value) {
    if (!c || c.videoId == null) continue;
    const key = String(c.videoId);
    if (!map.has(key)) {
      map.set(key, {
        videoId: key,
        title: c.title || "未命名视频",
        coverUrl: "",
        watchState: c.watchState || "NONE",
      });
    }
  }
  return Array.from(map.values());
});

const selectedVideoOption = computed(() => {
  if (selectedVideoId.value === "all") return null;
  return (
    pickerOptions.value.find((v) => v.videoId === String(selectedVideoId.value)) || {
      videoId: String(selectedVideoId.value),
      title: "已选视频",
      coverUrl: "",
      watchState: "NONE",
    }
  );
});

const sortedWatchVideos = computed(() => {
  const rankOf = (v) => {
    if ((v.failedCount || 0) > 0) return 0;
    if ((v.manualCount || 0) > 0) return 1;
    if ((v.draftCount || 0) > 0) return 2;
    return 3;
  };
  return [...watchVideos.value].sort((a, b) => rankOf(a) - rankOf(b));
});

function commentWatchBadge(row) {
  return formatCommentWatchBadge(row, {
    overviewLoaded: overviewLoaded.value,
    watchAvailable: watchAvailable.value,
  });
}

function isWatchOff(row) {
  return (
    overviewLoaded.value &&
    watchAvailable.value &&
    isVideoPublished(row) &&
    (!row.watchState || row.watchState === "NONE" || row.watchState === "STOPPED")
  );
}

function rowWatchTargetTab(row) {
  if (row.watchItemState === "FAILED") return "failed";
  if (row.watchItemState === "REVIEW" && row.watchCategory === "MANUAL") return "manual";
  if (row.watchItemState === "REVIEW") return "draft";
  return "history";
}

function isRowHandled(row) {
  return (
    Boolean(row.authorReplyText) ||
    row.watchItemState === "APPROVED" ||
    row.watchItemState === "SENT" ||
    row.watchItemState === "DISMISSED" ||
    row.watchItemState === "INVALID"
  );
}

function formatReplyText(text) {
  if (!text) return "";
  const str = String(text);
  return str.startsWith("我回复：") ? str : `我回复：${str}`;
}

function resetPortalState() {
  overviewLoaded.value = false;
  summary.value = {
    activeVideoCount: 0,
    totalPendingCount: 0,
    totalFailedCount: 0,
    totalManualCount: 0,
    totalDraftCount: 0,
  };
  comments.value = [];
  watchVideos.value = [];
  creatorVideos.value = [];
  hasMore.value = false;
  page.value = 1;
  selectedVideoId.value = "all";
  replyStatus.value = "all";
  searchInput.value = "";
  appliedKeyword.value = "";
  pickerOpen.value = false;
  quickReplyId.value = "";
  quickReplyText.value = "";
  deleteTarget.value = null;
  deleteError.value = "";
  actionBusy.value = false;
  deleting.value = false;
  error.value = "";
}

function syncDeleteScrollLock(open) {
  if (open && !bodyScrollLocked) {
    lockBodyScroll();
    bodyScrollLocked = true;
  } else if (!open && bodyScrollLocked) {
    unlockBodyScroll();
    bodyScrollLocked = false;
  }
}

function markCoverBroken(url) {
  if (url) brokenCovers[url] = true;
}

function setPickerOptionRef(idx, el) {
  pickerOptionRefs.value[idx] = el || null;
}

function setQuickReplyWrapRef(id, el) {
  if (el) {
    if (String(id) === quickReplyId.value) {
      quickReplyWrapRef.value = el;
    }
  } else if (!quickReplyId.value || String(id) === quickReplyId.value) {
    quickReplyWrapRef.value = null;
  }
}

function setQuickReplyInputRef(id, el) {
  if (el) {
    if (String(id) === quickReplyId.value) {
      quickReplyInputRef.value = el;
    }
  } else if (!quickReplyId.value || String(id) === quickReplyId.value) {
    quickReplyInputRef.value = null;
  }
}

async function loadData() {
  loadController?.abort();
  const controller = new AbortController();
  loadController = controller;
  const seq = ++loadSeq;
  error.value = "";

  if (!users.isLogin) {
    loading.value = false;
    resetPortalState();
    return;
  }

  loading.value = true;
  const opts = { signal: controller.signal, authUserId: users.user?.userId };

  try {
    if (activeTab.value === "watch") {
      const overviewRes = await fetchCommentWatchVideos(opts);
      if (seq !== loadSeq || unmounted) return;
      const d = overviewRes?.data || {};
      watchAvailable.value = d.available !== false;
      summary.value = d.summary || summary.value;
      watchVideos.value = Array.isArray(d.items) ? d.items : [];
      overviewLoaded.value = true;
    } else {
      const [overviewRes, videosRes, feedbackRes] = await Promise.allSettled([
        fetchCommentWatchVideos(opts),
        fetchCreatorVideos({ page: 1 }, opts),
        fetchCreatorFeedback(
          {
            source: "COMMENT",
            page: page.value,
            videoId: selectedVideoId.value === "all" ? "" : selectedVideoId.value,
            replyStatus: replyStatus.value,
            keyword: appliedKeyword.value,
          },
          opts
        ),
      ]);
      if (seq !== loadSeq || unmounted) return;
      if (feedbackRes.status === "rejected") {
        if (!isAbortError(feedbackRes.reason)) {
          error.value = extractRequestError(feedbackRes.reason, "加载失败，请重试");
        }
        return;
      }
      if (overviewRes.status === "fulfilled") {
        const ov = overviewRes.value?.data || {};
        watchAvailable.value = ov.available !== false;
        summary.value = ov.summary || summary.value;
        watchVideos.value = Array.isArray(ov.items) ? ov.items : [];
        overviewLoaded.value = true;
        if (!watchAvailable.value && replyStatus.value === "draft") {
          replyStatus.value = "all";
          loadData();
          return;
        }
      }
      if (videosRes.status === "fulfilled") {
        creatorVideos.value = Array.isArray(videosRes.value?.data?.items)
          ? videosRes.value.data.items
          : [];
      }
      comments.value = Array.isArray(feedbackRes.value?.data?.items)
        ? feedbackRes.value.data.items
        : [];
      hasMore.value = Boolean(feedbackRes.value?.data?.hasMore);
      if (quickReplyId.value) {
        const openRow = comments.value.find((r) => String(r.itemId) === quickReplyId.value);
        if (!openRow || !isVideoPublished(openRow)) {
          const activeEl = typeof document !== "undefined" ? document.activeElement : null;
          const hadFocusInside = Boolean(
            activeEl &&
            ((quickReplyWrapRef.value &&
              (activeEl === quickReplyWrapRef.value ||
                quickReplyWrapRef.value.contains?.(activeEl))) ||
              (quickReplyInputRef.value &&
                (activeEl === quickReplyInputRef.value ||
                  quickReplyInputRef.value.contains?.(activeEl))))
          );
          quickReplyId.value = "";
          quickReplyText.value = "";
          quickReplyWrapRef.value = null;
          quickReplyInputRef.value = null;
          quickReplyTriggerEl = null;
          if (hadFocusInside) {
            nextTick(() => {
              focusIfUsable(defaultPortalFocusFallback());
            });
          }
        }
      }
    }
  } catch (err) {
    if (isAbortError(err) || seq !== loadSeq || unmounted) return;
    error.value = extractRequestError(err, "加载失败，请重试");
  } finally {
    if (seq === loadSeq && !unmounted) {
      loading.value = false;
    }
  }
}

function switchPortalTab(tab) {
  if (actionBusy.value || deleting.value) return;
  const next = tab === "watch" ? "watch" : "all";
  pickerOpen.value = false;
  quickReplyId.value = "";
  deleteTarget.value = null;
  deleteError.value = "";
  deleteTriggerEl = null;
  if (activeTab.value === next && !error.value) {
    return;
  }
  activeTab.value = next;
  if (router) {
    const query = next === "watch" ? { tab: "watch" } : {};
    router.replace({ path: "/platform/comment", query }).catch(() => {});
  }
  loadData();
}

function onPortalTabKeydown(event) {
  const keys = ["ArrowLeft", "ArrowRight", "Home", "End"];
  if (!keys.includes(event.key)) return;
  event.preventDefault();
  const next =
    event.key === "Home"
      ? "all"
      : event.key === "End"
      ? "watch"
      : activeTab.value === "all"
      ? "watch"
      : "all";
  switchPortalTab(next);
  nextTick(() => {
    const tabBtn = document.getElementById(next === "watch" ? "portal-tab-watch" : "portal-tab-all");
    tabBtn?.focus?.();
  });
}

function togglePicker() {
  pickerOpen.value = !pickerOpen.value;
  if (pickerOpen.value) {
    nextTick(() => {
      const idx =
        selectedVideoId.value === "all"
          ? 0
          : Math.max(
              0,
              pickerOptions.value.findIndex((v) => v.videoId === String(selectedVideoId.value)) + 1
            );
      pickerOptionRefs.value[idx]?.focus?.();
    });
  }
}

function closePicker({ restoreFocus = false } = {}) {
  if (!pickerOpen.value) return;
  pickerOpen.value = false;
  if (restoreFocus) {
    nextTick(() => {
      pickerTriggerRef.value?.focus?.();
    });
  }
}

function onPickerTriggerKeydown(event) {
  if (event.key === "ArrowDown" || event.key === "ArrowUp") {
    event.preventDefault();
    if (!pickerOpen.value) {
      togglePicker();
    } else {
      const total = pickerOptions.value.length + 1;
      const idx = event.key === "ArrowUp" ? total - 1 : 0;
      pickerOptionRefs.value[idx]?.focus?.();
    }
  }
}

function onPickerOptionKeydown(event, idx) {
  const total = pickerOptions.value.length + 1;
  if (event.key === "ArrowDown") {
    event.preventDefault();
    pickerOptionRefs.value[(idx + 1) % total]?.focus?.();
  } else if (event.key === "ArrowUp") {
    event.preventDefault();
    pickerOptionRefs.value[(idx - 1 + total) % total]?.focus?.();
  } else if (event.key === "Home") {
    event.preventDefault();
    pickerOptionRefs.value[0]?.focus?.();
  } else if (event.key === "End") {
    event.preventDefault();
    pickerOptionRefs.value[total - 1]?.focus?.();
  } else if (event.key === "Tab") {
    event.preventDefault();
    closePicker({ restoreFocus: true });
  }
}

function selectVideoFilter(vid) {
  const nextId = String(vid);
  closePicker({ restoreFocus: true });
  if (selectedVideoId.value === nextId && !error.value) {
    return;
  }
  selectedVideoId.value = nextId;
  page.value = 1;
  quickReplyId.value = "";
  loadData();
}

function selectStatusFilter(status) {
  if (replyStatus.value === status) return;
  replyStatus.value = status;
  page.value = 1;
  quickReplyId.value = "";
  loadData();
}

function submitSearch() {
  appliedKeyword.value = searchInput.value.trim();
  page.value = 1;
  quickReplyId.value = "";
  loadData();
}

function onSearchEnter(event) {
  if (isImeComposing(event)) return;
  event.preventDefault();
  submitSearch();
}

function resetFilters() {
  selectedVideoId.value = "all";
  replyStatus.value = "all";
  searchInput.value = "";
  appliedKeyword.value = "";
  pickerOpen.value = false;
  page.value = 1;
  quickReplyId.value = "";
  loadData();
}

async function changePage(delta) {
  const next = page.value + delta;
  if (next < 1 || (delta > 0 && !hasMore.value) || loading.value) return;
  const prev = page.value;
  page.value = next;
  quickReplyId.value = "";
  await loadData();
  if (error.value && !unmounted) {
    page.value = prev;
  }
}

function toggleQuickReply(row, event) {
  if (!isVideoPublished(row)) return;
  const id = String(row.itemId);
  if (quickReplyId.value === id) {
    cancelQuickReply({ restoreFocus: true });
  } else {
    quickReplyTriggerEl = event?.currentTarget || null;
    quickReplyId.value = id;
    quickReplyText.value = "";
    nextTick(() => {
      quickReplyInputRef.value?.focus?.();
    });
  }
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

function defaultPortalFocusFallback() {
  return tableScrollWrapRef.value || (typeof document !== "undefined"
    ? document.getElementById(activeTab.value === "watch" ? "portal-tab-watch" : "portal-tab-all")
    : null);
}

function cancelQuickReply({ restoreFocus = false } = {}) {
  if (actionBusy.value) return;
  quickReplyId.value = "";
  quickReplyText.value = "";
  if (restoreFocus) {
    const target = quickReplyTriggerEl;
    quickReplyTriggerEl = null;
    nextTick(() => {
      focusIfUsable(target, defaultPortalFocusFallback);
    });
  } else {
    quickReplyTriggerEl = null;
  }
}

function onQuickReplyEnter(event, row) {
  if (isImeComposing(event)) return;
  event.preventDefault();
  sendQuickReply(row);
}

function onQuickReplyEsc(event) {
  if (isImeComposing(event)) return;
  event.preventDefault();
  event.stopPropagation();
  cancelQuickReply({ restoreFocus: true });
}

async function sendQuickReply(row) {
  const content = quickReplyText.value.trim();
  if (!content || actionBusy.value) return;
  const actor = users.user?.userId;
  mutationController?.abort();
  const localController = new AbortController();
  mutationController = localController;
  actionBusy.value = true;
  let sendFailed = false;
  try {
    await replyCreatorComment(
      row.itemId,
      { videoId: row.videoId, content },
      { signal: localController.signal, authUserId: actor }
    );
    if (unmounted || actor !== users.user?.userId || mutationController !== localController) return;
    ElMessage.success("回复已发送");
    quickReplyId.value = "";
    quickReplyText.value = "";
    quickReplyTriggerEl = null;
    notifyCommentWatchUpdated();
    await loadData();
    if (!unmounted && !error.value && activeTab.value === "all" && comments.value.length === 0 && page.value > 1) {
      page.value -= 1;
      await loadData();
    }
    if (!unmounted && typeof document !== "undefined" && document.activeElement === document.body) {
      await nextTick();
      if (tableScrollWrapRef.value && typeof tableScrollWrapRef.value.focus === "function") {
        tableScrollWrapRef.value.focus();
      } else {
        document.getElementById(activeTab.value === "watch" ? "portal-tab-watch" : "portal-tab-all")?.focus?.();
      }
    }
  } catch (err) {
    if (!isAbortError(err) && !unmounted && actor === users.user?.userId && mutationController === localController) {
      sendFailed = true;
      ElMessage.error(extractRequestError(err, "回复发送失败，请重试"));
    }
  } finally {
    if (!unmounted && actor === users.user?.userId && mutationController === localController) {
      actionBusy.value = false;
      if (
        sendFailed &&
        quickReplyId.value &&
        typeof document !== "undefined" &&
        document.activeElement === document.body
      ) {
        nextTick(() => {
          quickReplyInputRef.value?.focus?.();
        });
      }
    }
  }
}

async function enableWatch(videoId) {
  if (actionBusy.value) return;
  const actor = users.user?.userId;
  mutationController?.abort();
  const localController = new AbortController();
  mutationController = localController;
  actionBusy.value = true;
  try {
    await setVideoCommentWatchEnabled(videoId, true, {
      signal: localController.signal,
      authUserId: actor,
    });
    if (unmounted || actor !== users.user?.userId || mutationController !== localController) return;
    ElMessage.success("已开启 72 小时评论值守");
    notifyCommentWatchUpdated();
    await loadData();
  } catch (err) {
    if (!isAbortError(err) && !unmounted && actor === users.user?.userId && mutationController === localController) {
      ElMessage.error(extractRequestError(err, "开启值守失败，请重试"));
    }
  } finally {
    if (!unmounted && actor === users.user?.userId && mutationController === localController) {
      actionBusy.value = false;
      if (typeof document !== "undefined" && document.activeElement === document.body) {
        nextTick(() => {
          if (tableScrollWrapRef.value && typeof tableScrollWrapRef.value.focus === "function") {
            tableScrollWrapRef.value.focus();
          } else {
            document.getElementById(activeTab.value === "watch" ? "portal-tab-watch" : "portal-tab-all")?.focus?.();
          }
        });
      }
    }
  }
}

function goWatchWorkbench(videoId, tab = "") {
  if (!router) return;
  const routeLoc = {
    name: "CommentWatch",
    params: { videoId: String(videoId) },
  };
  if (tab) {
    routeLoc.query = { tab };
  }
  router.push(routeLoc);
}

async function openDeleteConfirm(row, event) {
  pickerOpen.value = false;
  deleteError.value = "";
  deleteTriggerEl = event?.currentTarget || (typeof document !== "undefined" ? document.activeElement : null);
  deleteTarget.value = {
    itemId: String(row.itemId),
    nickname: row.nickname || "用户",
    content: row.content || "",
  };
  await nextTick();
  deleteModalRef.value?.focusCancel?.();
}

function closeDeleteConfirm() {
  if (deleting.value) return;
  deleteTarget.value = null;
  deleteError.value = "";
  const target = deleteTriggerEl;
  deleteTriggerEl = null;
  nextTick(() => {
    focusIfUsable(target, defaultPortalFocusFallback);
  });
}

async function confirmDeleteComment() {
  if (!deleteTarget.value || deleting.value) return;
  const actor = users.user?.userId;
  mutationController?.abort();
  const localController = new AbortController();
  mutationController = localController;
  deleting.value = true;
  deleteError.value = "";
  let deleteFailed = false;
  try {
    await deleteCreatorFeedback("COMMENT", deleteTarget.value.itemId, {
      signal: localController.signal,
      authUserId: actor,
    });
    if (unmounted || actor !== users.user?.userId || mutationController !== localController) return;
    ElMessage.success("已删除该条评论");
    deleteTarget.value = null;
    deleteError.value = "";
    deleteTriggerEl = null;
    if (comments.value.length <= 1 && page.value > 1) {
      page.value -= 1;
    }
    notifyCommentWatchUpdated();
    await loadData();
    if (!unmounted && !error.value && activeTab.value === "all" && comments.value.length === 0 && page.value > 1) {
      page.value -= 1;
      await loadData();
    }
    if (!unmounted) {
      await nextTick();
      if (tableScrollWrapRef.value && typeof tableScrollWrapRef.value.focus === "function") {
        tableScrollWrapRef.value.focus();
      } else if (typeof document !== "undefined") {
        document.getElementById(activeTab.value === "watch" ? "portal-tab-watch" : "portal-tab-all")?.focus?.();
      }
    }
  } catch (err) {
    if (!isAbortError(err) && !unmounted && actor === users.user?.userId && mutationController === localController) {
      deleteFailed = true;
      const msg = extractRequestError(err, "删除评论失败，请重试");
      deleteError.value = msg;
      ElMessage.error(msg);
    }
  } finally {
    if (!unmounted && actor === users.user?.userId && mutationController === localController) {
      deleting.value = false;
      if (
        deleteFailed &&
        deleteTarget.value &&
        typeof document !== "undefined" &&
        document.activeElement === document.body
      ) {
        nextTick(() => {
          deleteModalRef.value?.focusCancel?.();
        });
      }
    }
  }
}

function handleDocumentPointerDown(event) {
  if (pickerOpen.value && pickerWrapRef.value && !pickerWrapRef.value.contains(event.target)) {
    pickerOpen.value = false;
  }
}

function handleDocumentFocusIn(event) {
  if (pickerOpen.value && pickerWrapRef.value && !pickerWrapRef.value.contains(event.target)) {
    pickerOpen.value = false;
  }
}

function handleDocumentKeydown(event) {
  if (event.defaultPrevented || isImeComposing(event)) return;
  if (deleteTarget.value && event.key === "Tab") {
    trapDialogTabKey(deleteModalRef.value?.cardRef, event);
    return;
  }
  if (event.key === "Escape") {
    if (deleteTarget.value) {
      event.preventDefault();
      closeDeleteConfirm();
    } else if (pickerOpen.value) {
      event.preventDefault();
      closePicker({ restoreFocus: true });
    } else if (quickReplyId.value) {
      const target = event.target;
      const tag = target?.tagName?.toUpperCase?.() || "";
      const isOutsideField =
        (tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT") &&
        !target?.closest?.(".inline-quick-reply");
      if (!isOutsideField) {
        event.preventDefault();
        cancelQuickReply({ restoreFocus: true });
      }
    }
  }
}

function handleVisibilityChange() {
  if (
    typeof document !== "undefined" &&
    !document.hidden &&
    users.isLogin &&
    !loading.value &&
    !actionBusy.value &&
    !deleting.value
  ) {
    loadData();
  }
}

watch(
  () => route?.query?.tab,
  (tabQuery) => {
    if (route?.path !== "/platform/comment") return;
    const target = tabQuery === "watch" ? "watch" : "all";
    if (target !== activeTab.value) {
      activeTab.value = target;
      pickerOpen.value = false;
      quickReplyId.value = "";
      deleteTarget.value = null;
      deleteError.value = "";
      deleteTriggerEl = null;
      loadData();
    }
  }
);

watch(
  () => Boolean(deleteTarget.value),
  (open) => {
    syncDeleteScrollLock(open);
  }
);

watch(
  () => [users.isLogin, users.user?.userId],
  () => {
    mutationController?.abort();
    mutationController = null;
    resetPortalState();
    loadData();
  },
  { immediate: true }
);

onMounted(() => {
  unsubscribeWatch = subscribeCommentWatchUpdates(() => {
    if (users.isLogin && !loading.value && !actionBusy.value && !deleting.value) {
      loadData();
    }
  });
  if (typeof document !== "undefined") {
    document.addEventListener("pointerdown", handleDocumentPointerDown);
    document.addEventListener("mousedown", handleDocumentPointerDown);
    document.addEventListener("focusin", handleDocumentFocusIn);
    document.addEventListener("keydown", handleDocumentKeydown);
    document.addEventListener("visibilitychange", handleVisibilityChange);
  }
});

onBeforeUnmount(() => {
  unmounted = true;
  loadSeq += 1;
  loadController?.abort();
  mutationController?.abort();
  unsubscribeWatch?.();
  syncDeleteScrollLock(false);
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
  <section class="comment-portal">
    <h1 class="visually-hidden">评论管理</h1>
    <div class="portal-tabs-bar">
      <div class="underline-tabs" role="tablist" aria-label="评论管理视图">
        <button
          id="portal-tab-all"
          type="button"
          role="tab"
          class="u-tab"
          :class="{ active: activeTab === 'all' }"
          :aria-selected="activeTab === 'all'"
          :tabindex="activeTab === 'all' ? 0 : -1"
          aria-controls="portal-panel-all"
          @click="switchPortalTab('all')"
          @keydown="onPortalTabKeydown"
        >
          <span>全部评论</span>
        </button>
        <button
          id="portal-tab-watch"
          type="button"
          role="tab"
          class="u-tab"
          :class="{ active: activeTab === 'watch' }"
          :aria-selected="activeTab === 'watch'"
          :tabindex="activeTab === 'watch' ? 0 : -1"
          aria-controls="portal-panel-watch"
          @click="switchPortalTab('watch')"
          @keydown="onPortalTabKeydown"
        >
          <span>AI 值守中心</span>
          <span v-if="pendingBadgeText" class="u-tab-badge">{{ pendingBadgeText }}</span>
        </button>
      </div>
    </div>

    <div v-if="!users.isLogin" class="portal-card empty-state-box" role="alert">
      <div class="empty-state-title">登录状态已失效，请重新登录</div>
      <router-link to="/" class="btn btn-primary btn-sm link-btn">
        <span>返回首页</span>
      </router-link>
    </div>

    <template v-else>
    <div v-if="error" class="portal-error-box" role="alert">
      <span>{{ error }}</span>
      <button type="button" class="btn btn-sm" @click="loadData">重试</button>
    </div>

    <div
      v-if="activeTab === 'all'"
      id="portal-panel-all"
      role="tabpanel"
      aria-labelledby="portal-tab-all"
    >
      <template v-if="overviewLoaded && !error && watchAvailable">
        <div v-if="showActiveReminder" class="watch-reminder-bar">
          <div class="watch-reminder-left">
            <template v-if="summary.totalPendingCount > 0">
              <strong class="reminder-lead">{{
                summary.activeVideoCount > 0
                  ? `${summary.activeVideoCount} 条视频值守中：`
                  : "仍有未处理的评论值守待办："
              }}</strong>
              <span class="tag tag-red">失败 {{ summary.totalFailedCount }}</span>
              <span class="tag tag-amber">需人工 {{ summary.totalManualCount }}</span>
              <span class="tag tag-green">待确认 {{ summary.totalDraftCount }}</span>
            </template>
            <strong v-else class="reminder-lead">
              {{ summary.activeVideoCount }} 条视频值守中，当前无待办
            </strong>
          </div>
          <button
            type="button"
            class="btn btn-primary btn-sm"
            @click="switchPortalTab('watch')"
          >
            <span>{{ summary.totalPendingCount > 0 ? "去处理" : "查看详情" }}</span>
            <svg aria-hidden="true" viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2">
              <path d="M5 12h14m-6-6 6 6-6 6" />
            </svg>
          </button>
        </div>
        <div v-else class="watch-reminder-bar watch-reminder-idle">
          <div class="watch-reminder-left">
            <span class="idle-reminder-text">{{
              watchVideos.length > 0
                ? "暂无进行中的值守，可查看历史记录或重新开启"
                : "当前暂无开启值守的视频，可在已发布稿件上开启 72 小时自动值守"
            }}</span>
          </div>
          <button
            v-if="watchVideos.length > 0"
            type="button"
            class="btn btn-sm link-btn"
            @click="switchPortalTab('watch')"
          >
            <span>AI 值守中心</span>
            <svg aria-hidden="true" viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2">
              <path d="M5 12h14m-6-6 6 6-6 6" />
            </svg>
          </button>
          <router-link v-else to="/platform/manuscripts" class="btn btn-sm link-btn">
            <span>前往稿件管理</span>
            <svg aria-hidden="true" viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2">
              <path d="M5 12h14m-6-6 6 6-6 6" />
            </svg>
          </router-link>
        </div>
      </template>

      <div class="portal-card" :aria-busy="loading ? 'true' : 'false'">
        <div class="filter-bar">
          <div ref="pickerWrapRef" class="video-picker-wrap">
            <button
              ref="pickerTriggerRef"
              type="button"
              class="video-picker-trigger"
              :aria-label="`按视频筛选：${selectedVideoOption ? selectedVideoOption.title : '全部视频'}`"
              :aria-expanded="pickerOpen"
              aria-haspopup="listbox"
              aria-controls="portal-video-listbox"
              @click="togglePicker"
              @keydown="onPickerTriggerKeydown"
            >
              <span class="vp-trigger-left">
                <img
                  v-if="selectedVideoOption && selectedVideoOption.coverUrl && !brokenCovers[selectedVideoOption.coverUrl]"
                  class="vp-mini-thumb"
                  :src="mediaUrl(selectedVideoOption.coverUrl, 320)"
                  alt=""
                  @error="markCoverBroken(selectedVideoOption.coverUrl)"
                />
                <span v-else class="vp-mini-placeholder" aria-hidden="true">
                  <svg viewBox="0 0 24 24" width="13" height="13" fill="none" stroke="currentColor" stroke-width="2">
                    <rect x="2" y="5" width="14" height="14" rx="2" />
                    <path d="m16 10 6-3v10l-6-3Z" />
                  </svg>
                </span>
                <span class="vp-trigger-title">{{
                  selectedVideoOption ? selectedVideoOption.title : "全部视频"
                }}</span>
              </span>
              <svg
                aria-hidden="true"
                class="vp-chevron"
                :class="{ open: pickerOpen }"
                viewBox="0 0 24 24"
                width="14"
                height="14"
                fill="none"
                stroke="currentColor"
                stroke-width="2.2"
              >
                <path d="m6 9 6 6 6-6" />
              </svg>
            </button>

            <div
              v-if="pickerOpen"
              id="portal-video-listbox"
              class="video-picker-dropdown"
              role="listbox"
              aria-label="选择视频筛选"
            >
              <button
                :ref="(el) => setPickerOptionRef(0, el)"
                type="button"
                role="option"
                class="vp-option"
                :class="{ selected: selectedVideoId === 'all' }"
                :aria-selected="selectedVideoId === 'all'"
                @click="selectVideoFilter('all')"
                @keydown="onPickerOptionKeydown($event, 0)"
              >
                <span class="vp-opt-placeholder" aria-hidden="true">全部</span>
                <span class="vp-opt-info">
                  <span class="vp-opt-title">全部视频</span>
                </span>
              </button>

              <button
                v-for="(v, idx) in pickerOptions"
                :key="v.videoId"
                :ref="(el) => setPickerOptionRef(idx + 1, el)"
                type="button"
                role="option"
                class="vp-option"
                :class="{ selected: selectedVideoId === v.videoId }"
                :aria-selected="selectedVideoId === v.videoId"
                @click="selectVideoFilter(v.videoId)"
                @keydown="onPickerOptionKeydown($event, idx + 1)"
              >
                <img
                  v-if="v.coverUrl && !brokenCovers[v.coverUrl]"
                  class="vp-opt-thumb"
                  :src="mediaUrl(v.coverUrl, 320)"
                  alt=""
                  @error="markCoverBroken(v.coverUrl)"
                />
                <span v-else class="vp-opt-placeholder" aria-hidden="true">视频</span>
                <span class="vp-opt-info">
                  <span class="vp-opt-title" :title="v.title">{{ v.title }}</span>
                  <span v-if="overviewLoaded && watchAvailable" class="vp-opt-meta">
                    <span class="tag" :class="watchStateTag(v.watchState).cls">{{
                      watchStateTag(v.watchState).text
                    }}</span>
                  </span>
                </span>
              </button>
            </div>
          </div>

          <div class="seg-group" role="group" aria-label="评论回复状态">
            <button
              v-for="st in visibleStatusFilters"
              :key="st.id"
              type="button"
              class="seg-btn"
              :class="{ active: replyStatus === st.id }"
              :aria-pressed="replyStatus === st.id"
              @click="selectStatusFilter(st.id)"
            >
              {{ st.label }}
            </button>
          </div>

          <div class="search-group">
            <input
              v-model="searchInput"
              class="input-box search-input"
              type="search"
              aria-label="搜索昵称或评论"
              placeholder="搜昵称或评论…"
              @keydown.enter="onSearchEnter"
              @search="submitSearch"
            />
            <button
              type="button"
              class="btn btn-icon"
              aria-label="搜索评论"
              title="搜索评论"
              @click="submitSearch"
            >
              <svg aria-hidden="true" viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2">
                <circle cx="11" cy="11" r="7" />
                <path d="m21 21-4.3-4.3" />
              </svg>
            </button>
          </div>
        </div>

        <div v-if="loading && !comments.length" class="empty-state-box" role="status">
          <div class="empty-state-title">正在加载评论…</div>
        </div>

        <div v-else-if="!error && !comments.length" class="empty-state-box">
          <template v-if="hasActiveFilters">
            <div class="empty-state-title">暂无符合条件的观众评论</div>
            <button type="button" class="btn btn-sm" @click="resetFilters">
              重置筛选
            </button>
          </template>
          <template v-else>
            <div class="empty-state-title">还没有收到观众评论</div>
            <router-link to="/platform/manuscripts" class="btn btn-sm link-btn">
              前往稿件管理
            </router-link>
          </template>
        </div>

        <div
          v-else-if="comments.length"
          ref="tableScrollWrapRef"
          class="table-scroll-wrap"
          :class="{ 'is-refreshing': loading }"
          tabindex="0"
          role="region"
          aria-label="观众评论列表"
        >
          <table class="data-table">
            <caption class="visually-hidden">
              观众评论管理列表
            </caption>
            <thead>
              <tr>
                <th scope="col" class="col-viewer">观众</th>
                <th scope="col" class="col-comment">评论内容</th>
                <th scope="col" class="col-video">所属视频</th>
                <th scope="col" class="col-actions">操作</th>
              </tr>
            </thead>
            <tbody>
              <tr v-for="row in comments" :key="row.itemId">
                <td>
                  <div class="viewer-cell">
                    <span class="avatar-circle" aria-hidden="true">{{ avatarChar(row.nickname) }}</span>
                    <div class="viewer-meta">
                      <strong :title="row.nickname || '用户'">{{ row.nickname || "用户" }}</strong>
                      <time>{{ formatWatchTime(row.createdAt) }}</time>
                    </div>
                  </div>
                </td>
                <td>
                  <div class="comment-text-cell">{{ row.content }}</div>
                  <div v-if="row.authorReplyText" class="author-reply-box">
                    {{ formatReplyText(row.authorReplyText) }}
                  </div>
                  <div
                    v-if="isVideoPublished(row) && quickReplyId === String(row.itemId)"
                    :ref="(el) => setQuickReplyWrapRef(row.itemId, el)"
                    class="inline-quick-reply"
                  >
                    <input
                      :ref="(el) => setQuickReplyInputRef(row.itemId, el)"
                      v-model="quickReplyText"
                      class="input-box quick-reply-input"
                      maxlength="500"
                      :disabled="actionBusy"
                      :aria-label="`回复 ${row.nickname || '用户'} 的评论`"
                      :placeholder="`回复 ${row.nickname || '用户'}…`"
                      @keydown.enter="onQuickReplyEnter($event, row)"
                      @keydown.esc="onQuickReplyEsc"
                    />
                    <button
                      type="button"
                      class="btn btn-primary btn-sm"
                      :disabled="actionBusy || !quickReplyText.trim()"
                      @click="sendQuickReply(row)"
                    >
                      {{ actionBusy ? "发送中…" : "发送" }}
                    </button>
                    <button
                      type="button"
                      class="btn btn-icon"
                      aria-label="取消回复"
                      title="取消回复"
                      :disabled="actionBusy"
                      @click="cancelQuickReply({ restoreFocus: true })"
                    >
                      <svg aria-hidden="true" viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2.2">
                        <path d="M18 6 6 18M6 6l12 12" />
                      </svg>
                    </button>
                  </div>
                </td>
                <td>
                  <div class="video-title-cell" :title="row.title">{{ row.title }}</div>
                  <div v-if="commentWatchBadge(row).text" class="video-badge-row">
                    <span class="tag" :class="commentWatchBadge(row).cls">{{
                      commentWatchBadge(row).text
                    }}</span>
                  </div>
                </td>
                <td>
                  <div class="row-actions">
                    <button
                      v-if="isVideoPublished(row)"
                      type="button"
                      class="btn btn-sm"
                      :aria-expanded="quickReplyId === String(row.itemId)"
                      :disabled="actionBusy"
                      @click="toggleQuickReply(row, $event)"
                    >
                      回复
                    </button>
                    <button
                      v-if="isWatchOff(row)"
                      type="button"
                      class="btn btn-sm"
                      :disabled="actionBusy"
                      @click="enableWatch(row.videoId)"
                    >
                      开启值守
                    </button>
                    <button
                      v-else-if="overviewLoaded && watchAvailable && isVideoPublished(row) && isRowHandled(row)"
                      type="button"
                      class="btn btn-sm"
                      @click="goWatchWorkbench(row.videoId, rowWatchTargetTab(row))"
                    >
                      <span>查看记录</span>
                    </button>
                    <button
                      v-else-if="overviewLoaded && watchAvailable && isVideoPublished(row)"
                      type="button"
                      class="btn btn-soft-brand btn-sm"
                      @click="goWatchWorkbench(row.videoId, row.watchItemState === 'FAILED' || row.watchItemState === 'REVIEW' ? rowWatchTargetTab(row) : '')"
                    >
                      <span>去值守</span>
                    </button>
                    <button
                      v-else-if="overviewLoaded && watchAvailable && !isVideoPublished(row) && row.watchItemState"
                      type="button"
                      class="btn btn-sm"
                      @click="goWatchWorkbench(row.videoId, rowWatchTargetTab(row))"
                    >
                      <span>查看记录</span>
                    </button>
                    <span
                      v-else-if="!isVideoPublished(row)"
                      class="tag tag-gray"
                    >
                      暂不可回复
                    </span>
                    <button
                      type="button"
                      class="btn btn-danger-outline btn-icon"
                      aria-label="删除评论"
                      title="删除评论"
                      :disabled="actionBusy"
                      @click="openDeleteConfirm(row, $event)"
                    >
                      <svg aria-hidden="true" viewBox="0 0 24 24" width="14" height="14" fill="none" stroke="currentColor" stroke-width="2">
                        <path d="M3 6h18M8 6V4a2 2 0 0 1 2-2h4a2 2 0 0 1 2 2v2m3 0-1 14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2L4 6h16Z" />
                      </svg>
                    </button>
                  </div>
                </td>
              </tr>
            </tbody>
          </table>
        </div>

        <footer v-if="comments.length || page > 1" class="portal-pagination">
          <button
            type="button"
            class="btn btn-sm"
            :disabled="loading || page <= 1"
            @click="changePage(-1)"
          >
            上一页
          </button>
          <span class="page-indicator">第 {{ page }} 页</span>
          <button
            type="button"
            class="btn btn-sm"
            :disabled="loading || !hasMore"
            @click="changePage(1)"
          >
            下一页
          </button>
        </footer>
      </div>
    </div>

    <WatchCenterPanel
      v-else
      :loading="loading"
      :error="error"
      :watch-available="watchAvailable"
      :summary="summary"
      :sorted-watch-videos="sortedWatchVideos"
      :broken-covers="brokenCovers"
      @switch-all="switchPortalTab('all')"
      @open-video="goWatchWorkbench"
      @cover-error="markCoverBroken"
    />
    </template>

    <PortalDeleteModal
      ref="deleteModalRef"
      :target="deleteTarget"
      :deleting="deleting"
      :error="deleteError"
      @close="closeDeleteConfirm"
      @confirm="confirmDeleteComment"
    />
  </section>
</template>

<style scoped>
.comment-portal {
  --brand: #b45538;
  --brand-hover: #9f462b;
  --brand-soft: #fdf2ee;
  --brand-soft-text: #a84c31;
  --brand-border: #f0cfc3;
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
  padding: 6px 8px 32px;
  color: var(--text-main);
  box-sizing: border-box;
}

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

.is-refreshing {
  opacity: 0.68;
  transition: opacity 150ms ease;
}

.portal-tabs-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  flex-wrap: wrap;
  gap: 8px 12px;
  border-bottom: 1px solid var(--border);
  margin-bottom: 14px;
}

.underline-tabs {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px 20px;
}

.u-tab {
  position: relative;
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 10px 6px 11px;
  border: 1px solid transparent;
  border-bottom: 2px solid transparent;
  border-radius: 6px 6px 0 0;
  margin-bottom: -1px;
  background: transparent;
  color: var(--text-sub);
  font: inherit;
  font-size: 15px;
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;
}

.u-tab:hover {
  background: #f6f8fb;
  color: var(--text-main);
}

.u-tab.active {
  color: var(--brand);
  font-weight: 600;
  border-bottom-color: var(--brand);
}

.u-tab-badge {
  font-size: 11px;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--red);
  color: #ffffff;
  line-height: 16px;
}

.portal-error-box {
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

.portal-error-box > span {
  min-width: 0;
  overflow-wrap: anywhere;
}

.watch-reminder-bar {
  background: #fff9f6;
  border: 1px solid var(--brand-border);
  border-radius: 8px;
  padding: 9px 14px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 14px;
}

.watch-reminder-idle {
  background: #f8fafc;
  border-color: var(--border);
}

.watch-reminder-left {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12.5px;
}

.reminder-lead {
  color: var(--brand);
  font-weight: 600;
}

.idle-reminder-text {
  color: var(--text-sub);
}

.portal-card {
  background: #ffffff;
  border: 1px solid var(--border);
  border-radius: 10px;
}

.filter-bar {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 12px 16px;
  border-bottom: 1px solid var(--border);
  flex-wrap: wrap;
}

.video-picker-wrap {
  position: relative;
}

.video-picker-trigger {
  display: inline-flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  height: 34px;
  min-width: 240px;
  max-width: 300px;
  padding: 0 10px;
  border: 1px solid var(--border-strong);
  border-radius: 6px;
  background: #ffffff;
  color: var(--text-main);
  font: inherit;
  font-size: 13px;
  cursor: pointer;
}

.video-picker-trigger:hover {
  background: #f8fafc;
  border-color: #b5bfce;
}

.vp-trigger-left {
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 0;
  overflow: hidden;
}

.vp-mini-thumb {
  width: 34px;
  height: 20px;
  border-radius: 3px;
  object-fit: cover;
  flex-shrink: 0;
}

.vp-mini-placeholder {
  width: 34px;
  height: 20px;
  border-radius: 3px;
  background: #475569;
  color: #ffffff;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  flex-shrink: 0;
}

.vp-trigger-title {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.vp-chevron {
  flex-shrink: 0;
  color: var(--text-sub);
  transition: transform 0.15s ease;
}

.vp-chevron.open {
  transform: rotate(180deg);
}

.video-picker-dropdown {
  position: absolute;
  top: calc(100% + 6px);
  left: 0;
  width: min(440px, calc(100vw - 48px));
  max-height: 340px;
  overflow-y: auto;
  overscroll-behavior: contain;
  background: #ffffff;
  border: 1px solid var(--border-strong);
  border-radius: 9px;
  box-shadow: 0 12px 30px rgba(15, 23, 42, 0.16);
  padding: 6px;
  z-index: 70;
}

.vp-option {
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 7px 9px;
  border-radius: 6px;
  border: 1px solid transparent;
  background: transparent;
  width: 100%;
  text-align: left;
  font: inherit;
  cursor: pointer;
}

.vp-option:hover {
  background: #f6f7fa;
}

.vp-option.selected {
  background: var(--brand-soft);
  border-color: var(--brand-border);
}

.vp-opt-thumb,
.vp-opt-placeholder {
  width: 68px;
  height: 38px;
  border-radius: 5px;
  flex-shrink: 0;
  object-fit: cover;
  border: 1px solid #e3e7ed;
}

.vp-opt-placeholder {
  background: #475569;
  color: #ffffff;
  font-size: 11px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.vp-opt-info {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.vp-opt-title {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-main);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.vp-opt-meta {
  display: flex;
  align-items: center;
  gap: 6px;
}

.seg-group {
  display: inline-flex;
  flex-wrap: wrap;
  background: #f1f3f6;
  padding: 2px;
  border-radius: 6px;
  border: 1px solid var(--border);
  gap: 2px;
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
  background: rgba(255, 255, 255, 0.7);
  color: var(--text-main);
}

.seg-btn.active {
  background: #ffffff;
  color: var(--brand);
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(0, 0, 0, 0.08);
}

.search-group {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  margin-left: auto;
}

.input-box {
  border: 1px solid var(--border-strong);
  border-radius: 6px;
  padding: 6px 10px;
  font: inherit;
  font-size: 13px;
  color: var(--text-main);
  background: #ffffff;
  height: 34px;
  box-sizing: border-box;
}

.search-input {
  width: 200px;
  min-width: 0;
}

.search-group .btn-icon {
  width: 34px;
  height: 34px;
  min-width: 34px;
  min-height: 34px;
}

.table-scroll-wrap {
  overflow-x: auto;
}

.data-table {
  width: 100%;
  min-width: 820px;
  border-collapse: collapse;
}

.data-table th {
  text-align: left;
  font-size: 12px;
  font-weight: 600;
  color: var(--text-sub);
  background: #f8f9fb;
  padding: 10px 14px;
  border-bottom: 1px solid var(--border);
  white-space: nowrap;
}

.data-table td {
  padding: 12px 14px;
  border-bottom: 1px solid #f0f2f6;
  vertical-align: middle;
  font-size: 13px;
}

.data-table tr:last-child td {
  border-bottom: 0;
}

.col-viewer {
  width: 164px;
}

.col-comment {
  min-width: 240px;
}

.col-video {
  width: 220px;
}

.col-actions {
  width: 204px;
}

.viewer-cell {
  display: flex;
  align-items: center;
  gap: 8px;
}

.avatar-circle {
  width: 28px;
  height: 28px;
  border-radius: 50%;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  font-weight: 600;
  font-size: 12px;
  background: var(--brand-soft);
  color: var(--brand-soft-text);
  border: 1px solid var(--brand-border);
  flex-shrink: 0;
}

.viewer-meta {
  display: flex;
  flex-direction: column;
  min-width: 0;
  max-width: 100px;
}

.viewer-meta strong {
  font-size: 13px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.viewer-meta time {
  font-size: 11px;
  color: var(--text-muted);
  font-variant-numeric: tabular-nums;
}

.comment-text-cell {
  white-space: pre-wrap;
  overflow-wrap: anywhere;
  line-height: 1.5;
}

.author-reply-box {
  margin-top: 6px;
  font-size: 12px;
  color: var(--text-sub);
  background: #f3f5f8;
  padding: 5px 9px;
  border-radius: 5px;
  overflow-wrap: anywhere;
}

.inline-quick-reply {
  margin-top: 8px;
  padding: 7px 9px;
  background: #f8f9fb;
  border: 1px solid var(--border);
  border-radius: 6px;
  display: flex;
  align-items: center;
  gap: 8px;
}

.quick-reply-input {
  flex: 1;
  min-width: 0;
  height: 28px;
}

.inline-quick-reply .btn-icon,
.row-actions .btn-icon {
  width: 28px;
  height: 28px;
  min-width: 28px;
  min-height: 28px;
}

.video-title-cell {
  font-size: 13px;
  color: var(--text-main);
  overflow-wrap: anywhere;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.video-badge-row {
  margin-top: 5px;
}

.row-actions {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: nowrap;
}

.portal-pagination {
  display: flex;
  align-items: center;
  justify-content: center;
  gap: 14px;
  padding: 14px 16px;
  border-top: 1px solid #f0f2f6;
}

.page-indicator {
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
  text-decoration: none;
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

.btn-primary {
  background: var(--brand);
  border-color: var(--brand);
  color: #ffffff;
}

.btn-primary:hover:not(:disabled) {
  background: var(--brand-hover);
  border-color: var(--brand-hover);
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

.btn-danger-outline {
  background: #ffffff;
  border-color: #f5a8a1;
  color: var(--red);
}

.btn-danger-outline:hover:not(:disabled) {
  background: var(--red-soft);
  border-color: #ef867c;
}

.empty-state-box {
  padding: 40px 20px;
  text-align: center;
  color: var(--text-sub);
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 12px;
}

.empty-state-title {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-main);
}

@media (max-width: 799px) {
  .search-group {
    margin-left: 0;
    width: 100%;
  }
  .search-input {
    flex: 1;
  }
}

@media (max-width: 699px) {
  .comment-portal {
    padding: 0 0 20px;
  }
}

@media (prefers-reduced-motion: reduce) {
  .vp-chevron,
  .is-refreshing {
    transition: none;
  }
}
</style>
