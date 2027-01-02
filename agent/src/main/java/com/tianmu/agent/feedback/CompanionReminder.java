package com.tianmu.agent.feedback;

import java.time.*;
import java.util.regex.Pattern;

/** Counts are per source. Weak evidence can support a todo but never a notification. */
public record CompanionReminder(int people, int strong, int audience) {
    private static final Pattern CHATTER = Pattern.compile("[哈呵]{2,}|([0-9])\\1{2,}|[\\p{So}\\uFE0F\\u200D]+");

    public static boolean substantive(String text) {
        return !text.isBlank() && !CHATTER.matcher(text.strip()).matches();
    }

    public boolean todo(boolean existing) {
        return people >= 3 && (existing || people >= 5 || people * 10L >= audience);
    }

    public boolean qualifies() {
        return strong >= 3 && strong * 10L >= audience;
    }

    public boolean grew(int previous) {
        return qualifies() && strong >= previous + 2L;
    }

    public static boolean defer(Instant now,Instant sent) {
        int hour = now.atOffset(ZoneOffset.ofHours(8)).getHour();
        return hour < 8 || hour >= 22 || sent != null && now.isBefore(sent.plus(Duration.ofDays(1)));
    }
}
