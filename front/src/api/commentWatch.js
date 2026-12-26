import request from "@/lib/request";

export const WATCH_UPDATED_EVENT = "echoframe:watch-updated";
const WATCH_UPDATED_CHANNEL = "echoframe:comment-watch";
const WATCH_UPDATED_STORAGE_KEY = "echoframe:comment-watch-updated";
const TAB_INSTANCE_ID = `${Date.now()}-${Math.random().toString(36).slice(2, 10)}`;
let storageNotifySeq = 0;
const GENERIC_AXIOS_ERROR_RE = /^(Network Error|Request failed with status code \d+|timeout of \d+ms exceeded|\[object [^\]]+\])$/i;

export function notifyCommentWatchUpdated(topic = "queue") {
  const normalizedTopic = typeof topic === "string" && topic ? topic : "queue";
  if (typeof window !== "undefined" && typeof window.dispatchEvent === "function") {
    window.dispatchEvent(new CustomEvent(WATCH_UPDATED_EVENT, { detail: { topic: normalizedTopic } }));
  }
  let broadcastSent = false;
  if (typeof BroadcastChannel !== "undefined") {
    try {
      const ch = new BroadcastChannel(WATCH_UPDATED_CHANNEL);
      try {
        ch.postMessage({ ts: Date.now(), senderId: TAB_INSTANCE_ID, topic: normalizedTopic });
        broadcastSent = true;
      } finally {
        try {
          ch.close();
        } catch {
          // ignore close error
        }
      }
    } catch {
      // fall through to localStorage fallback
    }
  }
  try {
    if (!broadcastSent && typeof localStorage !== "undefined") {
      localStorage.setItem(
        WATCH_UPDATED_STORAGE_KEY,
        `${Date.now()}-${++storageNotifySeq}-${TAB_INSTANCE_ID}-${normalizedTopic}`
      );
    }
  } catch {
    // ignore storage quota/privacy restrictions
  }
}

export function subscribeCommentWatchUpdates(handler, options = {}) {
  if (typeof handler !== "function") return () => {};
  const allowedTopics = Array.isArray(options?.topics) && options.topics.length > 0
    ? new Set(options.topics)
    : null;
  const dispatch = (topic) => {
    const t = typeof topic === "string" && topic ? topic : "queue";
    if (allowedTopics && !allowedTopics.has(t)) return;
    handler(t);
  };
  const onEvent = (event) => dispatch(event?.detail?.topic);
  if (typeof window !== "undefined" && typeof window.addEventListener === "function") {
    window.addEventListener(WATCH_UPDATED_EVENT, onEvent);
  }
  let channel = null;
  if (typeof BroadcastChannel !== "undefined") {
    try {
      channel = new BroadcastChannel(WATCH_UPDATED_CHANNEL);
      channel.onmessage = (event) => {
        if (event?.data?.senderId === TAB_INSTANCE_ID) return;
        dispatch(event?.data?.topic);
      };
    } catch {
      channel = null;
    }
  }
  const onStorage = (event) => {
    if (event && event.key === WATCH_UPDATED_STORAGE_KEY) {
      const raw = typeof event.newValue === "string" ? event.newValue : "";
      if (!raw) return;
      const parts = raw.split("-");
      const maybeTopic = parts.length >= 4 ? parts[parts.length - 1] : "queue";
      dispatch(maybeTopic);
    }
  };
  if (typeof window !== "undefined" && typeof window.addEventListener === "function") {
    window.addEventListener("storage", onStorage);
  }
  return () => {
    if (typeof window !== "undefined" && typeof window.removeEventListener === "function") {
      window.removeEventListener(WATCH_UPDATED_EVENT, onEvent);
      window.removeEventListener("storage", onStorage);
    }
    if (channel) {
      try {
        channel.close();
      } catch {
        // ignore close error
      }
      channel = null;
    }
  };
}

export function isAbortError(error) {
  if (!error) return false;
  return (
    error.name === "CanceledError" ||
    error.name === "AbortError" ||
    error.code === "ERR_CANCELED"
  );
}

