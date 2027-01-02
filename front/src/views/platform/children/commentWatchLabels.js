export const QUEUE_TABS = [
  { id: "failed", label: "发送失败", dotClass: "red", countKey: "failed" },
  { id: "manual", label: "需人工", dotClass: "amber", countKey: "manual" },
  { id: "draft", label: "AI 待确认", dotClass: "green", countKey: "draft" },
  { id: "history", label: "已处理", dotClass: "gray", countKey: "history" },
];

export const HISTORY_FILTERS = [
  { id: "all", label: "全部" },
  { id: "pending_send", label: "待发送" },
  { id: "sent", label: "已发送" },
  { id: "retracted", label: "已撤回" },
  { id: "dismissed", label: "已忽略" },
  { id: "auto_filtered", label: "自动过滤" },
  { id: "invalid", label: "已失效" },
];

export const REASON_META = {
  SAFETY: { key: "SAFETY", cls: "tag-red", text: "安全拦截" },
  NEGATIVE: { key: "NEGATIVE", cls: "tag-red", text: "负面争议" },
  QUESTION: { key: "QUESTION", cls: "tag-amber", text: "含提问" },
  CHAT: { key: "CHAT", cls: "tag-gray", text: "闲聊" },
  UNDECIDED: { key: "UNDECIDED", cls: "tag-gray", text: "系统未判定" },
};

export const SKIP_REASON_LABELS = {
  DELETED: "已删",
  PLAYER_REPLIED: "播放页已回",
  ALREADY_SENT: "已发出",
  ALREADY_QUEUED: "已在排队中",
  STATE_CHANGED: "状态已变更",
  UNSAFE_DRAFT: "触发安全拦截",
};

export function mapReasonCodeToTag(code, isLong = false) {
  if (code === "UNDECIDED") {
    return {
      key: isLong ? "LONG_600" : "UNDECIDED",
      cls: "tag-gray",
      text: isLong ? "超长评 (>600字)" : "系统未判定",
    };
  }
  return REASON_META[code] || null;
}

export function formatSkipReasonLabel(reason) {
  return SKIP_REASON_LABELS[reason] || "";
}

export function formatSkipSummary(skipped) {
  if (!Array.isArray(skipped) || skipped.length === 0) return "";
  const order = ["DELETED", "PLAYER_REPLIED", "ALREADY_SENT", "ALREADY_QUEUED", "STATE_CHANGED", "UNSAFE_DRAFT"];
  const parts = [];
  for (const code of order) {
    const count = skipped.filter((s) => s.reason === code).length;
    if (count > 0) parts.push(`${formatSkipReasonLabel(code)} ${count}`);
  }
  return parts.length > 0 ? `（${parts.join(" · ")}）` : "";
}

export function manualReasonTags(item, forceManual = false) {
  if (!item) return [];
  const isManualCategory = item.category === "MANUAL" || (forceManual && !item.category);
  if (!isManualCategory || item.primaryReason === "AUTO_AT_CHAT") return [];

  const isLong = String(item.content || "").length > 600;
  const tags = [];
  const seenKeys = new Set();
  const pushTag = (tag) => {
    if (!tag || seenKeys.has(tag.key) || tags.length >= 2) return;
    seenKeys.add(tag.key);
    tags.push(tag);
  };

  if (item.primaryReason == null || item.primaryReason === "") {
    pushTag({
      key: "LEGACY_MANUAL",
      cls: "tag-gray",
      text: "历史人工",
      title: "历史人工项（未细分原因）",
    });
  } else {
    const pCode = String(item.primaryReason);
    const sCode = item.secondaryReason ? String(item.secondaryReason) : "";
    pushTag(mapReasonCodeToTag(pCode, isLong));
    if (sCode && sCode !== pCode) {
      pushTag(mapReasonCodeToTag(sCode, isLong));
    }
  }

  if (isLong && !seenKeys.has("LONG_600") && tags.length < 2) {
    pushTag({
      key: "LONG_600",
      cls: "tag-gray",
      text: "超长评 (>600字)",
    });
  }
  return tags.slice(0, 2);
}

export function draftSourceLabel(item) {
  if (item.primaryReason === "FAST_PRAISE_POOL") {
    return { cls: "tag-green", text: "短语池 ¥0" };
  }
  if (item.category === "THANKS") return { cls: "tag-green", text: "内置规则" };
  return { cls: "tag-gray", text: "AI 拟稿" };
}

