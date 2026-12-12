package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.Classroom;
import com.karyakina.schedule.domain.Discipline;
import com.karyakina.schedule.domain.StudyGroup;
import com.karyakina.schedule.domain.Tarification;
import com.karyakina.schedule.domain.Teacher;
import com.karyakina.schedule.domain.TeacherLoad;
import com.karyakina.schedule.repository.ClassroomRepository;
import com.karyakina.schedule.repository.DisciplineRepository;
import com.karyakina.schedule.repository.StudyGroupRepository;
import com.karyakina.schedule.repository.TeacherLoadRepository;
import com.karyakina.schedule.repository.TeacherRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
@RequiredArgsConstructor
public class ImportPersistenceService {

    private final TeacherRepository teacherRepository;
    private final DisciplineRepository disciplineRepository;
    private final StudyGroupRepository groupRepository;
    private final TeacherLoadRepository loadRepository;
    private final ClassroomRepository classroomRepository;
    private final MonthlyRecordService monthlyRecordService;
    private final com.karyakina.schedule.repository.ScheduleRepository scheduleRepository;
    private final org.springframework.beans.factory.ObjectProvider<AdminDeletionService> adminDeletionServiceProvider;

    public static class ImportResult {
        public int processedLoads;
        public int createdTeachers;
        public int createdDisciplines;
        public int createdGroups;
        public int createdLoads;
        public int updatedLoads;
        public int removedLoads;
        public List<String> zeroedButScheduled = new java.util.ArrayList<>();
        public List<String> vacancyKeptWithTeacher = new java.util.ArrayList<>();
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public ImportResult applyRows(List<ImportService.ParsedRow> rows, Integer academicYear) {
        ImportResult result = new ImportResult();

        for (ImportService.ParsedRow row : rows) {
            Teacher teacher = resolveExplicitTeacherOrNull(row, result);

            Discipline discipline = disciplineRepository.findByNameIgnoreCase(row.disciplineName.trim())
                    .orElseGet(() -> {
                        result.createdDisciplines++;
                        Discipline d = Discipline.builder().name(row.disciplineName.trim()).build();
                        return disciplineRepository.save(d);
                    });

            StudyGroup group = groupRepository.findByNameIgnoreCase(row.groupName.trim())
                    .orElseGet(() -> {
                        result.createdGroups++;
                        StudyGroup g = StudyGroup.builder().name(row.groupName.trim()).build();
                        return groupRepository.save(g);
                    });

            int totalHours = row.totalHours != null ? row.totalHours
                    : (nz(row.hours1) + nz(row.hours2));
            int hours1 = row.hours1 != null ? row.hours1 : totalHours / 2;
            int hours2 = row.hours2 != null ? row.hours2 : (totalHours - hours1);

            TeacherLoad existing = findExistingLoad(
                    teacher != null ? teacher.getId() : null, group.getId(), discipline.getId(), academicYear);
            if (existing != null) {
                existing.setPlannedHours(totalHours);
                existing.setFirstSemesterHours(hours1);
                existing.setSecondSemesterHours(hours2);
                if (row.hoursPerWeek != null) existing.setHoursPerWeek(row.hoursPerWeek);
                if (row.lessonType != null) existing.setLessonType(row.lessonType);
                if (row.preferredDaysTime != null) existing.setPreferredDays(row.preferredDaysTime);
                if (row.controlPointType != null) existing.setControlPointType1(row.controlPointType);
                if (row.candidateTeachers != null) existing.setCandidateTeacherNames(row.candidateTeachers);
                loadRepository.save(existing);
                result.updatedLoads++;
            } else {
                TeacherLoad load = TeacherLoad.builder()
                        .teacher(teacher)
                        .candidateTeacherNames(row.candidateTeachers)
                        .group(group)
                        .discipline(discipline)
                        .plannedHours(totalHours)
                        .firstSemesterHours(hours1)
                        .secondSemesterHours(hours2)
                        .readHours(0)
                        .academicYear(academicYear)
                        .hoursPerWeek(row.hoursPerWeek)
                        .lessonType(row.lessonType)
                        .preferredDays(row.preferredDaysTime)
                        .controlPointType1(row.controlPointType)
                        .overload(false)
                        .build();
                TeacherLoad savedLoad = loadRepository.save(load);
                result.createdLoads++;
                monthlyRecordService.createMonthlyRecordsForLoad(savedLoad);
            }
            result.processedLoads++;
        }
        return result;
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public ImportResult applyRowsWithDecisions(List<ImportService.ParsedRow> rows, Integer academicYear,
                                                java.util.Map<Integer, com.karyakina.schedule.dto.ImportRowDecisionDto> decisions,
                                                List<Teacher> allTeachers) {
        ImportResult result = new ImportResult();
        java.util.Map<Long, Teacher> teacherById = new java.util.HashMap<>();
        allTeachers.forEach(t -> teacherById.put(t.getId(), t));

        for (int i = 0; i < rows.size(); i++) {
            ImportService.ParsedRow row = rows.get(i);
            com.karyakina.schedule.dto.ImportRowDecisionDto decision = decisions != null ? decisions.get(i) : null;

            Teacher teacher = resolveTeacherForRow(row, decision, teacherById, result);

            Discipline discipline = disciplineRepository.findByNameIgnoreCase(row.disciplineName.trim())
                    .orElseGet(() -> {
                        result.createdDisciplines++;
                        Discipline d = Discipline.builder().name(row.disciplineName.trim()).build();
                        return disciplineRepository.save(d);
                    });

            StudyGroup group = groupRepository.findByNameIgnoreCase(row.groupName.trim())
                    .orElseGet(() -> {
                        result.createdGroups++;
                        StudyGroup g = StudyGroup.builder().name(row.groupName.trim()).build();
                        return groupRepository.save(g);
                    });

            int totalHours = row.totalHours != null ? row.totalHours
                    : (nz(row.hours1) + nz(row.hours2));
            int hours1 = row.hours1 != null ? row.hours1 : totalHours / 2;
            int hours2 = row.hours2 != null ? row.hours2 : (totalHours - hours1);

            TeacherLoad existing = findExistingLoad(
                    teacher != null ? teacher.getId() : null, group.getId(), discipline.getId(), academicYear);
            if (existing != null) {
                existing.setPlannedHours(nz(existing.getPlannedHours()) + totalHours);
                existing.setFirstSemesterHours(nz(existing.getFirstSemesterHours()) + hours1);
                existing.setSecondSemesterHours(nz(existing.getSecondSemesterHours()) + hours2);
                if (row.hoursPerWeek != null) existing.setHoursPerWeek(row.hoursPerWeek);
                if (row.lessonType != null) existing.setLessonType(row.lessonType);
                if (row.preferredDaysTime != null) existing.setPreferredDays(row.preferredDaysTime);
                if (row.controlPointType != null) existing.setControlPointType1(row.controlPointType);
                if (row.candidateTeachers != null) existing.setCandidateTeacherNames(row.candidateTeachers);
                loadRepository.save(existing);
                result.updatedLoads++;
            } else {
                TeacherLoad load = TeacherLoad.builder()
                        .teacher(teacher)
                        .candidateTeacherNames(row.candidateTeachers)
                        .group(group)
                        .discipline(discipline)
                        .plannedHours(totalHours)
                        .firstSemesterHours(hours1)
                        .secondSemesterHours(hours2)
                        .readHours(0)
                        .academicYear(academicYear)
                        .hoursPerWeek(row.hoursPerWeek)
                        .lessonType(row.lessonType)
                        .preferredDays(row.preferredDaysTime)
                        .controlPointType1(row.controlPointType)
                        .overload(false)
                        .build();
                TeacherLoad savedLoad = loadRepository.save(load);
                result.createdLoads++;
                monthlyRecordService.createMonthlyRecordsForLoad(savedLoad);
            }
            result.processedLoads++;
        }
        return result;
    }

    private Teacher resolveTeacherForRow(ImportService.ParsedRow row,
                                          com.karyakina.schedule.dto.ImportRowDecisionDto decision,
                                          java.util.Map<Long, Teacher> teacherById,
                                          ImportResult result) {
        if (decision != null && "LINK".equals(decision.getAction()) && decision.getTeacherId() != null) {
            Teacher existing = teacherById.get(decision.getTeacherId());
            if (existing != null) return existing;
            return teacherRepository.findById(decision.getTeacherId())
                    .orElseThrow(() -> new RuntimeException("Преподаватель не найден: " + decision.getTeacherId()));
        }

        if (decision != null && "CREATE".equals(decision.getAction())) {
            result.createdTeachers++;
            Teacher t = Teacher.builder()
                    .fullName(row.teacherName.trim())
                    .department(decision.getDepartment() != null ? decision.getDepartment() : row.department)
                    .position(decision.getPosition())
                    .phone(decision.getPhone())
                    .build();
            Teacher saved = teacherRepository.save(t);
            teacherById.put(saved.getId(), saved);
            return saved;
        }

        if (isBlank(row.teacherName)) {
            return null;
        }

        List<Teacher> existing = teacherRepository.findByFullNameIgnoreCase(row.teacherName.trim());
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        result.createdTeachers++;
        Teacher t = Teacher.builder()
                .fullName(row.teacherName.trim())
                .department(row.department)
                .build();
        return teacherRepository.save(t);
    }

    private Teacher resolveExplicitTeacherOrNull(ImportService.ParsedRow row, ImportResult result) {
        if (isBlank(row.teacherName)) {
            return null;
        }
        List<Teacher> existing = teacherRepository.findByFullNameIgnoreCase(row.teacherName.trim());
        if (!existing.isEmpty()) {
            return existing.get(0);
        }
        result.createdTeachers++;
        Teacher t = Teacher.builder()
                .fullName(row.teacherName.trim())
                .department(row.department)
                .build();
        return teacherRepository.save(t);
    }

    private boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public int applyGroupsSheet(java.util.Map<String, String> groupDisciplines) {
        int created = 0;
        for (String groupName : groupDisciplines.keySet()) {
            if (isBlank(groupName)) continue;
            String trimmed = groupName.trim();
            if (groupRepository.findByNameIgnoreCase(trimmed).isPresent()) continue;
            groupRepository.save(StudyGroup.builder().name(trimmed).build());
            created++;
        }
        return created;
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public int applyClassrooms(List<ImportService.ParsedClassroom> rooms) {
        int created = 0;
        for (ImportService.ParsedClassroom parsed : rooms) {
            if (parsed.name() == null || parsed.name().isBlank()) continue;
            String name = parsed.name().trim();

            Classroom classroom = classroomRepository.findByNameIgnoreCase(name).orElse(null);
            boolean isNew = classroom == null;
            if (isNew) {
                classroom = Classroom.builder().name(name).allowedDisciplines(new java.util.ArrayList<>()).build();
            }

            if (parsed.capacity() != null) {
                classroom.setCapacity(parsed.capacity());
            }
            if (parsed.allowedDisciplines() != null && !parsed.allowedDisciplines().isEmpty()) {
                java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>(
                        classroom.getAllowedDisciplines() == null ? List.of() : classroom.getAllowedDisciplines());
                merged.addAll(parsed.allowedDisciplines());
                classroom.setAllowedDisciplines(new java.util.ArrayList<>(merged));
            }

            classroomRepository.save(classroom);
            if (isNew) created++;
        }
        return created;
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public int applyTeacherDisciplines(java.util.Map<String, String> disciplinesByTeacherName) {
        int updated = 0;
        for (java.util.Map.Entry<String, String> entry : disciplinesByTeacherName.entrySet()) {
            String teacherName = entry.getKey();
            String disciplinesCsv = entry.getValue();
            if (isBlank(teacherName) || isBlank(disciplinesCsv)) continue;

            List<Teacher> teachers = teacherRepository.findByFullNameIgnoreCase(teacherName.trim());
            if (teachers.isEmpty()) continue;
            Teacher teacher = teachers.get(0);

            java.util.LinkedHashSet<String> merged = new java.util.LinkedHashSet<>();
            if (teacher.getSpecialization() != null && !teacher.getSpecialization().isBlank()) {
                for (String tok : teacher.getSpecialization().split(",")) {
                    String t = tok.trim();
                    if (!t.isEmpty()) merged.add(t);
                }
            }
            for (String tok : disciplinesCsv.split(",")) {
                String t = tok.trim();
                if (!t.isEmpty()) merged.add(t);
            }

            teacher.setSpecialization(String.join(", ", merged));
            teacherRepository.save(teacher);
            updated++;
        }
        return updated;
    }

    public record TariffImpact(String group, String discipline, String teacher, int oldAutumn, int newAutumn,
                              int oldSpring, int newSpring, String action) {}
    public record TariffPlan(java.util.Map<String, TeacherLoad> matches, List<TeacherLoad> missing,
                            List<TariffImpact> impacts) {}

    public TariffPlan planTarification(List<TarificationImportService.TarificationRow> rows, Tarification tariff) {
        List<TeacherLoad> unmatched = tariff.getId() == null ? new java.util.ArrayList<>()
                : new java.util.ArrayList<>(loadRepository.findByTarificationId(tariff.getId()));
        unmatched.sort(java.util.Comparator.comparing(TeacherLoad::getId));
        var grouped = rows.stream().collect(java.util.stream.Collectors.groupingBy(
                r -> nameKey(r.teacherName, r.groupName, r.disciplineName), java.util.LinkedHashMap::new,
                java.util.stream.Collectors.toList()));
        var matches = new java.util.LinkedHashMap<String, TeacherLoad>();
        var impacts = new java.util.ArrayList<TariffImpact>();
        for (var entry : grouped.entrySet()) {
            var r = entry.getValue().get(0);
            var candidates = unmatched.stream().filter(l -> entry.getKey().equals(loadNameKey(l))).toList();
            if (candidates.isEmpty() && isBlank(r.teacherName)) {
                candidates = unmatched.stream().filter(l -> l.getTeacher() != null
                        && r.groupName.trim().equalsIgnoreCase(l.getGroup().getName())
                        && r.disciplineName.trim().equalsIgnoreCase(l.getDiscipline().getName())
                        && !grouped.containsKey(loadNameKey(l)) && used(l)).toList();
            }
            if (candidates.size() > 1) throw new IllegalArgumentException("Неоднозначная строка тарификации: " + r.groupName + ", " + r.disciplineName);
            TeacherLoad found = candidates.isEmpty() ? null : candidates.get(0);
            if (found != null) {
                matches.put(entry.getKey(), found);
                unmatched.remove(found);
            }
            int autumn = entry.getValue().stream().mapToInt(v -> nz(v.hours1)).sum();
            int spring = entry.getValue().stream().mapToInt(v -> nz(v.hours2)).sum();
            String teacher = found != null && found.getTeacher() != null ? found.getTeacher().getFullName()
                    : (isBlank(r.teacherName) ? "Вакансия" : r.teacherName);
            impacts.add(new TariffImpact(r.groupName, r.disciplineName, teacher, found == null ? 0 : nz(found.getFirstSemesterHours()),
                    autumn, found == null ? 0 : nz(found.getSecondSemesterHours()), spring, found == null ? "Создать" : "Обновить"));
        }
        for (TeacherLoad l : unmatched) {
            impacts.add(new TariffImpact(l.getGroup().getName(), l.getDiscipline().getName(),
                    l.getTeacher() == null ? "Вакансия" : l.getTeacher().getFullName(), nz(l.getFirstSemesterHours()), 0,
                    nz(l.getSecondSemesterHours()), 0, used(l) ? "Обнулить план" : "Удалить нагрузку"));
        }
        return new TariffPlan(matches, unmatched, impacts);
    }

    private boolean used(TeacherLoad load) {
        return nz(load.getReadHours()) > 0 || !scheduleRepository.findByTeacherLoadId(load.getId()).isEmpty();
    }

    private String loadNameKey(TeacherLoad l) {
        return nameKey(l.getTeacher() == null ? null : l.getTeacher().getFullName(), l.getGroup().getName(), l.getDiscipline().getName());
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public ImportResult applyTarificationRows(List<TarificationImportService.TarificationRow> rows,
                                              Tarification tarification, TariffPlan plan) {
        ImportResult result = new ImportResult();
        Integer academicYear = tarification.getAcademicYear();
        java.util.Map<String, TeacherLoad> touched = new java.util.LinkedHashMap<>();
        for (TarificationImportService.TarificationRow row : rows) {
            Teacher teacher = null;
            if (!isBlank(row.teacherName)) {
                List<Teacher> existingTeachers = teacherRepository.findByFullNameIgnoreCase(row.teacherName.trim());
                if (!existingTeachers.isEmpty()) {
                    teacher = existingTeachers.get(0);
                } else {
                    result.createdTeachers++;
                    teacher = teacherRepository.save(Teacher.builder().fullName(row.teacherName.trim()).build());
                }
            }

            Discipline discipline = disciplineRepository.findByNameIgnoreCase(row.disciplineName.trim())
                    .orElseGet(() -> {
                        result.createdDisciplines++;
                        return disciplineRepository.save(Discipline.builder().name(row.disciplineName.trim()).build());
                    });

            StudyGroup group = groupRepository.findByNameIgnoreCase(row.groupName.trim())
                    .orElseGet(() -> {
                        result.createdGroups++;
                        return groupRepository.save(StudyGroup.builder()
                                .name(row.groupName.trim())
                                .specialty(row.specialty)
                                .course(row.course)
                                .studentCount(row.studentCount)
                                .build());
                    });

            int hours1 = nz(row.hours1);
            int hours2 = nz(row.hours2);
            String key = nameKey(row.teacherName, row.groupName, row.disciplineName);

            TeacherLoad seenInFile = touched.get(key);
            if (seenInFile != null) {
                seenInFile.setFirstSemesterHours(nz(seenInFile.getFirstSemesterHours()) + hours1);
                seenInFile.setSecondSemesterHours(nz(seenInFile.getSecondSemesterHours()) + hours2);
                seenInFile.setPlannedHours(seenInFile.getFirstSemesterHours() + seenInFile.getSecondSemesterHours());
                loadRepository.save(seenInFile);
                result.processedLoads++;
                continue;
            }

            TeacherLoad existing = plan.matches().get(key);
            if (existing != null && teacher == null && existing.getTeacher() != null) {
                result.vacancyKeptWithTeacher.add(discipline.getName() + " / " + group.getName() + " (" + existing.getTeacher().getFullName() + ")");
            }
            if (existing != null) {
                existing.setFirstSemesterHours(hours1);
                existing.setSecondSemesterHours(hours2);
                existing.setPlannedHours(hours1 + hours2);
                existing.setControlPointType1(row.control1);
                existing.setControlPointType2(row.control2);
                touched.put(key, loadRepository.save(existing));
                result.updatedLoads++;
                result.processedLoads++;
                continue;
            }

            TeacherLoad load = TeacherLoad.builder()
                    .teacher(teacher)
                    .group(group)
                    .discipline(discipline)
                    .plannedHours(hours1 + hours2)
                    .firstSemesterHours(hours1)
                    .secondSemesterHours(hours2)
                    .controlPointType1(row.control1)
                    .controlPointType2(row.control2)
                    .readHours(0)
                    .academicYear(academicYear)
                    .tarification(tarification)
                    .overload(false)
                    .build();
            TeacherLoad savedLoad = loadRepository.save(load);
            touched.put(key, savedLoad);
            result.createdLoads++;
            monthlyRecordService.createMonthlyRecordsForLoad(savedLoad);
            result.processedLoads++;
        }

        for (TeacherLoad stale : plan.missing()) {
            boolean used = nz(stale.getReadHours()) > 0 || !scheduleRepository.findByTeacherLoadId(stale.getId()).isEmpty();
            if (used) {
                if (nz(stale.getPlannedHours()) > 0) {
                    result.zeroedButScheduled.add(stale.getDiscipline().getName() + " / " + stale.getGroup().getName()
                            + " (" + (stale.getTeacher() != null ? stale.getTeacher().getFullName() : "без преподавателя") + ")");
                }
                stale.setFirstSemesterHours(0);
                stale.setSecondSemesterHours(0);
                stale.setPlannedHours(0);
                loadRepository.save(stale);
            } else {
                adminDeletionServiceProvider.getObject().deleteTeacherLoadCompletely(stale.getId());
            }
            result.removedLoads++;
        }
        return result;
    }

    private static String nameKey(String teacher, String group, String discipline) {
        return (teacher == null ? "" : teacher.trim().toLowerCase()) + "|"
                + (group == null ? "" : group.trim().toLowerCase()) + "|"
                + (discipline == null ? "" : discipline.trim().toLowerCase());
    }

    private TeacherLoad findExistingLoad(Long teacherId, Long groupId, Long disciplineId, Integer year) {
        return loadRepository.findByAcademicYear(year).stream()
                .filter(l -> sameTeacher(l.getTeacher() != null ? l.getTeacher().getId() : null, teacherId)
                        && l.getGroup().getId().equals(groupId)
                        && l.getDiscipline().getId().equals(disciplineId))
                .findFirst()
                .orElse(null);
    }

    private boolean sameTeacher(Long a, Long b) {
        return a == null ? b == null : a.equals(b);
    }

    private int nz(Integer v) {
        return v == null ? 0 : v;
    }
}