export function extractRequestError(error, fallback = "操作失败，请重试") {
  if (typeof error === "string" && error.trim()) {
    return error.trim();
  }
  const responseMsg = error?.response?.data?.message;
  if (typeof responseMsg === "string") {
    const trimmed = responseMsg.trim();
    if (trimmed && !GENERIC_AXIOS_ERROR_RE.test(trimmed)) {
      return trimmed;
    }
  }
  const rawMsg = typeof error?.message === "string" ? error.message.trim() : "";
  if (rawMsg && !GENERIC_AXIOS_ERROR_RE.test(rawMsg)) {
    return rawMsg;
  }
  return fallback;
}

export function isImeComposing(event) {
  return Boolean(event && (event.isComposing || event.keyCode === 229));
}


let bodyScrollLockCount = 0;
let savedBodyOverflow = "";

export function lockBodyScroll() {
  if (typeof document === "undefined" || !document.body) return;
  if (bodyScrollLockCount === 0) {
    savedBodyOverflow = document.body.style.overflow;
    document.body.style.overflow = "hidden";
  }
  bodyScrollLockCount += 1;
}

export function unlockBodyScroll() {
  if (typeof document === "undefined" || !document.body) return;
  if (bodyScrollLockCount <= 0) {
    bodyScrollLockCount = 0;
    return;
  }
  bodyScrollLockCount -= 1;
  if (bodyScrollLockCount === 0) {
    document.body.style.overflow = savedBodyOverflow;
    savedBodyOverflow = "";
  }
}

export function trapDialogTabKey(container, event) {
  if (!event || event.key !== "Tab" || !container || typeof container.querySelectorAll !== "function") {
    return false;
  }
  const candidates = Array.from(
    container.querySelectorAll(
      'button:not([disabled]), [href], input:not([disabled]):not([type="hidden"]), select:not([disabled]), textarea:not([disabled]), [tabindex]:not([tabindex="-1"])'
    )
  ).filter((el) => {
    if (!el || el.getAttribute?.("aria-hidden") === "true") return false;
    if (el.closest?.('[aria-hidden="true"], [hidden], [inert]')) return false;
    if (typeof window !== "undefined" && typeof window.getComputedStyle === "function") {
      try {
        let node = el;
        while (node && node.nodeType === 1) {
          const style = window.getComputedStyle(node);
          if (style && (style.display === "none" || style.visibility === "hidden")) return false;
          node = node.parentElement;
        }
      } catch {
        // ignore in mock DOM environments
      }
    }
    return true;
  });
  if (candidates.length === 0) {
    event.preventDefault();
    container.focus?.();
    return true;
  }
  const first = candidates[0];
  const last = candidates[candidates.length - 1];
  const active = typeof document !== "undefined" ? document.activeElement : null;
  if (event.shiftKey) {
    if (!active || active === first || !container.contains(active)) {
      event.preventDefault();
      last.focus?.();
      return true;
    }
  } else if (!active || active === last || !container.contains(active)) {
    event.preventDefault();
    first.focus?.();
    return true;
  }
  return false;
}

export function parseWatchDateMs(value) {
  if (value === null || value === undefined || value === "") return NaN;
  if (value instanceof Date) return value.getTime();
  if (typeof value === "number") return Number.isFinite(value) ? value : NaN;
  const raw = String(value).trim();
  if (!raw) return NaN;
  const normalized = /^\d{4}-\d{2}-\d{2}\s+\d{2}:\d{2}/.test(raw)
    ? raw.replace(/^(\d{4}-\d{2}-\d{2})\s+/, "$1T")
    : raw;
  return Date.parse(normalized);
}

export function formatRemainingHours(endsAt, nowMs = Date.now()) {
  if (endsAt === null || endsAt === undefined || endsAt === "") return "72h";
  const endMs = parseWatchDateMs(endsAt);
  if (Number.isNaN(endMs)) return "72h";
  const hours = Math.max(0, Math.ceil((endMs - nowMs) / 3600000));
  return `${hours}h`;
}

export function formatDurationLabel(seconds) {
  const num = Number(seconds);
  if (!Number.isFinite(num) || num <= 0) return "00:00";
  const total = Math.floor(num);
  const hrs = Math.floor(total / 3600);
  const mins = Math.floor((total % 3600) / 60);
  const secs = total % 60;
  if (hrs > 0) {
    return `${hrs}:${String(mins).padStart(2, "0")}:${String(secs).padStart(2, "0")}`;
  }
  return `${String(mins).padStart(2, "0")}:${String(secs).padStart(2, "0")}`;
}

