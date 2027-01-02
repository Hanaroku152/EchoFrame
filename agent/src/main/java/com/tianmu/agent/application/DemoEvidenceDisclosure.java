package com.tianmu.agent.application;

import com.tianmu.agent.core.AgentException;
import com.tianmu.agent.core.AgentTypes.Evidence;
import com.tianmu.agent.core.AgentTypes.MetricData;
import com.tianmu.agent.core.DanmakuTypes;
import com.tianmu.agent.core.FeedbackAnalysis;
import com.tianmu.agent.core.ReportCheckpoint;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** Ensures final answers accurately disclose demo evidence without duplicating valid markers. */
public final class DemoEvidenceDisclosure {
    static final String ALL_DEMO_NOTICE = "注：以上数据为演示数据，仅供功能参考，不代表真实统计结果。";
    static final String COMPACT_ALL_DEMO_MARKER = "（演示数据）";
    static final int MAX_ANSWER_LENGTH = 8000;
    private static final String DEMO_FEEDBACK_MODEL = "demo-scripted-feedback";

    private static final Pattern DEMO_DISCLOSURE = Pattern.compile(
            "(?:演示|模拟|示例|样例)(?:模拟)?(?:数据|环境|结果|记录|统计|指标)"
                    + "|【(?:演示|模拟)(?:数据)?】"
                    + "|[（(]\\s*(?:(?:演示|模拟)(?:数据)?|(?i:demo)(?:\\s*data)?)\\s*[）)]"
                    + "|(?i)(?<![a-z0-9_./-])demo\\s*(?:数据|data|环境|mode)(?![a-z0-9_])");

    private static final Pattern NEGATION_PREFIX = Pattern.compile(
            "(?:非|不是|并非是|并非|不属于|不为|(?i:not)|(?i:non-))$");

    private static final Pattern BLANKET_LEADING = Pattern.compile("^\\s*【(?:演示|模拟)(?:数据)?】");
    private static final Pattern BLANKET_DEMO = Pattern.compile(
            "(?:(?:以上|上述|全部|所有|整篇|本次|当前)(?:引用|返回|这些)?的?(?:数据|结果|统计|指标|内容)?(?:均|都)?(?:为|属于|来自)|(?:均|都)(?:为|属于|来自))(?:演示|模拟)");

    private static final Pattern CLAUSE_SPLIT = Pattern.compile("\\r?\\n|[。！？!；;，,]");
    private static final Pattern CONTRAST_TERM = Pattern.compile("真实|实际|非演示|非模拟");
    private static final Pattern FACT_TERM_IN_TAIL = Pattern.compile("\\d|昨天|前天|今天|评论|弹幕|画面|转写|反馈|视频");
    private static final Pattern TRAILING_PARAGRAPH = Pattern.compile("(\\r?\\n\\s*\\r?\\n)([^\\r\\n]+(?:\\r?\\n[^\\r\\n]+)*)\\s*$");
    private static final Pattern TRAILING_LINE = Pattern.compile("(\\r?\\n)([^\\r\\n]+)\\s*$");

    private DemoEvidenceDisclosure() {}

    public static String ensure(String text, List<Evidence> citedEvidence, Map<String, Evidence> allEvidence) {
        return ensure(text, citedEvidence, allEvidence, null);
    }

    public static String ensure(String text, List<Evidence> citedEvidence,
                                Map<String, Evidence> allEvidence, LocalDate businessDate) {
        if (text == null || text.isBlank() || citedEvidence == null || citedEvidence.isEmpty()) {
            return text;
        }
        Map<String, Evidence> known = allEvidence == null ? Map.of() : allEvidence;
        Map<String, Evidence> uniqueCited = new LinkedHashMap<>();
        for (Evidence item : citedEvidence) {
            if (item != null) uniqueCited.putIfAbsent(item.id(), item);
        }
        List<Evidence> demoItems = new ArrayList<>();
        List<Evidence> realItems = new ArrayList<>();
        for (Evidence item : uniqueCited.values()) {
            if (isDemo(item, known)) demoItems.add(item);
            else realItems.add(item);
        }
        if (demoItems.isEmpty()) return text;
        if (realItems.isEmpty()) {
            return ensureAllDemo(text, demoItems, known, businessDate);
        }
        return ensureMixed(text, demoItems, realItems, known, businessDate);
    }

    static boolean isDemo(Evidence evidence, Map<String, Evidence> allEvidence) {
        return isDemo(evidence, allEvidence == null ? Map.of() : allEvidence, new HashSet<>());
    }

