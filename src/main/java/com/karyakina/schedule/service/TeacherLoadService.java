package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.*;
import com.karyakina.schedule.dto.DashboardDto;
import com.karyakina.schedule.dto.ProductivityDto;
import com.karyakina.schedule.dto.TeacherProfileDto;
import com.karyakina.schedule.repository.CuratorshipRepository;
import com.karyakina.schedule.repository.TeacherLoadRepository;
import com.karyakina.schedule.repository.TeacherRepository;
import com.karyakina.schedule.util.AcademicYearUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.LocalDate;
import java.time.Month;
import java.time.format.TextStyle;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class TeacherLoadService {

    private final TeacherLoadRepository loadRepository;
    private final TeacherRepository teacherRepository;
    private final CuratorshipRepository curatorshipRepository;
    private final LessonInstanceService lessonInstanceService;
    private final HoursRecalculationService recalculation;
    private final java.time.Clock clock;

    public List<TeacherLoad> findByYear(Integer year) {
        return loadRepository.findByAcademicYear(year);
    }

    public List<TeacherLoad> findByTeacherAndYear(Long teacherId, Integer year) {
        return loadRepository.findByTeacherIdAndYearWithDetails(teacherId, year);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public TeacherLoad updateReadHours(Long loadId, Integer newReadHours) {
        return updateReadHours(loadId, newReadHours, "admin");
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public TeacherLoad updateReadHours(Long loadId, Integer newReadHours, String changedBy) {
        TeacherLoad load = loadRepository.findById(loadId)
                .orElseThrow(() -> new NoSuchElementException("Load not found: " + loadId));
        int previous = load.getReadHours() == null ? 0 : load.getReadHours();
        lessonInstanceService.correctReadHours(load, newReadHours == null ? 0 : newReadHours, changedBy);
        if (newReadHours != null && newReadHours > previous) {
            recalculation.afterHoursCredited(load.getAcademicYear(), AcademicYearUtil.semesterOfDate(LocalDate.now(clock)), List.of(loadId));
        }
        return load;
    }

    public List<ProductivityDto> calculateProductivity(Integer year) {
        return calculateProductivity(year, null);
    }

    public List<ProductivityDto> calculateProductivity(Integer year, Long onlyTeacher) {
        List<TeacherLoad> loads = onlyTeacher == null ? loadRepository.findByAcademicYear(year)
                : loadRepository.findByTeacherIdAndAcademicYear(onlyTeacher, year);
        Map<Long, List<TeacherLoad>> byTeacher = loads.stream()
                .filter(l -> l.getTeacher() != null)
                .collect(Collectors.groupingBy(l -> l.getTeacher().getId()));

        int progress = calculateAcademicYearProgress();
        double targetProgress = Math.min(progress, 100);

        List<ProductivityDto> result = new ArrayList<>();
        byTeacher.forEach((teacherId, teacherLoads) -> {
            Teacher t = teacherLoads.get(0).getTeacher();
            double totalPlan = teacherLoads.stream().mapToInt(TeacherLoad::getPlannedHours).sum();
            double totalRead = teacherLoads.stream().mapToInt(TeacherLoad::getReadHours).sum();

            List<Curatorship> curatorships = curatorshipRepository.findByTeacherId(teacherId);
            double curatorshipPlan = curatorships.stream()
                    .mapToDouble(c -> CuratorshipService.yearPlanHours(c, year)).sum();
            double curatorshipDone = curatorshipDoneHours(curatorships, year);

            long totalCp = teacherLoads.stream()
                    .mapToLong(l -> l.getControlPoints().size()).sum();
            long onTimeCp = teacherLoads.stream()
                    .flatMap(l -> l.getControlPoints().stream())
                    .filter(cp -> cp.getStatus() == ControlPoint.ControlPointStatus.ON_TIME)
                    .count();

            long totalAdjustments = teacherLoads.stream()
                    .mapToLong(l -> l.getMonthlyRecords().stream()
                            .filter(r -> r.getAdjustedHours() != null)
                            .count())
                    .sum();
            long totalRecords = teacherLoads.stream()
                    .mapToLong(l -> l.getMonthlyRecords().size())
                    .sum();
            double accuracy = totalRecords > 0
                    ? 100.0 - ((double) totalAdjustments / totalRecords * 100)
                    : 100.0;

            double planCompletion = computePlanCompletion(
                    teacherLoads, totalPlan, totalRead, curatorshipPlan, curatorshipDone, progress);

            double timeliness = totalCp > 0 ? ((double) onTimeCp / totalCp) * 100 : 100;

            double index = (planCompletion * 0.5) + (timeliness * 0.3) + (accuracy * 0.2);
            index = Math.round(Math.max(0, Math.min(100, index)) * 100.0) / 100.0;

            String level;
            String color;
            if (index >= 90) {
                level = "HIGH";
                color = "success";
            } else if (index >= 70) {
                level = "MEDIUM";
                color = "warning";
            } else {
                level = "LOW";
                color = "danger";
            }

            result.add(ProductivityDto.builder()
                    .teacherId(teacherId)
                    .teacherName(t.getFullName())
                    .productivityIndex(index)
                    .color(color)
                    .level(level)
                    .planCompletionPercent(Math.round(planCompletion * 100.0) / 100.0)
                    .timelinessPercent(Math.round(timeliness * 100.0) / 100.0)
                    .accuracyPercent(Math.round(accuracy * 100.0) / 100.0)
                    .targetProgress(Math.round(targetProgress * 100.0) / 100.0)
                    .curatorshipPlannedHours(curatorshipPlan)
                    .curatorshipDoneHours(curatorshipDone)
                    .formulaUsed("(План*0.5) + (Своевременность*0.3) + (Точность*0.2); План = факт/ожидаемое-на-сегодня " +
                            "по расписанию + кураторские часы")
                    .build());
        });

        result.sort(Comparator.comparingDouble(ProductivityDto::getProductivityIndex).reversed());
        return result;
    }

    private double curatorshipDoneHours(List<Curatorship> curatorships, int year) {
        return curatorships.stream().mapToDouble(c -> CuratorshipService.doneHours(c, year)).sum();
    }

    private double computePlanCompletion(List<TeacherLoad> teacherLoads, double totalPlan, double totalRead,
                                          double curatorshipPlan, double curatorshipDone, int yearProgressPercent) {
        double expectedTeachingToDate = computeExpectedHoursToDate(teacherLoads);
        double yearProgress = yearProgressPercent / 100.0;
        double expectedCuratorshipToDate = curatorshipPlan * yearProgress;

        double expectedToDate = expectedTeachingToDate > 0.5
                ? expectedTeachingToDate + expectedCuratorshipToDate
                : (totalPlan * yearProgress) + expectedCuratorshipToDate;

        double actualToDate = totalRead + curatorshipDone;
        return expectedToDate > 0 ? Math.min(150, (actualToDate / expectedToDate) * 100) : 0;
    }

    private double computeExpectedHoursToDate(List<TeacherLoad> teacherLoads) {
        LocalDate today = LocalDate.now();
        double total = 0;
        for (TeacherLoad load : teacherLoads) {
            if (load.getAcademicYear() == null) continue;
            int academicYearStart = load.getAcademicYear();
            for (MonthlyRecord mr : load.getMonthlyRecords()) {
                int hours = mr.getHours() != null ? mr.getHours() : 0;
                if (hours == 0) continue;
                int calendarYear = mr.getMonth() >= 9 ? academicYearStart : academicYearStart + 1;
                LocalDate monthStart = LocalDate.of(calendarYear, mr.getMonth(), 1);
                LocalDate monthEnd = monthStart.withDayOfMonth(monthStart.lengthOfMonth());
                if (today.isAfter(monthEnd)) {
                    total += hours;
                } else if (!today.isBefore(monthStart)) {
                    double fraction = today.getDayOfMonth() / (double) monthStart.lengthOfMonth();
                    total += hours * fraction;
                }
            }
        }
        return total;
    }

    private int calculateAcademicYearProgress() {
        LocalDate today = LocalDate.now();
        int currentYear = today.getYear();
        int currentMonth = today.getMonthValue();

        int startYear = currentMonth >= 9 ? currentYear : currentYear - 1;
        int startMonth = 9;

        LocalDate startDate = LocalDate.of(startYear, startMonth, 1);
        LocalDate endDate = startDate.plusMonths(9);

        if (today.isBefore(startDate)) {
            return 0;
        }
        if (today.isAfter(endDate)) {
            return 100;
        }

        long totalDays = java.time.temporal.ChronoUnit.DAYS.between(startDate, endDate);
        long elapsedDays = java.time.temporal.ChronoUnit.DAYS.between(startDate, today);

        return totalDays <= 0 ? 0 : (int) ((double) elapsedDays / totalDays * 100);
    }

    public TeacherProfileDto buildProfile(Long teacherId, Integer year) {
        Teacher teacher = teacherRepository.findById(teacherId)
                .orElseThrow(() -> new NoSuchElementException("Teacher not found: " + teacherId));
        List<TeacherLoad> loads = loadRepository.findByTeacherIdAndAcademicYear(teacherId, year);

        int totalPlanned = loads.stream().mapToInt(TeacherLoad::getPlannedHours).sum();
        int totalRead = loads.stream().mapToInt(TeacherLoad::getReadHours).sum();

        List<TeacherProfileDto.LoadSummaryDto> summaries = loads.stream().map(l ->
                TeacherProfileDto.LoadSummaryDto.builder()
                        .loadId(l.getId())
                        .discipline(l.getDiscipline().getName())
                        .groupName(l.getGroup().getName())
                        .planned(l.getPlannedHours())
                        .read(l.getReadHours())
                        .remaining(l.getRemainingHours())
                        .completion(Math.round(l.getCompletionPercent() * 100.0) / 100.0)
                        .build()
        ).toList();

        Map<String, Integer> monthMap = new LinkedHashMap<>();
        List<Month> academicMonths = List.of(
                Month.SEPTEMBER, Month.OCTOBER, Month.NOVEMBER, Month.DECEMBER,
                Month.JANUARY, Month.FEBRUARY, Month.MARCH, Month.APRIL,
                Month.MAY, Month.JUNE, Month.JULY, Month.AUGUST
        );
        academicMonths.forEach(m -> monthMap.put(m.getDisplayName(TextStyle.FULL, Locale.forLanguageTag("ru")), 0));

        loads.stream()
                .flatMap(l -> l.getMonthlyRecords().stream())
                .forEach(mr -> {
                    String name = Month.of(mr.getMonth()).getDisplayName(TextStyle.FULL, Locale.forLanguageTag("ru"));
                    monthMap.merge(name, mr.getConductedHoursOrZero(), Integer::sum);
                });

        List<TeacherProfileDto.MonthlyHoursDto> dynamics = monthMap.entrySet().stream()
                .map(e -> TeacherProfileDto.MonthlyHoursDto.builder().month(e.getKey()).hours(e.getValue()).build())
                .toList();

        double avgProd = calculateProductivity(year, teacherId).stream()
                .filter(p -> p.getTeacherId().equals(teacherId))
                .findFirst()
                .map(ProductivityDto::getProductivityIndex)
                .orElse(0.0);

        String initials = buildInitials(teacher.getFullName());
        String level = avgProd >= 90 ? "HIGH" : (avgProd >= 70 ? "MEDIUM" : "LOW");

        return TeacherProfileDto.builder()
                .id(teacher.getId())
                .fullName(teacher.getFullName())
                .initials(initials)
                .department(teacher.getDepartment())
                .position(teacher.getPosition())
                .email(teacher.getEmail())
                .phone(teacher.getPhone())
                .rate(teacher.getRate())
                .birthDate(teacher.getBirthDate())
                .totalDisciplines(loads.size())
                .totalPlannedHours(totalPlanned)
                .totalReadHours(totalRead)
                .totalRemainingHours(totalPlanned - totalRead)
                .avgProductivity(avgProd)
                .productivityIndex(avgProd)
                .productivityLevel(level)
                .loads(summaries)
                .monthlyDynamics(dynamics)
                .build();
    }

    public DashboardDto buildDashboard(Long teacherId, Integer year) {
        Teacher teacher = teacherRepository.findById(teacherId)
                .orElseThrow(() -> new NoSuchElementException("Teacher not found: " + teacherId));
        List<TeacherLoad> loads = loadRepository.findByTeacherIdAndAcademicYear(teacherId, year);

        double totalPlan = loads.stream().mapToInt(TeacherLoad::getPlannedHours).sum();
        double totalRead = loads.stream().mapToInt(TeacherLoad::getReadHours).sum();

        long totalCp = loads.stream().mapToLong(l -> l.getControlPoints().size()).sum();
        long onTimeCp = loads.stream()
                .flatMap(l -> l.getControlPoints().stream())
                .filter(cp -> cp.getStatus() == ControlPoint.ControlPointStatus.ON_TIME)
                .count();

        long totalAdjustments = loads.stream()
                .mapToLong(l -> l.getMonthlyRecords().stream()
                        .filter(r -> r.getAdjustedHours() != null)
                        .count())
                .sum();
        long totalRecords = loads.stream()
                .mapToLong(l -> l.getMonthlyRecords().size())
                .sum();
        double accuracy = totalRecords > 0
                ? 100.0 - ((double) totalAdjustments / totalRecords * 100)
                : 100.0;

        int academicYearProgress = calculateAcademicYearProgress();
        List<Curatorship> curatorships = curatorshipRepository.findByTeacherId(teacherId);
        double curatorshipPlan = curatorships.stream()
                .mapToDouble(c -> CuratorshipService.yearPlanHours(c, year)).sum();
        double curatorshipDone = curatorshipDoneHours(curatorships, year);

        double planCompletion = computePlanCompletion(
                loads, totalPlan, totalRead, curatorshipPlan, curatorshipDone, academicYearProgress);

        double timeliness = totalCp > 0 ? ((double) onTimeCp / totalCp) * 100 : 100;

        double index = (planCompletion * 0.5) + (timeliness * 0.3) + (accuracy * 0.2);
        index = Math.round(Math.max(0, Math.min(100, index)) * 100.0) / 100.0;

        String level;
        String color;
        if (index >= 90) {
            level = "HIGH";
            color = "success";
        } else if (index >= 70) {
            level = "MEDIUM";
            color = "warning";
        } else {
            level = "LOW";
            color = "danger";
        }

        double targetProgress = academicYearProgress;

        DashboardDto.ProductivityBarDto productivity = DashboardDto.ProductivityBarDto.builder()
                .index(index)
                .target(Math.round(targetProgress * 100.0) / 100.0)
                .level(level)
                .color(color)
                .planCompletionPercent(Math.round(planCompletion * 100.0) / 100.0)
                .timelinessPercent(Math.round(timeliness * 100.0) / 100.0)
                .accuracyPercent(Math.round(accuracy * 100.0) / 100.0)
                .build();

        List<DashboardDto.TeacherLoadRowDto> rows = loads.stream().map(l ->
                DashboardDto.TeacherLoadRowDto.builder()
                        .id(l.getId())
                        .discipline(l.getDiscipline().getName())
                        .controlPoint1(l.getControlPoint1())
                        .controlPoint2(l.getControlPoint2())
                        .plannedHoursFirst(l.getFirstSemesterHours() != null ? l.getFirstSemesterHours() : 0)
                        .plannedHoursSecond(l.getSecondSemesterHours() != null ? l.getSecondSemesterHours() : 0)
                        .totalPlannedHours(l.getPlannedHours())
                        .remainingHours(l.getRemainingHours())
                        .readHours(l.getReadHours())
                        .groupName(l.getGroup().getName())
                        .build()
        ).toList();

        int totalDisciplines = loads.size();
        int totalGroups = (int) loads.stream().map(l -> l.getGroup().getId()).distinct().count();
        int totalHours1 = rows.stream().mapToInt(DashboardDto.TeacherLoadRowDto::getPlannedHoursFirst).sum();
        int totalHours2 = rows.stream().mapToInt(DashboardDto.TeacherLoadRowDto::getPlannedHoursSecond).sum();
        int totalYearHours = rows.stream().mapToInt(DashboardDto.TeacherLoadRowDto::getTotalPlannedHours).sum();
        int totalRemaining = rows.stream().mapToInt(DashboardDto.TeacherLoadRowDto::getRemainingHours).sum();
        int totalReadSum = rows.stream().mapToInt(DashboardDto.TeacherLoadRowDto::getReadHours).sum();

        TeacherProfileDto profile = buildProfile(teacherId, year);

        String initials = buildInitials(teacher.getFullName());

        return DashboardDto.builder()
                .id(teacher.getId())
                .fullName(teacher.getFullName())
                .initials(initials)
                .department(teacher.getDepartment())
                .position(teacher.getPosition())
                .email(teacher.getEmail())
                .phone(teacher.getPhone())
                .rate(teacher.getRate())
                .birthDate(teacher.getBirthDate())
                .productivity(productivity)
                .loads(rows)
                .totalDisciplines(totalDisciplines)
                .totalGroups(totalGroups)
                .totalHours1(totalHours1)
                .totalHours2(totalHours2)
                .totalYearHours(totalYearHours)
                .totalRemaining(totalRemaining)
                .totalRead(totalReadSum)
                .profile(profile)
                .build();
    }

    private String buildInitials(String fullName) {
        if (fullName == null || fullName.isBlank()) return "?";
        String[] parts = fullName.trim().split("\\s+");
        if (parts.length == 1) return parts[0].substring(0, 1).toUpperCase();
        return (parts[0].substring(0, 1) + parts[1].substring(0, 1)).toUpperCase();
    }
}
