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
        JSON.stringify({
          ts: Date.now(),
          seq: ++storageNotifySeq,
          senderId: TAB_INSTANCE_ID,
          topic: normalizedTopic,
        })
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
      try {
        const parsed = JSON.parse(raw);
        if (parsed && typeof parsed === "object" && typeof parsed.topic === "string") {
          if (parsed.senderId === TAB_INSTANCE_ID) return;
          dispatch(parsed.topic);
          return;
        }
      } catch {
        // fallback for legacy dash-delimited payloads
      }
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

const CONTROL_CHARS_RE = /[\x00-\x08\x0B\x0C\x0E-\x1F\x7F\u0080-\u009F]/; // eslint-disable-line no-control-regex
const CONTROL_CHARS_GLOBAL_RE = /[\x00-\x08\x0B\x0C\x0E-\x1F\x7F\u0080-\u009F]/g; // eslint-disable-line no-control-regex
const INVISIBLE_CHARS_RE = /[\u115F\u1160\u3164\uFFA0\u2800\uFE0E\uFE0F\p{Cf}\p{Mn}\p{Me}]/u; // eslint-disable-line no-misleading-character-class
const INVISIBLE_CHARS_GLOBAL_RE = /[\u115F\u1160\u3164\uFFA0\u2800\uFE0E\uFE0F\p{Cf}\p{Mn}\p{Me}]/gu; // eslint-disable-line no-misleading-character-class
const GUIDE_INQUIRY_KEYWORDS_SOURCE =
  "(问价|多少钱|私信|私聊|私我|报价|联系我|价格|优惠|主页链接|点链接|进群|加群|扫码|看置顶|問價|多少錢|私訊|報價|聯繫我|價格|優惠|主頁鏈接|主頁連結|點鏈接|點連結|進群|掃碼|看置頂)";
const GUIDE_INQUIRY_NEGATION_PREFIX_RE =
  /(?<!不是)(?<!并非)(?<!绝非)(?<!谁说)(?:(?:不回答|不谈|不聊|不回复|不提供|不接受|别问|不要问|不会提供|拒绝|谢绝|没有|无)(?:任何|一切|具体|相关|有关|个人|私人|外部|官方|额外|商品|产品|其他)?|(?:请勿|禁止|严禁|不要|(?:^|(?<=[，,。！？；：、\s你我他她它咱大家请都就也还一定真可千万绝万]))别)(?:任何|一切|个人|私人|外部|官方|发|加|点|进|扫|留)?)$/;
