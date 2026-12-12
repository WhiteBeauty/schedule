package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.*;
import com.karyakina.schedule.dto.WipeScheduleResultDto;
import com.karyakina.schedule.dto.WipeDatabaseResultDto;
import com.karyakina.schedule.repository.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.util.*;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
@Slf4j
public class AdminDeletionService {

    private final ScheduleTicketRepository ticketRepository;
    private final TeacherRepository teacherRepository;
    private final DisciplineRepository disciplineRepository;
    private final StudyGroupRepository groupRepository;
    private final TeacherLoadRepository loadRepository;
    private final ScheduleRepository scheduleRepository;
    private final LessonInstanceRepository lessonInstanceRepository;
    private final SubstitutionRequestRepository substitutionRequestRepository;
    private final SickLeaveRepository sickLeaveRepository;
    private final CuratorshipRepository curatorshipRepository;
    private final NotificationRepository notificationRepository;
    private final UserRepository userRepository;
    private final NotificationService notificationService;
    private final MonthlyRecordService monthlyRecordService;
    private final ClassroomRepository classroomRepository;
    private final AppSettingRepository appSettingRepository;
    private final AuditLogRepository auditLogRepository;
    private final ControlPointRepository controlPointRepository;
    private final MonthlyRecordRepository monthlyRecordRepository;
    private final com.karyakina.schedule.repository.PaceAdjustmentSuggestionRepository paceAdjustmentSuggestionRepository;
    private final com.karyakina.schedule.repository.SpecialEventRepository specialEventRepository;
    private final com.karyakina.schedule.repository.UnresolvedRescheduleRepository unresolvedRescheduleRepository;
    private final com.karyakina.schedule.repository.TarificationRepository tarificationRepository;
    private final LessonInstanceService lessonInstanceService;
    private final org.springframework.beans.factory.ObjectProvider<com.karyakina.schedule.component.DataInitializer> dataInitializerProvider;

