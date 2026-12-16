package com.karyakina.schedule.service;

import com.karyakina.schedule.domain.Discipline;
import com.karyakina.schedule.domain.Schedule;
import com.karyakina.schedule.domain.StudyGroup;
import com.karyakina.schedule.domain.Teacher;
import com.karyakina.schedule.domain.TeacherLoad;
import com.karyakina.schedule.domain.UnresolvedReschedule;
import com.karyakina.schedule.dto.GenerationRequestDTO;
import com.karyakina.schedule.dto.GenerationResultDTO;
import com.karyakina.schedule.dto.MissingResourceRequest;
import com.karyakina.schedule.dto.PlannedLessonDto;
import com.karyakina.schedule.dto.ResolutionDecision;
import com.karyakina.schedule.dto.ScheduleGenerationResultDto;
import com.karyakina.schedule.repository.ScheduleRepository;
import com.karyakina.schedule.repository.ClassroomRepository;
import com.karyakina.schedule.repository.TarificationRepository;
import com.karyakina.schedule.repository.TeacherLoadRepository;
import com.karyakina.schedule.repository.TeacherRepository;
import com.karyakina.schedule.repository.UnresolvedRescheduleRepository;
import com.karyakina.schedule.service.generator.GenerationGrid;
import com.karyakina.schedule.service.generator.OccupancyIndex;
import com.karyakina.schedule.service.generator.ScheduleSolver;
import com.karyakina.schedule.service.generator.SolverConfig;
import com.karyakina.schedule.service.generator.SolverInput;
import com.karyakina.schedule.service.generator.SolverResult;
import com.karyakina.schedule.service.generator.TeacherAvailability;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.karyakina.schedule.util.AcademicYearUtil;
import com.karyakina.schedule.util.ScheduleOccurrence;

@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
@Slf4j
public class ScheduleGeneratorService {

    private final TeacherLoadRepository loadRepository;
    private final ScheduleRepository scheduleRepository;
    private final ClassroomRepository classroomRepository;
    private final TeacherRepository teacherRepository;
    private final TeacherAssignmentService teacherAssignmentService;
    private final ScheduleChangeNotifier scheduleChangeNotifier;
    private final MonthlyRecordService monthlyRecordService;
    private final SettingsService settingsService;
    private final ScheduleSolver solver;
    private final GenerationSessionStore sessionStore;
    private final TarificationRepository tarificationRepository;
    private final UnresolvedRescheduleRepository unresolvedRescheduleRepository;
    private final com.karyakina.schedule.repository.SpecialEventRepository specialEventRepository;
    private final GroupWindowService groupWindows;

    private static final int APPROX_WEEKS_PER_YEAR = 36;
    private static final int GROUP_MAX_WEEKLY_PAIRS = CalendarSlotFinder.PREFERRED_GROUP_WEEK_LOAD;

    @ScheduleWriteLock.Guarded
    @Transactional
    public GenerationResultDTO generateInteractive(GenerationRequestDTO request, String adminName) {
        return generateInteractive(request, adminName, Set.of());
    }

    // черновик из окна автосоставления его можно открыть снова если окно закрыли
    @Transactional(readOnly = true)
    public GenerationResultDTO generateDraft(GenerationRequestDTO request, String adminName) {
        GenerationRequestDTO preview = request == null ? null : new GenerationRequestDTO(request.academicYear(),
                request.tarificationId(), request.groupIds(), request.manualLoad(), request.grid(), false, request.semester());
        GenerationResultDTO result = generateInteractive(preview, adminName, Set.of());
        sessionStore.find(result.sessionId()).ifPresent(s -> s.setUserDraft(true));
        return result;
    }

    public java.util.Optional<Map<String, Object>> latestDraft(int academicYear) {
        return sessionStore.latestDraft(academicYear).map(session -> {
            Map<String, Object> draft = new LinkedHashMap<>();
            draft.put("sessionId", session.getId());
            draft.put("semester", resolveSemester(session));
            draft.put("pairs", session.getDraft().size());
            draft.put("updatedAt", session.getTouchedAt().toString());
            draft.put("result", session.getLastResult());
            return draft;
        });
    }

    public record GroupChange(String group, int before, int after, List<String> teachers) {}
    public record DraftComparison(java.time.LocalDate effective, List<GroupChange> groups, boolean stale, String version) {}

    @Transactional(readOnly = true)
    public DraftComparison comparison(String id) {
        var session = sessionStore.find(id).orElseThrow(() -> new IllegalArgumentException("Черновик устарел"));
        synchronized (session) {
            return compare(session);
        }
    }