export function historySourceLabel(item) {
  if (item.state === "DISMISSED" && item.primaryReason === "AUTO_AT_CHAT") {
    return "纯@直通 · ¥0";
  }
  if (item.state === "DISMISSED" && item.primaryReason === "FAST_PRAISE_IGNORE") {
    return "纯水赞直通 · ¥0";
  }
  if (item.primaryReason === "FAST_PRAISE_POOL") {
    return "短语池 ¥0";
  }
  if (item.category === "SUGGESTED") return "AI 拟稿";
  if (item.category === "THANKS") return "内置规则";
  if (item.category === "MANUAL") return "人工处理";
  return "";
}

export function historyStateBadge(item) {
  if (item.state === "RETRACTED") return { cls: "tag-gray", text: "已撤回" };
  if (item.state === "APPROVED") return { cls: "tag-amber", text: "待发送" };
  if (item.state === "SENT") {
    return {
      cls: "tag-green",
      text: item.playerReplied ? "播放页已回" : "已发送",
    };
  }
  if (item.state === "DISMISSED") {
    if (item.primaryReason === "AUTO_AT_CHAT") {
      return { cls: "tag-gray", text: "自动过滤 · 纯@好友" };
    }
    if (item.primaryReason === "FAST_PRAISE_IGNORE") {
      return { cls: "tag-gray", text: "自动过滤 · 纯水赞" };
    }
    return { cls: "tag-gray", text: "已忽略" };
  }
  if (item.state === "INVALID") {
    return item.playerReplied
      ? { cls: "tag-green", text: "播放页已回" }
      : { cls: "tag-amber", text: "已失效" };
  }
  return { cls: "tag-gray", text: item.state || "已处理" };
}

export function watchStateTag(state) {
  if (state === "ACTIVE") return { cls: "tag-brand", text: "值守中" };
  if (state === "PAUSED") return { cls: "tag-amber", text: "已暂停" };
  if (state === "ENDED") return { cls: "tag-gray", text: "72h 已结束" };
  if (state === "STOPPED") return { cls: "tag-gray", text: "已停止" };
  return { cls: "tag-gray", text: "未开启" };
}

export function avatarChar(name) {
  return Array.from(String(name || "用户"))[0] || "用";
}

export function isVideoPublished(row) {
  if (!row || row.videoStatus === undefined || row.videoStatus === null) return true;
  return Number(row.videoStatus) === 2;
}

export function commentWatchBadge(row, { overviewLoaded = true, watchAvailable = true } = {}) {
  if (!isVideoPublished(row)) {
    const status = Number(row.videoStatus);
    if (status === 1) return { cls: "tag-gray", text: "审核中" };
    if (status === 0) return { cls: "tag-gray", text: "已下架" };
    return { cls: "tag-gray", text: "非公开稿件" };
  }
  if (row.authorReplyText && (row.watchItemState === "REVIEW" || row.watchItemState === "FAILED")) {
    return { cls: "tag-green", text: "已回复" };
  }
  if (row.watchItemState === "FAILED") {
    return { cls: "tag-red", text: "发送失败" };
  }
  if (row.watchItemState === "REVIEW" && row.watchCategory === "MANUAL") {
    const reasonTag = REASON_META[row.watchPrimaryReason];
    if (reasonTag && row.watchPrimaryReason !== "UNDECIDED") {
      return { cls: reasonTag.cls, text: reasonTag.text };
    }
    return { cls: "tag-amber", text: "需人工" };
  }
  if (
    row.watchItemState === "REVIEW" &&
    (row.watchCategory === "SUGGESTED" || row.watchCategory === "THANKS")
  ) {
    return { cls: "tag-green", text: "AI 待确认" };
  }
  if (row.watchItemState === "APPROVED") {
    return { cls: "tag-amber", text: "待发送" };
  }
  if (row.authorReplyText || row.watchItemState === "SENT") {
    return { cls: "tag-gray", text: "已回复" };
  }
  if (
    row.watchItemState === "DISMISSED" &&
    (row.watchPrimaryReason === "AUTO_AT_CHAT" ||
      row.watchPrimaryReason === "FAST_PRAISE_IGNORE")
  ) {
    return { cls: "tag-gray", text: "自动过滤" };
  }
  if (row.watchState === "ACTIVE") return { cls: "tag-brand", text: "值守中" };
  if (row.watchState === "PAUSED") return { cls: "tag-amber", text: "已暂停" };
  if (row.watchState === "ENDED") return { cls: "tag-gray", text: "72h 已结束" };
  if (row.watchState === "STOPPED") return { cls: "tag-gray", text: "已停止" };
  if (!overviewLoaded || !watchAvailable) return { cls: "", text: "" };
  return { cls: "tag-gray", text: "未开启" };
}
