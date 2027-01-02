package com.tianmu.agent.feedback;

import java.time.Instant;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CompanionReminderTest {
    @Test void todoIsStableButNotificationNeedsEnoughStrongVotes() {
        assertTrue(new CompanionReminder(3,3,30).qualifies());
        assertFalse(new CompanionReminder(3,2,30).qualifies());
        var diluted = new CompanionReminder(3,3,31);
        assertFalse(diluted.todo(false));
        assertTrue(diluted.todo(true));
        assertFalse(diluted.qualifies());
        assertFalse(new CompanionReminder(2,2,2).todo(true));
        var popular = new CompanionReminder(8,8,300);
        assertTrue(popular.todo(false));
        assertFalse(popular.qualifies());
        assertFalse(new CompanionReminder(8,4,30).grew(3));
        assertTrue(new CompanionReminder(8,5,30).grew(3));
    }

    @Test void shortQuestionsCountButChatterDoesNot() {
        for (String text : new String[]{" ", "哈哈哈", "66666", "😂😂"})
            assertFalse(CompanionReminder.substantive(text));
        for (String text : new String[]{"？？？", "太吵", "没懂", "404", "哈哈，没声音"})
            assertTrue(CompanionReminder.substantive(text));
    }

    @Test void quietHoursAndCooldownMustBothEnd() {
        var morning = Instant.parse("2027-01-02T00:00:00Z");
        assertTrue(CompanionReminder.defer(morning.minusSeconds(1),null));
        assertFalse(CompanionReminder.defer(morning,null));
        assertTrue(CompanionReminder.defer(morning.plusSeconds(14*3600),null));
        assertTrue(CompanionReminder.defer(morning,morning.minusSeconds(86399)));
        assertFalse(CompanionReminder.defer(morning,morning.minusSeconds(86400)));
    }
}