    @ScheduleWriteLock.Guarded
    @Transactional
    public void deleteTeacherCompletely(Long teacherId) {
        Teacher teacher = teacherRepository.findById(teacherId)
                .orElseThrow(() -> new RuntimeException("Преподаватель не найден: " + teacherId));

        List<SubstitutionRequest> subRequests = substitutionRequestRepository
                .findByOriginalTeacherIdOrCandidateTeacherId(teacherId, teacherId);
        substitutionRequestRepository.deleteAll(subRequests);

        List<LessonInstance> instances = lessonInstanceRepository
                .findByOriginalTeacherIdOrActualTeacherId(teacherId, teacherId);
        deleteInstancesWithSubstitutions(instances);

        List<TeacherLoad> loads = loadRepository.findByTeacherId(teacherId);
        for (TeacherLoad load : loads) {
            deleteTeacherLoadCascade(load);
        }

        sickLeaveRepository.deleteAll(sickLeaveRepository.findByTeacherId(teacherId));
        curatorshipRepository.deleteAll(curatorshipRepository.findByTeacherId(teacherId));
        notificationRepository.deleteAll(notificationRepository.findByRecipientTeacherIdOrderByCreatedAtDesc(teacherId));

        userRepository.findByTeacherId(teacherId).ifPresent(user -> {
            teacher.setUser(null);
            if (user.getRole() == User.Role.ADMIN) {
                user.setTeacher(null);
                userRepository.saveAndFlush(user);
            } else {
                userRepository.delete(user);
            }
        });

        teacherRepository.delete(teacher);
        log.info("Преподаватель полностью удалён: {} (id={})", teacher.getFullName(), teacherId);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void deleteDisciplineCompletely(Long disciplineId) {
        Discipline discipline = disciplineRepository.findById(disciplineId)
                .orElseThrow(() -> new RuntimeException("Дисциплина не найдена: " + disciplineId));

        List<TeacherLoad> loads = loadRepository.findByDisciplineId(disciplineId);
        notifyAffectedTeachers(loads, "Дисциплина «" + discipline.getName() + "» удалена администратором " +
                "вместе со всеми связанными парами в расписании.");

        for (TeacherLoad load : loads) {
            deleteTeacherLoadCascade(load);
        }

        disciplineRepository.delete(discipline);
        log.info("Дисциплина полностью удалена: {} (id={}), затронуто нагрузок: {}",
                discipline.getName(), disciplineId, loads.size());
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void deleteGroupCompletely(Long groupId) {
        StudyGroup group = groupRepository.findById(groupId)
                .orElseThrow(() -> new RuntimeException("Группа не найдена: " + groupId));

        List<TeacherLoad> loads = loadRepository.findByGroupId(groupId);
        notifyAffectedTeachers(loads, "Группа «" + group.getName() + "» удалена администратором " +
                "вместе со всеми связанными парами в расписании.");

        for (TeacherLoad load : loads) {
            deleteTeacherLoadCascade(load);
        }

        curatorshipRepository.deleteAll(curatorshipRepository.findByGroupId(groupId));

        specialEventRepository.deleteAll(specialEventRepository.findAll().stream()
                .filter(e -> e.getGroup() != null && groupId.equals(e.getGroup().getId())).toList());
        groupRepository.delete(group);
        log.info("Группа полностью удалена: {} (id={}), затронуто нагрузок: {}",
                group.getName(), groupId, loads.size());
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public WipeScheduleResultDto wipeSchedule(Integer academicYear, DayOfWeek dayOfWeek, Integer academicWeek) {
        List<Schedule> schedules;
        String scope;

        if (dayOfWeek != null && academicWeek != null) {
            schedules = scheduleRepository.findByAcademicYearAndDayOfWeek(academicYear, dayOfWeek).stream()
                    .filter(s -> academicWeek.equals(s.getAcademicWeek()))
                    .collect(Collectors.toList());
            scope = "день " + dayOfWeek + ", неделя " + academicWeek;
        } else if (dayOfWeek != null) {
            schedules = scheduleRepository.findByAcademicYearAndDayOfWeek(academicYear, dayOfWeek);
            scope = "день " + dayOfWeek + " (все недели)";
        } else if (academicWeek != null) {
            schedules = scheduleRepository.findByAcademicYearAndAcademicWeek(academicYear, academicWeek);
            scope = "неделя " + academicWeek + " (все дни)";
        } else {
            schedules = scheduleRepository.findByAcademicYear(academicYear);
            scope = "весь учебный год " + academicYear;
        }

        List<Schedule> toDelete = withoutFinishedSemesters(schedules);
        int count = toDelete.size();

        Map<Long, List<Schedule>> byTeacher = new HashMap<>();
        for (Schedule s : toDelete) {
            if (s.getTeacherLoad() == null || s.getTeacherLoad().getTeacher() == null) continue;
            byTeacher.computeIfAbsent(s.getTeacherLoad().getTeacher().getId(), k -> new ArrayList<>()).add(s);
        }
        for (Map.Entry<Long, List<Schedule>> entry : byTeacher.entrySet()) {
            Teacher t = entry.getValue().get(0).getTeacherLoad().getTeacher();
            try {
                notificationService.notifyTeacher(t, Notification.Type.SCHEDULE_CHANGED,
                        "Массовое удаление пар из расписания",
                        "Администратор удалил из вашего расписания пар: " + entry.getValue().size()
                                + " (" + scope + ").",
                        null, "/schedule", false);
            } catch (Exception e) {
                log.warn("Не удалось отправить уведомление преподавателю {}: {}", t.getId(), e.getMessage());
            }
        }

        deleteSchedulesCascade(toDelete, true);
        if (dayOfWeek == null && academicWeek == null) {
            List<Long> stale = unresolvedRescheduleRepository.findByAcademicYearOrderByOriginalDateAsc(academicYear)
                    .stream()
                    .filter(u -> (!semesterFinished(1, academicYear) && u.belongsTo(1))
                            || (!semesterFinished(2, academicYear) && u.belongsTo(2)))
                    .map(com.karyakina.schedule.domain.UnresolvedReschedule::getId)
                    .toList();
            if (!stale.isEmpty()) {
                unresolvedRescheduleRepository.deleteAllByIdInBatch(stale);
            }
        }

        log.info("Снос расписания: {} ({} пар удалено вместе с прошедшими занятиями, {} оставлено в закончившемся семестре)",
                scope, toDelete.size(), count - toDelete.size());
        return WipeScheduleResultDto.builder().deletedPairs(toDelete.size()).scope(scope).build();
    }

    // закончившийся семестр не трогаем иначе пропадут его часы
    private List<Schedule> withoutFinishedSemesters(List<Schedule> schedules) {
        List<Schedule> toDelete = new ArrayList<>();
        for (Schedule s : schedules) {
            int semester = s.getSemester() != null ? s.getSemester()
                    : com.karyakina.schedule.util.AcademicYearUtil.getCurrentSemester();
            if (!semesterFinished(semester, s.getAcademicYear())) {
                toDelete.add(s);
            }
        }
        return toDelete;
    }

    private static boolean semesterFinished(int semester, int academicYear) {
        return java.time.LocalDate.now().isAfter(
                com.karyakina.schedule.util.AcademicYearUtil.semesterEnd(semester, academicYear));
    }

    // недельные пары группы в семестре вместе с их занятиями чтобы собрать неделю заново
    @ScheduleWriteLock.Guarded
    @Transactional
    public int deleteGroupWeek(Long groupId, int academicYear, int semester) {
        List<Schedule> week = scheduleRepository.findByAcademicYear(academicYear).stream()
                .filter(s -> s.getTeacherLoad() != null && s.getTeacherLoad().getGroup() != null
                        && groupId.equals(s.getTeacherLoad().getGroup().getId()))
                .filter(s -> s.getSemester() == null || s.getSemester() == semester)
                .filter(s -> s.getAcademicWeek() == null && s.getSpecialEventId() == null
                        && s.getRescheduledFromDate() == null)
                .toList();
        deleteSchedulesCascade(week, true);
        return week.size();
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void deleteScheduleEntryCompletely(Long scheduleId) {
        Schedule schedule = scheduleRepository.findById(scheduleId)
                .orElseThrow(() -> new RuntimeException("Запись расписания не найдена: " + scheduleId));
        deleteSchedulesCascade(List.of(schedule), true);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public void deleteTeacherLoadCompletely(Long loadId) {
        TeacherLoad load = loadRepository.findById(loadId)
                .orElseThrow(() -> new RuntimeException("Нагрузка не найдена: " + loadId));
        deleteTeacherLoadCascade(load);
    }

    private static final java.util.regex.Pattern MULTI_VALUE_SPLIT = java.util.regex.Pattern.compile("[,;]+");

    private List<String> splitTokens(String raw) {
        List<String> tokens = new ArrayList<>();
        for (String part : MULTI_VALUE_SPLIT.split(raw)) {
            String t = part.trim();
            if (!t.isEmpty()) tokens.add(t);
        }
        return tokens;
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public Map<String, Object> splitMergedGroupsAndDisciplines() {
        List<TeacherLoad> allLoads = loadRepository.findAll();
        int loadsSplit = 0, loadsCreated = 0, schedulesRemoved = 0;
        Set<Long> touchedGroupIds = new HashSet<>();
        Set<Long> touchedDisciplineIds = new HashSet<>();

        for (TeacherLoad load : new ArrayList<>(allLoads)) {
            String groupName = load.getGroup().getName();
            String disciplineName = load.getDiscipline().getName();
            List<String> groupTokens = splitTokens(groupName);
            List<String> disciplineTokens = splitTokens(disciplineName);
            if (groupTokens.isEmpty()) groupTokens = List.of(groupName);
            if (disciplineTokens.isEmpty()) disciplineTokens = List.of(disciplineName);
            if (groupTokens.size() <= 1 && disciplineTokens.size() <= 1) continue;

            touchedGroupIds.add(load.getGroup().getId());
            touchedDisciplineIds.add(load.getDiscipline().getId());
            schedulesRemoved += scheduleRepository.findByTeacherLoadId(load.getId()).size();

            for (String g : groupTokens) {
                StudyGroup group = groupRepository.findByNameIgnoreCase(g)
                        .orElseGet(() -> groupRepository.save(StudyGroup.builder().name(g).build()));
                for (String d : disciplineTokens) {
                    Discipline discipline = disciplineRepository.findByNameIgnoreCase(d)
                            .orElseGet(() -> disciplineRepository.save(Discipline.builder().name(d).build()));

                    TeacherLoad copy = TeacherLoad.builder()
                            .teacher(load.getTeacher())
                            .candidateTeacherNames(load.getCandidateTeacherNames())
                            .group(group)
                            .discipline(discipline)
                            .plannedHours(load.getPlannedHours())
                            .firstSemesterHours(load.getFirstSemesterHours())
                            .secondSemesterHours(load.getSecondSemesterHours())
                            .readHours(0)
                            .academicYear(load.getAcademicYear())
                            .hoursPerWeek(load.getHoursPerWeek())
                            .lessonType(load.getLessonType())
                            .preferredDays(load.getPreferredDays())
                            .controlPointType1(load.getControlPointType1())
                            .overload(load.getOverload())
                            .build();
                    TeacherLoad saved = loadRepository.save(copy);
                    monthlyRecordService.createMonthlyRecordsForLoad(saved);
                    loadsCreated++;
                }
            }

            try {
                notifyAffectedTeachers(List.of(load),
                        "Исправлена ошибка данных: нагрузка «" + disciplineName + "» / «" + groupName + "» была " +
                        "слитным названием нескольких групп/дисциплин и разбита на отдельные записи. Прежние пары " +
                        "по ней удалены — расписание по новым записям нужно составить заново.");
            } catch (Exception e) {
                log.warn("Не удалось уведомить преподавателя об очистке слитной нагрузки {}: {}", load.getId(), e.getMessage());
            }

            deleteTeacherLoadCascade(load);
            loadsSplit++;
        }

        int groupsDeleted = 0;
        for (Long groupId : touchedGroupIds) {
            StudyGroup group = groupRepository.findById(groupId).orElse(null);
            if (group != null && loadRepository.findByGroupId(groupId).isEmpty()) {
                groupRepository.delete(group);
                groupsDeleted++;
            }
        }
        int disciplinesDeleted = 0;
        for (Long disciplineId : touchedDisciplineIds) {
            Discipline discipline = disciplineRepository.findById(disciplineId).orElse(null);
            if (discipline != null && loadRepository.findByDisciplineId(disciplineId).isEmpty()) {
                disciplineRepository.delete(discipline);
                disciplinesDeleted++;
            }
        }

        log.info("Очистка слитных названий: разобрано нагрузок {}, создано новых {}, удалено пар {}, удалено групп {}, удалено дисциплин {}",
                loadsSplit, loadsCreated, schedulesRemoved, groupsDeleted, disciplinesDeleted);

        Map<String, Object> result = new HashMap<>();
        result.put("loadsSplit", loadsSplit);
        result.put("loadsCreated", loadsCreated);
        result.put("schedulesRemoved", schedulesRemoved);
        result.put("groupsDeleted", groupsDeleted);
        result.put("disciplinesDeleted", disciplinesDeleted);
        return result;
    }

    private void deleteTeacherLoadCascade(TeacherLoad load) {
        List<Schedule> schedules = scheduleRepository.findByTeacherLoadId(load.getId());
        deleteSchedulesCascade(schedules);

        List<LessonInstance> directInstances = lessonInstanceRepository.findByTeacherLoadId(load.getId());
        deleteInstancesWithSubstitutions(directInstances);

        paceAdjustmentSuggestionRepository.deleteAll(paceAdjustmentSuggestionRepository.findByTeacherLoadId(load.getId()));
        specialEventRepository.findAll().stream()
                .filter(e -> e.getTeacherLoad() != null && load.getId().equals(e.getTeacherLoad().getId()))
                .forEach(e -> {
                    e.setTeacherLoad(null);
                    specialEventRepository.save(e);
                });
        unresolvedRescheduleRepository.deleteAll(unresolvedRescheduleRepository.findAll().stream()
                .filter(u -> load.getId().equals(u.getTeacherLoadId())).toList());

        loadRepository.delete(load);
    }

    private void deleteSchedulesCascade(List<Schedule> schedules) {
        deleteSchedulesCascade(schedules, false);
    }

    private void deleteSchedulesCascade(List<Schedule> schedules, boolean revertHours) {
        if (schedules.isEmpty()) return;
        List<Long> scheduleIds = schedules.stream().map(Schedule::getId).collect(Collectors.toList());
        List<LessonInstance> instances = lessonInstanceRepository.findByScheduleIdIn(scheduleIds);
        if (revertHours) {
            lessonInstanceService.revertHoursBeforeScheduleDeletion(instances);
        }
        deleteInstancesWithSubstitutions(instances);
        scheduleRepository.deleteAll(schedules);
    }

    private void deleteInstancesWithSubstitutions(List<LessonInstance> instances) {
        if (instances.isEmpty()) return;
        List<Long> instanceIds = instances.stream().map(LessonInstance::getId).collect(Collectors.toList());
        substitutionRequestRepository.deleteByLessonInstanceIdIn(instanceIds);
        lessonInstanceRepository.deleteAll(instances);
    }

    private void notifyAffectedTeachers(List<TeacherLoad> loads, String message) {
        Set<Long> notifiedTeacherIds = new HashSet<>();
        for (TeacherLoad load : loads) {
            Teacher t = load.getTeacher();
            if (t == null || !notifiedTeacherIds.add(t.getId())) continue;
            try {
                notificationService.notifyTeacher(t, Notification.Type.LOAD_CHANGED,
                        "Изменение в вашей нагрузке", message, null, "/schedule", false);
            } catch (Exception e) {
                log.warn("Не удалось отправить уведомление преподавателю {}: {}", t.getId(), e.getMessage());
            }
        }
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public WipeDatabaseResultDto wipeAllExceptAdmins() {
        ticketRepository.deleteAllInBatch();
        int substitutionRequests = (int) substitutionRequestRepository.count();
        substitutionRequestRepository.deleteAllInBatch();

        int lessonInstances = (int) lessonInstanceRepository.count();
        lessonInstanceRepository.deleteAllInBatch();

        int schedules = (int) scheduleRepository.count();
        scheduleRepository.deleteAllInBatch();

        paceAdjustmentSuggestionRepository.deleteAllInBatch();
        specialEventRepository.deleteAllInBatch();
        unresolvedRescheduleRepository.deleteAllInBatch();

        int controlPoints = (int) controlPointRepository.count();
        controlPointRepository.deleteAllInBatch();

        int monthlyRecords = (int) monthlyRecordRepository.count();
        monthlyRecordRepository.deleteAllInBatch();

        int teacherLoads = (int) loadRepository.count();
        loadRepository.deleteAllInBatch();

        tarificationRepository.deleteAllInBatch();

        int sickLeaves = (int) sickLeaveRepository.count();
        sickLeaveRepository.deleteAllInBatch();

        int curatorships = (int) curatorshipRepository.count();
        curatorshipRepository.deleteAllInBatch();

        int notifications = (int) notificationRepository.count();
        notificationRepository.deleteAllInBatch();

        userRepository.detachTeacherProfiles(User.Role.ADMIN);
        int deletedUsers = userRepository.deleteExceptRole(User.Role.ADMIN);

        int teachers = (int) teacherRepository.count();
        teacherRepository.deleteAllInBatch();

        int groups = (int) groupRepository.count();
        groupRepository.deleteAllInBatch();

        int disciplines = (int) disciplineRepository.count();
        disciplineRepository.deleteAllInBatch();

        int classrooms = (int) classroomRepository.count();
        classroomRepository.deleteAllInBatch();

        int appSettings = (int) appSettingRepository.count();
        appSettingRepository.deleteAllInBatch();

        int auditLogs = (int) auditLogRepository.count();
        auditLogRepository.deleteAllInBatch();

        dataInitializerProvider.getObject().ensureDefaultClassrooms();

        int remainingAdmins = (int) userRepository.count();

        log.warn("ПОЛНЫЙ СНОС БД (кроме входа администраторов) выполнен. Осталось учёток-админов: {}",
                remainingAdmins);

        return WipeDatabaseResultDto.builder()
                .deletedTeachers(teachers)
                .deletedDisciplines(disciplines)
                .deletedGroups(groups)
                .deletedTeacherLoads(teacherLoads)
                .deletedSchedules(schedules)
                .deletedLessonInstances(lessonInstances)
                .deletedSubstitutionRequests(substitutionRequests)
                .deletedSickLeaves(sickLeaves)
                .deletedCuratorships(curatorships)
                .deletedNotifications(notifications)
                .deletedNonAdminUsers(deletedUsers)
                .deletedClassrooms(classrooms)
                .deletedControlPoints(controlPoints)
                .deletedMonthlyRecords(monthlyRecords)
                .deletedAppSettings(appSettings)
                .deletedAuditLogs(auditLogs)
                .remainingAdmins(remainingAdmins)
                .build();
    }
}
