package vn.edu.unieee.ai_advisor.internal.bitmask;

import java.util.EnumSet;
import java.util.Set;
import vn.edu.unieee.catalog.dto.ScheduleSlotResponse;

/** Parts of the KMA school day: periods 1-6, 7-12 and 13-16. */
public enum Session {
    MORNING("buổi sáng"), AFTERNOON("buổi chiều"), EVENING("buổi tối");

    private static final int MORNING_END = 6;
    private static final int AFTERNOON_END = 12;

    public final String label;

    Session(String label) {
        this.label = label;
    }

    /** Every part of the day the class touches. Periods 6-8 count as an afternoon class that starts early. */
    public static Set<Session> of(ScheduleSlotResponse slot) {
        int end = slot.startPeriod() + slot.periodCount() - 1;
        Set<Session> sessions = EnumSet.noneOf(Session.class);
        if (slot.startPeriod() < MORNING_END || end <= MORNING_END) {
            sessions.add(MORNING);
        }
        if (slot.startPeriod() <= AFTERNOON_END && end > MORNING_END) {
            sessions.add(AFTERNOON);
        }
        if (end > AFTERNOON_END) {
            sessions.add(EVENING);
        }
        return sessions;
    }
}
