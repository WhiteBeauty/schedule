package com.karyakina.schedule.service.generator;

import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.NavigableSet;

public final class GroupLoadBalance {

    private GroupLoadBalance() {
    }

    public static int dayCost(int pairs) {
        return pairs * pairs + (pairs == 1 ? 8 : 0);
    }

    public static int dayChange(int pairs, int change) {
        return dayCost(pairs + change) - dayCost(pairs);
    }

    public static double weekGap(LocalDate week, NavigableSet<LocalDate> occupiedWeeks,
                                 LocalDate firstWeek, LocalDate lastWeek) {
        LocalDate previous = occupiedWeeks.lower(week);
        LocalDate next = occupiedWeeks.higher(week);
        if (previous == null) previous = firstWeek.minusWeeks(1);
        if (next == null) next = lastWeek.plusWeeks(1);
        return (double) ChronoUnit.WEEKS.between(previous, week) * ChronoUnit.WEEKS.between(week, next);
    }
}