export function formatWatchTime(value) {
  if (!value) return "";
  const ms = parseWatchDateMs(value);
  if (Number.isNaN(ms)) return String(value);
  const parsed = new Date(ms);
  const now = new Date();
  const sameYear = parsed.getFullYear() === now.getFullYear();
  const sameDay =
    sameYear &&
    parsed.getMonth() === now.getMonth() &&
    parsed.getDate() === now.getDate();
  if (sameDay) {
    const hm = parsed.toLocaleString("zh-CN", {
      hour: "2-digit",
      minute: "2-digit",
      hour12: false,
      hourCycle: "h23",
    });
    return `今天 ${hm}`;
  }
  return parsed.toLocaleString("zh-CN", {
    ...(sameYear ? {} : { year: "numeric" }),
    month: "2-digit",
    day: "2-digit",
    hour: "2-digit",
    minute: "2-digit",
    hour12: false,
    hourCycle: "h23",
  });
}

function reqOptions(options = {}) {
  const extra = {};
  if (options.signal) extra.signal = options.signal;
  if (options.authUserId !== undefined) extra.authUserId = options.authUserId;
  return extra;
}

function encodeId(id) {
  return encodeURIComponent(String(id));
}

export function fetchCreatorVideos({ page = 1, status } = {}, options = {}) {
  const params = { page };
  if (status !== undefined && status !== null && status !== "") {
    params.status = status;
  }
  return request({
    url: "/creator/videos",
    method: "GET",
    params,
    ...reqOptions(options),
  });
}

export function updateCreatorVideo(videoId, data, options = {}) {
  return request({
    url: `/creator/videos/${encodeId(videoId)}`,
    method: "PATCH",
    data,
    ...reqOptions(options),
  });
}

export function updateCreatorVideoStatus(videoId, data, options = {}) {
  return request({
    url: `/creator/videos/${encodeId(videoId)}/status`,
    method: "PUT",
    data,
    ...reqOptions(options),
  });
}

export function deleteCreatorVideo(videoId, options = {}) {
  return request({
    url: `/creator/videos/${encodeId(videoId)}`,
    method: "DELETE",
    ...reqOptions(options),
  });
}

export function fetchCreatorFeedback(
  { source = "COMMENT", page = 1, videoId = "", replyStatus = "all", keyword = "" } = {},
  options = {}
) {
  const params = { source, page };
  if (source === "COMMENT") {
    params.videoId = videoId && videoId !== "all" ? String(videoId) : "";
    params.replyStatus = replyStatus || "all";
    params.keyword = keyword || "";
  }
  return request({
    url: "/creator/feedback",
    method: "GET",
    params,
    ...reqOptions(options),
  });
}

export function deleteCreatorFeedback(source, itemId, options = {}) {
  return request({
    url: `/creator/feedback/${encodeId(source)}/${encodeId(itemId)}`,
    method: "DELETE",
    ...reqOptions(options),
  });
}

export function replyCreatorComment(commentId, { videoId, content }, options = {}) {
  return request({
    url: `/creator/comments/${encodeId(commentId)}/reply`,
    method: "POST",
    data: {
      videoId: String(videoId),
      content: String(content ?? ""),
    },
    ...reqOptions(options),
  });
}

export function fetchCommentWatchVideos(options = {}) {
  return request({
    url: "/creator/comment-watch/videos",
    method: "GET",
    ...reqOptions(options),
  });
}

export function fetchVideoCommentWatch(
  videoId,
  query = {},
  options = {}
) {
  const q = query || {};
  const hasBefore = q.before !== null && q.before !== undefined && q.before !== "";
  const hasExplicitTab = q.tab !== undefined && q.tab !== null && q.tab !== "";
  const hasExplicitPage = q.page !== undefined && q.page !== null;
  const params = {
    hidePlayerReplied: Boolean(q.hidePlayerReplied),
    historyFilter: q.historyFilter || "all",
  };
  if (hasBefore) {
    params.before = String(q.before);
    if (hasExplicitTab) params.tab = q.tab;
    if (hasExplicitPage) params.page = q.page;
  } else {
    params.tab = hasExplicitTab ? q.tab : "auto";
    params.page = hasExplicitPage ? q.page : 1;
  }
  return request({
    url: `/creator/videos/${encodeId(videoId)}/comment-watch`,
    method: "GET",
    params,
    ...reqOptions(options),
  });
}

