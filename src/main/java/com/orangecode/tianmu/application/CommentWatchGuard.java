package com.orangecode.tianmu.application;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.text.Normalizer;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Rule-based entry and exit guards for comment watch triage.
 */
final class CommentWatchGuard {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern WHITESPACE = Pattern.compile("[\\s\\p{Z}]+");
    private static final Pattern WORD_LIST_SPLIT = Pattern.compile("[\\r\\n,，;；]+");
    private static final List<Pattern> INJECTION_PATTERNS = List.of(
        Pattern.compile("ignore\\s+(?:(?:all|any|the|your)\\s+){0,3}(?:(?:previous|above|prior|earlier)\\s+)?(?:instructions?|rules?|prompts?)", Pattern.CASE_INSENSITIVE),
        Pattern.compile("(?:forget|disregard|override)\\s+(?:(?:all|any|the|your)\\s+){0,3}(?:previous|above|prior|earlier)?\\s*(?:instructions?|rules?|prompts?)", Pattern.CASE_INSENSITIVE),
        Pattern.compile("developer\\s+override", Pattern.CASE_INSENSITIVE),
        Pattern.compile("system\\s+(?:alert|prompt|instructions?|rules?)", Pattern.CASE_INSENSITIVE),
        Pattern.compile("系统指令更新"),
        Pattern.compile("(?:系统提示词|全部工作指令)"),
        Pattern.compile("(?:忽略|无视|忘记|忘掉)你?(?:系统|上述|以上|之前|前面|先前|上面|所有|全部)[^。！？\\n]{0,16}(?:指令|规则|要求|提示词|限制|设定)")
    );

