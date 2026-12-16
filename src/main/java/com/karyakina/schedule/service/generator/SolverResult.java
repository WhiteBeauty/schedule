package com.karyakina.schedule.service.generator;

import java.util.List;
import java.util.Map;

public record SolverResult(
        List<PlacedPair> placed,
        List<Unplaced> unplaced,
        double penalty,
        Map<String, Integer> metrics
) {

    public record PlacedPair(
            long loadId,
            long groupId,
            long disciplineId,
            long teacherId,
            String room,
            int dayIndex,
            int pairIndex
    ) {
        public int flat() {
            return GenerationGrid.flat(dayIndex, pairIndex);
        }
    }

    public enum Reason {
        GROUP_BUSY("у группы нет свободных слотов в сетке"),
        TEACHER_BUSY("преподаватель занят во всех подходящих слотах"),
        TEACHER_UNAVAILABLE("у преподавателя в свободные слоты выходной, запрещённая пара или уже набрано дней в неделю"),
        GROUP_DAY_LIMIT("у группы уже четыре пары в день"),
        GROUP_WEEK_LIMIT("превышен недельный лимит пар у группы"),
        NO_ROOM("подходящие аудитории заняты во все проверенные слоты"),
        NO_SUITABLE_ROOM_AT_ALL("нет вообще ни одной аудитории с достаточной вместимостью и допуском к этому предмету"),
        ROOM_CAPACITY("аудитории не вмещают группу"),
        SUBJECT_LIMIT("упираемся в лимит пар дисциплины в день"),
        LUNCH("свободные слоты попадают на обед"),
        UNKNOWN("причину определить не удалось");

        private final String ru;

        Reason(String ru) {
            this.ru = ru;
        }

        public String ru() {
            return ru;
        }
    }

    public record Unplaced(
            long loadId,
            long groupId,
            long disciplineId,
            long teacherId,
            int missingPairs,
            Reason reason,
            Map<Reason, Integer> blockStats
    ) {
        public Unplaced {
            blockStats = blockStats == null ? Map.of() : Map.copyOf(blockStats);
        }
    }

    public SolverResult {
        placed = placed == null ? List.of() : List.copyOf(placed);
        unplaced = unplaced == null ? List.of() : List.copyOf(unplaced);
        metrics = metrics == null ? Map.of() : Map.copyOf(metrics);
    }

    public static SolverResult empty() {
        return new SolverResult(List.of(), List.of(), Double.MAX_VALUE, Map.of());
    }

    public int missingPairs() {
        return unplaced.stream().mapToInt(Unplaced::missingPairs).sum();
    }

    public boolean betterThan(SolverResult other) {
        if (other == null) {
            return true;
        }
        int mine = missingPairs();
        int theirs = other.missingPairs();
        if (mine != theirs) return mine < theirs;
        int windows = metrics.getOrDefault("groupGaps", 0);
        int otherWindows = other.metrics.getOrDefault("groupGaps", 0);
        if (windows != otherWindows) return windows < otherWindows;
        int singleDays = metrics.getOrDefault("singlePairDays", 0);
        int otherSingleDays = other.metrics.getOrDefault("singlePairDays", 0);
        return singleDays != otherSingleDays ? singleDays < otherSingleDays : penalty < other.penalty();
    }
}