    private static boolean isDemo(Evidence evidence, Map<String, Evidence> allEvidence, Set<String> visited) {
        if (evidence == null || !visited.add(evidence.id())) return false;
        if (evidence.data() != null) return evidence.data().demo();
        if (evidence.analysis() != null) return evidence.analysis().demo();
        if (evidence.feedback() != null) return DEMO_FEEDBACK_MODEL.equals(evidence.feedback().model());
        ReportCheckpoint checkpoint = evidence.reportCheckpoint();
        if (checkpoint != null) {
            return isDemo(allEvidence.get(checkpoint.evidenceId()), allEvidence, visited);
        }
        return false;
    }

    static String scopeLabel(Evidence evidence, Map<String, Evidence> allEvidence) {
        return scopeLabel(evidence, allEvidence == null ? Map.of() : allEvidence, new HashSet<>());
    }

    private static String scopeLabel(Evidence evidence, Map<String, Evidence> allEvidence, Set<String> visited) {
        if (evidence == null || !visited.add(evidence.id())) return "报告检查点";
        MetricData metric = evidence.data();
        if (metric != null) {
            return "视频 " + metric.videoId() + " " + metric.date() + " " + metricLabel(metric.metric());
        }
        DanmakuTypes.Dataset analysis = evidence.analysis();
        if (analysis != null) {
            return "视频 " + analysis.query().videoId() + " 弹幕分析";
        }
        FeedbackAnalysis.Binding feedback = evidence.feedback();
        if (feedback != null) {
            return "视频 " + feedback.request().query().videoId() + " 反馈分析";
        }
        ReportCheckpoint checkpoint = evidence.reportCheckpoint();
        if (checkpoint != null) {
            Evidence target = allEvidence.get(checkpoint.evidenceId());
            return target == null ? "报告检查点" : scopeLabel(target, allEvidence, visited);
        }
        return "相关数据";
    }

    private static String metricLabel(String metric) {
        return "bullet_count".equals(metric) ? "弹幕数" : metric;
    }

    private static String ensureAllDemo(String text, List<Evidence> demoItems,
                                        Map<String, Evidence> known, LocalDate businessDate) {
        if (demoItems.size() == 1) {
            if (hasPositiveDisclosure(text)) return text;
            return appendBounded(text, "\n\n" + ALL_DEMO_NOTICE, COMPACT_ALL_DEMO_MARKER);
        }
        List<String> clauses = splitClauses(text);
        List<String> disclosureClauses = clauses.stream().filter(DemoEvidenceDisclosure::hasPositiveDisclosure).toList();
        if (disclosureClauses.isEmpty()) {
            return appendBounded(text, "\n\n" + ALL_DEMO_NOTICE, COMPACT_ALL_DEMO_MARKER);
        }
        List<List<Evidence>> perClauseTargets = new ArrayList<>();
        boolean anyUnscopedOrAll = false;
        for (String clause : disclosureClauses) {
            List<Evidence> matched = new ArrayList<>();
            for (Evidence item : demoItems) {
                if (clauseIdentifiesItem(clause, item, demoItems, known, businessDate)) {
                    matched.add(item);
                }
            }
            if (matched.isEmpty() || matched.size() == demoItems.size()) {
                anyUnscopedOrAll = true;
                break;
            }
            perClauseTargets.add(matched);
        }
        if (anyUnscopedOrAll) return text;
        Set<String> covered = new HashSet<>();
        for (List<Evidence> matched : perClauseTargets) {
            for (Evidence item : matched) covered.add(item.id());
        }
        if (covered.size() == demoItems.size()) return text;
        return appendBounded(text, "\n\n" + ALL_DEMO_NOTICE, COMPACT_ALL_DEMO_MARKER);
    }

    private static String ensureMixed(String text, List<Evidence> demoItems, List<Evidence> realItems,
                                      Map<String, Evidence> known, LocalDate businessDate) {
        Set<String> demoLabels = new LinkedHashSet<>();
        for (Evidence item : demoItems) {
            demoLabels.add(scopeLabel(item, known));
        }
        String joined = String.join("、", demoLabels);
        String scopedNotice = "注：仅" + joined + "为演示数据，其余引用数据按实际来源统计。";
        String compactNotice = "（仅" + joined + "为演示数据）";
        if (text.contains(scopedNotice) || text.contains(compactNotice)) return text;
        if (isAccuratelyScopedMixed(text, demoItems, realItems, known, businessDate)) {
            return text;
        }
        String replaced = replaceTrailingGenericDisclosure(text, scopedNotice, compactNotice);
        if (replaced != null) return replaced;
        return appendBounded(text, "\n\n" + scopedNotice, compactNotice);
    }