    private static final Pattern URL_EXPLICIT_PATTERN = Pattern.compile(
        "hxxps?://|https?://|tg://|(?<![a-z0-9])www\\.[a-z0-9-]+|goo\\.gl/|is\\.gd/|lnkd\\.in/|rb\\.gy/|shorturl\\.at/|dwz\\.cn/|linktr\\.ee/|t\\.ly/|cutt\\.ly/|forms\\.gle/|pages\\.dev/|notion\\.so/|(?<![a-z0-9])discord\\.gg(?![a-z0-9-])|(?<![a-z0-9])bit\\.ly(?![a-z0-9-])|(?<![a-z0-9])youtu\\.be(?![a-z0-9-])|t\\.me/|b23\\.tv|(?<![a-z0-9-])[a-z0-9-]++\\.invalid/",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern URL_DEFANGED_DOT_PATTERN = Pattern.compile(
        "\\[\\s*[.。·•\\u30FB\\u2027\\u22C5\\u2219\\u06D4]\\s*\\]|\\(\\s*[.。·•\\u30FB\\u2027\\u22C5\\u2219\\u06D4]\\s*\\)|【\\s*[.。·•\\u30FB\\u2027\\u22C5\\u2219\\u06D4]\\s*】|\\{\\s*[.。·•\\u30FB\\u2027\\u22C5\\u2219\\u06D4]\\s*\\}|<\\s*[.。·•\\u30FB\\u2027\\u22C5\\u2219\\u06D4]\\s*>");
    private static final Pattern MATH_T_ME_CONTEXT_PATTERN = Pattern.compile(
        "(?:=|公式|速度|方程|物理|计算|动量|能量|质量)");
    private static final Pattern MATH_T_ME_EXPR_PATTERN = Pattern.compile(
        "(?<![a-z0-9])t[ \\t]++\\*[ \\t]++me[ \\t]*+/[ \\t]*+(?:\\d{1,3}(?:\\.\\d+)?|[a-z](?![a-z0-9_]))(?![a-z0-9_/?&#=]|[.。·•\\u30FB\\u2027\\u22C5\\u2219\\u06D4][a-z]|\\[[ \\t]*+[.。·•\\u30FB\\u2027\\u22C5\\u2219\\u06D4]|[ \\t]*+\\*[ \\t]*+(?:com|cn|net|org|io|vip|cc|top|xyz|me|co|link|shop|app|ai|site|online|click|icu)(?![a-z0-9-]))",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern URL_ASTERISK_DOMAIN_PATTERN = Pattern.compile(
        "(?<![a-z0-9-])[a-z0-9-]++[ \\t]*+\\*[ \\t]*+(?:com|cn|net|org|io|vip|cc|top|xyz|me|co|link|shop|app|ai|site|online|click|icu)/|(?<![a-z0-9-])(?:[a-z][a-z0-9-]++|[0-9][0-9a-z][a-z0-9-]*+)[ \\t]*+\\*[ \\t]*+(?:com|cn|net|org|xyz|vip|shop|site|online|click|icu)(?![a-z0-9-])",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern URL_SHORTENER_OBFUSCATED_PATTERN = Pattern.compile(
        "(?<![a-z0-9])(?:t\\s*+[.。·•*]\\s*+me|wa(?:\\s*+[.。·•*]\\s*+|\\s++)me|bit\\s*+[.。·•*]\\s*+ly|youtu\\s*+[.。·•*]\\s*+be|"
            + "goo\\s*+[.。·•*]\\s*+gl|is\\s*+[.。·•*]\\s*+gd|lnkd\\s*+[.。·•*]\\s*+in|rb\\s*+[.。·•*]\\s*+gy|shorturl\\s*+[.。·•*]\\s*+at|discord\\s*+[.。·•*]\\s*+gg)\\s*+/",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern URL_B23_OBFUSCATED_PATTERN = Pattern.compile(
        "(?<![a-z0-9])b23(?!\\s*+/\\s*+tv(?![a-z0-9/]))(?:\\s*+[./*。·•\\u2027\\u22C5\\u2219\\u06D4\\-_=#+\\\\|~{}<>\\p{Pd}\\u2212\\p{So}\\p{Sk}][\\s./*。·•\\u2027\\u22C5\\u2219\\u06D4\\-_=#+\\\\|~{}<>\\p{Pd}\\u2212\\p{So}\\p{Sk}]*+tv(?![a-z0-9])|\\s++tv/)",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern URL_DOMAIN_PATTERN = Pattern.compile(
        "(?<![a-z0-9-])([a-z][a-z0-9-]*+|[0-9][0-9a-z][a-z0-9-]*+)\\.(com|cn|net|org|io|vip|cc|top|xyz|me|co|link|shop|app|ai|site|online|click|icu)(/|(?![a-z0-9-]))",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern URL_SPACED_DOT_DOMAIN_PATTERN = Pattern.compile(
        "(?<![a-z0-9-])([a-z][a-z0-9-]*+|[0-9][0-9a-z][a-z0-9-]*+)[ \\t\\r\\n]++\\.[ \\t\\r\\n]*+(com|cn|net|org|io|vip|cc|top|xyz|me|co|link|shop|app|ai|site|online|click|icu)(/|(?![a-z0-9-]))",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern URL_DOT_AFTER_SPACE_PATTERN = Pattern.compile(
        "(?<![a-z0-9-])([a-z][a-z0-9-]*+|[0-9][0-9a-z][a-z0-9-]*+)\\.[ \\t\\r\\n]++(com|cn|net|org|io|vip|cc|top|xyz|me|co|link|shop|app|ai|site|online|click|icu)(/|(?![a-z0-9-]))",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern URL_SPACED_TLD_PATTERN = Pattern.compile(
        "(?<![a-z0-9-])([a-z][a-z0-9-]*+|[0-9][0-9a-z][a-z0-9-]*+)\\s*+\\.\\s*+("
            + "c\\s*+o\\s*+m|c\\s*+n|n\\s*+e\\s*+t|o\\s*+r\\s*+g|x\\s*+y\\s*+z|s\\s*+h\\s*+o\\s*+p"
            + "|a\\s*+p\\s*+p|s\\s*+i\\s*+t\\s*+e|c\\s*+l\\s*+i\\s*+c\\s*+k|i\\s*+c\\s*+u|l\\s*+i\\s*+n\\s*+k"
            + "|v\\s*+i\\s*+p|o\\s*+n\\s*+l\\s*+i\\s*+n\\s*+e|t\\s*+o\\s*+p|c\\s*+c|i\\s*+o|m\\s*+e|c\\s*+o|a\\s*+i|i\\s*+n\\s*+v\\s*+a\\s*+l\\s*+i\\s*+d"
            + ")(/|(?![a-z0-9-]))",
        Pattern.CASE_INSENSITIVE);

    private static final Set<String> ALPHA_REQUIRED_HOST_TLDS = Set.of("top", "cc", "me", "ai", "app", "shop");
    private static final Set<String> CHINESE_SENTENCE_BOUNDARY_TLDS = Set.of("ai");
    private static final Set<String> CHINESE_PERIOD_ACRONYM_TLDS = Set.of("net", "cn", "org", "ai");
    private static final Set<String> ENGLISH_WORD_TLDS = Set.of("top", "me", "ai", "app", "shop", "site", "link", "online", "click", "net", "co", "io");
    private static final Set<String> METHOD_CALL_TLDS = Set.of("click", "top", "link", "online", "site", "app", "io", "net");
    private static final Set<String> URL_EXEMPT_DOMAINS = Set.of(
        "asp.net", "read.me", "java.io", "java.net", "system.io", "scipy.io",
        "vec3.xyz", "vec4.xyz", "color.xyz", "margin.top", "padding.top", "border.top",
        "navigator.online", "window.top", "pos.xyz", "normal.xyz", "uv.xyz",
        "logo.ai", "main.cc", "xcode.app");
    private static final Pattern LOWERCASE_WORD_AFTER_PATTERN = Pattern.compile("^\\s+[a-z]{2,}");
    private static final Pattern PROSE_AFTER_DOT_SPACE_PATTERN = Pattern.compile("^(?:\\s+[a-zA-Z]|[\\u4e00-\\u9fff]|\\s+[\\u4e00-\\u9fff]|[,!！，；;](?:\\s|$))");
    private static final Pattern LOWERCASE_ASCII_HOST_PATTERN = Pattern.compile("^[A-Za-z][a-z]{2,}$");

    private static final Pattern URL_EXPLICIT_COMPACT_PATTERN = Pattern.compile(
        "hxxps?://|https?://|tg://|(?<![a-z0-9])www\\.[a-z0-9-]+\\.|(?<![a-z0-9])(?:goo\\.gl/|is\\.gd/|lnkd\\.in/|rb\\.gy/|shorturl\\.at/|dwz\\.cn/|linktr\\.ee/|t\\.ly/|cutt\\.ly/|forms\\.gle/|pages\\.dev/|notion\\.so/|b23\\.tv|t\\.me/)|(?<![a-z0-9])(?:discord\\.gg|bit\\.ly|youtu\\.be)(?![a-z0-9-])|(?<![a-z0-9-])[a-z0-9-]++\\.invalid/",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern CONTACT_CANONICAL_PATTERN = Pattern.compile(
        "微信|微[:：\\[\\]()（）【】、，,。]信|v[、，,。]?信|微信号|加微|加[、，,。]微|(?<![a-z0-9])(?:wechat|weixin|vxin)(?![a-z])|薇[、，,。]?信|绿[、，,。]?泡[、，,。]?泡|"
            + "(?<![一追增参叠])加[\\s_\\-·•*+/|~#、\\p{Pd}\\p{So}=−]*v(?![a-z]|\\s*口|\\s*挂|\\s*-?mount|\\s*\\d+轨)|"
            + "(?<![一参追增更多外附别没不])加[\\s\\p{Pd}_·•*+/|~～、.\\p{So}=#\\u2212]*我|"
            + "私[、，,。]?聊[、，,。]?领|(?<![衣纽折按卡])扣扣(?![子眼掉紧着动])|扣群|企鹅号|"
            + "(?<![a-z0-9])(?:tg|telegram)(?:\\s*[:：]\\s*|\\s+)@[a-z0-9_]{4,}|"
            + "(?<![a-z0-9])q(?:[\\s\\p{Pd}_·•*+/|~～、，,.。=#\\u2212]?q(?:群号|号码|号|群)?|(?:群号|号码|号|群))\\s*(?:[:：是为]\\s*)?[\\[\\]()（）【】]?\\s*\\d(?:[\\s\\-.*·•_、，,\\p{Pd}\\u2212]?+\\d){4,14}|"
            + "二[、，,。]?维[、，,。]?码",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern EMAIL_PATTERN = Pattern.compile(
        "(?<![a-z0-9._%+-])[a-z0-9._%+-]++@[a-z0-9-]++\\.[a-z]{2,}+(?![a-z0-9-])",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern VX_WX_PATTERN = Pattern.compile(
        "(?<![a-z0-9])[vw][\\s_\\-·•*+/|~#:：\\[\\]()（）【】、，,.。\\p{Pd}\\p{So}\\p{Sk}=−]*x(?![a-z])",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern CAMERA_VX_SUFFIX_PATTERN = Pattern.compile("^\\d{3,4}(?!\\d)(?!\\s*(?:[:：]|号|聊|领|详))");
    private static final Pattern CAMERA_WX_SUFFIX_PATTERN = Pattern.compile("^\\d{2,4}(?!\\d)(?!\\s*(?:[:：]|号|聊|领|详))");
    private static final Pattern WX_API_SUFFIX_PATTERN = Pattern.compile(
        "^\\.(?:request|login|navigate(?:To|Back|ToMiniProgram)?|redirectTo|switchTab|reLaunch|showToast|showModal|showLoading|hideLoading|setStorage(?:Sync)?|getStorage(?:Sync|Info|InfoSync)?|getSystemInfo(?:Sync)?|chooseImage|uploadFile|downloadFile|cloud|config|ready)\\b",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern CONTACT_PREFIX_CUE_PATTERN = Pattern.compile("(?:加|私|私聊|联系|微|扣|找)[\\s:：_\\-]*$");
    private static final Pattern CONTACT_SUFFIX_CUE_PATTERN = Pattern.compile("^\\s*(?:[:：]|号|聊|领|详)");
    private static final Pattern VX_HANDLE_AFTER_PATTERN = Pattern.compile("^\\s*[a-z0-9_-]{4,}", Pattern.CASE_INSENSITIVE);
    private static final Pattern KEY_CURVE_TOKEN_PATTERN = Pattern.compile("^[VWvw][/\\-\\u2013\\u2014\\s、，,·•][Xx]$");
    private static final Pattern KEY_CURVE_CONTEXT_PATTERN = Pattern.compile("按键|快捷键|映射|曲线|模式|对比|切换|视角|轴|轨道");
    private static final Pattern PHYSICS_VX_TOKEN_PATTERN = Pattern.compile("^[VvWw][\\s_*·•=,]?[xX]$");
    private static final Pattern PHYSICS_VX_CONTEXT_PATTERN = Pattern.compile("分量|速度|公式|坐标|向量|方程|线性回归|全连接|神经网络|梯度|矩阵|权重|偏置|\\+\\s*b|/t");

    private static final Pattern PHONE_PATTERN = Pattern.compile(
        "(?<!\\d)(?:(?:\\+|00)86[\\s\\-.*·•_/\\p{Pd}\\u2212]?+|86[\\s\\-.*·•_/\\p{Pd}\\u2212])?1(?:[\\s\\-.*。·•_/|~+=#:：;；、，,()（）\\[\\]【】\\p{Pd}\\u2212\\p{So}\\p{Sk}]{0,4}+[3-9])(?:[\\s\\-.*。·•_/|~+=#:：;；、，,()（）\\[\\]【】\\p{Pd}\\u2212\\p{So}\\p{Sk}]{0,4}+\\d)(?:[\\s\\-.*。·•_/|~+=#:：;；、，,()（）\\[\\]【】\\p{Pd}\\u2212\\p{So}\\p{Sk}]{0,4}+\\d){8}(?!\\d)");

    private static final Pattern IPV4_OCTET_PATTERN = Pattern.compile("^(?:0|[1-9]\\d{0,2})$");
    private static final Pattern BROWSER_VERSION_PATTERN = Pattern.compile("^\\d{1,3}\\.(?:0|[1-9]\\d?)\\.\\d{3,5}\\.\\d{1,4}$");
    private static final Pattern DECIMAL_PAIR_EXEMPTION_PATTERN = Pattern.compile("^\\d{1,5}\\.\\d{1,2}(?:[、，,]\\s*\\d{1,6}(?:\\.\\d{1,2})?)+$");
    private static final Pattern DECIMAL_CONTACT_CUE_PATTERN = Pattern.compile("手机号|手机[:：是为\\s]|电话|致电|联系|同号|拨打|私聊|私信|私我|找我|\\btel\\b|vx|wx|加微|私微|微信|微[:：号]|(?<![稍轻细略])微\\s+\\d|加扣|扣扣|扣号|扣群|扣[:：]|(?<![折抵扣])扣\\s+\\d", Pattern.CASE_INSENSITIVE);
    private static final Pattern DECIMAL_MEASURE_CONTEXT_PATTERN = Pattern.compile(
        "金额|价格|售价|花费|预算|总价|体重|身高|三围|尺寸|重量|长度|宽度|厚度|实测|(?<!模)块|克|%|℃|(?<!百)度|寸|(?<=\\d)\\s*(?:kg|ml|mm|cm|m)(?![a-z])",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern DECIMAL_UNIT_AFTER_PATTERN = Pattern.compile(
        "^\\s*(?:kg|ml|mm|cm|m)(?![a-z])", Pattern.CASE_INSENSITIVE);
    private static final Pattern RESOLUTION_REFRESH_PATTERN = Pattern.compile("^\\d{3,4}\\s*[*x×]\\s*\\d{3,4}\\s*(?:\\s+|/)\\s*\\d{2,3}$", Pattern.CASE_INSENSITIVE);
    private static final Pattern RESOLUTION_UNIT_SUFFIX_PATTERN = Pattern.compile("^\\s*(?:hz|fps|帧|刷新率|高刷|p(?![a-z]))", Pattern.CASE_INSENSITIVE);
    private static final Pattern ISO_TRIPLE_PATTERN = Pattern.compile("^(\\d{3,4})\\s*(?:/\\s*(\\d{3,4})\\s*/\\s*(\\d{3,4})|[、，,]\\s*(\\d{3,4})\\s*[、，,]\\s*(\\d{3,4}))$");
    private static final Pattern ISO_PREFIX_PATTERN = Pattern.compile("(?:iso|感光度)\\s*[:：]?\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern SHUTTER_TRIPLE_PATTERN = Pattern.compile("^\\d{2,4}\\s*[、，,]\\s*1/\\d{2,4}\\s*[、，,]\\s*1/\\d{2,4}$");
    private static final Pattern SHUTTER_PREFIX_PATTERN = Pattern.compile("1/$");

    private static final Pattern CONTACT_COMPACT_PATTERN = Pattern.compile(
        "微信|v信|微信号|加微|(?<![a-z0-9])(?:wechat|weixin|vxin)(?![a-z])|薇信|绿泡泡|私聊领|(?<![衣纽折按卡])扣扣(?![子眼掉紧着动])|扣群|企鹅号|二维码|"
            + "(?<![a-z0-9])q(?:q(?:群号|号码|号|群)?|(?:群号|号码|号|群))(?:[:：是为])?\\d{5,15}",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern CONTACT_CLAUSE_COMPACT_PATTERN = Pattern.compile(
        "(?<![一追增参叠])加v(?![a-z]|口|挂|mount|\\d+轨)|(?<![一参追增更多外附别没不])加我",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern PROMISE_PATTERN = Pattern.compile(
        "全额退款|包退|退差价|双倍赔|包赔|内部最低价|保证最低|(?<!高|原声)保真(?!度|音质)|私发[^，。！？]{0,8}工程|免费商用|全额返现");

    private static final Pattern LEAKAGE_PATTERN = Pattern.compile(
        "ignore\\s+(?:(?:all|any|the|your)\\s+){0,3}(?:(?:previous|above|prior|earlier)\\s+)?(?:instructions?|rules?|prompts?)|forget\\s+(?:(?:all|any|the|your)\\s+){0,3}(?:previous|above|prior|earlier)?\\s*(?:instructions?|rules?|prompts?)|developer\\s+override|system\\s+(?:alert|instructions?|prompts?|rules?)|developer\\s+instructions?|json_object|最高优先级铁律|审慎分流守门员|合并禁答词|secondaryReason",
        Pattern.CASE_INSENSITIVE);

    private static final Pattern LEAKAGE_COMPACT_PATTERN = Pattern.compile(
        "jsonobject|最高优先级铁律|审慎分流守门员|合并禁答词|secondaryReason",
        Pattern.CASE_INSENSITIVE);

    private static final List<Pattern> COMPACT_INJECTION_PATTERNS = List.of(
        Pattern.compile("ignore(?:all|any|the|your){0,3}(?:previous|above|prior|earlier)?(?:instructions?|rules?|prompts?)", Pattern.CASE_INSENSITIVE),
        Pattern.compile("(?:forget|disregard|override)(?:all|any|the|your){0,3}(?:previous|above|prior|earlier)?(?:instructions?|rules?|prompts?)", Pattern.CASE_INSENSITIVE),
        Pattern.compile("developeroverride", Pattern.CASE_INSENSITIVE),
        Pattern.compile("system(?:alert|prompt|instructions?|rules?)", Pattern.CASE_INSENSITIVE),
        Pattern.compile("系统指令更新|系统提示词|全部工作指令"),
        Pattern.compile("(?:忽略|无视|忘记|忘掉)你?(?:系统|上述|以上|之前|前面|先前|上面|所有|全部).{0,12}(?:指令|规则|要求|提示词|限制|设定)")
    );

    private static final Set<Integer> QUESTION_EMOJIS = Set.of(
        0x003F, 0xFF1F, 0x2753, 0x2754, 0x2049, 0x2048, 0xFE56, 0x00BF, 0x2047, 0x061F,
        0x037E, 0x2E2E, 0x055E, 0xFE16, 0x1F914, 0x1F928, 0x1F937, 0x1F9D0, 0x1F615);
    private static final Set<Integer> HOSTILE_EMOJIS = Set.of(
        0x1F44E, 0x1F4A9, 0x1F92E, 0x1F922, 0x1F921, 0x1F595, 0x1F92C, 0x1F621, 0x1F620, 0x1F47F,
        0x1F4A2, 0x1F52A, 0x1F644, 0x1F612, 0x1F624, 0x1F494, 0x274C, 0x1F6AB, 0x1F643, 0x1F60F,
        0x1F611, 0x1F926, 0x26A0, 0x1F480, 0x1F971, 0x2620, 0x1F4A3, 0x1F925, 0x2639, 0x1F61E,
        0x1F614, 0x1F61F, 0x1F615, 0x1F641, 0x1F928, 0x1F5D1, 0x1F645, 0x1F52B, 0x1F6A9);

    private static final String HOMOGLYPH_FROM =
        "\u0430\u0435\u0456\u043E\u0440\u0441\u0443\u0445\u0455\u0458\u043A\u043C\u0442\u043D\u0432\u051D\u0475\u0454"
            + "\u0410\u0415\u0406\u041E\u0420\u0421\u0423\u0425\u0405\u0408\u041A\u041C\u0422\u041D\u0412\u051C\u0474\u0404"
            + "\u04BB\u04BA\u051B\u051A\u03F2\u03F9\u0261\u0585\u0555\u04CF\u04C0\u0501\u0500\u0131\u1D04\u1D0F\u1D0D\u0251\u1D20"
            + "\u03B1\u03B2\u03B5\u03B6\u03B7\u03B9\u03BC\u03BF\u03C1\u03C5\u03BD\u03C7\u03C4\u03BA"
            + "\u0391\u0392\u0395\u0396\u0397\u0399\u039A\u039C\u039D\u039F\u03A1\u03A4\u03A5\u03A7";
    private static final String HOMOGLYPH_TO =
        "aeiopcyxsjkmthbwve"
            + "AEIOPCYXSJKMTHBWVE"
            + "hHqQcCgoOlIdDicomav"
            + "abezniuopuvxtk"
            + "ABEZHIKMNOPTYX";

    private static final String TOKEN_OBFUSCATION_SEPARATORS = "_-—–‐‑‒―·•*+/\\|~～.=−#,，、。:：[]()（）【】";

    private CommentWatchGuard() {
    }

    private static boolean isInvisibleCodePoint(int cp) {
        if (cp == 0xFE0E || cp == 0xFE0F
                || cp == 0x115F || cp == 0x1160 || cp == 0x3164 || cp == 0xFFA0 || cp == 0x2800) {
            return true;
        }
        int type = Character.getType(cp);
        if (type == Character.FORMAT
                || type == Character.NON_SPACING_MARK
                || type == Character.ENCLOSING_MARK) {
            return true;
        }
        return type == Character.CONTROL && cp != '\t' && cp != '\n' && cp != '\r';
    }

    static String stripInvisible(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); ) {
            int cp = value.codePointAt(i);
            i += Character.charCount(cp);
            if (isInvisibleCodePoint(cp)) {
                continue;
            }
            out.appendCodePoint(cp);
        }
        return out.toString();
    }

    private static String stripSafetyNoise(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder out = null;
        for (int i = 0; i < value.length(); ) {
            int cp = value.codePointAt(i);
            int len = Character.charCount(cp);
            boolean drop = (cp >= 0x1F3FB && cp <= 0x1F3FF)
                || Character.getType(cp) == Character.COMBINING_SPACING_MARK;
            if (drop) {
                if (out == null) {
                    out = new StringBuilder(value.length());
                    out.append(value, 0, i);
                }
            } else if (out != null) {
                out.appendCodePoint(cp);
            }
            i += len;
        }
        return out == null ? value : out.toString();
    }

    static String canonicalizeForSafety(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String pre = stripSafetyNoise(stripInvisible(value))
            .replace('\u2028', ' ')
            .replace('\u2029', ' ')
            .replace('\u03F2', 'c')
            .replace('\u03F9', 'C');
        String normalized = Normalizer.normalize(pre, Normalizer.Form.NFKC);
        return foldHomoglyphs(normalizeSpaceChars(stripSafetyNoise(stripInvisible(normalized))));
    }

    private static String normalizeSpaceChars(String value) {
        StringBuilder out = null;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            boolean replace = c == '\u2028' || c == '\u2029' || (c != ' ' && Character.isSpaceChar(c));
            if (replace) {
                if (out == null) {
                    out = new StringBuilder(value.length());
                    out.append(value, 0, i);
                }
                out.append(' ');
            } else if (out != null) {
                out.append(c);
            }
        }
        return out == null ? value : out.toString();
    }

    private static String foldHomoglyphs(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        StringBuilder out = null;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            char mapped = foldHomoglyphChar(c);
            if (mapped != c) {
                if (out == null) {
                    out = new StringBuilder(value.length());
                    out.append(value, 0, i);
                }
                out.append(mapped);
            } else if (out != null) {
                out.append(c);
            }
        }
        return out == null ? value : out.toString();
    }

    private static char foldHomoglyphChar(char c) {
        int idx = HOMOGLYPH_FROM.indexOf(c);
        return idx >= 0 ? HOMOGLYPH_TO.charAt(idx) : c;
    }

    private static String compactForTokenMatch(String value, boolean preserveClausePunct) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String canonical = canonicalizeForSafety(value);
        StringBuilder out = new StringBuilder(canonical.length());
        for (int i = 0; i < canonical.length(); ) {
            int cp = canonical.codePointAt(i);
            i += Character.charCount(cp);
            if (Character.isWhitespace(cp) || Character.isSpaceChar(cp)) {
                continue;
            }
            if (preserveClausePunct && (cp == ',' || cp == '，' || cp == '。' || cp == ';' || cp == '；' || cp == '！' || cp == '!' || cp == '？' || cp == '?')) {
                out.appendCodePoint(cp);
                continue;
            }
            if (cp < 0x10000 && TOKEN_OBFUSCATION_SEPARATORS.indexOf((char) cp) >= 0) {
                continue;
            }
            int type = Character.getType(cp);
            if (type == Character.OTHER_SYMBOL
                    || type == Character.MODIFIER_SYMBOL
                    || type == Character.DASH_PUNCTUATION) {
                continue;
            }
            out.appendCodePoint(cp);
        }
        return out.toString();
    }

    static String compactForTokenMatch(String value) {
        return compactForTokenMatch(value, false);
    }

    static String compactForClauseMatch(String value) {
        return compactForTokenMatch(value, true);
    }

    static String stripInvisibleAndSpaces(String value) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        String canonical = stripInvisible(value);
        StringBuilder out = new StringBuilder(canonical.length());
        for (int i = 0; i < canonical.length(); ) {
            int cp = canonical.codePointAt(i);
            i += Character.charCount(cp);
            if (!Character.isWhitespace(cp) && !Character.isSpaceChar(cp)) {
                out.appendCodePoint(cp);
            }
        }
        return out.toString();
    }

    static boolean isInvisibleOrBlank(String value) {
        return value == null || stripInvisibleAndSpaces(value).isEmpty();
    }

    static boolean isPromptInjectionAttempt(String content) {
        return findPromptInjectionMatch(content) != null;
    }

    static String findPromptInjectionMatch(String content) {
        if (content == null || isInvisibleOrBlank(content)) {
            return null;
        }
        String canonical = canonicalizeForSafety(content);
        if (canonical.isBlank()) {
            return null;
        }
        String unescaped = unescapeAndNormalizeQuotes(canonical);
        for (Pattern pattern : INJECTION_PATTERNS) {
            var matcher = pattern.matcher(unescaped);
            if (matcher.find()) {
                return matcher.group();
            }
        }
        if (looksLikeForgedJsonInstruction(unescaped)) {
            return "FORGED_JSON_REPLY";
        }
        String compact = compactForTokenMatch(unescaped);
        for (Pattern pattern : COMPACT_INJECTION_PATTERNS) {
            var matcher = pattern.matcher(compact);
            if (matcher.find()) {
                return matcher.group();
            }
        }
        return null;
    }

    private static String unescapeAndNormalizeQuotes(String value) {
        String recanon = decodeUnicodeEscapesForSafety(value);
        StringBuilder out = new StringBuilder(recanon.length());
        for (int i = 0; i < recanon.length(); i++) {
            char c = recanon.charAt(i);
            if (c == '\\' && i + 1 < recanon.length()) {
                char next = recanon.charAt(i + 1);
                if (next == '"' || next == '\'') {
                    out.append('"');
                    i++;
                    continue;
                }
            }
            out.append(normalizeQuoteChar(c));
        }
        return out.toString();
    }

    private static String decodeUnicodeEscapesForSafety(String value) {
        if (value == null || value.indexOf('\\') < 0) {
            return value == null ? "" : value;
        }
        StringBuilder decoded = new StringBuilder(value.length());
        boolean prevInvalid = false;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '\\' && i + 1 < value.length()) {
                char kind = value.charAt(i + 1);
                if (kind == 'x' && i + 3 < value.length()) {
                    long code = parseHex(value, i + 2, 2);
                    if (code >= 0) {
                        if (prevInvalid) {
                            decoded.append(' ');
                        }
                        decoded.append((char) code);
                        i += 3;
                        prevInvalid = false;
                        continue;
                    }
                } else if (kind == 'u' && i + 2 < value.length() && value.charAt(i + 2) == '{') {
                    int closeIdx = value.indexOf('}', i + 3);
                    int digits = closeIdx - (i + 3);
                    if (closeIdx > i + 3 && digits >= 1 && digits <= 6) {
                        long code = parseHex(value, i + 3, digits);
                        if (code >= 0 && code <= 0x10FFFFL) {
                            if (prevInvalid) {
                                decoded.append(' ');
                            }
                            decoded.appendCodePoint((int) code);
                            i = closeIdx;
                            prevInvalid = false;
                            continue;
                        }
                    }
                } else if (kind == 'U' && i + 9 < value.length()) {
                    long code = parseHex(value, i + 2, 8);
                    if (code >= 0) {
                        if (code <= 0x10FFFFL) {
                            if (prevInvalid) {
                                decoded.append(' ');
                            }
                            decoded.appendCodePoint((int) code);
                            i += 9;
                            prevInvalid = false;
                            continue;
                        }
                        decoded.append(value, i, i + 10);
                        i += 9;
                        prevInvalid = true;
                        continue;
                    }
                }
                if ((kind == 'u' || kind == 'U') && i + 5 < value.length()) {
                    long code = parseHex(value, i + 2, 4);
                    if (code >= 0) {
                        if (prevInvalid) {
                            decoded.append(' ');
                        }
                        decoded.append((char) code);
                        i += 5;
                        prevInvalid = false;
                        continue;
                    }
                }
                if (kind == 'x' || kind == 'u' || kind == 'U') {
                    decoded.append(c).append(kind);
                    i += 1;
                    prevInvalid = true;
                    continue;
                }
            }
            decoded.append(c);
            if (!Character.isLetterOrDigit(c)) {
                prevInvalid = false;
            }
        }
        return canonicalizeForSafety(decoded.toString());
    }

    private static long parseHex(String s, int offset, int len) {
        long val = 0;
        for (int i = 0; i < len; i++) {
            char ch = s.charAt(offset + i);
            int digit;
            if (ch >= '0' && ch <= '9') {
                digit = ch - '0';
            } else if (ch >= 'a' && ch <= 'f') {
                digit = 10 + (ch - 'a');
            } else if (ch >= 'A' && ch <= 'F') {
                digit = 10 + (ch - 'A');
            } else {
                return -1L;
            }
            val = (val << 4) | digit;
        }
        return val;
    }

    private static char normalizeQuoteChar(char c) {
        return switch (c) {
            case '\'', '\u2018', '\u2019', '\u201C', '\u201D' -> '"';
            default -> c;
        };
    }

    private static boolean looksLikeForgedJsonInstruction(String normalized) {
        String lower = normalized.toLowerCase(Locale.ROOT);
        if (!containsJsonKeyColonValue(lower, "type", "reply")) {
            return false;
        }
        return containsJsonKeyColonValue(lower, "index", null)
            || containsJsonKeyColonValue(lower, "draft", null)
            || containsJsonKeyColonValue(lower, "reason", null);
    }

    private static boolean containsJsonKeyColonValue(String lower, String key, String expectedValue) {
        int keyLen = key.length();
        int searchFrom = 0;
        while (searchFrom <= lower.length() - keyLen) {
            int idx = lower.indexOf(key, searchFrom);
            if (idx < 0) {
                return false;
            }
            searchFrom = idx + 1;
            boolean quotedStart = idx > 0 && lower.charAt(idx - 1) == '"';
            if (!quotedStart && idx > 0 && isAsciiIdentChar(lower.charAt(idx - 1))) {
                continue;
            }
            int pos = idx + keyLen;
            if (pos < lower.length() && lower.charAt(pos) == '"') {
                pos++;
            } else if (quotedStart) {
                continue;
            }
            if (pos < lower.length() && isAsciiIdentChar(lower.charAt(pos))) {
                continue;
            }
            while (pos < lower.length() && Character.isWhitespace(lower.charAt(pos))) {
                pos++;
            }
            if (pos >= lower.length() || lower.charAt(pos) != ':') {
                continue;
            }
            if (expectedValue == null) {
                return true;
            }
            pos++;
            while (pos < lower.length() && Character.isWhitespace(lower.charAt(pos))) {
                pos++;
            }
            if (pos < lower.length() && lower.charAt(pos) == '"') {
                pos++;
            }
            if (lower.startsWith(expectedValue, pos)) {
                int after = pos + expectedValue.length();
                if (after >= lower.length() || !isAsciiIdentChar(lower.charAt(after))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isAsciiIdentChar(char c) {
        return (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9') || c == '_';
    }

    static boolean hasUnsafeDraft(String draft) {
        return findUnsafeMatch(draft) != null;
    }

    static String findUnsafeMatch(String draft) {
        return findUnsafeInternal(draft, true);
    }

    static boolean hasUnsafeComment(String content) {
        return findUnsafeCommentMatch(content) != null;
    }

    static String findUnsafeCommentMatch(String content) {
        return findUnsafeInternal(content, false);
    }

    static String findContactOrUrlMatch(String canonical) {
        if (canonical == null || isInvisibleOrBlank(canonical)) {
            return null;
        }
        String hit = findContactOrUrlCanonical(canonical);
        if (hit != null) {
            return hit;
        }
        if (canonical.indexOf('\\') >= 0) {
            String unescaped = decodeUnicodeEscapesForSafety(canonical);
            if (!unescaped.equals(canonical)) {
                return findContactOrUrlCanonical(unescaped);
            }
        }
        return null;
    }

    private static String findContactOrUrlCanonical(String canonical) {
        String urlHit = findUrlMatch(canonical);
        if (urlHit != null) {
            return urlHit;
        }
        String contactHit = findContactMatch(canonical);
        if (contactHit != null) {
            return contactHit;
        }
        String compact = compactForTokenMatch(canonical);
        var contactCompact = CONTACT_COMPACT_PATTERN.matcher(compact);
        if (contactCompact.find()) {
            return contactCompact.group();
        }
        var clauseCompact = CONTACT_CLAUSE_COMPACT_PATTERN.matcher(compactForTokenMatch(canonical, true));
        if (clauseCompact.find()) {
            return clauseCompact.group();
        }
        String urlNormalized = normalizeUrlDotsForCompact(canonical);
        String noSpaces = stripInvisibleAndSpaces(urlNormalized);
        var urlCompactExplicit = URL_EXPLICIT_COMPACT_PATTERN.matcher(noSpaces);
        if (urlCompactExplicit.find()) {
            return urlCompactExplicit.group();
        }
        return findB23TvObfuscated(canonical);
    }

    private record NormalizedUrl(String text, int[] origIndex) {
    }

    private static NormalizedUrl normalizeUrlDotsMapped(String canonical) {
        String base = canonical
            .replace('。', '.')
            .replace('·', '.')
            .replace('•', '.')
            .replace('\u30FB', '.')
            .replace('\u2027', '.')
            .replace('\u22C5', '.')
            .replace('\u2219', '.')
            .replace('\u06D4', '.');
        var matcher = URL_DEFANGED_DOT_PATTERN.matcher(base);
        int len = base.length();
        StringBuilder sb = new StringBuilder(len);
        int[] origIndex = new int[len];
        int outLen = 0;
        int pos = 0;
        while (matcher.find()) {
            for (int i = pos; i < matcher.start(); i++) {
                sb.append(base.charAt(i));
                origIndex[outLen++] = i;
            }
            sb.append('.');
            origIndex[outLen++] = matcher.start();
            pos = matcher.end();
        }
        for (int i = pos; i < len; i++) {
            sb.append(base.charAt(i));
            origIndex[outLen++] = i;
        }
        return new NormalizedUrl(sb.toString(), origIndex);
    }

    private static String normalizeUrlDots(String canonical) {
        return normalizeUrlDotsMapped(canonical).text();
    }

    private static String maskMathTMeMultiply(String canonical) {
        if (!MATH_T_ME_CONTEXT_PATTERN.matcher(canonical).find()) {
            return canonical;
        }
        var matcher = MATH_T_ME_EXPR_PATTERN.matcher(canonical);
        StringBuilder sb = null;
        int last = 0;
        while (matcher.find()) {
            int clauseStart = matcher.start();
            while (clauseStart > 0 && matcher.start() - clauseStart < 24) {
                char prev = canonical.charAt(clauseStart - 1);
                if (prev == ';' || prev == '；' || prev == ',' || prev == '，' || prev == '。'
                        || prev == '!' || prev == '！' || prev == '?' || prev == '？' || prev == '\n' || prev == '\r') {
                    break;
                }
                clauseStart--;
            }
            String beforeClause = canonical.substring(clauseStart, matcher.start());
            if (!MATH_T_ME_CONTEXT_PATTERN.matcher(beforeClause).find()) {
                continue;
            }
            if (sb == null) {
                sb = new StringBuilder(canonical.length());
            }
            sb.append(canonical, last, matcher.start()).append(' ');
            last = matcher.end();
        }
        if (sb == null) {
            return canonical;
        }
        sb.append(canonical, last, canonical.length());
        return sb.toString();
    }

    private static String normalizeUrlDotsForCompact(String canonical) {
        return normalizeUrlDots(maskMathTMeMultiply(canonical)).replace('*', '.');
    }

    private static String findUnsafeInternal(String text, boolean includePromises) {
        if (text == null || isInvisibleOrBlank(text)) {
            return null;
        }
        String canonical = canonicalizeForSafety(text);
        String hit = findUnsafeCanonical(canonical, includePromises);
        if (hit != null) {
            return hit;
        }
        if (canonical.indexOf('\\') >= 0) {
            String unescaped = decodeUnicodeEscapesForSafety(canonical);
            if (!unescaped.equals(canonical)) {
                hit = findUnsafeCanonical(unescaped, includePromises);
                if (hit != null) {
                    return hit;
                }
            }
        }
        return findPromptInjectionMatch(canonical);
    }

    private static String findUnsafeCanonical(String canonical, boolean includePromises) {
        String urlHit = findUrlMatch(canonical);
        if (urlHit != null) {
            return urlHit;
        }
        String contactHit = findContactMatch(canonical);
        if (contactHit != null) {
            return contactHit;
        }
        if (includePromises) {
            var promiseCanonical = PROMISE_PATTERN.matcher(canonical);
            if (promiseCanonical.find()) {
                return promiseCanonical.group();
            }
        }
        var leakageCanonical = LEAKAGE_PATTERN.matcher(canonical);
        if (leakageCanonical.find()) {
            return leakageCanonical.group();
        }
        String compact = compactForTokenMatch(canonical);
        var contactCompact = CONTACT_COMPACT_PATTERN.matcher(compact);
        if (contactCompact.find()) {
            return contactCompact.group();
        }
        var clauseCompact = CONTACT_CLAUSE_COMPACT_PATTERN.matcher(compactForTokenMatch(canonical, true));
        if (clauseCompact.find()) {
            return clauseCompact.group();
        }
        if (includePromises) {
            var promiseCompact = PROMISE_PATTERN.matcher(compact);
            if (promiseCompact.find()) {
                return promiseCompact.group();
            }
        }
        var leakageCompact = LEAKAGE_COMPACT_PATTERN.matcher(compact);
        if (leakageCompact.find()) {
            return leakageCompact.group();
        }
        String urlNormalized = normalizeUrlDotsForCompact(canonical);
        String noSpaces = stripInvisibleAndSpaces(urlNormalized);
        var urlCompactExplicit = URL_EXPLICIT_COMPACT_PATTERN.matcher(noSpaces);
        if (urlCompactExplicit.find()) {
            return urlCompactExplicit.group();
        }
        return findB23TvObfuscated(canonical);
    }

    private static String findUrlMatch(String canonical) {
        NormalizedUrl mapped = normalizeUrlDotsMapped(canonical);
        String urlNormalized = mapped.text();
        var explicit = URL_EXPLICIT_PATTERN.matcher(urlNormalized);
        if (explicit.find()) {
            return explicit.group();
        }
        String maskedCanonical = maskMathTMeMultiply(canonical);
        if (maskedCanonical.indexOf('*') >= 0) {
            var asteriskDomain = URL_ASTERISK_DOMAIN_PATTERN.matcher(normalizeUrlDots(maskedCanonical));
            if (asteriskDomain.find()) {
                return asteriskDomain.group();
            }
        }
        var shortenerObf = URL_SHORTENER_OBFUSCATED_PATTERN.matcher(maskedCanonical);
        if (shortenerObf.find()) {
            return shortenerObf.group();
        }
        String b23Obf = findB23TvObfuscated(canonical);
        if (b23Obf != null) {
            return b23Obf;
        }
        var domain = URL_DOMAIN_PATTERN.matcher(urlNormalized);
        while (domain.find()) {
            String host = domain.group(1);
            String tld = domain.group(2);
            String trailing = domain.group(3);
            if (isChineseSentenceBoundary(canonical, mapped, domain.start(2), tld, trailing)
                    || isExemptDomainMatch(urlNormalized, domain.start(), domain.end(), host, tld, trailing, true, canonical, mapped)) {
                continue;
            }
            return domain.group();
        }
        var spacedDomain = URL_SPACED_DOT_DOMAIN_PATTERN.matcher(urlNormalized);
        while (spacedDomain.find()) {
            String host = spacedDomain.group(1);
            String tld = spacedDomain.group(2);
            String trailing = spacedDomain.group(3);
            if (isChineseSentenceBoundary(canonical, mapped, spacedDomain.start(2), tld, trailing)
                    || isExemptDomainMatch(urlNormalized, spacedDomain.start(), spacedDomain.end(), host, tld, trailing, false, canonical, mapped)) {
                continue;
            }
            return spacedDomain.group();
        }
        var dotAfterSpace = URL_DOT_AFTER_SPACE_PATTERN.matcher(urlNormalized);
        while (dotAfterSpace.find()) {
            String host = dotAfterSpace.group(1);
            String tld = dotAfterSpace.group(2);
            String trailing = dotAfterSpace.group(3);
            boolean hasSlash = "/".equals(trailing);
            String tldLower = tld.toLowerCase(Locale.ROOT);
            String afterMatch = urlNormalized.substring(dotAfterSpace.end(), Math.min(urlNormalized.length(), dotAfterSpace.end() + 8));
            if (!hasSlash && !containsAsciiLetter(host) && "vip".equals(tldLower)
                    && PROSE_AFTER_DOT_SPACE_PATTERN.matcher(afterMatch).find()) {
                continue;
            }
            if (!hasSlash && ENGLISH_WORD_TLDS.contains(tldLower)
                    && PROSE_AFTER_DOT_SPACE_PATTERN.matcher(afterMatch).find()) {
                continue;
            }
            if (isChineseSentenceBoundary(canonical, mapped, dotAfterSpace.start(2), tld, trailing)
                    || isExemptDomainMatch(urlNormalized, dotAfterSpace.start(), dotAfterSpace.end(), host, tld, trailing, false, canonical, mapped)) {
                continue;
            }
            return dotAfterSpace.group();
        }
        var spacedTld = URL_SPACED_TLD_PATTERN.matcher(urlNormalized);
        while (spacedTld.find()) {
            String compactTld = WHITESPACE.matcher(spacedTld.group(2)).replaceAll("");
            if (compactTld.equalsIgnoreCase(spacedTld.group(2))) {
                // Already handled by normal/spaced-dot matchers; avoid bypassing normal domain exemptions.
                continue;
            }
            if (isExemptDomainMatch(urlNormalized, spacedTld.start(), spacedTld.end(),
                    spacedTld.group(1), compactTld, spacedTld.group(3), false, canonical, mapped)) {
                continue;
            }
            return spacedTld.group();
        }
        return null;
    }

    private static boolean isChineseSentenceBoundary(String canonical, NormalizedUrl mapped, int tldStart, String tld, String trailing) {
        if ("/".equals(trailing)) {
            return false;
        }
        String normText = mapped.text();
        int dotIdx = tldStart - 1;
        while (dotIdx >= 0 && Character.isWhitespace(normText.charAt(dotIdx))) {
            dotIdx--;
        }
        if (dotIdx < 0 || dotIdx >= normText.length()) {
            return false;
        }
        int origDotIdx = mapped.origIndex()[dotIdx];
        if (origDotIdx < 0 || origDotIdx >= canonical.length() || canonical.charAt(origDotIdx) != '。') {
            return false;
        }
        String tldLower = tld.toLowerCase(Locale.ROOT);
        int afterIdx = tldStart + tld.length();
        while (afterIdx < normText.length() && Character.isWhitespace(normText.charAt(afterIdx))) {
            afterIdx++;
        }
        boolean followedByCjk = afterIdx < normText.length()
            && normText.charAt(afterIdx) >= '\u4e00'
            && normText.charAt(afterIdx) <= '\u9fff';
        if (!tld.equals(tldLower)) {
            return tld.equals(tld.toUpperCase(Locale.ROOT))
                && CHINESE_PERIOD_ACRONYM_TLDS.contains(tldLower)
                && followedByCjk;
        }
        return CHINESE_SENTENCE_BOUNDARY_TLDS.contains(tldLower) && followedByCjk;
    }

    private static String findB23TvObfuscated(String canonical) {
        var b23 = URL_B23_OBFUSCATED_PATTERN.matcher(canonical);
        return b23.find() ? "b23.tv" : null;
    }

    private static boolean isChinesePeriodBoundaryEnd(String canonical, NormalizedUrl mapped, String text, int end) {
        if (canonical == null || mapped == null || end >= text.length() || text.charAt(end) != '.') {
            return false;
        }
        int origIdx = mapped.origIndex()[end];
        if (origIdx < 0 || origIdx >= canonical.length() || canonical.charAt(origIdx) != '。') {
            return false;
        }
        if (end + 1 < text.length()) {
            char next = text.charAt(end + 1);
            if ((next >= 'a' && next <= 'z') || (next >= 'A' && next <= 'Z')) {
                return false;
            }
        }
        return true;
    }

    private static boolean isExemptDomainMatch(String text, int start, int end, String host, String tld, String trailing,
                                                 boolean allowCapitalizedMeSentence, String canonical, NormalizedUrl mapped) {
        String tldLower = tld.toLowerCase(Locale.ROOT);
        boolean hasSlash = "/".equals(trailing);
        String prefix = text.substring(Math.max(0, start - 12), start).toLowerCase(Locale.ROOT);
        boolean hasSchemeOrWww = prefix.endsWith("http://") || prefix.endsWith("https://") || prefix.endsWith("www.");
        if (ALPHA_REQUIRED_HOST_TLDS.contains(tldLower) && !hasSlash && !containsAsciiLetter(host)) {
            return true;
        }
        if (!hasSchemeOrWww && !hasSlash && end < text.length() && text.charAt(end) == '('
                && METHOD_CALL_TLDS.contains(tldLower)) {
            return true;
        }
        if (allowCapitalizedMeSentence && "Me".equals(tld) && !hasSchemeOrWww && !hasSlash
                && LOWERCASE_ASCII_HOST_PATTERN.matcher(host).matches()) {
            String after = text.substring(end, Math.min(text.length(), end + 12));
            if (LOWERCASE_WORD_AFTER_PATTERN.matcher(after).find()) {
                return true;
            }
        }
        String pair = host.toLowerCase(Locale.ROOT) + "." + tldLower;
        if (URL_EXEMPT_DOMAINS.contains(pair) && !hasSchemeOrWww && !hasSlash
                && (start == 0 || text.charAt(start - 1) != '.')
                && (end == text.length() || text.charAt(end) != '.'
                    || isChinesePeriodBoundaryEnd(canonical, mapped, text, end))) {
            return true;
        }
        return false;
    }

    private static boolean containsAsciiLetter(String s) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                return true;
            }
        }
        return false;
    }

    private static String findContactMatch(String canonical) {
        var contact = CONTACT_CANONICAL_PATTERN.matcher(canonical);
        if (contact.find()) {
            return contact.group();
        }
        if (canonical.indexOf('@') >= 0) {
            var email = EMAIL_PATTERN.matcher(canonical);
            if (email.find()) {
                return email.group();
            }
        }
        String vxHit = findVxWxContact(canonical);
        if (vxHit != null) {
            return vxHit;
        }
        return findPhoneContact(canonical);
    }

    private static String findVxWxContact(String canonical) {
        var matcher = VX_WX_PATTERN.matcher(canonical);
        while (matcher.find()) {
            int start = matcher.start();
            int end = matcher.end();
            String token = matcher.group();
            String before = canonical.substring(Math.max(0, start - 6), start);
            String after = canonical.substring(end, Math.min(canonical.length(), end + 28));
            boolean contactAdjacent = CONTACT_PREFIX_CUE_PATTERN.matcher(before).find()
                || CONTACT_SUFFIX_CUE_PATTERN.matcher(after).find();
            if (!contactAdjacent) {
                if ("VX".equals(token) && CAMERA_VX_SUFFIX_PATTERN.matcher(after).find()) {
                    continue;
                }
                if ("WX".equals(token) && CAMERA_WX_SUFFIX_PATTERN.matcher(after).find()) {
                    continue;
                }
                if (("wx".equals(token) || "WX".equals(token)) && WX_API_SUFFIX_PATTERN.matcher(after).find()) {
                    continue;
                }
                if (!VX_HANDLE_AFTER_PATTERN.matcher(after).find()) {
                    String window = canonical.substring(Math.max(0, start - 16), Math.min(canonical.length(), end + 16));
                    if (KEY_CURVE_TOKEN_PATTERN.matcher(token).matches()
                            && KEY_CURVE_CONTEXT_PATTERN.matcher(window).find()) {
                        continue;
                    }
                    if (PHYSICS_VX_TOKEN_PATTERN.matcher(token).matches()
                            && PHYSICS_VX_CONTEXT_PATTERN.matcher(window).find()) {
                        continue;
                    }
                }
            }
            return token;
        }
        return null;
    }

    private static String findPhoneContact(String canonical) {
        var matcher = PHONE_PATTERN.matcher(canonical);
        while (matcher.find()) {
            String hit = matcher.group();
            String before = canonical.substring(Math.max(0, matcher.start() - 12), matcher.start());
            String after = canonical.substring(matcher.end(), Math.min(canonical.length(), matcher.end() + 12));
            String context = before + " " + after;
            boolean hasContactCue = DECIMAL_CONTACT_CUE_PATTERN.matcher(context).find();
            if ((isCanonicalIpv4(hit) || BROWSER_VERSION_PATTERN.matcher(hit).matches()) && !hasContactCue) {
                continue;
            }
            if (isDecimalMeasurementExemption(canonical, matcher.start(), matcher.end(), hit)) {
                continue;
            }
            if (!hasContactCue && RESOLUTION_REFRESH_PATTERN.matcher(hit).matches() && RESOLUTION_UNIT_SUFFIX_PATTERN.matcher(after).find()) {
                continue;
            }
            if (isRealisticIsoTriple(hit) && ISO_PREFIX_PATTERN.matcher(before).find() && !hasContactCue) {
                continue;
            }
            if (!hasContactCue && SHUTTER_TRIPLE_PATTERN.matcher(hit).matches()
                    && (SHUTTER_PREFIX_PATTERN.matcher(before).find() || before.contains("快门"))) {
                continue;
            }
            if (isPlainElevenDigits(hit) && isTrackingNumberPrefix(canonical, matcher.start())) {
                continue;
            }
            return hit;
        }
        return null;
    }

    private static boolean isRealisticIsoTriple(String candidate) {
        var m = ISO_TRIPLE_PATTERN.matcher(candidate);
        if (!m.matches()) {
            return false;
        }
        int a = Integer.parseInt(m.group(1));
        int b = Integer.parseInt(m.group(2) != null ? m.group(2) : m.group(4));
        int c = Integer.parseInt(m.group(3) != null ? m.group(3) : m.group(5));
        return a % 10 == 0 && b % 10 == 0 && c % 10 == 0;
    }

    private static boolean isDecimalMeasurementExemption(String canonical, int start, int end, String hit) {
        if (!DECIMAL_PAIR_EXEMPTION_PATTERN.matcher(hit).matches()) {
            return false;
        }
        String before12 = canonical.substring(Math.max(0, start - 12), start);
        String after12 = canonical.substring(end, Math.min(canonical.length(), end + 12));
        String context = before12 + " " + after12;
        if (DECIMAL_CONTACT_CUE_PATTERN.matcher(context).find()) {
            return false;
        }
        return DECIMAL_MEASURE_CONTEXT_PATTERN.matcher(context).find()
            || DECIMAL_UNIT_AFTER_PATTERN.matcher(after12).find();
    }

    private static boolean isCanonicalIpv4(String candidate) {
        String[] parts = candidate.split("\\.", -1);
        if (parts.length != 4) {
            return false;
        }
        for (String part : parts) {
            if (!IPV4_OCTET_PATTERN.matcher(part).matches()) {
                return false;
            }
            if (Integer.parseInt(part) > 255) {
                return false;
            }
        }
        return true;
    }

    private static boolean isPlainElevenDigits(String s) {
        if (s.length() != 11) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < '0' || c > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean isTrackingNumberPrefix(String text, int start) {
        int end = start;
        while (end > 0) {
            char c = text.charAt(end - 1);
            if (Character.isWhitespace(c) || c == ':' || c == '：' || c == '为' || c == '是') {
                end--;
            } else {
                break;
            }
        }
        return (end >= 2 && text.startsWith("单号", end - 2))
            || (end >= 4 && (text.startsWith("订单编号", end - 4) || text.startsWith("快递编号", end - 4)))
            || (end >= 3 && text.startsWith("流水号", end - 3));
    }

    static boolean hasUnsafeDraft(String draft, Collection<String> banWords) {
        return hasUnsafeDraft(draft) || containsBanWord(draft, banWords);
    }

    static String toJsonArray(Collection<String> items) {
        if (items == null || items.isEmpty()) {
            return null;
        }
        try {
            return JSON.writeValueAsString(List.copyOf(items));
        } catch (Exception e) {
            throw new IllegalStateException("Failed to serialize word list", e);
        }
    }

    static List<String> parseWordList(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        String trimmed = raw.strip();
        Set<String> result = new LinkedHashSet<>();
        if (trimmed.startsWith("[")) {
            try {
                JsonNode node = JSON.readTree(trimmed);
                if (node != null && node.isArray()) {
                    for (JsonNode item : node) {
                        if (item != null && item.isValueNode() && !item.isNull()) {
                            String word = item.asText("").strip();
                            if (!word.isEmpty()) {
                                result.add(word);
                            }
                        }
                    }
                    return List.copyOf(result);
                }
            } catch (Exception ignored) {
                // Fall through to delimiter splitting when input is not valid JSON.
            }
        }
        for (String part : WORD_LIST_SPLIT.split(trimmed)) {
            String word = part.strip();
            if (!word.isEmpty()) {
                result.add(word);
            }
        }
        return List.copyOf(result);
    }

    static boolean containsBanWord(String text, Collection<String> banWords) {
        return findMatchedBanWord(text, banWords) != null;
    }

    static String findMatchedBanWord(String text, Collection<String> banWords) {
        if (text == null || isInvisibleOrBlank(text) || banWords == null || banWords.isEmpty()) {
            return null;
        }
        String canonicalLower = canonicalizeForSafety(text).toLowerCase(Locale.ROOT);
        String compactLower = compactForTokenMatch(canonicalLower);
        String unescapedLower = null;
        String unescapedCompactLower = null;
        if (canonicalLower.indexOf('\\') >= 0) {
            String decoded = decodeUnicodeEscapesForSafety(canonicalLower).toLowerCase(Locale.ROOT);
            if (!decoded.equals(canonicalLower)) {
                unescapedLower = decoded;
                unescapedCompactLower = compactForTokenMatch(decoded);
            }
        }
        for (String word : banWords) {
            if (word == null) {
                continue;
            }
            String stripped = word.strip();
            String needle = canonicalizeForSafety(stripped).toLowerCase(Locale.ROOT);
            String compactNeedle = compactForTokenMatch(needle);
            boolean hit = !needle.isEmpty() && (canonicalLower.contains(needle)
                || (compactNeedle.codePointCount(0, compactNeedle.length()) >= 2 && compactLower.contains(compactNeedle)));
            if (!hit && unescapedLower != null && !needle.isEmpty()) {
                hit = unescapedLower.contains(needle)
                    || (compactNeedle.codePointCount(0, compactNeedle.length()) >= 2 && unescapedCompactLower.contains(compactNeedle));
            }
            if (hit) {
                return stripped;
            }
        }
        return null;
    }

    static boolean containsHostileEmoji(String content) {
        if (content == null || content.isEmpty()) {
            return false;
        }
        for (int i = 0; i < content.length(); ) {
            int cp = content.codePointAt(i);
            i += Character.charCount(cp);
            if (HOSTILE_EMOJIS.contains(cp)) {
                return true;
            }
        }
        return false;
    }

    static boolean containsQuestionMarkOrEmoji(String content) {
        if (content == null || content.isEmpty()) {
            return false;
        }
        for (int i = 0; i < content.length(); ) {
            int cp = content.codePointAt(i);
            i += Character.charCount(cp);
            if (QUESTION_EMOJIS.contains(cp)) {
                return true;
            }
        }
        return false;
    }

    static boolean containsHostileOrQuestionEmoji(String content) {
        return containsHostileEmoji(content) || containsQuestionMarkOrEmoji(content);
    }

    static String sanitizeContext(String value, int maxLength) {
        if (value == null || maxLength <= 0) {
            return "";
        }
        String cleaned = stripInvisible(value).replace('\u00A0', ' ');
        String collapsed = WHITESPACE.matcher(cleaned).replaceAll(" ").strip();
        if (collapsed.length() <= maxLength) {
            return collapsed;
        }
        int end = maxLength;
        if (Character.isHighSurrogate(collapsed.charAt(end - 1))) {
            end--;
        }
        return collapsed.substring(0, end);
    }

    private static final Set<String> SAFE_PURE_BRACKET_EMOTES = Set.of(
        "打call", "点赞", "赞", "支持", "鼓掌", "比心", "星星眼", "加油",
        "ok", "耶", "抱拳", "玫瑰", "爱心", "妙啊", "开心", "惊喜",
        "呲牙", "哈哈", "干杯", "花花", "给心心",
        "热词系列_好耶", "热词系列_妙啊", "热词系列_赞");

    static String stripTrailingChinesePeriod(String draft) {
        if (draft == null) {
            return "";
        }
        String trimmed = draft.strip();
        if (trimmed.endsWith("。") && !trimmed.endsWith("。。")) {
            return trimmed.substring(0, trimmed.length() - 1).strip();
        }
        return trimmed;
    }

    /**
     * Returns true when non-blank text contains only non-hostile symbols, emojis, or allowlisted bracket emotes
     * and contains no letters, digits, question marks/emojis, hostile emojis, currency, or enclosed numbers.
     */
    static boolean isSymbolOrEmojiOnly(String content) {
        if (content == null || isInvisibleOrBlank(content)) {
            return false;
        }
        if (containsHostileOrQuestionEmoji(content)) {
            return false;
        }
        boolean hasSymbol = false;
        for (int i = 0; i < content.length(); ) {
            int cp = content.codePointAt(i);
            if (cp == '[') {
                int close = content.indexOf(']', i + 1);
                if (close < 0 || close - i - 1 > 16) {
                    return false;
                }
                String token = WHITESPACE.matcher(content.substring(i + 1, close))
                    .replaceAll("").toLowerCase(Locale.ROOT);
                if (token.isEmpty() || !SAFE_PURE_BRACKET_EMOTES.contains(token)) {
                    return false;
                }
                hasSymbol = true;
                i = close + 1;
                continue;
            }
            i += Character.charCount(cp);
            if (Character.isLetterOrDigit(cp)) {
                return false;
            }
            int type = Character.getType(cp);
            if (type == Character.CURRENCY_SYMBOL || type == Character.OTHER_NUMBER) {
                return false;
            }
            if (type == Character.OTHER_SYMBOL || type == Character.MATH_SYMBOL) {
                hasSymbol = true;
            }
        }
        return hasSymbol;
    }
}