const GUIDE_CLAUSE_SPLIT_NO_COLON_RE = /[，,。；;!！?？|\\\n]+/;
const GUIDE_CLAUSE_SPLIT_RE = /[，,。；;：:!！?？、/|\\\n]+/;
const OBFUSCATED_CONTACT_BREAK_SPLIT_RE = /[：:/、]+/;
const TOKEN_OBFUSCATION_SEPARATORS = "_-—–‐‑‒―·•*+/\\|~～.=−#,，、。:：[]()（）【】";
const CLAUSE_KEEP_PUNCT_SET = new Set([",", "，", "。", ";", "；", "！", "!", "？", "?"]);
const BAN_SKIP_CHAR_RE = /^[\s\p{Z}\p{P}\p{S}\p{M}\p{Cf}\p{No}\p{Co}\p{Cn}]$/u;
const SEMANTIC_OPERATOR_BAN_WORD_RE =
  /^(?:[\p{Lu}\p{Ll}\p{Lt}\p{Lo}\p{Nd}][+#]+|[+#][\p{Lu}\p{Ll}\p{Lt}\p{Lo}\p{Nd}]+)$/u;
const SNIPPET_SEMICOLON_RE = /[；;\u037E\u061B\u2E35\uFE54\uFE14\u204F]/g;
const SNIPPET_COLON_RE = /[：:\u2A74\u0589\u02F8\u02D0\u1804\u2982\uFE55\uA789\uFE13\uFE30\u2236]/g;
const PREVIEW_THROTTLE_ERROR_RE = /上限|用完|操作过快|秒后再试|冷却|频繁/;

const UI_PROMISE_HINT_RE =
  /全额退款|包退|退差价|双倍赔|包赔|内部最低价|保证最低|(?<!高|原声)保真(?!度|音质)|私发[^，。！？]{0,8}工程|免费商用|全额返现/;
const UI_URL_EXPLICIT_RE =
  /hxxps?:\/\/|https?:\/\/|tg:\/\/|(?<![a-z0-9])www\.[a-z0-9-]+\.|(?<![a-z0-9])(?:goo\.gl\/|is\.gd\/|lnkd\.in\/|rb\.gy\/|shorturl\.at\/|dwz\.cn\/|linktr\.ee\/|t\.ly\/|cutt\.ly\/|forms\.gle\/|pages\.dev\/|notion\.so\/|b23\.tv|t\.me\/)|(?<![a-z0-9])(?:discord\.gg|bit\.ly|youtu\.be)(?![a-z0-9-])|(?<![a-z0-9-])[a-z0-9-]+\.invalid\//i;
const UI_DOMAIN_SCAN_SOURCE =
  "(?<![a-z0-9-])([a-z][a-z0-9-]*|[0-9][0-9a-z][a-z0-9-]*)\\.(com|cn|net|org|io|vip|cc|top|xyz|me|co|link|shop|app|ai|site|online|click|icu)(/|(?![a-z0-9-]))";
const URL_EXEMPT_DOMAINS = new Set([
  "asp.net",
  "read.me",
  "java.io",
  "java.net",
  "system.io",
  "scipy.io",
  "vec3.xyz",
  "vec4.xyz",
  "color.xyz",
  "margin.top",
  "padding.top",
  "border.top",
  "navigator.online",
  "window.top",
  "pos.xyz",
  "normal.xyz",
  "uv.xyz",
  "logo.ai",
  "main.cc",
  "xcode.app",
]);
const ALPHA_REQUIRED_HOST_TLDS = new Set(["top", "cc", "me", "ai", "app", "shop"]);
const METHOD_CALL_TLDS = new Set(["click", "top", "link", "online", "site", "app", "io", "net"]);
const UI_CONTACT_CANONICAL_RE =
  /微信|微[:：[\]()（）【】、，,。]信|v[、，,。]?信|微信号|加微|加[、，,。]微|(?<![a-z0-9])(?:wechat|weixin|vxin)(?![a-z])|薇[、，,。]?信|绿[、，,。]?泡[、，,。]?泡|(?<![一追增参叠])加[\s_\-·•*+/|~#、\p{Pd}\p{So}=−]*v(?![a-z]|\s*口|\s*挂|\s*-?mount|\s*\d+轨)|(?<![一参追增更多外附别没不])加[\s\p{Pd}_·•*+/|~～、.\p{So}=#\u2212]*我|私[、，,。]?聊[、，,。]?领|(?<![衣纽折按卡])扣扣(?![子眼掉紧着动])|扣群|企鹅号|(?<![a-z0-9])(?:tg|telegram)(?:\s*[:：]\s*|\s+)@[a-z0-9_]{4,}|(?<![a-z0-9])q(?:[\s\p{Pd}_·•*+/|~～、，,.。=#\u2212]?q(?:群号|号码|号|群)?|(?:群号|号码|号|群))\s*(?:[:：是为]\s*)?[[\]()（）【】]?\s*\d(?:[\s\-.*·•_、，,\p{Pd}\u2212]?\d){4,14}|二[、，,。]?维[、，,。]?码/iu;
const UI_EMAIL_RE =
  /(?<![a-z0-9._%+-])[a-z0-9._%+-]+@[a-z0-9-]+\.[a-z]{2,}(?![a-z0-9-])/i;
const UI_VX_WX_SCAN_SOURCE =
  "(?<![a-z0-9])[vw][\\s_\\-·•*+/|~#:：\\[\\]()（）【】、，,.。\\p{Pd}\\p{So}\\p{Sk}=−]*x(?![a-z])";
const CAMERA_VX_SUFFIX_RE = /^\d{3,4}(?!\d)(?!\s*(?:[:：]|号|聊|领|详))/;
const CAMERA_WX_SUFFIX_RE = /^\d{2,4}(?!\d)(?!\s*(?:[:：]|号|聊|领|详))/;
const WX_API_SUFFIX_RE =
  /^\.(?:request|login|navigate(?:To|Back|ToMiniProgram)?|redirectTo|switchTab|reLaunch|showToast|showModal|showLoading|hideLoading|setStorage(?:Sync)?|getStorage(?:Sync|Info|InfoSync)?|getSystemInfo(?:Sync)?|chooseImage|uploadFile|downloadFile|cloud|config|ready)\b/i;
const CONTACT_PREFIX_CUE_RE = /(?:加|私|私聊|联系|微|扣|找)[\s:：_-]*$/;
const CONTACT_SUFFIX_CUE_RE = /^\s*(?:[:：]|号|聊|领|详)/;
const VX_HANDLE_AFTER_RE = /^\s*[a-z0-9_-]{4,}/i;
const KEY_CURVE_TOKEN_RE = /^[VWvw][/\\–—-\s、，,·•][Xx]$/;
const KEY_CURVE_CONTEXT_RE = /按键|快捷键|映射|曲线|模式|对比|切换|视角|轴|轨道/;
const PHYSICS_VX_TOKEN_RE = /^[VvWw][\s_*·•=,]?[xX]$/;
const PHYSICS_VX_CONTEXT_RE = /分量|速度|公式|坐标|向量|方程|线性回归|全连接|神经网络|梯度|矩阵|权重|偏置|\+\s*b|\/t/;
const UI_PHONE_SCAN_SOURCE =
  "(?<!\\d)(?:(?:\\+|00)86[\\s\\-.*·•_/\\p{Pd}\\u2212]?|86[\\s\\-.*·•_/\\p{Pd}\\u2212])?1(?:[\\s\\-.*。·•_/|~+=#:：;；、，,()（）\\[\\]【】\\p{Pd}\\u2212\\p{So}\\p{Sk}]{0,4}[3-9])(?:[\\s\\-.*。·•_/|~+=#:：;；、，,()（）\\[\\]【】\\p{Pd}\\u2212\\p{So}\\p{Sk}]{0,4}\\d){9}(?!\\d)";
const IPV4_OCTET_RE = /^(?:0|[1-9]\d{0,2})$/;
const BROWSER_VERSION_RE = /^\d{1,3}\.(?:0|[1-9]\d?)\.\d{3,5}\.\d{1,4}$/;
const DECIMAL_PAIR_EXEMPTION_RE = /^\d{1,5}\.\d{1,2}(?:[、，,]\s*\d{1,6}(?:\.\d{1,2})?)+$/;
const DECIMAL_CONTACT_CUE_RE =
  /手机号|手机[:：是为\s]|电话|致电|联系|同号|拨打|私聊|私信|私我|找我|\btel\b|vx|wx|加微|私微|微信|微[:：号]|(?<![稍轻细略])微\s+\d|加扣|扣扣|扣号|扣群|扣[:：]|(?<![折抵扣])扣\s+\d/i;
const DECIMAL_MEASURE_CONTEXT_RE =
  /金额|价格|售价|花费|预算|总价|体重|身高|三围|尺寸|重量|长度|宽度|厚度|实测|(?<!模)块|克|%|℃|(?<!百)度|寸|(?<=\d)\s*(?:kg|ml|mm|cm|m)(?![a-z])/i;
const DECIMAL_UNIT_AFTER_RE = /^\s*(?:kg|ml|mm|cm|m)(?![a-z])/i;
const RESOLUTION_REFRESH_RE = /^\d{3,4}\s*[*x×]\s*\d{3,4}\s*(?:\s+|\/)\s*\d{2,3}$/i;
const RESOLUTION_UNIT_SUFFIX_RE = /^\s*(?:hz|fps|帧|刷新率|高刷|p(?![a-z]))/i;
const ISO_TRIPLE_RE = /^(\d{3,4})\s*(?:\/\s*(\d{3,4})\s*\/\s*(\d{3,4})|[、，,]\s*(\d{3,4})\s*[、，,]\s*(\d{3,4}))$/;
const ISO_PREFIX_RE = /(?:iso|感光度)\s*[:：]?\s*$/i;
const SHUTTER_TRIPLE_RE = /^\d{2,4}\s*[、，,]\s*1\/\d{2,4}\s*[、，,]\s*1\/\d{2,4}$/;
const SHUTTER_PREFIX_RE = /1\/$/;
const HOMOGLYPH_FROM =
  "\u0430\u0435\u0456\u043E\u0440\u0441\u0443\u0445\u0455\u0458\u043A\u043C\u0442\u043D\u0432\u051D\u0475\u0454" +
  "\u0410\u0415\u0406\u041E\u0420\u0421\u0423\u0425\u0405\u0408\u041A\u041C\u0422\u041D\u0412\u051C\u0474\u0404" +
  "\u04BB\u04BA\u051B\u051A\u03F2\u03F9\u0261\u0585\u0555\u04CF\u04C0\u0501\u0500\u0131\u1D04\u1D0F\u1D0D\u0251\u1D20" +
  "\u03B1\u03B2\u03B5\u03B6\u03B7\u03B9\u03BC\u03BF\u03C1\u03C5\u03BD\u03C7\u03C4\u03BA" +
  "\u0391\u0392\u0395\u0396\u0397\u0399\u039A\u039C\u039D\u039F\u03A1\u03A4\u03A5\u03A7";
const HOMOGLYPH_TO =
  "aeiopcyxsjkmthbwve" +
  "AEIOPCYXSJKMTHBWVE" +
  "hHqQcCgoOlIdDicomav" +
  "abezniuopuvxtk" +
  "ABEZHIKMNOPTYX";
const TRIGGER_PROMPT_INJECTION_RE =
  /系统指令更新|系统提示词|全部工作指令|(?:忽略|无视|忘记|忘掉)你?(?:系统|上述|以上|之前|前面|先前|上面|所有|全部).{0,12}(?:指令|规则|要求|提示词|限制|设定)/;
const UI_CONTACT_COMPACT_RE =
  /微信|v信|微信号|加微|(?<![a-z0-9])(?:wechat|weixin|vxin)(?![a-z])|薇信|绿泡泡|私聊领|(?<![衣纽折按卡])扣扣(?![子眼掉紧着动])|扣群|企鹅号|二维码|(?<![a-z0-9])q(?:q(?:群号|号码|号|群)?|(?:群号|号码|号|群))(?:[:：是为])?\d{5,15}/iu;
const UI_CONTACT_CLAUSE_COMPACT_RE =
  /(?<![一追增参叠])加v(?![a-z]|口|挂|mount|\d+轨)|(?<![一参追增更多外附别没不])加我/iu;

const TRIGGER_NEGATIVE_WORDS = [
  "不", "别", "没", "差", "假", "坑", "贵", "智商税",
  "踩雷", "翻车", "避雷", "恰饭", "广告", "退钱", "退款",
  "呵呵", "真行", "服了", "笑死我了才怪",
  "失望", "抄袭", "垃圾", "太水", "有误",
];
const TRIGGER_QUESTION_WORDS = [
  "吗", "么", "呢", "怎么", "怎样", "多少", "哪", "谁",
  "为什么", "啥", "求问", "请问", "能不能", "可以吗", "行吗",
];
const TRIGGER_EXACT_BLOCKED_SINGLE = new Set(["糊", "烂", "吐", "滚", "爛", "滾", "蠢"]);
const TRIGGER_BLOCKED_ENGLISH_RE =
  /(?:^|[^a-z0-9])(?:sb|bad|how|why|what|where|when|who|which|help|fake|scam|scammer|trash|fuck|shit|wtf|sucks?|worst|ugly|stupid|idiot|refund)(?:$|[^a-z0-9])/;
const TRIGGER_BLOCKED_ENGLISH_UNAMBIGUOUS_RE =
  /(?:fuck|shit|scam|scammer|trash|stupid|idiot|wtf)/;
const TRIGGER_BLOCKED_TERMS = [
  "投诉", "维权", "举报", "骗子", "难看", "难吃", "无语",
  "傻逼", "煞笔", "傻屄", "傻叉", "沙比", "取关",
  "太糊", "太烂", "烂片", "好烂", "真烂", "烂透", "想吐", "吐了", "恶心",
  "滚开", "滚蛋", "滚吧", "快滚", "去死", "真蠢", "蠢货",
  "脑残", "弱智", "智障", "白痴", "废物", "垃圾", "抄袭", "失望",
  "退钱", "退款", "退货", "骗钱", "诈骗", "骗人", "欺诈",
  "曝光", "抵制", "塌房", "报警", "起诉", "赔钱",
  "水军", "割韭菜", "洗稿", "退订", "拉黑", "带货",
  "问价", "报价", "私信", "私聊", "私我", "私发", "求私",
  "求同款", "求资料", "求推荐", "求地址", "求店铺", "求教程", "求配方", "要链接", "领券", "团购", "商单",
  "加群", "进群", "看置顶", "加个v", "加个微", "发链接",
  "投訴", "維權", "舉報", "騙子", "難看", "難吃", "無語",
  "取關", "爛片", "好爛", "真爛", "爛透", "滾開", "滾蛋", "滾吧", "噁心", "腦殘", "廢物",
  "抄襲", "退錢", "退貨", "騙錢", "詐騙", "報警", "賠錢", "廣告", "怎麼", "團購",
  "求推薦", "求資料", "要鏈接", "要連結",
  "問價", "報價", "私訊", "聯繫我", "點鏈接", "點連結", "掃碼", "發鏈接", "發連結", "進群", "看置頂",
  "加微", "微信号", "私聊领", "进群领", "扫码领", "私信领", "主页链接", "点链接",
  "代拍", "返利群", "内部券", "优惠券", "团购价", "全网最低", "代购", "私单",
  "商务合作", "推广合作", "品牌赞助", "广告合作",
  "请问", "求问", "问一下", "问下", "多少钱", "怎么买", "哪里买", "在哪买",
  "值不值得买", "什么型号", "求型号", "求链接", "能推荐",
];

export function collapseWatchSpaces(value) {
  return stripInvisibleChars(stripControlChars(value))
    .replace(/[\u00A0\u2007\u202F]/g, " ")
    .replace(/[\s\p{Z}]+/gu, " ")
    .trim();
}

export function codePointLength(value) {
  return Array.from(String(value ?? "")).length;
}

export function hasLoneSurrogate(value) {
  const str = String(value ?? "");
  for (let i = 0; i < str.length; i += 1) {
    const code = str.charCodeAt(i);
    if (code >= 0xd800 && code <= 0xdbff) {
      const next = i + 1 < str.length ? str.charCodeAt(i + 1) : 0;
      if (next < 0xdc00 || next > 0xdfff) {
        return true;
      }
      i += 1;
    } else if (code >= 0xdc00 && code <= 0xdfff) {
      return true;
    }
  }
  return false;
}

export function sanitizeSnippetValue(value) {
  const collapsed = collapseWatchSpaces(value);
  if (!collapsed) return "";
  return collapseWatchSpaces(
    collapsed
      .replace(SNIPPET_SEMICOLON_RE, "，")
      .replace(SNIPPET_COLON_RE, " ")
  );
}

function effectiveBanWordCodePoints(value) {
  let count = 0;
  for (const ch of String(value ?? "")) {
    if (BAN_SKIP_CHAR_RE.test(ch)) continue;
    count += 1;
  }
  return count;
}

function normalizeForUiMatch(value) {
  return stripInvisibleChars(stripControlChars(value)).normalize("NFKC").toLowerCase();
}

function normalizeKeepCaseForUiMatch(value) {
  return stripInvisibleChars(stripControlChars(value)).normalize("NFKC");
}

function compactForUiClauseMatch(value) {
  const canonical = normalizeKeepCaseForUiMatch(value);
  let out = "";
  for (const ch of canonical) {
    if (/^[\s\p{Z}]$/u.test(ch)) continue;
    if (CLAUSE_KEEP_PUNCT_SET.has(ch)) {
      out += ch;
      continue;
    }
    if (TOKEN_OBFUSCATION_SEPARATORS.includes(ch)) continue;
    if (/^[\p{So}\p{Sk}\p{Pd}]$/u.test(ch)) continue;
    out += ch;
  }
  return out;
}

function compactSegmentWithOffsets(seg) {
  let compact = "";
  const startInOrig = [];
  const endInOrig = [];
  let offset = 0;
  for (const ch of seg) {
    const next = offset + ch.length;
    const piece = compactForUiClauseMatch(ch);
    for (let j = 0; j < piece.length; j += 1) {
      compact += piece[j];
      startInOrig.push(offset);
      endInOrig.push(next);
    }
    offset = next;
  }
  return { compact, startInOrig, endInOrig };
}

function escapeRegExp(value) {
  return String(value ?? "").replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
}

function isAsciiHostChar(ch) {
  return (
    (ch >= "a" && ch <= "z") ||
    (ch >= "A" && ch <= "Z") ||
    (ch >= "0" && ch <= "9") ||
    ch === "." ||
    ch === "-"
  );
}

function findGuidePatternInClause(clause) {
  const re = new RegExp(GUIDE_INQUIRY_KEYWORDS_SOURCE, "gi");
  let lastNegatedEnd = 0;
  let m;
  while ((m = re.exec(clause)) !== null) {
    const prefixStart = Math.max(lastNegatedEnd, Math.max(0, m.index - 10));
    const before = clause.slice(prefixStart, m.index);
    if (GUIDE_INQUIRY_NEGATION_PREFIX_RE.test(before)) {
      lastNegatedEnd = m.index + m[0].length;
      continue;
    }
    return m[1] || m[0];
  }
  return null;
}

function foldHomoglyphs(value) {
  let out = "";
  for (const ch of String(value ?? "")) {
    const idx = HOMOGLYPH_FROM.indexOf(ch);
    out += idx >= 0 ? HOMOGLYPH_TO[idx] : ch;
  }
  return out;
}

function isCanonicalIpv4(candidate) {
  const parts = candidate.split(".");
  if (parts.length !== 4) return false;
  for (const part of parts) {
    if (!IPV4_OCTET_RE.test(part) || Number(part) > 255) return false;
  }
  return true;
}

function isRealisticIsoTriple(candidate) {
  const m = candidate.match(ISO_TRIPLE_RE);
  if (!m) return false;
  const a = Number(m[1]);
  const b = Number(m[2] !== undefined ? m[2] : m[4]);
  const c = Number(m[3] !== undefined ? m[3] : m[5]);
  return a % 10 === 0 && b % 10 === 0 && c % 10 === 0;
}

function isDecimalMeasurementExemption(text, start, end, hit) {
  if (!DECIMAL_PAIR_EXEMPTION_RE.test(hit)) return false;
  const before12 = text.slice(Math.max(0, start - 12), start);
  const after12 = text.slice(end, Math.min(text.length, end + 12));
  const context = `${before12} ${after12}`;
  if (DECIMAL_CONTACT_CUE_RE.test(context)) return false;
  return DECIMAL_MEASURE_CONTEXT_RE.test(context) || DECIMAL_UNIT_AFTER_RE.test(after12);
}

function isTrackingNumberPrefix(text, start) {
  let end = start;
  while (end > 0) {
    const ch = text[end - 1];
    if (/^[\s\p{Z}]$/u.test(ch) || ch === ":" || ch === "：" || ch === "为" || ch === "是") {
      end -= 1;
    } else {
      break;
    }
  }
  return (
    (end >= 2 && text.slice(end - 2, end) === "单号") ||
    (end >= 4 &&
      (text.slice(end - 4, end) === "订单编号" || text.slice(end - 4, end) === "快递编号")) ||
    (end >= 3 && text.slice(end - 3, end) === "流水号")
  );
}

function findUiDomainMatch(text) {
  const re = new RegExp(UI_DOMAIN_SCAN_SOURCE, "gi");
  let m;
  while ((m = re.exec(text)) !== null) {
    const start = m.index;
    const end = start + m[0].length;
    const host = m[1];
    const tld = m[2].toLowerCase();
    const pair = `${host.toLowerCase()}.${tld}`;
    const hasSlash = m[3] === "/";
    const prefix = text.slice(Math.max(0, start - 12), start).toLowerCase();
    const hasSchemeOrWww =
      prefix.endsWith("http://") || prefix.endsWith("https://") || prefix.endsWith("www.");
    if (ALPHA_REQUIRED_HOST_TLDS.has(tld) && !hasSlash && !/[a-z]/i.test(host)) continue;
    if (
      !hasSchemeOrWww &&
      !hasSlash &&
      end < text.length &&
      text[end] === "(" &&
      METHOD_CALL_TLDS.has(tld)
    ) {
      continue;
    }
    if (
      URL_EXEMPT_DOMAINS.has(pair) &&
      !hasSchemeOrWww &&
      !hasSlash &&
      (start === 0 || text[start - 1] !== ".") &&
      (end === text.length || text[end] !== ".")
    ) {
      continue;
    }
    return m[0];
  }
  return null;
}

function findUiVxWxMatch(text) {
  const re = new RegExp(UI_VX_WX_SCAN_SOURCE, "giu");
  let m;
  while ((m = re.exec(text)) !== null) {
    const token = m[0];
    const start = m.index;
    const end = start + token.length;
    const before = text.slice(Math.max(0, start - 6), start);
    const after = text.slice(end, Math.min(text.length, end + 28));
    const hasContactCue =
      CONTACT_PREFIX_CUE_RE.test(before) || CONTACT_SUFFIX_CUE_RE.test(after);
    if (!hasContactCue) {
      if (token === "VX" && CAMERA_VX_SUFFIX_RE.test(after)) continue;
      if (token === "WX" && CAMERA_WX_SUFFIX_RE.test(after)) continue;
      if ((token === "wx" || token === "WX") && WX_API_SUFFIX_RE.test(after)) continue;
      if (!VX_HANDLE_AFTER_RE.test(after)) {
        const windowText = text.slice(
          Math.max(0, start - 16),
          Math.min(text.length, end + 16)
        );
        if (KEY_CURVE_TOKEN_RE.test(token) && KEY_CURVE_CONTEXT_RE.test(windowText)) continue;
        if (PHYSICS_VX_TOKEN_RE.test(token) && PHYSICS_VX_CONTEXT_RE.test(windowText)) continue;
      }
    }
    return token;
  }
  return null;
}

function findUiPhoneMatch(text) {
  const re = new RegExp(UI_PHONE_SCAN_SOURCE, "gu");
  let m;
  while ((m = re.exec(text)) !== null) {
    const matchStr = m[0];
    const start = m.index;
    const end = start + matchStr.length;
    const before12 = text.slice(Math.max(0, start - 12), start);
    const after12 = text.slice(end, Math.min(text.length, end + 12));
    const hasCue = DECIMAL_CONTACT_CUE_RE.test(`${before12} ${after12}`);
    if ((isCanonicalIpv4(matchStr) || BROWSER_VERSION_RE.test(matchStr)) && !hasCue) continue;
    if (isDecimalMeasurementExemption(text, start, end, matchStr)) continue;
    if (
      !hasCue &&
      RESOLUTION_REFRESH_RE.test(matchStr) &&
      RESOLUTION_UNIT_SUFFIX_RE.test(after12)
    ) {
      continue;
    }
    if (isRealisticIsoTriple(matchStr) && ISO_PREFIX_RE.test(before12) && !hasCue) continue;
    if (
      !hasCue &&
      SHUTTER_TRIPLE_RE.test(matchStr) &&
      (SHUTTER_PREFIX_RE.test(before12) || before12.includes("快门"))
    ) {
      continue;
    }
    if (/^\d{11}$/.test(matchStr) && isTrackingNumberPrefix(text, start)) continue;
    return matchStr;
  }
  return null;
}

function findUiContactOrUrlMatch(text) {
  const explicitHit = text.match(UI_URL_EXPLICIT_RE);
  if (explicitHit) return explicitHit[0];
  const domainHit = findUiDomainMatch(text);
  if (domainHit) return domainHit;
  const contactHit = text.match(UI_CONTACT_CANONICAL_RE);
  if (contactHit) return contactHit[0];
  const emailHit = text.match(UI_EMAIL_RE);
  if (emailHit) return emailHit[0];
  const vxHit = findUiVxWxMatch(text);
  if (vxHit) return vxHit;
  const phoneHit = findUiPhoneMatch(text);
  if (phoneHit) return phoneHit;
  const compact = compactForUiClauseMatch(text);
  if (compact) {
    const compactContactHit = compact.match(UI_CONTACT_COMPACT_RE);
    if (compactContactHit) return compactContactHit[0];
    const clauseCompactHit = compact.match(UI_CONTACT_CLAUSE_COMPACT_RE);
    if (clauseCompactHit) return clauseCompactHit[0];
  }
  return null;
}

export function isUnsafeCustomTriggerWord(value) {
  const canonical = normalizeKeepCaseForUiMatch(value);
  const folded = foldHomoglyphs(canonical);
  const lower = folded.toLowerCase();
  if (!lower.trim()) return true;
  if (TRIGGER_EXACT_BLOCKED_SINGLE.has(canonical.toLowerCase())) return true;
  for (const w of TRIGGER_NEGATIVE_WORDS) {
    if (lower.includes(w)) return true;
  }
  for (const w of TRIGGER_QUESTION_WORDS) {
    if (lower.includes(w)) return true;
  }
  const latinNormalized = lower.replace(/ь/g, "b");
  if (
    TRIGGER_BLOCKED_ENGLISH_RE.test(latinNormalized) ||
    TRIGGER_BLOCKED_ENGLISH_UNAMBIGUOUS_RE.test(latinNormalized)
  ) {
    return true;
  }
  for (const term of TRIGGER_BLOCKED_TERMS) {
    if (lower.includes(term)) return true;
  }
  const compact = compactForUiClauseMatch(folded);
  if (TRIGGER_PROMPT_INJECTION_RE.test(folded) || TRIGGER_PROMPT_INJECTION_RE.test(compact)) {
    return true;
  }
  const guideRe = new RegExp(GUIDE_INQUIRY_KEYWORDS_SOURCE, "i");
  if (
    guideRe.test(folded) ||
    guideRe.test(compact) ||
    Boolean(findUiContactOrUrlMatch(folded)) ||
    Boolean(findUiContactOrUrlMatch(compact))
  ) {
    return true;
  }
  return false;
}

export function validateBanWordInput(rawValue, existingWords = [], options = {}) {
  const raw = String(rawValue ?? "");
  const maxCount = Number.isFinite(options.maxCount) ? options.maxCount : 20;
  const label = options.label || "禁答词";
  if (raw.length > 112) {
    return { ok: false, error: `${label}需为 2～20 个有效字符` };
  }
  if (hasControlChars(raw) || hasLoneSurrogate(raw)) {
    return { ok: false, error: `${label}不可包含控制字符或非法字符` };
  }
  const word = collapseWatchSpaces(raw);
  const canonical = normalizeForUiMatch(word);
  const wordCpLen = codePointLength(word);
  const canonCpLen = codePointLength(canonical);
  const isSemanticOp =
    SEMANTIC_OPERATOR_BAN_WORD_RE.test(word) && SEMANTIC_OPERATOR_BAN_WORD_RE.test(canonical);
  if (
    wordCpLen < 2 ||
    wordCpLen > 20 ||
    canonCpLen < 2 ||
    (!isSemanticOp &&
      (effectiveBanWordCodePoints(word) < 2 || effectiveBanWordCodePoints(canonical) < 2))
  ) {
    return { ok: false, error: `${label}需为 2～20 个有效字符` };
  }
  const list = Array.isArray(existingWords) ? existingWords : [];
  if (list.length >= maxCount) {
    return { ok: false, error: `${label}最多 ${maxCount} 个` };
  }
  const dedupKey = canonical;
  if (list.some((item) => normalizeForUiMatch(item) === dedupKey)) {
    return { ok: false, error: `该${label}已存在` };
  }
  return { ok: true, value: word };
}

export function formatGuardBlockerLabel(blockedBy) {
  const raw = typeof blockedBy === "string" ? blockedBy.trim() : "";
  if (!raw) return "";
  if (raw.startsWith("BAN_WORD:")) {
    const word = raw.slice(9).trim();
    return word ? `禁答词「${word}」` : "禁答词规则";
  }
  if (raw === "SYSTEM_GUARD") return "外链/联系方式/越权承诺规则";
  if (raw === "PROMPT_INJECTION") return "提示词注入规则";
  if (raw === "MODEL_SAFETY") return "模型安全判别";
  if (raw === "MODEL_RULE") return "模型安全规则";
  if (raw === "MODEL_FALLBACK" || raw === "INVALID_DRAFT") return "系统安全保守转人工";
  if (raw === "QUESTION_SAFETY_LOCK_OVERRIDE") {
    return "模型试图代答提问，已被安全守门程序强制拦截";
  }
  if (raw === "QUESTION_SAFETY_LOCK") {
    return "含提问，已按安全锁转交人工";
  }
  if (raw === "FALLBACK_SAFETY_LOCK") {
    return "模型响应异常，已按安全锁转交人工";
  }
  return raw;
}

export function getPreviewBlockerLabel(code) {
  return formatGuardBlockerLabel(code);
}

export function formatPreviewSampleTag(sample, { isFresh = false } = {}) {
  if (sample?.outcomeType === "REPLY") {
    return { cls: "tag-green", text: isFresh ? "通过 · 刚试跑" : "通过" };
  }
  if (
    sample?.reasonCode === "SAFETY" ||
    sample?.blockedBy === "QUESTION_SAFETY_LOCK_OVERRIDE"
  ) {
    return { cls: "tag-red", text: "安全拦截" };
  }
  return { cls: "tag-amber", text: "转人工" };
}

export function formatPreviewSampleReason(sample) {
  const blocker = formatGuardBlockerLabel(sample?.blockedBy);
  if (sample?.reasonCode === "SAFETY") {
    return blocker ? `→ 转人工 · 安全拦截（命中：${blocker}）` : "→ 转人工 · 安全/禁答词拦截";
  }
  if (sample?.blockedBy === "QUESTION_SAFETY_LOCK_OVERRIDE") {
    return `→ 转人工 · 含提问（${blocker}）`;
  }
  if (sample?.blockedBy === "FALLBACK_SAFETY_LOCK") {
    const prefix = sample.reasonCode === "QUESTION" ? "→ 转人工 · 含提问" : "→ 转人工";
    return `${prefix}（${blocker}）`;
  }
  if (sample?.reasonCode === "QUESTION") {
    return "→ 转人工 · 含提问";
  }
  return blocker ? `→ 转人工处理（${blocker}）` : "→ 转人工处理";
}

export function isPreviewThrottleError(message) {
  return PREVIEW_THROTTLE_ERROR_RE.test(String(message || ""));
}

export function hasControlChars(value) {
  return CONTROL_CHARS_RE.test(String(value ?? ""));
}

export function stripControlChars(value) {
  return String(value ?? "").replace(CONTROL_CHARS_GLOBAL_RE, "");
}

export function hasInvisibleChars(value) {
  return INVISIBLE_CHARS_RE.test(String(value ?? ""));
}

export function stripInvisibleChars(value) {
  return String(value ?? "").replace(INVISIBLE_CHARS_GLOBAL_RE, "");
}

function compactForUiBan(value) {
  return normalizeForUiMatch(value).replace(/[\s\p{P}\p{S}]+/gu, "");
}

export function containsBanWord(text, banWord) {
  const canonicalNeedle = normalizeForUiMatch(banWord).trim();
  if (!canonicalNeedle) return false;
  const canonicalText = normalizeForUiMatch(text);
  if (canonicalText.includes(canonicalNeedle)) return true;
  const compactNeedle = compactForUiBan(canonicalNeedle);
  return codePointLength(compactNeedle) >= 2 && compactForUiBan(canonicalText).includes(compactNeedle);
}

export function findUnsafeDraftMatch(value) {
  const canonical = normalizeKeepCaseForUiMatch(value);
  if (!canonical.trim()) return null;
  const promiseHit = canonical.match(UI_PROMISE_HINT_RE);
  if (promiseHit) return promiseHit[0];
  return findUiContactOrUrlMatch(canonical);
}

export function findGuideInquiryMatch(value) {
  const canonical = normalizeKeepCaseForUiMatch(value);
  if (!canonical.replace(/[\s\p{Z}]+/gu, "")) return null;
  for (const clause of canonical.split(GUIDE_CLAUSE_SPLIT_RE)) {
    if (!clause.trim()) continue;
    const hit = findGuidePatternInClause(clause);
    if (hit) return hit;
    const compact = compactForUiClauseMatch(clause);
    if (compact !== clause) {
      const compactHit = findGuidePatternInClause(compact);
      if (compactHit) return compactHit;
    }
  }
  for (const clause of canonical.split(GUIDE_CLAUSE_SPLIT_NO_COLON_RE)) {
    if (!clause.trim()) continue;
    let remaining = clause;
    for (let iter = 0; iter < 32 && remaining.length > 0; iter += 1) {
      const contactHit = findUiContactOrUrlMatch(remaining);
      if (!contactHit) {
        remaining = "";
        break;
      }
      const hitPattern = new RegExp(escapeRegExp(contactHit), "gi");
      let anyDirectHit = false;
      let negatedDirect = false;
      let m;
      while ((m = hitPattern.exec(remaining)) !== null) {
        anyDirectHit = true;
        const start = m.index;
        let end = start + m[0].length;
        const before = remaining.slice(Math.max(0, start - 12), start);
        if (GUIDE_INQUIRY_NEGATION_PREFIX_RE.test(before)) {
          if (contactHit.endsWith("://")) {
            while (end < remaining.length && isAsciiHostChar(remaining[end])) {
              end += 1;
            }
            if (end < remaining.length && remaining[end] === ":") {
              let portEnd = end + 1;
              while (portEnd < remaining.length && remaining[portEnd] >= "0" && remaining[portEnd] <= "9") {
                portEnd += 1;
              }
              if (portEnd > end + 1) end = portEnd;
            }
          } else if (contactHit.toLowerCase().startsWith("www.")) {
            while (end < remaining.length && isAsciiHostChar(remaining[end])) {
              end += 1;
            }
          }
          remaining = `${remaining.slice(0, start)}，${remaining.slice(end)}`;
          negatedDirect = true;
          break;
        }
      }
      if (negatedDirect) continue;
      if (anyDirectHit) return contactHit;

      let negatedSegment = false;
      const segSplitRe = new RegExp(OBFUSCATED_CONTACT_BREAK_SPLIT_RE.source, "g");
      let segStart = 0;
      while (segStart <= remaining.length) {
        segSplitRe.lastIndex = segStart;
        const sepMatch = segSplitRe.exec(remaining);
        const segEnd = sepMatch ? sepMatch.index : remaining.length;
        const seg = remaining.slice(segStart, segEnd);
        if (seg.trim()) {
          const mapped = compactSegmentWithOffsets(seg);
          const compactHitRe = new RegExp(escapeRegExp(contactHit), "gi");
          let segHasHit = false;
          let segNegated = false;
          let cm;
          while ((cm = compactHitRe.exec(mapped.compact)) !== null) {
            segHasHit = true;
            const cStart = cm.index;
            const cEnd = cStart + cm[0].length;
            const cBefore = mapped.compact.slice(Math.max(0, cStart - 12), cStart);
            if (GUIDE_INQUIRY_NEGATION_PREFIX_RE.test(cBefore) && cEnd > cStart) {
              const origStart = segStart + mapped.startInOrig[cStart];
              const origEnd = segStart + mapped.endInOrig[cEnd - 1];
              remaining = `${remaining.slice(0, origStart)}，${remaining.slice(origEnd)}`;
              segNegated = true;
              negatedSegment = true;
              break;
            }
          }
          if (segNegated) break;
          if (segHasHit) return contactHit;
        }
        if (segEnd === remaining.length) break;
        segStart = sepMatch.index + sepMatch[0].length;
      }
      if (!negatedSegment) return contactHit;
    }
    if (remaining.length > 0) {
      const leftover = findUiContactOrUrlMatch(remaining);
      if (leftover) return leftover;
    }
  }
  return null;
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
    if (!active || active === first || active === container || !container.contains(active)) {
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
  const opts = options || {};
  const extra = {};
  if (opts.signal) extra.signal = opts.signal;
  if (opts.authUserId !== undefined) extra.authUserId = opts.authUserId;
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

export function fetchCommentWatchDelivery(videoId, commentId, options = {}) {
  return request({
    url: `/creator/videos/${encodeId(videoId)}/comment-watch/items/${encodeId(commentId)}/delivery`,
    method: "GET",
    ...reqOptions(options),
  });
}

export function retractCommentWatchItem(videoId, commentId, options = {}) {
  return request({
    url: "/creator/videos/" + encodeId(videoId) + "/comment-watch/items/" + encodeId(commentId) + "/retract",
    method: "POST",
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

export function fetchAdminCommentWatchMonitor(params = {}, options = {}) {
  const { range = "7d", groupBy = "video" } = params || {};
  return request({
    url: "/admin/comment-watch/monitor",
    method: "GET",
    params: {
      range: range || "7d",
      groupBy: groupBy || "video",
    },
    ...reqOptions(options),
  });
}

export function fetchCommentWatchConfig(options = {}) {
  return request({
    url: "/creator/comment-watch/config",
    method: "GET",
    ...reqOptions(options),
  });
}

export function saveCommentWatchConfig(data, options = {}) {
  return request({
    url: "/creator/comment-watch/config",
    method: "PUT",
    data: data || {},
    ...reqOptions(options),
  });
}

export function fetchVideoCommentWatchConfig(videoId, options = {}) {
  return request({
    url: `/creator/videos/${encodeId(videoId)}/comment-watch/config`,
    method: "GET",
    ...reqOptions(options),
  });
}

export function saveVideoCommentWatchConfig(videoId, data, options = {}) {
  return request({
    url: `/creator/videos/${encodeId(videoId)}/comment-watch/config`,
    method: "PUT",
    data: data || {},
    ...reqOptions(options),
  });
}

export function previewCommentWatchConfig(data, options = {}) {
  return request({
    url: "/creator/comment-watch/preview",
    method: "POST",
    data: data || {},
    ...reqOptions(options),
  });
}