    private static boolean isAccuratelyScopedMixed(String text, List<Evidence> demoItems, List<Evidence> realItems,
                                                   Map<String, Evidence> known, LocalDate businessDate) {
        if (BLANKET_LEADING.matcher(text).find() || hasPositiveMatch(text, BLANKET_DEMO)) {
            return false;
        }
        List<String> clauses = splitClauses(text);
        List<String> disclosureClauses = clauses.stream().filter(DemoEvidenceDisclosure::hasPositiveDisclosure).toList();
        if (disclosureClauses.isEmpty()) return false;
        List<Evidence> allCited = new ArrayList<>(demoItems.size() + realItems.size());
        allCited.addAll(demoItems);
        allCited.addAll(realItems);
        Set<String> coveredDemoIds = new HashSet<>();
        for (Evidence demoItem : demoItems) {
            for (String clause : disclosureClauses) {
                if (!clauseIdentifiesItem(clause, demoItem, allCited, known, businessDate)) continue;
                boolean leaksReal = realItems.stream()
                        .anyMatch(real -> clauseIdentifiesItem(clause, real, allCited, known, businessDate));
                if (leaksReal && !CONTRAST_TERM.matcher(clause).find()) {
                    return false;
                }
                coveredDemoIds.add(demoItem.id());
            }
        }
        return coveredDemoIds.size() == demoItems.size();
    }

    private static boolean clauseIdentifiesItem(String clause, Evidence target, List<Evidence> peers,
                                                Map<String, Evidence> known, LocalDate businessDate) {
        Evidence resolved = unwrap(target, known);
        List<Evidence> otherItems = new ArrayList<>();
        for (Evidence peer : peers) {
            if (!peer.id().equals(target.id())) otherItems.add(unwrap(peer, known));
        }
        if (resolved == null) return false;
        MetricData metric = resolved.data();
        if (metric != null) {
            boolean hasSameVideoDiffDate = otherItems.stream()
                    .map(Evidence::data)
                    .anyMatch(other -> other != null
                            && other.videoId() == metric.videoId()
                            && !other.date().equals(metric.date()));
            if (hasSameVideoDiffDate) {
                return containsAnyToken(clause, dateTokens(metric.date(), businessDate));
            }
            boolean hasDiffVideo = otherItems.stream()
                    .map(Evidence::data)
                    .anyMatch(other -> other != null && other.videoId() != metric.videoId())
                    || otherItems.stream()
                    .anyMatch(other -> {
                        Long peerVideo = videoIdOf(other);
                        return peerVideo != null && peerVideo != metric.videoId();
                    });
            boolean hasSameVideoOtherKind = otherItems.stream()
                    .anyMatch(other -> other.data() == null && Long.valueOf(metric.videoId()).equals(videoIdOf(other)));
            if (hasSameVideoOtherKind && !hasDiffVideo) {
                return containsAnyToken(clause, sourceTokens(resolved))
                        || (dateDistinctFromPeers(metric.date(), otherItems)
                        && containsAnyToken(clause, dateTokens(metric.date(), businessDate)));
            }
            if (hasDiffVideo) {
                return containsNumberToken(clause, String.valueOf(metric.videoId()))
                        || (dateDistinctFromPeers(metric.date(), otherItems)
                        && containsAnyToken(clause, dateTokens(metric.date(), businessDate)));
            }
            return containsAnyToken(clause, dateTokens(metric.date(), businessDate))
                    || containsAnyToken(clause, sourceTokens(resolved));
        }
        Long targetVideo = videoIdOf(resolved);
        boolean sameVideoOtherKind = targetVideo != null && otherItems.stream()
                .anyMatch(other -> !sameKind(resolved, other) && targetVideo.equals(videoIdOf(other)));
        if (sameVideoOtherKind) {
            return containsAnyToken(clause, sourceTokens(resolved));
        }
        if (targetVideo != null && otherItems.stream().anyMatch(other -> {
            Long peerVideo = videoIdOf(other);
            return peerVideo != null && !peerVideo.equals(targetVideo);
        })) {
            return containsNumberToken(clause, String.valueOf(targetVideo));
        }
        return containsAnyToken(clause, sourceTokens(resolved));
    }

    private static Evidence unwrap(Evidence evidence, Map<String, Evidence> known) {
        Evidence current = evidence;
        Set<String> visited = new HashSet<>();
        while (current != null && current.reportCheckpoint() != null && visited.add(current.id())) {
            Evidence next = known.get(current.reportCheckpoint().evidenceId());
            if (next == null) break;
            current = next;
        }
        return current;
    }

    private static boolean dateDistinctFromPeers(LocalDate date, List<Evidence> others) {
        return others.stream().map(Evidence::data).noneMatch(d -> d != null && date.equals(d.date()));
    }