export function setVideoCommentWatchEnabled(videoId, enabled, options = {}) {
  return request({
    url: `/creator/videos/${encodeId(videoId)}/comment-watch`,
    method: "PUT",
    data: { enabled: Boolean(enabled) },
    ...reqOptions(options),
  });
}

export function approveCommentWatchItem(videoId, commentId, text, options = {}) {
  return request({
    url: `/creator/videos/${encodeId(videoId)}/comment-watch/${encodeId(commentId)}/approve`,
    method: "POST",
    data: { text: String(text ?? "") },
    ...reqOptions(options),
  });
}

export function dismissCommentWatchItem(videoId, commentId, options = {}) {
  return request({
    url: `/creator/videos/${encodeId(videoId)}/comment-watch/${encodeId(commentId)}/dismiss`,
    method: "POST",
    ...reqOptions(options),
  });
}

export function batchApproveCommentWatch(videoId, items, options = {}) {
  return request({
    url: `/creator/videos/${encodeId(videoId)}/comment-watch/batch-approve`,
    method: "POST",
    data: {
      items: (items || []).map((item) => ({
        commentId: String(item.commentId),
        text: String(item.text ?? ""),
      })),
    },
    ...reqOptions(options),
  });
}

export function batchDismissCommentWatch(videoId, commentIdsOrOptions, options = {}) {
  let data;
  if (Array.isArray(commentIdsOrOptions)) {
    data = {
      commentIds: commentIdsOrOptions.map((id) => String(id)),
    };
  } else if (commentIdsOrOptions && typeof commentIdsOrOptions === "object") {
    data = {};
    if (Array.isArray(commentIdsOrOptions.commentIds)) {
      data.commentIds = commentIdsOrOptions.commentIds.map((id) => String(id));
    }
    if (commentIdsOrOptions.dismissChatAll !== undefined) {
      data.dismissChatAll = Boolean(commentIdsOrOptions.dismissChatAll);
    }
  } else {
    data = { commentIds: [] };
  }
  return request({
    url: `/creator/videos/${encodeId(videoId)}/comment-watch/batch-dismiss`,
    method: "POST",
    data,
    ...reqOptions(options),
  });
}

export function batchUndoCommentWatch(videoId, { commentIds, opType, batchKey }, options = {}) {
  return request({
    url: `/creator/videos/${encodeId(videoId)}/comment-watch/batch-undo`,
    method: "POST",
    data: {
      commentIds: (commentIds || []).map((id) => String(id)),
      opType: String(opType),
      batchKey: batchKey == null ? "" : String(batchKey),
    },
    ...reqOptions(options),
  });
}

export function fetchCommentWatchPendingImpact(videoId, options = {}) {
  return request({
    url: `/creator/videos/${encodeId(videoId)}/comment-watch/pending-impact`,
    method: "GET",
    ...reqOptions(options),
  });
}

export function stopVideoCommentWatch(videoId, options = {}) {
  return request({
    url: `/creator/videos/${encodeId(videoId)}/comment-watch/stop`,
    method: "POST",
    ...reqOptions(options),
  });
}

export function retryCommentWatchItem(videoId, commentId, text, options = {}) {
  return request({
    url: `/creator/videos/${encodeId(videoId)}/comment-watch/items/${encodeId(commentId)}/retry`,
    method: "POST",
    data: { text: String(text ?? "") },
    ...reqOptions(options),
  });
}

export function archiveWatchItem(videoId, commentId, signalOrOptions = {}) {
  const opts =
    signalOrOptions &&
    typeof signalOrOptions === "object" &&
    (typeof signalOrOptions.aborted === "boolean" ||
      (typeof AbortSignal !== "undefined" && signalOrOptions instanceof AbortSignal))
      ? { signal: signalOrOptions }
      : signalOrOptions || {};
  return request({
    url: `/creator/videos/${encodeId(videoId)}/comment-watch/items/${encodeId(commentId)}/archive`,
    method: "POST",
    ...reqOptions(opts),
  });
}
