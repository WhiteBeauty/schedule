package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.Tarification;
import com.karyakina.schedule.domain.Teacher;
import com.karyakina.schedule.domain.TeacherLoad;
import com.karyakina.schedule.repository.TarificationRepository;
import com.karyakina.schedule.repository.TeacherLoadRepository;
import com.karyakina.schedule.repository.TeacherRepository;
import com.karyakina.schedule.service.generator.GenerationGrid;
import com.karyakina.schedule.service.generator.TeacherAvailability;
import com.karyakina.schedule.util.AcademicYearUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class TeacherAvailabilityService {

    private final TeacherRepository teacherRepository;
    private final TeacherLoadRepository loadRepository;
    private final TarificationRepository tarificationRepository;

    public List<Map<String, Object>> list(Long tarificationId, Integer semester, Integer academicYear) {
        Tarification tariff = tarificationId == null ? null : tarificationRepository.findById(tarificationId).orElseThrow();
        int year = tariff != null ? tariff.getAcademicYear() : academicYear != null ? academicYear : AcademicYearUtil.getCurrentAcademicYearStart();
        int term = semester != null && semester == 2 ? 2 : 1;
        double weeks = AcademicYearUtil.getSemesterWeeks(term, year);
        Map<Long, Teacher> teachers = new HashMap<>();
        if (tariff == null) teacherRepository.findAll().forEach(t -> teachers.put(t.getId(), t));
        var regular = new HashMap<Long, Integer>();
        var blocks = new HashMap<Long, Integer>();
        var loads = tariff == null ? loadRepository.findByAcademicYear(year) : loadRepository.findByTarificationId(tarificationId);
        for (TeacherLoad load : loads) {
            if (load.getTeacher() == null || Boolean.TRUE.equals(load.getOverload())) continue;
            Teacher teacher = load.getTeacher();
            teachers.putIfAbsent(teacher.getId(), teacher);
            Integer hours = term == 2 ? load.getSecondSemesterHours() : load.getFirstSemesterHours();
            var totals = ScheduleGeneratorService.isPracticeOrDriving(load.getDiscipline().getName()) ? blocks : regular;
            totals.merge(teacher.getId(), hours == null ? 0 : hours, Integer::sum);
        }
        return teachers.values().stream().sorted(java.util.Comparator.comparing(Teacher::getFullName)).map(t -> {
            int contact = regular.getOrDefault(t.getId(), 0), block = blocks.getOrDefault(t.getId(), 0);
            var row = toRow(t, (int) Math.round(contact / weeks / 2));
            row.put("blockHours", block);
            row.put("semesterHours", contact + block);
            return row;
        }).toList();
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public Map<String, Object> save(Long teacherId, Map<String, Object> body) {
        Teacher teacher = teacherRepository.findById(teacherId)
                .orElseThrow(() -> new IllegalArgumentException("Преподаватель не найден"));
        Set<Integer> daysOff = numbers(body.get("daysOff"), GenerationGrid.days());
        Set<Integer> optionalDays = numbers(body.get("optionalDays"), GenerationGrid.days());
        optionalDays.removeAll(daysOff);
        Set<Integer> forbidden = numbers(body.get("forbiddenPairs"), GenerationGrid.pairsPerDay());
        Set<Integer> undesired = numbers(body.get("undesiredPairs"), GenerationGrid.pairsPerDay());
        undesired.removeAll(forbidden);
        Integer maxDays = body.get("maxDaysPerWeek") == null || body.get("maxDaysPerWeek").toString().isBlank()
                ? null : Integer.valueOf(body.get("maxDaysPerWeek").toString().trim());
        if (daysOff.size() >= GenerationGrid.days()) {
            throw new IllegalArgumentException("Должен остаться хотя бы один рабочий день");
        }
        if (forbidden.size() >= GenerationGrid.pairsPerDay()) {
            throw new IllegalArgumentException("Нельзя запретить все пары");
        }
        if (maxDays != null && (maxDays < 1 || maxDays > GenerationGrid.days())) {
            throw new IllegalArgumentException("Дней в неделю от 1 до " + GenerationGrid.days());
        }
        if (maxDays != null && maxDays >= GenerationGrid.days()) maxDays = null;
        teacher.setDaysOff(join(daysOff));
        teacher.setOptionalDays(join(optionalDays));
        teacher.setMaxDaysPerWeek(maxDays);
        teacher.setForbiddenPairs(join(forbidden));
        teacher.setUndesiredPairs(join(undesired));
        return toRow(teacherRepository.save(teacher), null);
    }

    public static Map<String, Object> toRow(Teacher t, Integer weeklyPairs) {
        TeacherAvailability availability = TeacherAvailability.of(t);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("teacherId", t.getId());
        row.put("fullName", t.getFullName());
        row.put("daysOff", oneBased(availability.daysOff()));
        row.put("optionalDays", oneBased(availability.optionalDays()));
        row.put("maxDaysPerWeek", availability.maxDays() == 0 ? null : availability.maxDays());
        row.put("forbiddenPairs", oneBased(availability.forbiddenPairs()));
        row.put("undesiredPairs", oneBased(availability.undesiredPairs()));
        row.put("slotsPerWeek", availability.slotsPerWeek());
        row.put("weeklyPairs", weeklyPairs);
        row.put("summary", availability.describe());
        return row;
    }

    private static List<Integer> oneBased(Set<Integer> zeroBased) {
        List<Integer> result = new ArrayList<>();
        new TreeSet<>(zeroBased).forEach(i -> result.add(i + 1));
        return result;
    }

    private static Set<Integer> numbers(Object raw, int limit) {
        Set<Integer> result = new TreeSet<>();
        if (raw instanceof Collection<?> list) {
            for (Object value : list) {
                try {
                    int n = Integer.parseInt(String.valueOf(value).trim());
                    if (n >= 1 && n <= limit) result.add(n);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return result;
    }

    private static String join(Set<Integer> values) {
        if (values.isEmpty()) return null;
        List<String> parts = new ArrayList<>();
        values.forEach(v -> parts.add(String.valueOf(v)));
        return String.join(",", parts);
    }
}