    private static Long videoIdOf(Evidence evidence) {
        if (evidence == null) return null;
        if (evidence.data() != null) return evidence.data().videoId();
        if (evidence.analysis() != null) return evidence.analysis().query().videoId();
        if (evidence.feedback() != null) return evidence.feedback().request().query().videoId();
        if (evidence.comments() != null) return evidence.comments().query().videoId();
        if (evidence.videoContent() != null) return evidence.videoContent().videoId();
        if (evidence.transcript() != null) return evidence.transcript().context().videoId();
        return null;
    }

    private static boolean sameKind(Evidence a, Evidence b) {
        return (a.data() != null && b.data() != null)
                || (a.analysis() != null && b.analysis() != null)
                || (a.feedback() != null && b.feedback() != null)
                || (a.comments() != null && b.comments() != null)
                || (a.videoContent() != null && b.videoContent() != null)
                || (a.transcript() != null && b.transcript() != null)
                || (a.lookup() != null && b.lookup() != null);
    }

    private static List<String> dateTokens(LocalDate date, LocalDate businessDate) {
        List<String> tokens = new ArrayList<>();
        tokens.add(date.toString());
        int month = date.getMonthValue();
        int day = date.getDayOfMonth();
        tokens.add(month + "月" + day + "日");
        String padded = String.format("%02d月%02d日", month, day);
        if (!tokens.contains(padded)) tokens.add(padded);
        tokens.add(month + "/" + day);
        if (businessDate != null) {
            if (date.equals(businessDate.minusDays(1))) tokens.add("昨天");
            else if (date.equals(businessDate.minusDays(2))) tokens.add("前天");
            else if (date.equals(businessDate)) tokens.add("今天");
        }
        return tokens;
    }

    private static List<String> sourceTokens(Evidence evidence) {
        if (evidence.data() != null) return List.of("弹幕数", "弹幕量", "弹幕条数", "指标", "bullet_count");
        if (evidence.analysis() != null) return List.of("弹幕分析", "弹幕统计", "弹幕概览");
        if (evidence.feedback() != null) return List.of("反馈分析", "反馈报告", "反馈");
        if (evidence.comments() != null) return List.of("评论");
        if (evidence.videoContent() != null) return List.of("画面");
        if (evidence.transcript() != null) return List.of("转写", "音频");
        if (evidence.lookup() != null) return List.of("历史报告", "视频候选");
        return List.of();
    }

    private static boolean containsAnyToken(String clause, List<String> tokens) {
        for (String token : tokens) {
            if (token.matches("[0-9/]+")) {
                if (containsNumberToken(clause, token)) return true;
            } else if (clause.contains(token)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsNumberToken(String text, String token) {
        Pattern pattern = Pattern.compile("(?<!\\d)" + Pattern.quote(token) + "(?!\\d)");
        return pattern.matcher(text).find();
    }

    private static String replaceTrailingGenericDisclosure(String text, String scopedNotice, String compactNotice) {
        Matcher paragraph = TRAILING_PARAGRAPH.matcher(text);
        if (paragraph.find() && isPureGenericDisclosure(paragraph.group(2))) {
            String prefix = text.substring(0, paragraph.start());
            return appendBounded(prefix, "\n\n" + scopedNotice, compactNotice);
        }
        Matcher line = TRAILING_LINE.matcher(text);
        if (line.find() && isPureGenericDisclosure(line.group(2))) {
            String prefix = text.substring(0, line.start());
            if (!prefix.isBlank()) {
                return appendBounded(prefix, "\n\n" + scopedNotice, compactNotice);
            }
        }
        return null;
    }

    private static boolean isPureGenericDisclosure(String tail) {
        String stripped = tail.strip();
        if (!hasPositiveDisclosure(stripped)) return false;
        return !FACT_TERM_IN_TAIL.matcher(stripped).find();
    }

    private static List<String> splitClauses(String text) {
        String[] parts = CLAUSE_SPLIT.split(text);
        List<String> result = new ArrayList<>(parts.length);
        for (String part : parts) {
            String trimmed = part.strip();
            if (!trimmed.isEmpty()) result.add(trimmed);
        }
        return result;
    }

    static boolean hasPositiveDisclosure(String text) {
        return hasPositiveMatch(text, DEMO_DISCLOSURE);
    }

    private static boolean hasPositiveMatch(String text, Pattern pattern) {
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) {
            int start = matcher.start();
            String before = text.substring(Math.max(0, start - 6), start).stripTrailing();
            if (!NEGATION_PREFIX.matcher(before).find()) return true;
        }
        return false;
    }

    private static String appendBounded(String base, String preferred, String compact) {
        if (base.length() + preferred.length() <= MAX_ANSWER_LENGTH) return base + preferred;
        if (base.length() + compact.length() <= MAX_ANSWER_LENGTH) return base + compact;
        throw new AgentException("INVALID_ANSWER", "Answer exceeds maximum length after demo disclosure");
    }
}