    private String draftVersion(GenerationSessionStore.Session session) {
        String value = session.getId() + "|" + session.getBaseFingerprint() + "|" + session.getDraft();
        return java.util.UUID.nameUUIDFromBytes(value.getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
    }

    private DraftComparison compare(GenerationSessionStore.Session session) {
        int semester = resolveSemester(session);
        var existing = existingFor(session, session.getAcademicYear(), semester);
        var changes = new ArrayList<GroupChange>();
        if (session.getLastResult() != null) {
            var groups = session.getLastResult().successSchedule().stream()
                    .collect(java.util.stream.Collectors.groupingBy(PlannedLessonDto::groupId));
            for (var additions : groups.values()) {
                var first = additions.get(0);
                int before = (int) existing.stream().filter(s -> s.getAcademicWeek() == null && s.getTeacherLoad() != null
                        && s.getTeacherLoad().getGroup() != null && first.groupId().equals(s.getTeacherLoad().getGroup().getId())).count();
                changes.add(new GroupChange(first.groupName(), before, before + additions.size(),
                        additions.stream().map(PlannedLessonDto::teacherName).distinct().sorted().toList()));
            }
        }
        changes.sort(java.util.Comparator.comparing(GroupChange::group));
        return new DraftComparison(AcademicYearUtil.semesterStart(semester, session.getAcademicYear()), changes,
                session.getBaseFingerprint() != null && session.getBaseFingerprint() != inputFingerprint(session, existing), draftVersion(session));
    }

    public boolean discardDraft(String id) {
        var session = sessionStore.find(id).orElse(null);
        if (session == null) return true;
        synchronized (session) {
            if (session.isPersisted() || !session.isUserDraft()) return false;
            sessionStore.drop(id);
            return true;
        }
    }

    public void forget(String sessionId) {
        sessionStore.drop(sessionId);
    }

    // rebuildGroupIds это группы чью неделю собираем заново а не дописываем
    @ScheduleWriteLock.Guarded
    @Transactional
    public GenerationResultDTO generateInteractive(GenerationRequestDTO request, String adminName,
                                                   Set<Long> rebuildGroupIds) {
        Integer year = request != null && request.academicYear() != null
                ? request.academicYear()
                : com.karyakina.schedule.util.AcademicYearUtil.getCurrentAcademicYearStart();
        GenerationSessionStore.Session session = sessionStore.create(request, year);
        session.getRebuildGroupIds().addAll(rebuildGroupIds == null ? Set.of() : rebuildGroupIds);
        GenerationResultDTO result = run(session, adminName);
        if (request != null && request.persist() && !result.hasBlocking()) {
            return commit(session.getId(), adminName);
        }
        return result;
    }

    @Transactional(readOnly = true)
    public GenerationResultDTO applyDecisions(String sessionId, List<ResolutionDecision> decisions, String adminName) {
        GenerationSessionStore.Session session = sessionStore.find(sessionId).orElse(null);
        if (session == null) {
            return GenerationResultDTO.failed(sessionId, MissingResourceRequest.builder(
                            MissingResourceRequest.Code.DATA_ERROR, "Сессия автосоставления устарела")
                    .message("Черновик хранится ограниченное время. Запустите автосоставление заново — "
                            + "все данные нагрузки на месте, потерялись только ответы этой сессии.")
                    .option(MissingResourceRequest.ResolutionOption.of(
                            MissingResourceRequest.Actions.KEEP_AS_IS, "Запустить заново"))
                    .build());
        }
        synchronized (session) {
            if (session.isPersisted()) return session.getLastResult();
            try {
                for (ResolutionDecision decision : decisions == null ? List.<ResolutionDecision>of() : decisions) {
                    applyDecision(session, decision);
                }
            } catch (Exception e) {
                log.error("Не удалось применить решение администратора", e);
                return GenerationResultDTO.failed(session.getId(), MissingResourceRequest.technical(
                        "Решение не применилось: " + describe(e) + ". Остальные ответы сохранены, попробуйте ещё раз."));
            }
            return run(session, adminName);
        }
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public GenerationResultDTO commit(String sessionId, String adminName) {
        return commit(sessionId, adminName, null);
    }

    @ScheduleWriteLock.Guarded
    @Transactional
    public GenerationResultDTO commit(String sessionId, String adminName, String version) {
        GenerationSessionStore.Session session = sessionStore.find(sessionId).orElse(null);
        if (session == null) {
            return GenerationResultDTO.failed(sessionId, MissingResourceRequest.technical(
                    "Сессия автосоставления устарела — запустите генерацию заново."));
        }
        // двойное нажатие сохранить не должно записать пары дважды
        synchronized (session) {
            if (sessionStore.find(sessionId).isEmpty()) {
                return GenerationResultDTO.failed(sessionId, MissingResourceRequest.technical("Черновик удалён или истёк."));
            }
            if (!session.isPersisted() && version != null && !version.equals(draftVersion(session))) {
                return rebuiltBecauseChanged(session, adminName);
            }
            var result = commitLocked(session, adminName);
            return result;
        }
    }

    private GenerationResultDTO commitLocked(GenerationSessionStore.Session session, String adminName) {
        if (session.isPersisted()) {
            // этот черновик уже сохранён второй раз ничего не пишем и досчёт не запускаем
            return new GenerationResultDTO(session.getId(), GenerationResultDTO.Status.OK, true, List.of(), List.of(),
                    List.of("Этот черновик уже сохранён, повторно ничего не записано."),
                    Map.of("academicYear", session.getAcademicYear(), "semester", resolveSemester(session),
                            "alreadySaved", 1));
        }
        try {
            List<SolverResult.PlacedPair> draft = new ArrayList<>(session.getDraft());
            if (session.getLastResult() != null && session.getLastResult().hasBlocking()) {
                return session.getLastResult();
            }
            boolean hasUnplaced = session.getLastIssues().stream().anyMatch(issue -> issue.code() == MissingResourceRequest.Code.UNPLACED_LESSONS);
            if (draft.isEmpty() && !hasUnplaced) {
                return run(session, adminName);
            }
            List<Schedule> existing = existingFor(session, session.getAcademicYear(), resolveSemester(session));
            if (session.getBaseFingerprint() != null && session.getBaseFingerprint() != inputFingerprint(session, existing)) {
                return rebuiltBecauseChanged(session, adminName);
            }
            Map<Long, TeacherLoad> loadsById = loadsByIds(draft.stream().map(SolverResult.PlacedPair::loadId).toList());
            List<Schedule> created = new ArrayList<>();

            for (SolverResult.PlacedPair pair : draft) {
                TeacherLoad load = loadsById.get(pair.loadId());
                if (load == null) {
                    continue;
                }
                if (load.getTeacher() == null || !Long.valueOf(pair.teacherId()).equals(idOf(load.getTeacher()))) {
                    teacherRepository.findById(pair.teacherId()).ifPresent(load::setTeacher);
                    loadRepository.save(load);
                }
                created.add(Schedule.builder()
                        .teacherLoad(load)
                        .dayOfWeek(GenerationGrid.WORK_DAYS[pair.dayIndex()])
                        .startTime(GenerationGrid.start(pair.pairIndex()))
                        .endTime(GenerationGrid.end(pair.pairIndex()))
                        .classroom(pair.room())
                        .academicWeek(null)
                        .academicYear(load.getAcademicYear())
                        .semester(resolveSemester(session))
                        .build());
            }
            scheduleRepository.saveAll(created);
            checkDatedLessons(session, existing, created);
            log.info("Автосоставление {}: сохранено {} пар (год {}, семестр {}), администратор {}", session.getId(),
                    created.size(), session.getAcademicYear(), resolveSemester(session), adminName);
            recalculateMonthlyRecords(created, session.getAcademicYear());
            notifyTeachers(created, adminName);
            saveUnresolvedFromGeneration(session);
            session.getLastMetrics().put("academicYear", session.getAcademicYear());
            session.getLastMetrics().put("semester", resolveSemester(session));
            session.getLastMetrics().put("savedPairs", created.size());
            int missingPairs = session.getLastMetrics().getOrDefault("missingPairs", 0);
            GenerationResultDTO.Status status = missingPairs > 0
                    ? GenerationResultDTO.Status.PARTIAL
                    : GenerationResultDTO.Status.OK;
            var saved = new GenerationResultDTO(session.getId(), status, true, toDtos(created),
                    session.getLastIssues(), session.getLastWarnings(), session.getLastMetrics());
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            synchronized (session) {
                                session.setPersisted(true);
                                session.getDraft().clear();
                                session.setLastResult(saved);
                            }
                        }
                    });
            return saved;
        } catch (Exception e) {
            org.springframework.transaction.interceptor.TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
            log.error("Не удалось сохранить сгенерированное расписание", e);
            return GenerationResultDTO.failed(session.getId(), MissingResourceRequest.technical(
                    "Расписание не сохранено: " + describe(e) + ". Черновик остался в силе, изменения не применены."));
        }
    }

    private void checkDatedLessons(GenerationSessionStore.Session session, List<Schedule> existing, List<Schedule> created) {
        if (created.isEmpty()) return;
        var addedByGroup = created.stream().collect(Collectors.groupingBy(row -> row.getTeacherLoad().getGroup().getId()));
        Map<Long, Set<LocalDate>> days = new HashMap<>();
        for (Schedule row : existing) {
            if (row.getAcademicWeek() == null || row.getTeacherLoad() == null || row.getTeacherLoad().getGroup() == null) continue;
            Long group = row.getTeacherLoad().getGroup().getId();
            if (addedByGroup.getOrDefault(group, List.of()).stream().anyMatch(added -> added.getDayOfWeek() == row.getDayOfWeek())) {
                LocalDate date = ScheduleOccurrence.dateOf(row.getAcademicYear(), row.getAcademicWeek(), row.getDayOfWeek());
                days.computeIfAbsent(group, ignored -> new HashSet<>()).add(date);
            }
        }
        if (days.isEmpty()) return;
        var ids = created.stream().map(Schedule::getId).collect(Collectors.toSet());
        var outcome = groupWindows.enforcePublicationLimit(days, session.getAcademicYear(), ids);
        if (outcome.queued() > 0) {
            session.getLastWarnings().add("Вернули в очередь занятий сверх дневного лимита: " + outcome.queued() + ".");
        }
        session.getLastWarnings().addAll(outcome.warnings());
    }

    // черновик лежал а расписание за это время поменяли значит сохранять его поверх нельзя
    private GenerationResultDTO rebuiltBecauseChanged(GenerationSessionStore.Session session, String adminName) {
        log.info("Автосоставление {}: расписание изменилось после черновика, собираем заново", session.getId());
        GenerationResultDTO fresh = run(session, adminName);
        List<String> warnings = new ArrayList<>();
        warnings.add("Пока черновик ждал сохранения, расписание семестра поменялось, поэтому черновик собран заново "
                + "по текущему расписанию и ничего не сохранено. Проверьте его и нажмите «Сохранить в расписание» ещё раз.");
        warnings.addAll(fresh.warnings());
        GenerationResultDTO result = new GenerationResultDTO(fresh.sessionId(), fresh.status(), false,
                fresh.successSchedule(), fresh.missingData(), warnings, fresh.metrics());
        session.setLastResult(result);
        return result;
    }

    // ничего не встало сохранять нечего но в облако не вставших пар записать надо
    @ScheduleWriteLock.Guarded
    @Transactional
    public void rememberUnplaced(String sessionId) {
        sessionStore.find(sessionId).ifPresent(this::saveUnresolvedFromGeneration);
    }

    private void saveUnresolvedFromGeneration(GenerationSessionStore.Session session) {
        List<MissingResourceRequest> unplacedIssues = session.getLastIssues().stream()
                .filter(issue -> issue.code() == MissingResourceRequest.Code.UNPLACED_LESSONS)
                .toList();
        if (unplacedIssues.isEmpty()) {
            return;
        }
        SolverConfig hoursConfig = SolverConfig.defaults();
        int semester = resolveSemester(session);
        Set<Long> loadIds = new HashSet<>();
        unplacedIssues.forEach(issue -> {
            Long id = asLong(issue.context().get("loadId"));
            if (id != null) loadIds.add(id);
        });
        List<Long> stale = unresolvedRescheduleRepository.findByAcademicYearOrderByOriginalDateAsc(session.getAcademicYear())
                .stream()
                .filter(u -> u.getSpecialEventId() == null && u.getTeacherLoadId() != null
                        && loadIds.contains(u.getTeacherLoadId()) && u.belongsTo(semester)
                        && u.getReason() != null && u.getReason().startsWith("Автосоставление"))
                .map(UnresolvedReschedule::getId)
                .toList();
        if (!stale.isEmpty()) {
            unresolvedRescheduleRepository.deleteAllByIdInBatch(stale);
        }
        List<UnresolvedReschedule> rows = new ArrayList<>();
        for (MissingResourceRequest issue : unplacedIssues) {
            Long loadId = asLong(issue.context().get("loadId"));
            if (loadId == null) continue;
            TeacherLoad load = loadRepository.findById(loadId).orElse(null);
            if (load == null) continue;
            int missingPairs = asInt(issue.context().get("missingPairs"), 0);
            rows.add(UnresolvedReschedule.builder()
                    .teacherLoadId(loadId)
                    .groupId(load.getGroup().getId())
                    .groupName(load.getGroup().getName())
                    .disciplineName(load.getDiscipline().getName())
                    .teacherName(load.getTeacher() != null ? load.getTeacher().getFullName() : "Не назначен")
                    .hours(hoursConfig.pairsToHours(missingPairs))
                    .reason("Автосоставление: " + issue.message())
                    .academicYear(session.getAcademicYear())
                    .semester(semester)
                    .build());
        }
        unresolvedRescheduleRepository.saveAll(rows);
    }

    public ScheduleGenerationResultDto legacyResult(GenerationResultDTO result) {
        var review = !result.persisted() && !result.successSchedule().isEmpty() ? comparison(result.sessionId()) : null;
        List<String> conflicts = new ArrayList<>();
        List<String> capacityWarnings = new ArrayList<>(result.warnings());
        for (MissingResourceRequest issue : result.missingData()) {
            String options = issue.options().isEmpty() ? "" : " Варианты действий: "
                    + String.join("; ", issue.options().stream().map(o -> o.label()).toList()) + ".";
            String line = issue.title() + ". " + issue.message() + options;
            if (issue.severity() == MissingResourceRequest.Severity.BLOCKING) {
                conflicts.add(line);
            } else {
                capacityWarnings.add(line);
            }
        }
        return ScheduleGenerationResultDto.builder()
                .totalLoadsConsidered(result.metrics().getOrDefault("loadsConsidered", 0))
                .placedLessons(result.successSchedule().size())
                .unresolvedLoads(result.metrics().getOrDefault("unresolvedLoads", 0))
                .sessionId(result.sessionId()).persisted(result.persisted()).version(review == null ? null : review.version())
                .lessons(result.successSchedule())
                .comparison(review == null ? List.of() : review.groups().stream()
                        .map(g -> g.group() + " · еженедельных пар " + g.before() + " → " + g.after() + " · " + String.join(", ", g.teachers())).toList())
                .createdSchedules(List.of())
                .capacityWarnings(capacityWarnings)
                .conflicts(conflicts)
                .build();
    }

    private GenerationResultDTO run(GenerationSessionStore.Session session, String adminName) {
        GenerationResultDTO result = runOnce(session, adminName);
        session.setLastResult(result);
        return result;
    }

    private GenerationResultDTO runOnce(GenerationSessionStore.Session session, String adminName) {
        List<MissingResourceRequest> issues = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Map<String, Integer> metrics = new LinkedHashMap<>();
        try {
            Long tarificationId = session.getRequest() == null ? null : session.getRequest().tarificationId();
            Integer year = session.getAcademicYear();
            List<TeacherLoad> allLoads;
            if (tarificationId != null) {
                var tarification = tarificationRepository.findById(tarificationId).orElse(null);
                if (tarification == null) {
                    warnings.add("Выбранная тарификация не найдена — возможно, она была удалена.");
                    session.getDraft().clear();
                    return new GenerationResultDTO(session.getId(), GenerationResultDTO.Status.PARTIAL, false,
                            List.of(), List.of(), warnings, metrics);
                }
                year = tarification.getAcademicYear();
                session.setAcademicYear(year);
                allLoads = loadRepository.findByTarificationId(tarificationId);
            } else {
                allLoads = loadRepository.findByAcademicYear(year);
            }
            if (allLoads.isEmpty()) {
                warnings.add("За " + year + " учебный год нет ни одной записи нагрузки — "
                        + "импортируйте файл нагрузки или добавьте записи вручную.");
                session.getDraft().clear();
                return new GenerationResultDTO(session.getId(), GenerationResultDTO.Status.PARTIAL, false,
                        List.of(), List.of(), warnings, metrics);
            }

            List<Teacher> allTeachers = teacherRepository.findAll();
            // сами подбираем только тем у кого в импорте был список возможных преподавателей
            TeacherAssignmentService.Resolution assignment = teacherAssignmentService.resolve(allLoads.stream()
                    .filter(l -> l.getTeacher() != null
                            || (l.getCandidateTeacherNames() != null && !l.getCandidateTeacherNames().isBlank()))
                    .toList(), allTeachers);
            warnings.addAll(assignment.conflicts);

            int semester = resolveSemester(session);
            List<Schedule> existing = existingFor(session, year, semester);
            session.setBaseFingerprint(inputFingerprint(session, existing));
            Set<Long> loadsWithSchedule = new HashSet<>();
            existing.forEach(s -> {
                if (s.getTeacherLoad() != null && s.getTeacherLoad().getId() != null
                        && s.getAcademicWeek() == null && s.getSpecialEventId() == null
                        && s.getRescheduledFromDate() == null) {
                    loadsWithSchedule.add(s.getTeacherLoad().getId());
                }
            });

            Set<Long> groupFilter = new HashSet<>(session.getRequest() == null
                    ? List.of() : session.getRequest().groupIds());

            List<TeacherLoad> candidates = allLoads.stream()
                    .filter(l -> l.getId() != null && !loadsWithSchedule.contains(l.getId()))
                    .filter(l -> !session.getSkippedLoads().contains(l.getId()))
                    .filter(l -> l.getGroup() != null && l.getDiscipline() != null)
                    .filter(l -> !Boolean.TRUE.equals(l.getOverload()))
                    .filter(l -> groupFilter.isEmpty() || groupFilter.contains(l.getGroup().getId()))
                    .toList();
            metrics.put("loadsConsidered", candidates.size());
            log.info("Автосоставление {}: год {}, семестр {}, тарификация {}, записей нагрузки {}, уже расставлено {}, "
                            + "к расстановке {}", session.getId(), year, semester, tarificationId, allLoads.size(),
                    loadsWithSchedule.size(), candidates.size());

            List<TeacherLoad> practiceOrDriving = candidates.stream()
                    .filter(l -> isPracticeOrDriving(l.getDiscipline().getName()))
                    .toList();
            if (!practiceOrDriving.isEmpty()) {
                Set<String> distinctGroups = new java.util.TreeSet<>();
                practiceOrDriving.forEach(l -> distinctGroups.add(l.getGroup().getName()));
                warnings.add("Практика, вождение, ВКР, ГИА, ПДП и демоэкзамен (" + practiceOrDriving.size()
                        + " записей нагрузки, группы: " + String.join(", ", distinctGroups)
                        + ") не учтены в автосоставлении — по правилам их размещает администратор вручную, блоками.");
                candidates = candidates.stream().filter(l -> !isPracticeOrDriving(l.getDiscipline().getName())).toList();
            }

            SolverConfig config = buildConfig(session);
            Map<Long, List<com.karyakina.schedule.domain.SpecialEvent>> eventsByGroup = new HashMap<>();
            if (specialEventRepository != null) {
                specialEventRepository.findByAcademicYear(year).forEach(e -> {
                    if (e.getGroup() != null) {
                        eventsByGroup.computeIfAbsent(e.getGroup().getId(), k -> new ArrayList<>()).add(e);
                    }
                });
            }
            session.getEventsByGroup().clear();
            session.getEventsByGroup().putAll(eventsByGroup);

            detectDuplicates(candidates, session, issues);
            Map<Long, ResolvedHours> hoursByLoad = reconcileHours(candidates, session, config, issues);
            Map<Long, Teacher> teacherByLoad = resolveTeachers(candidates, assignment, session, allTeachers);

            List<String> vacancies = candidates.stream()
                    .filter(l -> !teacherByLoad.containsKey(l.getId()) && semesterHours(l, semester) > 0)
                    .map(this::describe)
                    .toList();
            if (!vacancies.isEmpty()) {
                metrics.put("vacancyLoads", vacancies.size());
                warnings.add("Вакансии без преподавателя (" + vacancies.size() + "): " + String.join(", ", vacancies)
                        + " — их пары ждут в окне «Вакансии»: назначьте преподавателя, и расписание само их впишет.");
            }

            List<SolverInput.Demand> demands = new ArrayList<>();
            Map<Long, Double> exactPairs = new HashMap<>();
            Map<Long, TeacherLoad> loadById = new HashMap<>();
            for (TeacherLoad load : candidates) {
                Teacher teacher = teacherByLoad.get(load.getId());
                if (teacher == null) {
                    continue;
                }
                loadById.put(load.getId(), load);
                ResolvedHours hours = hoursByLoad.getOrDefault(load.getId(),
                        new ResolvedHours(plannedHours(load), false));
                PeriodBasis basis = periodBasis(load, semester, session.getAcademicYear(), hours, eventsByGroup);
                int pairs = weeklyPairs(basis, config);
                exactPairs.put(load.getId(), basis.hours() / basis.weeks() / config.academicHoursPerPair());
                if (pairs <= 0) {
                    if (plannedHours(load) == 0) {
                        warnings.add("Нагрузка «" + describe(load) + "» пропущена: в ней 0 часов.");
                    }
                    continue;
                }
                demands.add(new SolverInput.Demand(load.getId(), load.getGroup().getId(),
                        load.getDiscipline().getId(), load.getDiscipline().getName(), teacher.getId(),
                        pairs, hours.annualHours(), preferredDayIndexes(load), preferredPairIndexes(load),
                        session.getMaxSameSubjectPerDay()));
            }

            List<SolverInput.GroupRef> groupRefs = buildGroups(candidates, config, session);
            Map<Long, Double> plannedPairsByGroup = new HashMap<>();
            demands.forEach(demand -> plannedPairsByGroup.merge(demand.groupId(), exactPairs.get(demand.loadId()), Double::sum));
            Set<Long> automaticLimits = candidates.stream().map(TeacherLoad::getGroup)
                    .filter(group -> group.getMaxWeeklyPairs() == null && !session.getGroupWeekLimitOverrides().containsKey(group.getId()))
                    .map(StudyGroup::getId).collect(Collectors.toSet());
            groupRefs = groupRefs.stream().map(group -> {
                int planned = (int) Math.round(plannedPairsByGroup.getOrDefault(group.id(), 0.0));
                if (!automaticLimits.contains(group.id()) || planned <= group.maxWeeklyPairs()) return group;
                return new SolverInput.GroupRef(group.id(), group.name(), group.studentCount(), group.maxPairsPerDay(),
                        Math.min(planned, GenerationGrid.MAX_GROUP_PAIRS_PER_WEEK), group.blockedSlots());
            }).toList();
            demands = fitIntoGroupWeekCap(demands, groupRefs, exactPairs, warnings);

            List<com.karyakina.schedule.domain.Classroom> dbRooms = classroomRepository.findAll();
            if (dbRooms.isEmpty()) {
                log.warn("Автосоставление {}: в базе нет ни одной аудитории — используется запасной встроенный список",
                        session.getId());
                warnings.add("Внимание: в базе нет аудиторий — расписание составлено по запасному списку из "
                        + GenerationGrid.rooms().size() + " аудиторий. Добавьте аудитории на странице «Импорт» "
                        + "(или перезапустите приложение — создадутся 30 по умолчанию) и составьте расписание заново.");
            }
            List<SolverInput.TeacherRef> teacherRefs = buildTeachers(teacherByLoad.values(), config, session);
            warnings.addAll(teacherCapacityWarnings(teacherRefs, demands));
            SolverInput input = new SolverInput(
                    groupRefs,
                    teacherRefs,
                    GenerationGrid.rooms(dbRooms),
                    demands,
                    config);

            checkGridCapacity(input, loadById, issues, warnings, session);
            if (log.isInfoEnabled()) {
                Map<Long, Integer> pairsByGroup = new HashMap<>();
                demands.forEach(d -> pairsByGroup.merge(d.groupId(), d.pairsPerWeek(), Integer::sum));
                for (SolverInput.GroupRef g : groupRefs) {
                    log.info("Автосоставление {}: группа {} — нужно {} пар/нед, лимит {} пар/нед, {} пар/день",
                            session.getId(), g.name(), pairsByGroup.getOrDefault(g.id(), 0), g.maxWeeklyPairs(),
                            g.maxPairsPerDay());
                }
            }

            long solveStart = System.currentTimeMillis();
            SolverResult solution = solver.solve(input, index -> occupyExisting(index, existing));
            log.info("Автосоставление {}: решатель за {} мс — поставлено {} пар, не встало {} пар по {} нагрузкам, "
                            + "метрики {}", session.getId(), System.currentTimeMillis() - solveStart,
                    solution.placed().size(), solution.missingPairs(), solution.unplaced().size(), solution.metrics());
            for (SolverResult.Unplaced u : solution.unplaced()) {
                TeacherLoad l = loadById.get(u.loadId());
                log.info("Автосоставление {}: не встало {} пар «{}» у группы {} (преп. {}) — {}; отказы по слотам: {}",
                        session.getId(), u.missingPairs(), l != null ? l.getDiscipline().getName() : u.loadId(),
                        l != null ? l.getGroup().getName() : u.groupId(),
                        l != null && l.getTeacher() != null ? l.getTeacher().getFullName() : u.teacherId(),
                        u.reason().ru(), u.blockStats());
            }

            session.getDraft().clear();
            session.getDraft().addAll(solution.placed());

            issues.addAll(unplacedIssues(solution, loadById, session));
            warnings.addAll(remainingHoursWarnings(solution, demands, loadById, config));
            if (solution.metrics().getOrDefault("groupGaps", 0) > 0) {
                warnings.add("У групп осталось окон: " + solution.metrics().get("groupGaps")
                        + ". Решатель оставил их, чтобы сохранить размещённые занятия.");
            }

            int singlePairDays = solution.metrics().getOrDefault("singlePairDays", 0);
            if (singlePairDays > 0) {
                warnings.add("В недельной сетке осталось дней с одной парой: " + singlePairDays
                        + ". При пересчёте по датам система попробует объединить их с другими занятиями.");
            }
            metrics.putAll(solution.metrics());
            metrics.put("unresolvedLoads", solution.unplaced().size());
            metrics.put("missingPairs", solution.missingPairs());

            for (int i = 0; i < issues.size(); i++) {
                MissingResourceRequest issue = issues.get(i);
                if (issue.severity() == MissingResourceRequest.Severity.BLOCKING
                        && session.getAnsweredIssueKeys().contains(issue.subjectKey())) {
                    log.warn("Автосоставление {}: конфликт {} остался после ответа — понижен до предупреждения",
                            session.getId(), issue.title());
                    issues.set(i, issue.asWarning("(Решение уже принималось, но конфликт остался — проверьте данные.)"));
                }
            }
            session.getOpenIssues().clear();
            issues.forEach(issue -> session.getOpenIssues().put(issue.id(), issue));
            session.getLastIssues().clear();
            session.getLastIssues().addAll(issues);
            session.getLastWarnings().clear();
            session.getLastWarnings().addAll(warnings);
            session.getLastMetrics().clear();
            session.getLastMetrics().putAll(metrics);

            issues.stream().filter(i -> i.severity() == MissingResourceRequest.Severity.BLOCKING)
                    .forEach(i -> log.info("Автосоставление {}: требуется решение — {}: {}", session.getId(),
                            i.title(), i.message()));
            GenerationResultDTO.Status status;
            if (issues.stream().anyMatch(i -> i.severity() == MissingResourceRequest.Severity.BLOCKING)) {
                status = GenerationResultDTO.Status.NEEDS_INPUT;
            } else if (!solution.unplaced().isEmpty()) {
                status = GenerationResultDTO.Status.PARTIAL;
            } else {
                status = GenerationResultDTO.Status.OK;
            }
            return new GenerationResultDTO(session.getId(), status, session.isPersisted(),
                    toDtos(solution.placed(), loadById, teacherByLoad), issues, warnings, metrics);

        } catch (Exception e) {
            log.error("Ошибка автосоставления расписания", e);
            return GenerationResultDTO.failed(session.getId(), MissingResourceRequest.technical(
                    "Внутренняя ошибка при расчёте: " + describe(e)
                            + ". Данные не изменены. Проверьте нагрузку за выбранный год и повторите попытку."));
        }
    }

    private Map<Long, ResolvedHours> reconcileHours(List<TeacherLoad> loads,
                                                    GenerationSessionStore.Session session,
                                                    SolverConfig config,
                                                    List<MissingResourceRequest> issues) {
        Map<String, GenerationRequestDTO.ManualLoadEntry> manualByKey = new HashMap<>();
        Map<Long, GenerationRequestDTO.ManualLoadEntry> manualByLoad = new HashMap<>();
        if (session.getRequest() != null) {
            for (GenerationRequestDTO.ManualLoadEntry entry : session.getRequest().manualLoad()) {
                if (entry.teacherLoadId() != null) {
                    manualByLoad.put(entry.teacherLoadId(), entry);
                }
                if (entry.groupId() != null && entry.disciplineId() != null) {
                    manualByKey.put(entry.groupId() + "|" + entry.disciplineId(), entry);
                }
            }
        }

        int semester = resolveSemester(session);
        Map<Long, ResolvedHours> result = new HashMap<>();
        for (TeacherLoad load : loads) {
            int fileHours = plannedHours(load);
            Integer approved = session.getApprovedHours().get(load.getId());
            if (approved != null) {
                result.put(load.getId(), new ResolvedHours(approved, true));
                continue;
            }

            GenerationRequestDTO.ManualLoadEntry manual = manualByLoad.get(load.getId());
            if (manual == null) {
                manual = manualByKey.get(load.getGroup().getId() + "|" + load.getDiscipline().getId());
            }
            Integer manualHours = manual == null ? null : manualAnnualHours(manual);

            if (manualHours != null && manualHours != fileHours) {
                issues.add(MissingResourceRequest.builder(MissingResourceRequest.Code.HOURS_MISMATCH,
                                "Расхождение по часам: " + describe(load))
                        .severity(MissingResourceRequest.Severity.BLOCKING)
                        .message(String.format(
                                "Для предмета «%s» (%s) расхождение по часам: в файле нагрузки — %d ч, "
                                        + "при ручном вводе указано %d ч. Что утверждаем?",
                                load.getDiscipline().getName(), load.getGroup().getName(), fileHours, manualHours))
                        .context("loadId", load.getId())
                        .context("groupName", load.getGroup().getName())
                        .context("disciplineName", load.getDiscipline().getName())
                        .context("fileHours", fileHours)
                        .context("manualHours", manualHours)
                        .option(MissingResourceRequest.ResolutionOption.of(
                                MissingResourceRequest.Actions.USE_FILE_HOURS,
                                "Утвердить часы из файла (" + fileHours + ")",
                                Map.of("hours", fileHours)))
                        .option(MissingResourceRequest.ResolutionOption.of(
                                MissingResourceRequest.Actions.USE_MANUAL_HOURS,
                                "Утвердить часы из ручного ввода (" + manualHours + ")",
                                Map.of("hours", manualHours)))
                        .option(MissingResourceRequest.ResolutionOption.withInput(
                                MissingResourceRequest.Actions.USE_CUSTOM_HOURS,
                                "Указать своё количество часов",
                                MissingResourceRequest.InputSpec.number("Часов за год", "hours", 0, 2000, fileHours)))
                        .build());
                result.put(load.getId(), new ResolvedHours(fileHours, false));
                continue;
            }

            boolean overridden = manualHours != null;
            int hours = overridden ? manualHours : fileHours;
            result.put(load.getId(), new ResolvedHours(hours, overridden));

            int pairs = weeklyPairs(periodBasis(load, semester, session.getAcademicYear(),
                    new ResolvedHours(hours, overridden), session.getEventsByGroup()), config);
            int maxPairs = GenerationGrid.slotCount();
            if (pairs > maxPairs) {
                int fitHours = config.pairsToHours(maxPairs) * APPROX_WEEKS_PER_YEAR;
                issues.add(MissingResourceRequest.builder(MissingResourceRequest.Code.HOURS_IMPLAUSIBLE,
                                "Слишком много часов: " + describe(load))
                        .severity(MissingResourceRequest.Severity.BLOCKING)
                        .message(String.format(
                                "По записи «%s» (%s) получается %d пар в неделю — это больше, чем есть слотов "
                                        + "в сетке (%d). Похоже, в часы попало суммарное "
                                        + "или годовое число по нескольким группам.",
                                load.getDiscipline().getName(), load.getGroup().getName(), pairs, maxPairs))
                        .context("loadId", load.getId())
                        .context("hours", hours)
                        .option(MissingResourceRequest.ResolutionOption.of(
                                MissingResourceRequest.Actions.REDUCE_HOURS_TO_FIT,
                                "Обрезать до максимума (" + fitHours + " ч/год)",
                                Map.of("hours", fitHours)))
                        .option(MissingResourceRequest.ResolutionOption.withInput(
                                MissingResourceRequest.Actions.USE_CUSTOM_HOURS,
                                "Указать правильное количество часов",
                                MissingResourceRequest.InputSpec.number("Часов за год", "hours", 0, 2000, fitHours)))
                        .option(MissingResourceRequest.ResolutionOption.of(
                                MissingResourceRequest.Actions.SKIP_LOAD,
                                "Пропустить эту нагрузку",
                                Map.of("loadId", load.getId())))
                        .build());
            }
        }
        return result;
    }

    private void detectDuplicates(List<TeacherLoad> loads,
                                  GenerationSessionStore.Session session,
                                  List<MissingResourceRequest> issues) {
        Map<String, List<TeacherLoad>> byTriple = new LinkedHashMap<>();
        for (TeacherLoad load : loads) {
            String key = (load.getTeacher() != null ? load.getTeacher().getId() : "auto")
                    + "|" + load.getDiscipline().getId() + "|" + load.getGroup().getId();
            byTriple.computeIfAbsent(key, k -> new ArrayList<>()).add(load);
        }
        for (List<TeacherLoad> group : byTriple.values()) {
            if (group.size() <= 1) {
                continue;
            }
            TeacherLoad first = group.get(0);
            int total = group.stream().mapToInt(this::plannedHours).sum();
            String hoursList = group.stream().map(l -> String.valueOf(plannedHours(l)))
                    .reduce((a, b) -> a + ", " + b).orElse("");
            List<Long> extraIds = group.stream().skip(1).map(TeacherLoad::getId).toList();

            issues.add(MissingResourceRequest.builder(MissingResourceRequest.Code.DUPLICATE_LOAD,
                            "Дубликат нагрузки: " + describe(first))
                    .severity(MissingResourceRequest.Severity.WARNING)
                    .message(String.format(
                            "Одна и та же связка «%s / %s / группа %s» задана %d записями с часами (%s). "
                                    + "Они будут конкурировать за одни и те же слоты.",
                            first.getTeacher() != null ? first.getTeacher().getFullName() : "преподаватель не назначен",
                            first.getDiscipline().getName(), first.getGroup().getName(), group.size(), hoursList))
                    .context("loadId", first.getId())
                    .context("duplicateIds", extraIds)
                    .option(MissingResourceRequest.ResolutionOption.of(
                            MissingResourceRequest.Actions.SUM_DUPLICATES,
                            "Свести в одну запись (" + total + " ч)",
                            Map.of("hours", total, "duplicateIds", extraIds)))
                    .option(MissingResourceRequest.ResolutionOption.of(
                            MissingResourceRequest.Actions.KEEP_FIRST_DUPLICATE,
                            "Оставить первую, остальные пропустить",
                            Map.of("duplicateIds", extraIds)))
                    .option(MissingResourceRequest.ResolutionOption.of(
                            MissingResourceRequest.Actions.KEEP_AS_IS, "Ставить все как есть"))
                    .build());
        }
    }

    // нагрузка без преподавателя не блокирует сохранение а ждёт в окне вакансий
    private Map<Long, Teacher> resolveTeachers(List<TeacherLoad> loads,
                                               TeacherAssignmentService.Resolution assignment,
                                               GenerationSessionStore.Session session,
                                               List<Teacher> allTeachers) {
        Map<Long, Teacher> byId = new HashMap<>();
        allTeachers.forEach(t -> byId.put(t.getId(), t));

        Map<Long, Teacher> result = new HashMap<>();
        for (TeacherLoad load : loads) {
            Long manual = session.getAssignedTeachers().get(load.getId());
            Teacher teacher = manual != null ? byId.get(manual) : null;
            if (teacher == null) {
                teacher = load.getTeacher() != null
                        ? load.getTeacher()
                        : assignment.resolvedTeacherByLoadId.get(load.getId());
            }
            if (teacher != null) {
                result.put(load.getId(), teacher);
            }
        }
        return result;
    }

    // расписание всегда с начала семестра поэтому смотрим все пары семестра
    private List<Schedule> existingFor(GenerationSessionStore.Session session, int year, int semester) {
        Set<Long> rebuildGroups = session.getRebuildGroupIds();
        return scheduleRepository.findByAcademicYear(year).stream()
                .filter(s -> s.getSemester() == null || s.getSemester().equals(semester))
                .filter(s -> rebuildGroups.isEmpty() || !isRebuiltSlot(s, rebuildGroups))
                .toList();
    }

    // от порядка строк не зависит меняется если пару добавили убрали или передвинули
    static long fingerprint(List<Schedule> schedules) {
        long acc = schedules.size();
        for (Schedule s : schedules) {
            acc += 1_000_003L * java.util.Objects.hash(s.getId(), s.getDayOfWeek(), s.getStartTime(), s.getEndTime(),
                    s.getClassroom(), s.getAcademicWeek(), s.getActiveFromWeek(), s.getActiveUntilWeek(),
                    s.getSemester(), s.getTeacherLoad() == null ? null : s.getTeacherLoad().getId(),
                    s.getTeacherLoad() == null ? null : idOf(s.getTeacherLoad().getTeacher()),
                    s.getTeacherLoad() == null || s.getTeacherLoad().getGroup() == null ? null : s.getTeacherLoad().getGroup().getId());
        }
        return acc;
    }

    private long inputFingerprint(GenerationSessionStore.Session session, List<Schedule> schedules) {
        long value = fingerprint(schedules);
        Long tariff = session.getRequest() == null ? null : session.getRequest().tarificationId();
        var loads = tariff == null ? loadRepository.findByAcademicYear(session.getAcademicYear()) : loadRepository.findByTarificationId(tariff);
        for (var load : loads) {
            var group = load.getGroup();
            value += 31L * java.util.Objects.hash(load.getId(), idOf(load.getTeacher()), load.getHoursPerWeek(),
                    load.getFirstSemesterHours(), load.getSecondSemesterHours(), load.getCandidateTeacherNames(),
                    group.getId(), group.getName(), group.getStudentCount(), load.getDiscipline().getId(), load.getDiscipline().getName());
        }
        for (var room : classroomRepository.findAll()) {
            value += 37L * java.util.Objects.hash(room.getId(), room.getName(), room.getCapacity(), Set.copyOf(room.getAllowedDisciplines()));
        }
        for (var teacher : teacherRepository.findAll()) {
            value += 41L * java.util.Objects.hash(teacher.getId(), teacher.getFullName(), teacher.getMaxPairsPerDay(), teacher.getMaxDaysPerWeek(),
                    teacher.getDaysOff(), teacher.getOptionalDays(), teacher.getForbiddenPairs(), teacher.getUndesiredPairs());
        }
        return value;
    }

    private static boolean isRebuiltSlot(Schedule s, Set<Long> rebuildGroups) {
        return s.getAcademicWeek() == null && s.getSpecialEventId() == null && s.getRescheduledFromDate() == null
                && s.getTeacherLoad() != null && s.getTeacherLoad().getGroup() != null
                && rebuildGroups.contains(s.getTeacherLoad().getGroup().getId());
    }

    public static boolean isPracticeOrDriving(String disciplineName) {
        return com.karyakina.schedule.domain.SpecialEvent.Type.forBlockDiscipline(disciplineName) != null;
    }

    private void checkGridCapacity(SolverInput input,
                                   Map<Long, TeacherLoad> loadById,
                                   List<MissingResourceRequest> issues,
                                   List<String> warnings,
                                   GenerationSessionStore.Session session) {
        Map<Long, Integer> pairsByGroup = new HashMap<>();
        input.demands().forEach(d -> pairsByGroup.merge(d.groupId(), d.pairsPerWeek(), Integer::sum));

        for (SolverInput.GroupRef group : input.groups()) {
            if (session.getDismissedCapacityWarnings().contains(group.id())) {
                continue;
            }
            int needed = pairsByGroup.getOrDefault(group.id(), 0);
            if (needed == 0) {
                continue;
            }
            int available = Math.min(
                    GenerationGrid.slotCount() - group.blockedSlots().size(),
                    group.maxPairsPerDay() * GenerationGrid.days());
            if (needed <= available) {
                continue;
            }
            var issue = MissingResourceRequest.builder(MissingResourceRequest.Code.GRID_CAPACITY,
                            "Не хватает слотов: группа " + group.name())
                    .severity(MissingResourceRequest.Severity.BLOCKING)
                    .message(String.format(
                            "Группе %s по плану нужно %d пар в неделю, в текущей сетке доступно %d. Лимит группы — четыре пары в день.",
                            group.name(), needed, available))
                    .context("groupId", group.id());
            if (group.maxPairsPerDay() < GenerationGrid.MAX_GROUP_PAIRS_PER_DAY) {
                issue.option(MissingResourceRequest.ResolutionOption.of(
                        MissingResourceRequest.Actions.INCREASE_PAIRS_PER_DAY, "Разрешить четыре пары в день",
                        Map.of("pairsPerDay", GenerationGrid.MAX_GROUP_PAIRS_PER_DAY)));
            }
            issues.add(issue.option(MissingResourceRequest.ResolutionOption.of(
                    MissingResourceRequest.Actions.KEEP_AS_IS, "Оставить лишние пары в очереди")).build());
        }
    }

    List<MissingResourceRequest> unplacedIssues(SolverResult solution,
                                                        Map<Long, TeacherLoad> loadById,
                                                        GenerationSessionStore.Session session) {
        List<MissingResourceRequest> result = new ArrayList<>();
        for (SolverResult.Unplaced unplaced : solution.unplaced()) {
            TeacherLoad load = loadById.get(unplaced.loadId());
            if (load == null) {
                continue;
            }
            String reasonText = unplaced.reason().ru();
            if (unplaced.reason() == SolverResult.Reason.TEACHER_UNAVAILABLE && load.getTeacher() != null) {
                String limits = TeacherAvailability.of(load.getTeacher()).describe();
                if (!limits.isBlank()) {
                    reasonText += " (" + load.getTeacher().getFullName() + ": " + limits + ")";
                }
            }
            MissingResourceRequest.Builder builder = MissingResourceRequest.builder(
                            MissingResourceRequest.Code.UNPLACED_LESSONS, "Не встали пары: " + describe(load))
                    .severity(MissingResourceRequest.Severity.WARNING)
                    .message(String.format("Не удалось поставить %d пар(ы) «%s» у группы %s — %s.",
                            unplaced.missingPairs(), load.getDiscipline().getName(),
                            load.getGroup().getName(), reasonText))
                    .context("loadId", load.getId())
                    .context("groupId", load.getGroup().getId())
                    .context("missingPairs", unplaced.missingPairs())
                    .context("reason", unplaced.reason().name());

            switch (unplaced.reason()) {
                case GROUP_WEEK_LIMIT -> builder.option(MissingResourceRequest.ResolutionOption.withInput(
                        MissingResourceRequest.Actions.RAISE_GROUP_WEEK_LIMIT,
                        "Поднять недельный лимит группы",
                        MissingResourceRequest.InputSpec.number("Пар в неделю", "pairsPerWeek",
                                GROUP_MAX_WEEKLY_PAIRS, GenerationGrid.MAX_GROUP_PAIRS_PER_WEEK,
                                Math.min(GenerationGrid.MAX_GROUP_PAIRS_PER_WEEK, GROUP_MAX_WEEKLY_PAIRS + unplaced.missingPairs()))));
                case SUBJECT_LIMIT -> builder.option(MissingResourceRequest.ResolutionOption.withInput(
                        MissingResourceRequest.Actions.RELAX_SUBJECT_PER_DAY,
                        "Разрешить больше пар этой дисциплины в день",
                        MissingResourceRequest.InputSpec.number("Пар в день", "perDay", 1,
                                GenerationGrid.pairsPerDay(), 3)));
                case GROUP_DAY_LIMIT, GROUP_BUSY, LUNCH -> {
                }
                default -> builder.option(MissingResourceRequest.ResolutionOption.withInput(
                        MissingResourceRequest.Actions.USE_CUSTOM_HOURS,
                        "Уменьшить часы этой дисциплины",
                        MissingResourceRequest.InputSpec.number("Часов за год", "hours", 0, 2000,
                                Math.max(0, plannedHours(load) - unplaced.missingPairs() * 2 * APPROX_WEEKS_PER_YEAR))));
            }
            builder.option(MissingResourceRequest.ResolutionOption.of(
                    MissingResourceRequest.Actions.KEEP_AS_IS, "Оставить нераспределённым"));
            result.add(builder.build());
        }
        return result;
    }

    private List<String> remainingHoursWarnings(SolverResult solution,
                                                List<SolverInput.Demand> demands,
                                                Map<Long, TeacherLoad> loadById,
                                                SolverConfig config) {
        Map<Long, Integer> placedByLoad = new HashMap<>();
        solution.placed().forEach(p -> placedByLoad.merge(p.loadId(), 1, Integer::sum));

        Map<String, Integer> remainingByTeacher = new LinkedHashMap<>();
        for (SolverInput.Demand demand : demands) {
            int placed = placedByLoad.getOrDefault(demand.loadId(), 0);
            int missing = Math.max(0, demand.pairsPerWeek() - placed);
            if (missing == 0) {
                continue;
            }
            TeacherLoad load = loadById.get(demand.loadId());
            String name = load != null && load.getTeacher() != null
                    ? load.getTeacher().getFullName() : "преподаватель #" + demand.teacherId();
            remainingByTeacher.merge(name, config.pairsToHours(missing), Integer::sum);
        }
        return remainingByTeacher.entrySet().stream()
                .map(e -> "У преподавателя " + e.getKey() + " осталось " + e.getValue()
                        + " нераспределённых часов нагрузки в неделю")
                .toList();
    }

    private List<SolverInput.Demand> fitIntoGroupWeekCap(List<SolverInput.Demand> demands,
                                                         List<SolverInput.GroupRef> groups,
                                                         Map<Long, Double> exactPairs,
                                                         List<String> warnings) {
        Map<Long, SolverInput.GroupRef> groupById = new HashMap<>();
        groups.forEach(g -> groupById.put(g.id(), g));
        Map<Long, List<SolverInput.Demand>> byGroup = new LinkedHashMap<>();
        demands.forEach(d -> byGroup.computeIfAbsent(d.groupId(), k -> new ArrayList<>()).add(d));
        List<SolverInput.Demand> result = new ArrayList<>();
        for (Map.Entry<Long, List<SolverInput.Demand>> entry : byGroup.entrySet()) {
            SolverInput.GroupRef group = groupById.get(entry.getKey());
            List<SolverInput.Demand> list = new ArrayList<>(entry.getValue());
            int cap = group == null ? Integer.MAX_VALUE : Math.min(group.maxWeeklyPairs(), Math.min(
                    GenerationGrid.slotCount() - group.blockedSlots().size(),
                    group.maxPairsPerDay() * GenerationGrid.days()));
            int total = list.stream().mapToInt(SolverInput.Demand::pairsPerWeek).sum();
            double exactTotal = list.stream().mapToDouble(demand -> exactPairs.getOrDefault(demand.loadId(), (double) demand.pairsPerWeek())).sum();
            int target = Math.min(cap, Math.max(list.size(), (int) Math.round(exactTotal)));
            int original = total;
            while (total != target) {
                int step = total > target ? -1 : 1;
                int best = -1;
                double bestBenefit = -Double.MAX_VALUE;
                for (int i = 0; i < list.size(); i++) {
                    SolverInput.Demand demand = list.get(i);
                    if (step < 0 && demand.pairsPerWeek() <= 1) continue;
                    double exact = exactPairs.getOrDefault(demand.loadId(), (double) demand.pairsPerWeek());
                    double benefit = step * (exact - demand.pairsPerWeek());
                    if (benefit > bestBenefit) {
                        bestBenefit = benefit;
                        best = i;
                    }
                }
                if (best < 0) break;
                SolverInput.Demand demand = list.get(best);
                list.set(best, new SolverInput.Demand(demand.loadId(), demand.groupId(), demand.disciplineId(), demand.disciplineName(),
                        demand.teacherId(), demand.pairsPerWeek() + step, demand.academicHours(), demand.preferredDays(),
                        demand.preferredPairs(), demand.maxPerDay()));
                total += step;
            }
            if (total != original) {
                log.info("Группа {}: недельный план уточнён с {} до {} пар при лимите {}",
                        group == null ? entry.getKey() : group.name(), original, total, cap);
            }
            if (target < Math.round(exactTotal)) {
                warnings.add("Группа " + (group == null ? entry.getKey() : group.name()) + " · недельный шаблон помещает "
                        + target + " пар из " + Math.round(exactTotal) + " по плану. Остаток будет проверен по учебным датам.");
            }
            result.addAll(list);
        }
        return result;
    }

    void applyDecision(GenerationSessionStore.Session session, ResolutionDecision decision) {
        if (decision == null || decision.actionCode() == null) {
            return;
        }
        MissingResourceRequest issue = session.getOpenIssues().get(decision.requestId());
        Long loadId = issue == null ? null : asLong(issue.context().get("loadId"));
        Long groupId = issue == null ? null : asLong(issue.context().get("groupId"));

        switch (decision.actionCode()) {
            case MissingResourceRequest.Actions.USE_FILE_HOURS,
                 MissingResourceRequest.Actions.USE_MANUAL_HOURS,
                 MissingResourceRequest.Actions.USE_CUSTOM_HOURS,
                 MissingResourceRequest.Actions.REDUCE_HOURS_TO_FIT -> {
                if (loadId != null) {
                    int hours = decision.intValue("hours", -1);
                    if (hours < 0 && issue != null) {
                        hours = asInt(issue.context().get("fileHours"), 0);
                    }
                    if (hours >= 0) {
                        session.getApprovedHours().put(loadId, hours);
                    }
                }
            }
            case MissingResourceRequest.Actions.SUM_DUPLICATES -> {
                if (loadId != null) {
                    session.getApprovedHours().put(loadId, decision.intValue("hours", 0));
                }
                skipAll(session, decision, issue);
            }
            case MissingResourceRequest.Actions.KEEP_FIRST_DUPLICATE -> skipAll(session, decision, issue);
            case MissingResourceRequest.Actions.ASSIGN_TEACHER -> {
                Long chosen = decision.longValue("teacherId");
                if (loadId != null && chosen != null) {
                    session.getAssignedTeachers().put(loadId, chosen);
                }
            }
            case MissingResourceRequest.Actions.SKIP_LOAD -> {
                Long target = decision.longValue("loadId");
                if (target == null) {
                    target = loadId;
                }
                if (target != null) {
                    session.getSkippedLoads().add(target);
                }
            }
            case MissingResourceRequest.Actions.INCREASE_PAIRS_PER_DAY -> {
                int pairsPerDay = decision.intValue("pairsPerDay", 0);
                if (pairsPerDay > 0) {
                    session.setMaxPairsPerDayGroup(Math.min(pairsPerDay, GenerationGrid.MAX_GROUP_PAIRS_PER_DAY));
                }
            }
            case MissingResourceRequest.Actions.RAISE_GROUP_WEEK_LIMIT -> {
                int pairsPerWeek = decision.intValue("pairsPerWeek", 0);
                if (groupId != null && pairsPerWeek > 0) {
                    session.getGroupWeekLimitOverrides().put(groupId, Math.min(pairsPerWeek, GenerationGrid.MAX_GROUP_PAIRS_PER_WEEK));
                }
            }
            case MissingResourceRequest.Actions.RELAX_SUBJECT_PER_DAY -> {
                int perDay = decision.intValue("perDay", 0);
                if (perDay > 0) {
                    session.setMaxSameSubjectPerDay(perDay);
                }
            }
            case MissingResourceRequest.Actions.KEEP_AS_IS -> {
                if (groupId != null && issue != null && issue.code() == MissingResourceRequest.Code.GRID_CAPACITY) {
                    session.getDismissedCapacityWarnings().add(groupId);
                }
            }
            default -> {
            }
        }
        if (issue != null) {
            session.getOpenIssues().remove(issue.id());
            session.getAnsweredIssueKeys().add(issue.subjectKey());
            if (issue.code() == MissingResourceRequest.Code.GRID_CAPACITY && groupId != null) {
                session.getDismissedCapacityWarnings().add(groupId);
            }
            log.info("Автосоставление {}: решение {} по вопросу {} ({})", session.getId(), decision.actionCode(),
                    issue.code(), issue.title());
        } else {
            log.warn("Автосоставление {}: пришло решение {} на неизвестный/устаревший вопрос {}", session.getId(),
                    decision.actionCode(), decision.requestId());
        }
    }

    private void skipAll(GenerationSessionStore.Session session, ResolutionDecision decision,
                         MissingResourceRequest issue) {
        Object ids = decision.payload().get("duplicateIds");
        if (ids == null && issue != null) {
            ids = issue.context().get("duplicateIds");
        }
        if (ids instanceof List<?> list) {
            list.forEach(value -> {
                Long id = asLong(value);
                if (id != null) {
                    session.getSkippedLoads().add(id);
                }
            });
        }
    }

    private SolverConfig buildConfig(GenerationSessionStore.Session session) {
        SolverConfig config = SolverConfig.defaults();
        GenerationRequestDTO.GridSettings grid = session.getRequest() == null ? null : session.getRequest().grid();
        Integer maxPairsPerDayGroup = session.getMaxPairsPerDayGroup() != null
                ? session.getMaxPairsPerDayGroup()
                : (grid == null ? null : grid.maxPairsPerDayGroup());
        return config.with(
                maxPairsPerDayGroup,
                grid == null ? null : grid.maxSameSubjectInRow(),
                session.getMaxSameSubjectPerDay() != null
                        ? session.getMaxSameSubjectPerDay()
                        : (grid == null ? null : grid.maxSameSubjectPerDay()),
                grid == null ? null : grid.restarts(),
                grid == null ? null : grid.maxWeeklyHoursPerSubjectPerGroup());
    }

    List<SolverInput.GroupRef> buildGroups(List<TeacherLoad> loads, SolverConfig config,
                                                   GenerationSessionStore.Session session) {
        Map<Long, StudyGroup> groups = new LinkedHashMap<>();
        loads.forEach(l -> groups.putIfAbsent(l.getGroup().getId(), l.getGroup()));

        List<SolverInput.GroupRef> result = new ArrayList<>();
        for (StudyGroup group : groups.values()) {
            LocalTime[] lunch = effectiveLunchWindow(group);
            Set<Integer> blocked = new HashSet<>();
            if (lunch != null) {
                for (int day = 0; day < GenerationGrid.days(); day++) {
                    for (int pair = 0; pair < GenerationGrid.pairsPerDay(); pair++) {
                        if (GenerationGrid.overlapsLunch(pair, lunch[0], lunch[1])) {
                            blocked.add(GenerationGrid.flat(day, pair));
                        }
                    }
                }
            }
            int groupDefault = group.getMaxWeeklyPairs() != null && group.getMaxWeeklyPairs() > 0
                    ? group.getMaxWeeklyPairs() : GROUP_MAX_WEEKLY_PAIRS;
            int maxWeeklyPairs = Math.min(GenerationGrid.MAX_GROUP_PAIRS_PER_WEEK,
                    session.getGroupWeekLimitOverrides().getOrDefault(group.getId(), groupDefault));
            result.add(new SolverInput.GroupRef(group.getId(), group.getName(),
                    group.getStudentCount() == null ? 0 : group.getStudentCount(),
                    config.maxPairsPerDayGroup(), maxWeeklyPairs, blocked));
        }
        return result;
    }

    private List<SolverInput.TeacherRef> buildTeachers(java.util.Collection<Teacher> teachers, SolverConfig config,
                                                       GenerationSessionStore.Session session) {
        Map<Long, Teacher> unique = new LinkedHashMap<>();
        teachers.forEach(t -> unique.putIfAbsent(t.getId(), t));

        List<SolverInput.TeacherRef> result = new ArrayList<>();
        for (Teacher teacher : unique.values()) {
            result.add(new SolverInput.TeacherRef(teacher.getId(), teacher.getFullName(), Set.of(),
                    TeacherAvailability.of(teacher)));
        }
        return result;
    }

    private List<String> teacherCapacityWarnings(List<SolverInput.TeacherRef> teachers,
                                                 List<SolverInput.Demand> demands) {
        Map<Long, Integer> pairsByTeacher = new HashMap<>();
        demands.forEach(d -> pairsByTeacher.merge(d.teacherId(), d.pairsPerWeek(), Integer::sum));
        List<String> result = new ArrayList<>();
        for (SolverInput.TeacherRef teacher : teachers) {
            TeacherAvailability availability = teacher.availability();
            if (availability.isEmpty()) continue;
            int need = pairsByTeacher.getOrDefault(teacher.id(), 0);
            int slots = availability.slotsPerWeek();
            log.info("Автосоставление: ограничения {} — {}; нужно {} пар/нед, доступно слотов {}",
                    teacher.fullName(), availability.describe(), need, slots);
            if (need > slots) {
                result.add("У преподавателя " + teacher.fullName() + " по плану " + need + " пар в неделю, а с учётом "
                        + "ограничений (" + availability.describe() + ") доступно не больше " + slots
                        + " слотов — часть пар не встанет. Ослабьте ограничения или передайте часть часов.");
            }
        }
        return result;
    }

    void occupyExisting(OccupancyIndex index, List<Schedule> existing) {
        for (Schedule schedule : existing) {
            if (schedule.getAcademicWeek() != null) {
                continue;
            }
            TeacherLoad load = schedule.getTeacherLoad();
            if (load == null) {
                continue;
            }
            int dayIdx = GenerationGrid.dayIndex(schedule.getDayOfWeek());
            if (dayIdx < 0) {
                continue;
            }
            Long groupId = load.getGroup() == null ? null : load.getGroup().getId();
            Long teacherId = load.getTeacher() == null ? null : load.getTeacher().getId();
            Long disciplineId = load.getDiscipline() == null ? null : load.getDiscipline().getId();

            for (int pairIdx : occupiedPairIndexes(schedule)) {
                int flat = GenerationGrid.flat(dayIdx, pairIdx);
                index.occupyExternal(groupId, teacherId, schedule.getClassroom(), flat);
                index.occupyExternalContent(groupId, teacherId, disciplineId, flat);
            }
        }
    }

    private List<Integer> occupiedPairIndexes(Schedule schedule) {
        int exact = GenerationGrid.pairIndex(schedule.getStartTime());
        if (exact >= 0 && GenerationGrid.end(exact).equals(schedule.getEndTime())) {
            return List.of(exact);
        }
        LocalTime start = schedule.getStartTime();
        LocalTime end = schedule.getEndTime();
        if (start == null || end == null) {
            return List.of();
        }
        List<Integer> result = new ArrayList<>();
        for (int pairIdx = 0; pairIdx < GenerationGrid.pairsPerDay(); pairIdx++) {
            if (start.isBefore(GenerationGrid.end(pairIdx)) && GenerationGrid.start(pairIdx).isBefore(end)) {
                result.add(pairIdx);
            }
        }
        return result;
    }

    private void recalculateMonthlyRecords(List<Schedule> created, Integer academicYear) {
        Map<Long, List<Schedule>> byLoad = new HashMap<>();
        try {
            scheduleRepository.findByAcademicYear(academicYear).forEach(s -> {
                if (s.getTeacherLoad() != null) {
                    byLoad.computeIfAbsent(s.getTeacherLoad().getId(), k -> new ArrayList<>()).add(s);
                }
            });
        } catch (Exception e) {
            log.warn("Не удалось перечитать расписание для помесячного учёта: {}", e.getMessage());
        }
        Set<Long> touched = new LinkedHashSet<>();
        created.forEach(s -> touched.add(s.getTeacherLoad().getId()));
        for (Long loadId : touched) {
            try {
                loadRepository.findById(loadId).ifPresent(load ->
                        monthlyRecordService.recalculateHoursForLoad(load, byLoad.getOrDefault(loadId, List.of())));
            } catch (Exception e) {
                log.warn("Не удалось пересчитать помесячный учёт для нагрузки {}: {}", loadId, e.getMessage());
            }
        }
    }

    private void notifyTeachers(List<Schedule> created, String adminName) {
        if (adminName == null) {
            return;
        }
        for (Schedule schedule : created) {
            try {
                scheduleChangeNotifier.pairCreated(schedule, adminName);
            } catch (Exception e) {
                log.warn("Не удалось отправить уведомление о новой паре: {}", e.getMessage());
            }
        }
    }

    private Map<Long, TeacherLoad> loadsByIds(List<Long> ids) {
        Map<Long, TeacherLoad> result = new HashMap<>();
        for (Long id : new LinkedHashSet<>(ids)) {
            loadRepository.findById(id).ifPresent(load -> result.put(id, load));
        }
        return result;
    }

    private List<PlannedLessonDto> toDtos(List<SolverResult.PlacedPair> placed,
                                          Map<Long, TeacherLoad> loadById,
                                          Map<Long, Teacher> teacherByLoad) {
        List<PlannedLessonDto> result = new ArrayList<>(placed.size());
        for (SolverResult.PlacedPair pair : placed) {
            TeacherLoad load = loadById.get(pair.loadId());
            Teacher teacher = teacherByLoad.get(pair.loadId());
            StudyGroup group = load == null ? null : load.getGroup();
            Discipline discipline = load == null ? null : load.getDiscipline();
            result.add(new PlannedLessonDto(
                    null,
                    pair.loadId(),
                    group == null ? null : group.getId(),
                    group == null ? "—" : group.getName(),
                    discipline == null ? null : discipline.getId(),
                    discipline == null ? "—" : discipline.getName(),
                    teacher == null ? null : teacher.getId(),
                    teacher == null ? "не назначен" : teacher.getFullName(),
                    pair.room(),
                    GenerationGrid.WORK_DAYS[pair.dayIndex()],
                    GenerationGrid.dayName(pair.dayIndex()),
                    pair.pairIndex() + 1,
                    GenerationGrid.start(pair.pairIndex()),
                    GenerationGrid.end(pair.pairIndex())));
        }
        return result;
    }

    private List<PlannedLessonDto> toDtos(List<Schedule> schedules) {
        List<PlannedLessonDto> result = new ArrayList<>(schedules.size());
        for (Schedule schedule : schedules) {
            int pairIdx = GenerationGrid.pairIndex(schedule.getStartTime());
            int dayIdx = GenerationGrid.dayIndex(schedule.getDayOfWeek());
            result.add(PlannedLessonDto.from(schedule, pairIdx + 1, GenerationGrid.dayName(dayIdx)));
        }
        return result;
    }

    private LocalTime[] effectiveLunchWindow(StudyGroup group) {
        if (group.getLunchStart() != null && group.getLunchEnd() != null) {
            return new LocalTime[]{group.getLunchStart(), group.getLunchEnd()};
        }
        try {
            return settingsService.getGlobalLunchWindow();
        } catch (Exception e) {
            return null;
        }
    }

    private int plannedHours(TeacherLoad load) {
        return load.getPlannedHours() == null ? 0 : Math.max(0, load.getPlannedHours());
    }

    private Integer manualAnnualHours(GenerationRequestDTO.ManualLoadEntry entry) {
        if (entry.academicHours() != null && entry.academicHours() >= 0) {
            return entry.academicHours();
        }
        if (entry.hoursPerWeek() != null && entry.hoursPerWeek() >= 0) {
            return entry.hoursPerWeek() * APPROX_WEEKS_PER_YEAR;
        }
        return null;
    }

    private record ResolvedHours(int annualHours, boolean overridden) {
    }

    private int resolveSemester(GenerationSessionStore.Session session) {
        Integer requested = session.getRequest() == null ? null : session.getRequest().semester();
        if (requested != null && requested == 2) return 2;
        if (requested != null) return 1;
        return AcademicYearUtil.getCurrentSemester();
    }

    private int semesterHours(TeacherLoad load, int semester) {
        Integer h = semester == 2 ? load.getSecondSemesterHours() : load.getFirstSemesterHours();
        return h == null ? 0 : Math.max(0, h);
    }

    record PeriodBasis(int hours, double weeks, boolean overridden) {
    }

    // неделя считается на весь семестр с первого дня а прошедшие пары потом засчитает автосписание
    PeriodBasis periodBasis(TeacherLoad load, int semester, int academicYear, ResolvedHours hours,
                            Map<Long, List<com.karyakina.schedule.domain.SpecialEvent>> eventsByGroup) {
        if (hours.overridden()) {
            return new PeriodBasis(hours.annualHours(), APPROX_WEEKS_PER_YEAR, true);
        }
        java.time.LocalDate start = AcademicYearUtil.semesterStart(semester, academicYear);
        java.time.LocalDate end = AcademicYearUtil.semesterEnd(semester, academicYear);
        int planHours = semesterHours(load, semester);

        List<com.karyakina.schedule.domain.SpecialEvent> events = load.getGroup() == null || eventsByGroup == null
                ? List.of() : eventsByGroup.getOrDefault(load.getGroup().getId(), List.of());
        int days = 0;
        for (java.time.LocalDate d = start; !d.isAfter(end); d = d.plusDays(1)) {
            if (!AcademicYearUtil.isWorkDay(d) || AcademicYearUtil.isVacation(d)) continue;
            final java.time.LocalDate day = d;
            if (events.stream().anyMatch(e -> !day.isBefore(e.getStartDate()) && !day.isAfter(e.getEndDate()))) continue;
            days++;
        }
        double weeks = Math.max(1.0, days / (double) GenerationGrid.days());

        return new PeriodBasis(planHours, weeks, false);
    }

    private int weeklyPairs(PeriodBasis basis, SolverConfig config) {
        if (basis.hours() <= 0) {
            return 0;
        }
        double hoursPerWeek = basis.hours() / basis.weeks();
        int pairs = (int) Math.round(hoursPerWeek / config.academicHoursPerPair());
        if (pairs <= 0) {
            return 1;
        }
        return Math.min(pairs, GenerationGrid.slotCount());
    }

    private static int nz(Integer v) {
        return v == null ? 0 : Math.max(0, v);
    }

    private String describe(TeacherLoad load) {
        return load.getDiscipline().getName() + " / " + load.getGroup().getName();
    }

    private String describe(Exception e) {
        return e.getClass().getSimpleName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
    }

    private static Long idOf(Teacher teacher) {
        return teacher == null ? null : teacher.getId();
    }

    private Long asLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private int asInt(Object value, int fallback) {
        Long parsed = asLong(value);
        return parsed == null ? fallback : parsed.intValue();
    }

    private Set<Integer> preferredDayIndexes(TeacherLoad load) {
        if (load.getPreferredDays() == null || load.getPreferredDays().isBlank()) {
            return Set.of();
        }
        Set<Integer> result = new LinkedHashSet<>();
        for (String token : load.getPreferredDays().split("[,;]")) {
            DayOfWeek day = parseDay(token);
            if (day == null) {
                continue;
            }
            int idx = GenerationGrid.dayIndex(day);
            if (idx >= 0) {
                result.add(idx);
            }
        }
        return result;
    }

    private Set<Integer> preferredPairIndexes(TeacherLoad load) {
        if (load.getPreferredTimeSlots() == null || load.getPreferredTimeSlots().isBlank()) {
            return Set.of();
        }
        Set<Integer> result = new LinkedHashSet<>();
        for (String token : load.getPreferredTimeSlots().split("[,;]")) {
            try {
                int number = Integer.parseInt(token.trim());
                if (number >= 1 && number <= GenerationGrid.pairsPerDay()) {
                    result.add(number - 1);
                }
            } catch (NumberFormatException ignored) {
            }
        }
        return result;
    }

    private DayOfWeek parseDay(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        Matcher matcher = Pattern.compile("^[А-Яа-яЁёA-Za-z]+").matcher(token.trim());
        if (!matcher.find()) {
            return null;
        }
        String word = matcher.group().toUpperCase(Locale.ROOT).replace("Ё", "Е");
        return switch (word) {
            case "ПН", "ПОНЕДЕЛЬНИК" -> DayOfWeek.MONDAY;
            case "ВТ", "ВТОРНИК" -> DayOfWeek.TUESDAY;
            case "СР", "СРЕДА" -> DayOfWeek.WEDNESDAY;
            case "ЧТ", "ЧЕТВЕРГ" -> DayOfWeek.THURSDAY;
            case "ПТ", "ПЯТНИЦА" -> DayOfWeek.FRIDAY;
            case "СБ", "СУББОТА" -> DayOfWeek.SATURDAY;
            case "ВС", "ВОСКРЕСЕНЬЕ" -> DayOfWeek.SUNDAY;
            default -> {
                try {
                    yield DayOfWeek.valueOf(word);
                } catch (IllegalArgumentException e) {
                    yield null;
                }
            }
        };
    }
}
