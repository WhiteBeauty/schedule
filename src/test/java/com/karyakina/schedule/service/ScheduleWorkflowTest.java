package com.karyakina.schedule.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.karyakina.schedule.component.DataInitializer;
import com.karyakina.schedule.domain.*;
import com.karyakina.schedule.dto.GenerationRequestDTO;
import com.karyakina.schedule.dto.MissingResourceRequest;
import com.karyakina.schedule.dto.MonthLessonDto;
import com.karyakina.schedule.repository.*;
import com.karyakina.schedule.service.generator.GenerationGrid;
import com.karyakina.schedule.util.AcademicYearUtil;
import com.zaxxer.hikari.HikariDataSource;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.apache.poi.ss.usermodel.CellType;
import org.apache.poi.ss.usermodel.DateUtil;
import org.apache.poi.ss.usermodel.PrintSetup;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import javax.sql.DataSource;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.sql.DriverManager;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@SpringBootTest(properties = {"app.auto-deduct-cron=-", "app.pace-cron=-", "app.demo-password="})
@AutoConfigureMockMvc
@EnabledIfEnvironmentVariable(named = "SCHEDULE_TEST_DB_URL", matches = "jdbc:postgresql:.+")
class ScheduleWorkflowTest {
    private static final String SCHEMA = "schedule_test_" + UUID.randomUUID().toString().replace("-", "");
    private static final String BOOTSTRAP = "first@example.test";
    private static final String JDBC = System.getenv("SCHEDULE_TEST_DB_URL");
    private static final String DB_USER = System.getenv("SCHEDULE_TEST_DB_USER");
    private static final String DB_PASSWORD = System.getenv("SCHEDULE_TEST_DB_PASSWORD");
    private static final int YEAR = LocalDate.now().getYear() + 1;
    private static final LocalDate MONDAY = LocalDate.of(YEAR, 10, 12).with(DayOfWeek.MONDAY);

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry registry) throws Exception {
        try (var c = DriverManager.getConnection(JDBC, DB_USER, DB_PASSWORD); var s = c.createStatement()) {
            s.execute("create schema " + SCHEMA);
        }
        registry.add("spring.datasource.url", () -> JDBC + (JDBC.contains("?") ? "&" : "?") + "currentSchema=" + SCHEMA);
        registry.add("spring.jpa.properties.hibernate.default_schema", () -> SCHEMA);
        registry.add("spring.datasource.username", () -> DB_USER);
        registry.add("spring.datasource.password", () -> DB_PASSWORD);
        registry.add("app.initial-admin-email", () -> BOOTSTRAP);
        registry.add("app.initial-admin-password", () -> UUID.randomUUID().toString());
    }

    @AfterAll
    static void removeTestSchema() throws Exception {
        try (var c = DriverManager.getConnection(JDBC, DB_USER, DB_PASSWORD); var s = c.createStatement()) {
            s.execute("drop schema if exists " + SCHEMA + " cascade");
        }
    }

    @Autowired AdminDeletionService deletion;
    @Autowired TeacherRepository teachers;
    @Autowired StudyGroupRepository groups;
    @Autowired DisciplineRepository subjects;
    @Autowired TeacherLoadRepository loads;
    @Autowired ScheduleRepository schedules;
    @Autowired UserRepository users;
    @Autowired ScheduleService timetable;
    @Autowired HoursRecalculationService recalculation;
    @Autowired HourAccountingService accounting;
    @Autowired TeacherAvailabilityService availability;
    @Autowired NotificationService notices;
    @Autowired LoadEditService loadEdits;
    @Autowired TeacherLoadService teacherLoads;
    @Autowired LessonInstanceService journal;
    @Autowired LessonInstanceRepository instances;
    @Autowired MonthlyRecordRepository months;
    @Autowired MonthlyRecordService monthLedger;
    @Autowired MonthScheduleService calendar;
    @Autowired OccurrenceEditService editor;
    @Autowired ScheduleDeskService desk;
    @Autowired ScheduleExportService export;
    @Autowired SpecialEventService eventService;
    @Autowired SpecialEventRepository events;
    @Autowired UnresolvedRescheduleRepository unresolved;
    @Autowired ScheduleGeneratorService generator;
    @Autowired AfterSaveService afterSave;
    @Autowired ScheduleTicketRepository tickets;
    @Autowired SickLeaveReschedulingService sick;
    @Autowired SubstitutionService subs;
    @Autowired TarificationImportService imports;
    @Autowired TarificationRepository tariffs;
    @Autowired CuratorshipRepository curators;
    @Autowired DataInitializer initializer;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired ScheduleWriteLock writeLock;
    @Autowired DataSource dataSource;
    @MockBean Clock clock;

    StudyGroup group;
    Teacher teacher;
    Discipline subject;
    TeacherLoad load;

    @BeforeEach
    void prepare() {
        when(clock.getZone()).thenReturn(ZoneOffset.UTC);
        when(clock.instant()).thenReturn(MONDAY.minusWeeks(2).atTime(18, 0).toInstant(ZoneOffset.UTC));
        deletion.wipeAllExceptAdmins();
        group = groups.save(StudyGroup.builder().name("A").studentCount(10).build());
        teacher = newTeacher("Иванов");
        subject = subjects.save(Discipline.builder().name("Математика").build());
        load = newLoad(teacher, group, subject);
    }

    Teacher newTeacher(String name) { return teachers.save(Teacher.builder().fullName(name).build()); }
    TeacherLoad newLoad(Teacher t, StudyGroup g, Discipline d) {
        return loads.save(TeacherLoad.builder().teacher(t).group(g).discipline(d).academicYear(YEAR)
                .plannedHours(36).firstSemesterHours(36).secondSemesterHours(0).readHours(0).hoursPerWeek(2).build());
    }
    void plan(TeacherLoad entry, int autumn, int spring) {
        entry.setPlannedHours(autumn + spring);
        entry.setFirstSemesterHours(autumn);
        entry.setSecondSemesterHours(spring);
        loads.save(entry);
    }
    Schedule pair(TeacherLoad l, LocalDate date, int index, String room) {
        return timetable.createSchedule(l.getId(), date.getDayOfWeek(), GenerationGrid.start(index), GenerationGrid.end(index),
                room, AcademicYearUtil.academicWeek(date, YEAR), YEAR, 1);
    }
    User account(String email, User.Role role, Teacher attached) {
        return users.save(User.builder().email(email).username(email).password(UUID.randomUUID().toString())
                .role(role).teacher(attached).build());
    }
    MockHttpSession session(User u) {
        var session = new MockHttpSession();
        var auth = new UsernamePasswordAuthenticationToken(u.getEmail(), null, List.of(new SimpleGrantedAuthority("ROLE_" + u.getRole())));
        session.setAttribute("SPRING_SECURITY_CONTEXT", new SecurityContextImpl(auth));
        return session;
    }

    @Test
    void wipePreservesEveryAdminAndBootstrapDoesNotRestoreRevokedUsers() {
        User first = users.findByEmail(BOOTSTRAP).orElseThrow();
        User second = account("linked-" + UUID.randomUUID() + "@example.test", User.Role.ADMIN, teacher);
        account("teacher@example.test", User.Role.TEACHER, newTeacher("Петров"));
        curators.save(Curatorship.builder().teacher(teacher).group(group).logs(new ArrayList<>(List.of("Запись"))).build());
        deletion.wipeAllExceptAdmins();
        initializer.run();
        var preserved = users.findById(second.getId()).orElseThrow();
        assertThat(preserved.getPassword()).isEqualTo(second.getPassword());
        assertThat(preserved.getTeacher()).isNull();
        assertThat(users.findById(first.getId()).orElseThrow().getPassword()).isEqualTo(first.getPassword());
        assertThat(users.findByEmail("teacher@example.test")).isEmpty();
        assertThat(teachers.count()).isZero();
        preserved.setRole(User.Role.TEACHER);
        users.save(preserved);
        initializer.run();
        assertThat(users.findById(preserved.getId()).orElseThrow().getRole()).isEqualTo(User.Role.TEACHER);
    }

    @Test
    @Timeout(25)
    void concurrentWipesWaitBeforeTakingDatabaseConnections() throws Exception {
        pair(load, MONDAY, 0, "1");
        var pool = dataSource.unwrap(HikariDataSource.class).getHikariPoolMXBean();
        var waiters = new ConcurrentLinkedQueue<Thread>();
        var attempts = new ArrayList<Future<Integer>>();
        int workers = 6;
        try (var executor = Executors.newCachedThreadPool()) {
            writeLock.runExclusive(() -> {
                for (int i = 0; i < workers; i++) {
                    attempts.add(executor.submit(() -> {
                        waiters.add(Thread.currentThread());
                        return deletion.wipeSchedule(YEAR, null, null).getDeletedPairs();
                    }));
                }
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (System.nanoTime() < deadline
                        && (waiters.size() < workers || !waiters.stream().allMatch(this::waitingForScheduleWrite))) {
                    LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(10));
                }
                assertThat(waiters).hasSize(workers).allMatch(this::waitingForScheduleWrite);
                assertThat(pool.getActiveConnections()).isZero();
                try {
                    assertThat(executor.submit(() -> schedules.count()).get(2, TimeUnit.SECONDS)).isEqualTo(1L);
                } catch (Exception e) {
                    throw new AssertionError("Чтение расписания заблокировано ожидающими операциями", e);
                }
                return null;
            });
            int deleted = 0;
            for (var attempt : attempts) {
                deleted += attempt.get(5, TimeUnit.SECONDS);
            }
            assertThat(deleted).isOne();
        }
        assertThat(users.findByEmail(BOOTSTRAP)).isPresent();
    }

    private boolean waitingForScheduleWrite(Thread thread) {
        return Arrays.stream(thread.getStackTrace()).anyMatch(frame ->
                frame.getClassName().equals(ScheduleWriteLock.class.getName()) && frame.getMethodName().equals("acquire"));
    }

    @Test
    void overlapAndWrongYearAreRejectedWhileTouchingIntervalsAreAllowed() {
        pair(load, MONDAY, 0, "1");
        int week = AcademicYearUtil.academicWeek(MONDAY, YEAR);
        assertThatThrownBy(() -> timetable.createSchedule(load.getId(), DayOfWeek.MONDAY, LocalTime.of(9, 0),
                LocalTime.of(10, 0), "1", week, YEAR, 1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> timetable.createSchedule(load.getId(), DayOfWeek.MONDAY, GenerationGrid.start(1),
                GenerationGrid.end(1), "1", week, YEAR + 1, 1)).hasMessageContaining("год");
        timetable.createSchedule(load.getId(), DayOfWeek.MONDAY, GenerationGrid.end(0), LocalTime.of(10, 30), "1", week, YEAR, 1);
        assertThat(schedules.count()).isEqualTo(2);
    }

    @Test
    void movingAcrossSemestersFailsInBothEditors() {
        var row = pair(load, MONDAY, 0, "1");
        LocalDate spring = LocalDate.of(YEAR + 1, 3, 15).with(DayOfWeek.MONDAY);
        assertThatThrownBy(() -> timetable.updateSchedule(row.getId(), DayOfWeek.MONDAY, row.getStartTime(), row.getEndTime(),
                "1", AcademicYearUtil.academicWeek(spring, YEAR))).hasMessageContaining("семестр");
        assertThatThrownBy(() -> editor.preview(new OccurrenceEditService.Move(row.getId(), MONDAY, spring,
                row.getStartTime(), "1", null))).hasMessageContaining("семестр");
        assertThat(schedules.findById(row.getId()).orElseThrow().getAcademicWeek()).isEqualTo(AcademicYearUtil.academicWeek(MONDAY, YEAR));
    }

    @Test
    void recurringEditPreservesConfirmedDatesAndRepeatedDeductionIsIdempotent() {
        when(clock.instant()).thenReturn(MONDAY.plusDays(2).atTime(18,0).toInstant(ZoneOffset.UTC));
        var row = timetable.createSchedule(load.getId(), DayOfWeek.MONDAY, GenerationGrid.start(0), GenerationGrid.end(0),
                "1", null, YEAR, 1);
        timetable.autoDeductHours(YEAR);
        int before = loads.findById(load.getId()).orElseThrow().getReadHours();
        assertThat(before).isPositive();
        var edited = timetable.updateSchedule(row.getId(), DayOfWeek.TUESDAY, row.getStartTime(), row.getEndTime(), "1", null);
        assertThat(edited.getId()).isNotEqualTo(row.getId());
        timetable.autoDeductHours(YEAR);
        assertThat(loads.findById(load.getId()).orElseThrow().getReadHours()).isEqualTo(before);
        assertThat(instances.findByScheduleIdAndLessonDate(edited.getId(), MONDAY.plusDays(1))).isEmpty();
        assertThat(months.findByTeacherLoadId(load.getId()).stream().mapToInt(MonthlyRecord::getConductedHoursOrZero).sum()).isEqualTo(before);
    }

    @Test
    void wipingSpringPreservesAutumnJournalAndKeepsTheAutumnPartOfLegacyRows() throws Exception {
        when(clock.instant()).thenReturn(MONDAY.atTime(18, 0).toInstant(ZoneOffset.UTC));
        plan(load, 8, 8);
        var autumn = pair(load, MONDAY, 0, "1");
        journal.generateInstancesForDate(MONDAY, YEAR);
        var credited = instances.findByScheduleIdAndLessonDate(autumn.getId(), MONDAY).orElseThrow();
        journal.confirmInstance(credited.getId(), "test");
        var legacy = schedules.save(autumn.toBuilder().id(null).semester(null).academicWeek(null)
                .dayOfWeek(DayOfWeek.TUESDAY).build());
        LocalDate april = LocalDate.of(YEAR + 1, 4, 5).with(DayOfWeek.MONDAY);
        var spring = timetable.createSchedule(load.getId(), april.getDayOfWeek(), GenerationGrid.start(0), GenerationGrid.end(0),
                "1", AcademicYearUtil.academicWeek(april, YEAR), YEAR, 2);
        journal.generateInstancesForDate(april.plusDays(1), YEAR);
        assertThat(instances.findByScheduleIdAndLessonDate(legacy.getId(), april.plusDays(1))).isPresent();
        var autumnWait = unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).semester(1).teacherLoadId(load.getId()).hours(2).build());
        var ambiguous = unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).teacherLoadId(load.getId()).hours(2).build());
        unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).semester(2).teacherLoadId(load.getId()).hours(2).build());
        var admin = session(users.findByEmail(BOOTSTRAP).orElseThrow());

        mvc.perform(post("/api/schedule/wipe").session(admin).param("academicYear", String.valueOf(YEAR)).param("semester", "3"))
                .andExpect(status().isBadRequest());
        assertThat(schedules.findById(spring.getId())).isPresent();
        mvc.perform(post("/api/schedule/wipe").session(admin).param("academicYear", String.valueOf(YEAR)).param("semester", "2"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.deletedPairs").value(2));

        assertThat(schedules.findById(spring.getId())).isEmpty();
        assertThat(schedules.findById(legacy.getId()).orElseThrow().getSemester()).isOne();
        assertThat(instances.findByScheduleIdAndLessonDate(legacy.getId(), april.plusDays(1))).isEmpty();
        assertThat(instances.findById(credited.getId()).orElseThrow().getStatus()).isEqualTo(LessonInstance.Status.CONFIRMED);
        assertThat(loads.findById(load.getId()).orElseThrow().getReadHours()).isEqualTo(2);
        assertThat(unresolved.findByAcademicYearOrderByOriginalDateAsc(YEAR)).extracting(UnresolvedReschedule::getId)
                .containsExactlyInAnyOrder(autumnWait.getId(), ambiguous.getId());
        assertThat(users.findByEmail(BOOTSTRAP)).isPresent();
    }

    @Test
    void autumnHoursAreCreditedToAutumnEvenWhenTheFirstRecalculationRunsInSpring() {
        var row = pair(load, MONDAY, 0, "1");
        when(clock.instant()).thenReturn(LocalDate.of(YEAR + 1, 1, 15).atTime(18, 0).toInstant(ZoneOffset.UTC));
        timetable.autoDeductHours(YEAR);
        timetable.autoDeductHours(YEAR);
        var dated = instances.findByScheduleIdAndLessonDate(row.getId(), MONDAY).orElseThrow();
        assertThat(LessonInstanceService.isCredited(dated)).isTrue();
        assertThat(instances.findByAcademicYear(YEAR)).hasSize(1);
        assertThat(months.findByTeacherLoadId(load.getId()).stream().filter(m -> m.getConductedHoursOrZero() > 0)
                .map(MonthlyRecord::getMonth)).containsExactly(MONDAY.getMonthValue());
    }

    @Test
    void publishingSpringBeforeItStartsLeavesActualHoursAtZero() throws Exception {
        when(clock.instant()).thenReturn(MONDAY.atTime(12, 0).toInstant(ZoneOffset.UTC));
        plan(load, 2, 4);
        var autumn = pair(load, MONDAY, 0, "1");
        LocalDate february = LocalDate.of(YEAR + 1, 2, 8).with(DayOfWeek.MONDAY);
        var spring = timetable.createSchedule(load.getId(), february.getDayOfWeek(), GenerationGrid.start(0), GenerationGrid.end(0),
                "1", AcademicYearUtil.academicWeek(february, YEAR), YEAR, 2);
        var oldEntry = months.save(MonthlyRecord.builder().month(2).year(YEAR).teacherLoad(load).hours(2).conductedHours(2).build());
        var admin = session(users.findByEmail(BOOTSTRAP).orElseThrow());

        var job = afterSave.submit("Сохранение второго семестра", "spring-test", YEAR, List.of(2), Set.of(load.getId()));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while ((job.getStatus() == AfterSaveService.Status.QUEUED || job.getStatus() == AfterSaveService.Status.RUNNING)
                && System.nanoTime() < deadline) {
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(15));
        }
        assertThat(job.getStatus()).isEqualTo(AfterSaveService.Status.DONE);
        assertThat(afterSave.latest().orElseThrow().get("notes").toString()).contains("Начало 2 семестра");
        assertThat(instances.findByScheduleIdAndLessonDate(autumn.getId(), MONDAY)).isEmpty();
        assertThat(loads.findById(load.getId()).orElseThrow().getReadHours()).isZero();

        journal.generateInstancesForDate(february, YEAR);
        var instance = instances.findByScheduleIdAndLessonDate(spring.getId(), february).orElseThrow();
        assertThat(journal.confirmInstance(instance.getId(), "test").getStatus()).isEqualTo(LessonInstance.Status.PLANNED);
        assertThat(accounting.getSummary(YEAR, 2, teacher.getId())).singleElement().satisfies(row -> {
            assertThat(row.getConductedHours()).isZero();
            assertThat(row.getRemainingHours()).isEqualTo(4);
        });
        assertThat(accounting.getMonthlySummary(YEAR, teacher.getId(), 2)).singleElement().satisfies(row -> {
            assertThat(row.getConductedHours()).isZero();
            assertThat(row.getRemainingHours()).isPositive();
        });
        mvc.perform(post("/api/monthly/{id}/adjust", oldEntry.getId()).session(admin)
                        .contentType("application/json").content("{\"adjustedHours\":3}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("Часы можно зачесть после начала учебного периода."));
    }

    @Test
    void scheduledSpringCreditLeavesAutumnJournalUntouched() {
        plan(load, 2, 2);
        var autumn = pair(load, MONDAY, 0, "1");
        LocalDate spring = LocalDate.of(YEAR + 1, 3, 15).with(DayOfWeek.MONDAY);
        timetable.createSchedule(load.getId(), spring.getDayOfWeek(), GenerationGrid.start(0), GenerationGrid.end(0),
                "1", AcademicYearUtil.academicWeek(spring, YEAR), YEAR, 2);
        when(clock.instant()).thenReturn(spring.atTime(12, 0).toInstant(ZoneOffset.UTC));
        timetable.autoDeductHours(YEAR, 2);
        assertThat(instances.findByScheduleIdAndLessonDate(autumn.getId(), MONDAY)).isEmpty();
        var updated = loads.findById(load.getId()).orElseThrow();
        assertThat(updated.getReadHours()).isEqualTo(2);
        assertThat(accounting.conductedInSemester(updated, 1, spring)).isZero();
        assertThat(accounting.conductedInSemester(updated, 2, spring)).isEqualTo(2);
    }

    @Test
    void manualEditingRejectsAFifthLessonAndWarnsAboutAWindow() {
        pair(load, MONDAY, 0, "1");
        var second = pair(load, MONDAY, 1, "1");
        pair(load, MONDAY, 2, "1");
        pair(load, MONDAY, 3, "1");
        assertThatThrownBy(() -> pair(load, MONDAY, 4, "1")).hasMessageContaining("четырёх");
        LocalDate nextDay = MONDAY.plusDays(1);
        var next = pair(load, nextDay, 0, "1");
        assertThatThrownBy(() -> editor.preview(new OccurrenceEditService.Move(next.getId(), nextDay, MONDAY,
                GenerationGrid.start(4), "1", null))).hasMessageContaining("четырёх");
        var preview = editor.preview(new OccurrenceEditService.Move(second.getId(), MONDAY, nextDay,
                second.getStartTime(), "1", null));
        assertThat(preview.groupGaps()).containsExactly(new OccurrenceEditService.GroupGap(group.getName(), MONDAY, 0, 1));
        editor.publish(new OccurrenceEditService.Move(second.getId(), MONDAY, nextDay, second.getStartTime(), "1", null),
                preview.version(), "test");
        assertThat(calendar.getRange(nextDay, nextDay, YEAR, null, group.getId(), false).lessons()).hasSize(2);
    }

    @Test
    void publishingAWeeklyScheduleKeepsTheDayLimitWithAnExistingDatedLesson() {
        var dated = pair(load, MONDAY, 4, "1");
        for (int pair = 0; pair < 4; pair++) {
            Teacher instructor = newTeacher("Ведёт пару " + pair);
            instructor.setDaysOff("2,3,4,5");
            var unavailable = new ArrayList<>(List.of("1", "2", "3", "4", "5"));
            unavailable.remove(String.valueOf(pair + 1));
            instructor.setForbiddenPairs(String.join(",", unavailable));
            teachers.save(instructor);
            var discipline = subjects.save(Discipline.builder().name("Предмет " + pair).build());
            newLoad(instructor, group, discipline);
        }

        var request = new GenerationRequestDTO(YEAR, null, List.of(group.getId()), List.of(), null, false, 1);
        var draft = generator.generateDraft(request, "test");
        assertThat(draft.successSchedule()).filteredOn(lesson -> lesson.dayOfWeek() == DayOfWeek.MONDAY).hasSize(4);
        var result = generator.commit(draft.sessionId(), "test", generator.comparison(draft.sessionId()).version());
        assertThat(result.persisted()).isTrue();
        assertThat(calendar.getRange(MONDAY, MONDAY, YEAR, null, group.getId(), true).lessons())
                .hasSize(4).anySatisfy(lesson -> assertThat(lesson.scheduleId()).isEqualTo(dated.getId()));
        assertThat(unresolved.findByAcademicYearOrderByOriginalDateAsc(YEAR)).singleElement()
                .satisfies(item -> assertThat(item.getReason()).contains("четырёх пар"));
    }

    @Test
    void oldFifthLessonIsRescheduledWithoutAWindowWithinItsSemester() {
        plan(load, 10, 0);
        Schedule first = pair(load, MONDAY, 0, "1");
        for (int pair = 1; pair < 5; pair++) {
            schedules.save(first.toBuilder().id(null).startTime(GenerationGrid.start(pair)).endTime(GenerationGrid.end(pair)).build());
        }
        when(clock.instant()).thenReturn(MONDAY.atTime(7, 0).toInstant(ZoneOffset.UTC));

        var result = recalculation.recalculate(YEAR, 1, null, false);
        assertThat(result.uncoveredLoadIds()).isEmpty();
        assertThat(calendar.getRange(MONDAY, MONDAY, YEAR, null, group.getId(), true).lessons()).hasSize(4);
        assertThat(calendar.getRange(MONDAY.plusDays(1), MONDAY.plusDays(4), YEAR, null, group.getId(), true).lessons())
                .singleElement().satisfies(lesson -> assertThat(AcademicYearUtil.semesterOfDate(lesson.date())).isOne());
    }

    @Test
    void balancesFourAndOneInTheSameWeekWithoutChangingHoursOrTheManualLesson() {
        LocalDate end = AcademicYearUtil.semesterEnd(1, YEAR);
        LocalDate start = end.with(DayOfWeek.MONDAY);
        LocalDate next = start.plusDays(1);
        when(clock.instant()).thenReturn(start.atTime(7, 0).toInstant(ZoneOffset.UTC));
        plan(load, 8, 0);
        for (int pairIdx = 0; pairIdx < 4; pairIdx++) {
            var generated = pair(load, start, pairIdx, "1");
            generated.setRescheduledReason(HoursRecalculationService.ADDED_REASON);
            schedules.save(generated);
        }
        var anchorLoad = newLoad(newTeacher("Второй преподаватель"), group, subject);
        plan(anchorLoad, 2, 0);
        var anchor = pair(anchorLoad, next, 0, "1");

        var preview = recalculation.recalculate(YEAR, 1, null, true);
        assertThat(preview.moved()).isOne();
        assertThat(calendar.getRange(start, start, YEAR, null, group.getId(), false).lessons()).hasSize(4);
        assertThat(calendar.getRange(next, next, YEAR, null, group.getId(), false).lessons()).hasSize(1);

        var result = recalculation.recalculate(YEAR, 1, null, false);
        assertThat(result.moved()).isOne();
        assertThat(result.added()).isEmpty();
        assertThat(result.cancelled()).isEmpty();
        var lessons = calendar.getRange(start, end, YEAR, null, group.getId(), false).lessons();
        assertThat(lessons).hasSize(5);
        assertThat(lessons.stream().collect(java.util.stream.Collectors.groupingBy(MonthLessonDto::date))).satisfies(days -> {
            assertThat(days.get(start)).hasSize(3);
            assertThat(days.get(next)).hasSize(2).anyMatch(lesson -> anchor.getId().equals(lesson.scheduleId()));
        });
        assertThat(lessons.stream().mapToInt(MonthLessonDto::durationHours).sum()).isEqualTo(10);
        assertThat(notices.findForTeacher(teacher.getId())).anySatisfy(notice ->
                assertThat(notice.getMessage()).contains("Причина — Выравнивание нагрузки группы в семестре"));
        assertThat(recalculation.recalculate(YEAR, 1, null, false).moved()).isZero();
    }

    @Test
    void thinningRecurringLessonsLeavesClassesAcrossTheSemesterAtTheExactPlan() {
        LocalDate start = AcademicYearUtil.semesterStart(1, YEAR);
        LocalDate end = AcademicYearUtil.semesterEnd(1, YEAR);
        when(clock.instant()).thenReturn(start.atTime(7, 0).toInstant(ZoneOffset.UTC));
        plan(load, 20, 0);
        for (int pairIdx = 0; pairIdx < 2; pairIdx++) {
            timetable.createSchedule(load.getId(), DayOfWeek.MONDAY, GenerationGrid.start(pairIdx), GenerationGrid.end(pairIdx),
                    "1", null, YEAR, 1);
        }

        var result = recalculation.recalculate(YEAR, 1, null, false);
        var lessons = calendar.getRange(start, end, YEAR, null, group.getId(), false).lessons();
        assertThat(result.uncoveredLoadIds()).isEmpty();
        assertThat(lessons).hasSize(10);
        assertThat(lessons.stream().map(lesson -> lesson.date().getMonthValue()).distinct())
                .containsExactly(9, 10, 11, 12);
        assertThat(lessons.stream().mapToInt(MonthLessonDto::durationHours).sum()).isEqualTo(20);
        assertThat(lessons.stream().collect(java.util.stream.Collectors.groupingBy(MonthLessonDto::date)).values())
                .allSatisfy(day -> assertThat(day.size()).isBetween(2, 4));
        assertThat(loads.findById(load.getId()).orElseThrow().getReadHours()).isZero();
    }

    @Test
    void movesAlreadyPlannedPairsFromOneBusyWeekAcrossTheSemester() {
        LocalDate start = AcademicYearUtil.semesterStart(1, YEAR);
        LocalDate end = AcademicYearUtil.semesterEnd(1, YEAR);
        LocalDate firstMonday = start.with(java.time.temporal.TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        when(clock.instant()).thenReturn(start.atTime(7, 0).toInstant(ZoneOffset.UTC));
        plan(load, 16, 0);
        for (int day = 0; day < 4; day++) {
            for (int pairIdx = 0; pairIdx < 2; pairIdx++) {
                var generated = pair(load, firstMonday.plusDays(day), pairIdx, "1");
                generated.setRescheduledReason(HoursRecalculationService.ADDED_REASON);
                schedules.save(generated);
            }
        }

        var result = recalculation.recalculate(YEAR, 1, null, false);
        var lessons = calendar.getRange(start, end, YEAR, null, group.getId(), false).lessons();
        assertThat(result.added()).isEmpty();
        assertThat(result.cancelled()).isEmpty();
        assertThat(result.moved()).isPositive();
        assertThat(lessons).hasSize(8).anyMatch(lesson -> lesson.date().isAfter(end.minusWeeks(5)));
        assertThat(lessons.stream().map(lesson -> AcademicYearUtil.academicWeek(lesson.date(), YEAR)).distinct().count()).isEqualTo(4);
        assertThat(lessons.stream().collect(java.util.stream.Collectors.groupingBy(MonthLessonDto::date)).values())
                .allSatisfy(day -> assertThat(day).hasSize(2));
        assertThat(lessons.stream().mapToInt(MonthLessonDto::durationHours).sum()).isEqualTo(16);
    }

    @Test
    void placingAWaitingLoadUsesTheSemesterAndGroupsLessonsIntoTeachingDays() {
        LocalDate start = AcademicYearUtil.semesterStart(1, YEAR);
        LocalDate end = AcademicYearUtil.semesterEnd(1, YEAR);
        when(clock.instant()).thenReturn(start.atTime(7, 0).toInstant(ZoneOffset.UTC));
        plan(load, 24, 0);
        unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).semester(1).teacherLoadId(load.getId())
                .hours(24).reason("Автосоставление").build());

        var result = recalculation.recalculate(YEAR, 1, null, false);
        var lessons = calendar.getRange(start, end, YEAR, null, group.getId(), false).lessons();
        assertThat(result.uncoveredLoadIds()).isEmpty();
        assertThat(lessons).hasSize(12).anyMatch(lesson -> lesson.date().isBefore(start.plusWeeks(4)))
                .anyMatch(lesson -> lesson.date().isAfter(end.minusWeeks(4)));
        assertThat(lessons.stream().mapToInt(MonthLessonDto::durationHours).sum()).isEqualTo(24);
        assertThat(lessons.stream().collect(java.util.stream.Collectors.groupingBy(MonthLessonDto::date)).values())
                .allSatisfy(day -> assertThat(day.size()).isBetween(2, 4));
        assertThat(unresolved.findByAcademicYearOrderByOriginalDateAsc(YEAR)).isEmpty();
    }

    @Test
    void aFlexibleLessonCanBeMovedToPlaceARestrictedWaitingTeacherWithoutAWindow() {
        when(clock.instant()).thenReturn(MONDAY.atTime(7, 0).toInstant(ZoneOffset.UTC));
        plan(load, 2, 0);
        var flexible = pair(load, MONDAY, 0, "1");
        flexible.setRescheduledReason(HoursRecalculationService.ADDED_REASON);
        schedules.save(flexible);

        var restricted = newTeacher("Ведёт только первую пару");
        restricted.setForbiddenPairs("2,3,4,5");
        restricted.setDaysOff("2,3,4,5");
        teachers.save(restricted);
        var waiting = newLoad(restricted, group, subject);
        plan(waiting, 2, 0);
        for (LocalDate day = MONDAY.plusWeeks(1); !day.isAfter(AcademicYearUtil.semesterEnd(1, YEAR)); day = day.plusWeeks(1)) {
            events.save(SpecialEvent.builder().academicYear(YEAR).group(group).type(SpecialEvent.Type.EXAM)
                    .startDate(day).endDate(day).build());
        }
        unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).semester(1)
                .teacherLoadId(waiting.getId()).hours(2).reason("Автосоставление").build());

        var preview = recalculation.recalculate(YEAR, 1, Set.of(waiting.getId()), true);
        assertThat(preview.remainingHours()).isZero();
        assertThat(preview.moved()).isOne();
        assertThat(instances.findByScheduleIdAndLessonDate(flexible.getId(), MONDAY)).isEmpty();

        var applied = recalculation.recalculate(YEAR, 1, Set.of(waiting.getId()), false);
        assertThat(applied.remainingHours()).isZero();
        assertThat(applied.moved()).isOne();
        assertThat(calendar.getRange(MONDAY, MONDAY, YEAR, null, group.getId(), false).lessons())
                .extracting(MonthLessonDto::pairNumber, MonthLessonDto::actualTeacherId)
                .containsExactly(org.assertj.core.api.Assertions.tuple(1, restricted.getId()), org.assertj.core.api.Assertions.tuple(2, teacher.getId()));
        assertThat(unresolved.findByAcademicYearOrderByOriginalDateAsc(YEAR)).isEmpty();
    }

    @Test
    void closesAnAutomaticWindowByShiftingToTheOtherSideOfTheDay() {
        when(clock.instant()).thenReturn(MONDAY.atTime(7, 0).toInstant(ZoneOffset.UTC));
        plan(load, 2, 0);
        teacher.setForbiddenPairs("2,3,5");
        teachers.save(teacher);
        var early = pair(load, MONDAY, 0, "1");
        early.setRescheduledReason(HoursRecalculationService.ADDED_REASON);
        schedules.save(early);

        var restricted = newTeacher("Ведёт третью пару");
        restricted.setForbiddenPairs("1,2,4,5");
        teachers.save(restricted);
        var fixed = newLoad(restricted, group, subject);
        plan(fixed, 2, 0);
        pair(fixed, MONDAY, 2, "1");

        var applied = recalculation.recalculate(YEAR, 1, null, false);
        assertThat(applied.unresolved()).noneMatch(warning -> warning.startsWith("Окно у группы"));
        assertThat(calendar.getRange(MONDAY, MONDAY, YEAR, null, group.getId(), false).lessons())
                .extracting(MonthLessonDto::pairNumber).containsExactly(3, 4);
    }

    @Test
    void rebuildsAWholeDayWhenTwoCoordinatedMovesAreNeededToCloseAWindow() {
        LocalDate day = AcademicYearUtil.semesterEnd(1, YEAR);
        when(clock.instant()).thenReturn(day.atTime(7, 0).toInstant(ZoneOffset.UTC));
        plan(load, 2, 0);
        teacher.setForbiddenPairs("3,4,5");
        teachers.save(teacher);
        var first = pair(load, day, 0, "1");
        first.setRescheduledReason(HoursRecalculationService.ADDED_REASON);
        schedules.save(first);

        var secondTeacher = newTeacher("Ведёт вторую или третью пару");
        secondTeacher.setForbiddenPairs("1,4,5");
        teachers.save(secondTeacher);
        var secondLoad = newLoad(secondTeacher, group, subject);
        plan(secondLoad, 2, 0);
        var second = pair(secondLoad, day, 1, "1");
        second.setRescheduledReason(HoursRecalculationService.ADDED_REASON);
        schedules.save(second);

        var fixed = newLoad(newTeacher("Ведёт закреплённую пару"), group, subject);
        plan(fixed, 2, 0);
        var anchor = pair(fixed, day, 3, "1");

        var preview = recalculation.recalculate(YEAR, 1, null, true);
        assertThat(preview.moved()).isEqualTo(2);
        assertThat(calendar.getRange(day, day, YEAR, null, group.getId(), false).lessons())
                .extracting(MonthLessonDto::pairNumber).containsExactly(1, 2, 4);

        var applied = recalculation.recalculate(YEAR, 1, null, false);
        assertThat(applied.moved()).isEqualTo(2);
        assertThat(applied.added()).isEmpty();
        assertThat(applied.cancelled()).isEmpty();
        var lessons = calendar.getRange(day, day, YEAR, null, group.getId(), false).lessons();
        assertThat(lessons).extracting(MonthLessonDto::pairNumber).containsExactly(2, 3, 4);
        assertThat(lessons.getLast().scheduleId()).isEqualTo(anchor.getId());
    }

    @Test
    void splitsFourAutomaticLessonsAcrossTwoDaysWhenTheWeekHasRoom() {
        LocalDate end = AcademicYearUtil.semesterEnd(1, YEAR);
        LocalDate monday = end.with(DayOfWeek.MONDAY);
        when(clock.instant()).thenReturn(monday.atTime(7, 0).toInstant(ZoneOffset.UTC));
        plan(load, 8, 0);
        for (int pairIdx = 0; pairIdx < 4; pairIdx++) {
            var generated = pair(load, monday, pairIdx, "1");
            generated.setRescheduledReason(HoursRecalculationService.ADDED_REASON);
            schedules.save(generated);
        }

        var result = recalculation.recalculate(YEAR, 1, null, false);
        assertThat(result.moved()).isEqualTo(2);
        var lessons = calendar.getRange(monday, end, YEAR, null, group.getId(), false).lessons();
        assertThat(lessons).hasSize(4);
        assertThat(lessons.stream().collect(java.util.stream.Collectors.groupingBy(MonthLessonDto::date)).values())
                .hasSize(2).allSatisfy(day -> assertThat(day).hasSize(2));
    }

    @Test
    void automaticWeeklyLimitUsesSpareCapacityWhileExplicitEighteenStaysInForce() {
        LocalDate end = AcademicYearUtil.semesterEnd(1, YEAR);
        LocalDate monday = end.with(DayOfWeek.MONDAY).minusWeeks(1);
        when(clock.instant()).thenReturn(monday.atTime(7, 0).toInstant(ZoneOffset.UTC));
        group.setMaxWeeklyPairs(18);
        groups.save(group);
        plan(load, 36, 0);
        for (int day = 0; day < 5; day++) {
            for (int pairIdx = 0; pairIdx < (day == 4 ? 2 : 4); pairIdx++) {
                pair(load, monday.plusDays(day), pairIdx, "1");
            }
        }
        events.save(SpecialEvent.builder().academicYear(YEAR).group(group).type(SpecialEvent.Type.EXAM)
                .startDate(monday.plusWeeks(1)).endDate(end).build());
        var waiting = newLoad(newTeacher("Ожидает свободной пары"), group, subject);
        plan(waiting, 2, 0);
        unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).semester(1)
                .teacherLoadId(waiting.getId()).hours(2).reason("Автосоставление").build());

        assertThat(recalculation.recalculate(YEAR, 1, Set.of(waiting.getId()), false).remainingHours()).isEqualTo(2);
        group.setMaxWeeklyPairs(null);
        groups.save(group);
        assertThat(recalculation.recalculate(YEAR, 1, Set.of(waiting.getId()), false).remainingHours()).isZero();
        assertThat(calendar.getRange(monday, monday.plusDays(4), YEAR, null, group.getId(), false).lessons()).hasSize(19);
        assertThat(calendar.getRange(monday.plusDays(4), monday.plusDays(4), YEAR, null, group.getId(), false).lessons()).hasSize(3);
    }

    @Test
    void liveRecalculationReportsAnUnavoidableWindow() {
        LocalDate end = AcademicYearUtil.semesterEnd(1, YEAR);
        while (!AcademicYearUtil.isWorkDay(end) || AcademicYearUtil.isVacation(end)) end = end.minusDays(1);
        when(clock.instant()).thenReturn(end.atTime(7, 0).toInstant(ZoneOffset.UTC));
        plan(load, 2, 0);
        pair(load, end, 0, "1");
        Teacher restricted = newTeacher("Доступна третья пара");
        restricted.setForbiddenPairs("1,2,4,5");
        teachers.save(restricted);
        var waiting = newLoad(restricted, group, subject);
        plan(waiting, 2, 0);
        unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).semester(1)
                .teacherLoadId(waiting.getId()).hours(2).reason("Автосоставление").build());

        var result = recalculation.recalculate(YEAR, 1, Set.of(waiting.getId()), false);
        assertThat(result.uncoveredLoadIds()).isEmpty();
        assertThat(result.unresolved()).anySatisfy(message -> assertThat(message).contains("Окно у группы"));
        assertThat(schedules.findByTeacherLoadId(waiting.getId())).singleElement()
                .satisfies(row -> assertThat(row.getSemester()).isOne());
        assertThat(unresolved.findByAcademicYearOrderByOriginalDateAsc(YEAR)).isEmpty();
    }

    @Test
    void liveRecalculationPrefersANearbyDayWithoutAWindow() {
        when(clock.instant()).thenReturn(MONDAY.atTime(7, 0).toInstant(ZoneOffset.UTC));
        plan(load, 2, 0);
        pair(load, MONDAY, 0, "1");
        Teacher restricted = newTeacher("Доступна третья пара");
        restricted.setForbiddenPairs("1,2,4,5");
        teachers.save(restricted);
        var waiting = newLoad(restricted, group, subject);
        plan(waiting, 2, 0);
        unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).semester(1)
                .teacherLoadId(waiting.getId()).hours(2).reason("Автосоставление").build());

        var result = recalculation.recalculate(YEAR, 1, Set.of(waiting.getId()), false);
        assertThat(result.uncoveredLoadIds()).isEmpty();
        assertThat(calendar.getRange(MONDAY, MONDAY.plusDays(2), YEAR, restricted.getId(), null, false).lessons())
                .extracting(MonthLessonDto::date).containsExactly(MONDAY.plusDays(1));
    }

    @Test
    void completingHoursFreesCapacityAndSchedulesAWaitingLoadWithoutCrossingSemesters() {
        LocalDate end = AcademicYearUtil.semesterEnd(1, YEAR);
        while (!AcademicYearUtil.isWorkDay(end) || AcademicYearUtil.isVacation(end)) end = end.minusDays(1);
        when(clock.instant()).thenReturn(end.atTime(7, 0).toInstant(ZoneOffset.UTC));
        group.setMaxWeeklyPairs(1);
        groups.save(group);
        plan(load, 2, 0);
        var past = pair(load, end.minusWeeks(1), 0, "1");
        var extra = pair(load, end, 0, "1");
        var waiting = newLoad(newTeacher("Ожидающий"), group, subject);
        plan(waiting, 2, 0);
        var spring = newLoad(newTeacher("Весенний"), group, subject);
        plan(spring, 0, 2);
        var springItem = unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).semester(2)
                .teacherLoadId(spring.getId()).hours(2).reason("Автосоставление").build());

        var firstPass = recalculation.recalculate(YEAR, 1, Set.of(waiting.getId()), false);
        assertThat(firstPass.uncoveredLoadIds()).contains(waiting.getId());
        assertThat(schedules.findByTeacherLoadId(waiting.getId())).isEmpty();
        var preview = recalculation.recalculate(YEAR, 1, Set.of(load.getId()), true);
        assertThat(preview.cancelled()).extracting(HoursRecalculationService.Change::loadId).containsExactly(load.getId());
        assertThat(preview.added()).extracting(HoursRecalculationService.Change::loadId).containsExactly(waiting.getId());
        assertThat(instances.findByScheduleIdAndLessonDate(extra.getId(), end)).isEmpty();
        assertThat(schedules.findByTeacherLoadId(waiting.getId())).isEmpty();

        timetable.autoDeductHours(YEAR);
        assertThat(loads.findById(load.getId()).orElseThrow().getReadHours()).isEqualTo(2);
        assertThat(instances.findByScheduleIdAndLessonDate(extra.getId(), end).orElseThrow().getStatus())
                .isEqualTo(LessonInstance.Status.CANCELLED);
        assertThat(calendar.getRange(end, end, YEAR, null, group.getId(), true).lessons())
                .singleElement().satisfies(l -> assertThat(l.actualTeacherName()).isEqualTo("Ожидающий"));
        assertThat(calendar.getRange(end.minusWeeks(1), end.minusWeeks(1), YEAR, teacher.getId(), null, true).lessons())
                .singleElement().satisfies(l -> {
                    assertThat(l.scheduleId()).isEqualTo(past.getId());
                    assertThat(l.status()).isEqualTo("CONFIRMED");
                });
        assertThat(notices.findForTeacher(teacher.getId())).anySatisfy(n ->
                assertThat(n.getMessage()).contains("Причина", "Все часы по этой нагрузке за семестр уже зачтены"));
        assertThat(schedules.findByTeacherLoadId(waiting.getId())).singleElement()
                .satisfies(row -> assertThat(row.getSemester()).isOne());
        assertThat(schedules.findByTeacherLoadId(spring.getId())).isEmpty();
        assertThat(unresolved.findByAcademicYearOrderByOriginalDateAsc(YEAR)).extracting(UnresolvedReschedule::getId)
                .containsExactly(springItem.getId());
        var noticeCount = notices.findForTeacher(waiting.getTeacher().getId()).size();
        assertThat(notices.findForTeacher(waiting.getTeacher().getId())).anySatisfy(n -> assertThat(n.getMessage()).contains("Причина", "плана семестра"));
        timetable.autoDeductHours(YEAR);
        assertThat(recalculation.recalculate(YEAR, 1, Set.of(load.getId()), false).added()).isEmpty();
        assertThat(schedules.findByTeacherLoadId(waiting.getId())).hasSize(1);
        assertThat(notices.findForTeacher(waiting.getTeacher().getId())).hasSize(noticeCount);
    }

    @Test
    void automaticCreditStopsAtSemesterPlanAndGivesTheReleasedTimeToTheQueue() {
        when(clock.instant()).thenReturn(MONDAY.atTime(12, 0).toInstant(ZoneOffset.UTC));
        plan(load, 160, 20);
        teacherLoads.updateReadHours(load.getId(), 158, "test");
        var lastAllowed = pair(load, MONDAY, 0, "1");
        var extraToday = pair(load, MONDAY, 1, "1");
        var extraNextWeek = pair(load, MONDAY.plusWeeks(1), 0, "1");

        var waiting = newLoad(newTeacher("Ожидающий"), group, subject);
        plan(waiting, 2, 0);
        unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).semester(1)
                .teacherLoadId(waiting.getId()).hours(2).reason("Автосоставление").build());

        timetable.autoDeductHours(YEAR);
        timetable.autoDeductHours(YEAR);

        var updated = loads.findById(load.getId()).orElseThrow();
        assertThat(updated.getReadHours()).isEqualTo(160);
        assertThat(accounting.conductedInSemester(updated, 1, MONDAY)).isEqualTo(160);
        assertThat(accounting.conductedInSemester(updated, 2, MONDAY)).isZero();
        assertThat(instances.findByScheduleIdAndLessonDate(lastAllowed.getId(), MONDAY).orElseThrow().getStatus())
                .isEqualTo(LessonInstance.Status.CONFIRMED);
        assertThat(instances.findByScheduleIdAndLessonDate(extraToday.getId(), MONDAY).orElseThrow().getNote())
                .contains("Часы по учебному плану уже зачтены");
        assertThat(calendar.getRange(MONDAY, MONDAY.plusWeeks(1), YEAR, null, group.getId(), true).lessons())
                .noneMatch(lesson -> Set.of(extraToday.getId(), extraNextWeek.getId()).contains(lesson.scheduleId()))
                .anySatisfy(lesson -> assertThat(lesson.actualTeacherId()).isEqualTo(waiting.getTeacher().getId()));
        assertThat(unresolved.findByAcademicYearOrderByOriginalDateAsc(YEAR)).isEmpty();
    }

    @Test
    void monthlyAndYearlyManualCorrectionsRejectAnIncreaseOverThePlan() throws Exception {
        when(clock.instant()).thenReturn(MONDAY.atTime(10, 0).toInstant(ZoneOffset.UTC));
        plan(load, 2, 2);
        teacherLoads.updateReadHours(load.getId(), 2, "test");
        var october = months.findByTeacherLoadId(load.getId()).stream()
                .filter(row -> row.getMonth() == 10).findFirst().orElseThrow();
        var admin = session(users.findByEmail(BOOTSTRAP).orElseThrow());

        mvc.perform(post("/api/loads/{id}/read-hours", load.getId()).session(admin)
                        .contentType("application/json").content("{\"readHours\":3}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("По учебному плану можно зачесть ещё 0 ч."));
        mvc.perform(post("/api/monthly/{id}/adjust", october.getId()).session(admin)
                        .contentType("application/json").content("{\"adjustedHours\":3}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.error").value("По учебному плану можно зачесть ещё 0 ч."));

        assertThat(loads.findById(load.getId()).orElseThrow().getReadHours()).isEqualTo(2);
        assertThat(months.findById(october.getId()).orElseThrow().getConductedHoursOrZero()).isEqualTo(2);
    }

    @Test
    void recalculateUsesAShortLessonWhenOnlyOneAcademicHourFits() {
        when(clock.instant()).thenReturn(MONDAY.atTime(7, 0).toInstant(ZoneOffset.UTC));
        LocalDate tuesday = MONDAY.plusDays(1);
        plan(load, 3, 0);
        pair(load, MONDAY, 0, "1");
        var original = pair(load, tuesday, 0, "1");
        var waiting = newLoad(newTeacher("Ожидающий"), group, subject);
        plan(waiting, 1, 0);
        unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).semester(1)
                .teacherLoadId(waiting.getId()).hours(1).reason("Автосоставление").build());

        var preview = recalculation.recalculate(YEAR, 1, Set.of(load.getId()), true);
        assertThat(preview.added()).hasSize(2);
        assertThat(instances.findByScheduleIdAndLessonDate(original.getId(), tuesday)).isEmpty();
        var result = recalculation.recalculate(YEAR, 1, Set.of(load.getId()), false);
        assertThat(result.uncoveredLoadIds()).isEmpty();

        assertThat(calendar.getRange(MONDAY, tuesday, YEAR, teacher.getId(), null, true).lessons())
                .extracting(MonthLessonDto::durationHours).containsExactly(2, 1);
        assertThat(calendar.getRange(MONDAY, tuesday, YEAR, waiting.getTeacher().getId(), null, true).lessons())
                .singleElement().satisfies(lesson -> {
                    assertThat(lesson.durationHours()).isOne();
                    assertThat(Duration.between(LocalTime.parse(lesson.startTime()), LocalTime.parse(lesson.endTime()))).isEqualTo(Duration.ofMinutes(45));
                });
        assertThat(unresolved.findByAcademicYearOrderByOriginalDateAsc(YEAR)).isEmpty();

        when(clock.instant()).thenReturn(tuesday.atTime(18, 0).toInstant(ZoneOffset.UTC));
        timetable.autoDeductHours(YEAR);
        assertThat(loads.findById(load.getId()).orElseThrow().getReadHours()).isEqualTo(3);
        assertThat(loads.findById(waiting.getId()).orElseThrow().getReadHours()).isOne();
    }

    @Test
    void automaticCreditShortensTheNextLessonWhenOneHourRemainsInTheYear() {
        plan(load, 2, 4);
        load.setPlannedHours(5);
        loads.save(load);
        pair(load, MONDAY, 0, "1");
        LocalDate march = LocalDate.of(YEAR + 1, 3, 15).with(DayOfWeek.MONDAY);
        LocalDate nextDay = march.plusDays(1);
        for (LocalDate day : List.of(march, nextDay)) {
            timetable.createSchedule(load.getId(), day.getDayOfWeek(), GenerationGrid.start(0), GenerationGrid.end(0),
                    "1", AcademicYearUtil.academicWeek(day, YEAR), YEAR, 2);
        }

        when(clock.instant()).thenReturn(MONDAY.atTime(12, 0).toInstant(ZoneOffset.UTC));
        timetable.autoDeductHours(YEAR);
        assertThat(loads.findById(load.getId()).orElseThrow().getReadHours()).isEqualTo(2);

        when(clock.instant()).thenReturn(march.atTime(12, 0).toInstant(ZoneOffset.UTC));
        timetable.autoDeductHours(YEAR);
        assertThat(loads.findById(load.getId()).orElseThrow().getReadHours()).isEqualTo(4);
        assertThat(calendar.getRange(nextDay, nextDay, YEAR, teacher.getId(), null, true).lessons())
                .extracting(MonthLessonDto::durationHours).containsExactly(1);

        when(clock.instant()).thenReturn(nextDay.atTime(12, 0).toInstant(ZoneOffset.UTC));
        timetable.autoDeductHours(YEAR);
        assertThat(loads.findById(load.getId()).orElseThrow().getReadHours()).isEqualTo(5);
    }

    @Test
    void finalCreditReleasesAnUpcomingReplacementAlongWithTheRegularSchedule() {
        plan(load, 2, 0);
        pair(load, MONDAY, 0, "1");
        LocalDate nextWeek = MONDAY.plusWeeks(1);
        var future = pair(load, nextWeek, 0, "1");
        journal.generateInstancesForDate(nextWeek, YEAR);
        var pending = instances.findByScheduleIdAndLessonDate(future.getId(), nextWeek).orElseThrow();
        Teacher substitute = newTeacher("Замещающий");
        journal.replaceInstance(pending.getId(), substitute, "Замена", "test");

        when(clock.instant()).thenReturn(MONDAY.atTime(12, 0).toInstant(ZoneOffset.UTC));
        timetable.autoDeductHours(YEAR);
        assertThat(loads.findById(load.getId()).orElseThrow().getReadHours()).isEqualTo(2);
        assertThat(calendar.getRange(nextWeek, nextWeek, YEAR, substitute.getId(), null, true).lessons()).isEmpty();
        assertThat(notices.findForTeacher(substitute.getId())).anySatisfy(n -> assertThat(n.getMessage())
                .contains("Все часы по этой нагрузке за семестр уже зачтены"));
    }

    @Test
    void aDeliveredSubstitutionUsesTheCoursesPlanOnce() {
        plan(load, 2, 0);
        var original = pair(load, MONDAY, 0, "1");
        var surplus = pair(load, MONDAY, 1, "1");
        journal.generateInstancesForDate(MONDAY, YEAR);
        var instance = instances.findByScheduleIdAndLessonDate(original.getId(), MONDAY).orElseThrow();
        var replacement = journal.replaceInstance(instance.getId(), newTeacher("Замещающий"), "Замена", "test");

        when(clock.instant()).thenReturn(MONDAY.atTime(12, 0).toInstant(ZoneOffset.UTC));
        timetable.autoDeductHours(YEAR);
        assertThat(loads.findById(replacement.getTeacherLoad().getId()).orElseThrow().getReadHours()).isEqualTo(2);
        assertThat(loads.findById(load.getId()).orElseThrow().getReadHours()).isZero();
        assertThat(instances.findByScheduleIdAndLessonDate(surplus.getId(), MONDAY).orElseThrow().getStatus())
                .isEqualTo(LessonInstance.Status.CANCELLED);
        assertThat(calendar.getRange(MONDAY, MONDAY, YEAR, null, group.getId(), true).lessons())
                .singleElement().satisfies(lesson -> assertThat(lesson.actualTeacherName()).isEqualTo("Замещающий"));
    }

    @Test
    void partialCreditCanPlaceAWaitingTransferAndUndoingItsEventRestoresTheOriginalLesson() {
        LocalDate last = AcademicYearUtil.semesterEnd(1, YEAR);
        while (!AcademicYearUtil.isWorkDay(last) || AcademicYearUtil.isVacation(last)) last = last.minusDays(1);
        when(clock.instant()).thenReturn(last.atTime(7, 0).toInstant(ZoneOffset.UTC));
        group.setMaxWeeklyPairs(2);
        groups.save(group);
        plan(load, 4, 0);
        pair(load, last, 0, "1");
        pair(load, last, 1, "1");
        var waitingTeacher = newTeacher("Кузнецов");
        var waiting = newLoad(waitingTeacher, group, subject);
        plan(waiting, 2, 0);
        LocalDate originalDate = last.minusWeeks(1);
        var original = pair(waiting, originalDate, 0, "2");
        var event = events.save(SpecialEvent.builder().type(SpecialEvent.Type.EXAM).group(group).academicYear(YEAR)
                .startDate(originalDate).endDate(originalDate).note("Экзамен по математике").build());
        journal.generateInstancesForDate(originalDate, YEAR);
        var lesson = instances.findByScheduleIdAndLessonDate(original.getId(), originalDate).orElseThrow();
        var cancelled = journal.cancelInstance(lesson.getId(), event.getNote(), "test");
        cancelled.setCancelledBySpecialEventId(event.getId());
        instances.save(cancelled);
        unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).semester(1).hours(2).teacherLoadId(waiting.getId())
                .specialEventId(event.getId()).originalDate(originalDate).originalStartTime(original.getStartTime()).build());
        var ambiguous = newLoad(newTeacher("Оба семестра"), group, subject);
        plan(ambiguous, 2, 2);
        var legacy = unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).hours(2)
                .teacherLoadId(ambiguous.getId()).reason("Автосоставление").build());

        var blocked = recalculation.recalculate(YEAR, 1, Set.of(waiting.getId()), false);
        assertThat(blocked.uncoveredLoadIds()).contains(waiting.getId());
        assertThat(unresolved.findByAcademicYearOrderByOriginalDateAsc(YEAR)).hasSize(2);
        teacherLoads.updateReadHours(load.getId(), 2, "Диспетчер");
        assertThat(schedules.findBySpecialEventId(event.getId())).singleElement()
                .satisfies(pair -> assertThat(pair.getRescheduledFromDate()).isEqualTo(originalDate));
        assertThat(calendar.getRange(last, last, YEAR, null, group.getId(), false).lessons())
                .extracting(l -> l.actualTeacherName()).containsExactlyInAnyOrder("Иванов", "Кузнецов");
        assertThat(notices.findForTeacher(waitingTeacher.getId())).anySatisfy(n -> assertThat(n.getMessage())
                .contains(originalDate.toString(), "Причина — Экзамен по математике"));
        assertThat(unresolved.findByAcademicYearOrderByOriginalDateAsc(YEAR)).extracting(UnresolvedReschedule::getId)
                .containsExactly(legacy.getId());
        eventService.deleteEvent(event.getId());
        assertThat(schedules.findByTeacherLoadId(waiting.getId())).extracting(Schedule::getId).containsExactly(original.getId());
        assertThat(instances.findByScheduleIdAndLessonDate(original.getId(), originalDate).orElseThrow().getStatus())
                .isEqualTo(LessonInstance.Status.PLANNED);
    }

    @Test
    void weekShowsElapsedAndFutureLessonsBeforeLedgerCatchupAndMonthCanBeChanged() throws Exception {
        pair(load, MONDAY, 0, "1");
        var cancelled = pair(load, MONDAY, 1, "1");
        var tuesday = MONDAY.plusDays(1);
        pair(load, tuesday, 0, "1");
        pair(load, tuesday, 1, "1");
        journal.generateInstancesForDate(MONDAY, YEAR);
        var cancelledId = instances.findByScheduleIdAndLessonDate(cancelled.getId(), MONDAY).orElseThrow().getId();
        journal.cancelInstance(cancelledId, "Отмена", "test");

        LocalTime until = GenerationGrid.end(0);
        when(clock.instant()).thenReturn(MONDAY.atTime(until).toInstant(ZoneOffset.UTC));
        var progress = accounting.progressToDate(YEAR, 1, teacher.getId()).get(load.getId());
        assertThat(progress.expectedHours()).isEqualTo(2);
        assertThat(progress.readHours()).isZero();
        assertThat(progress.status()).isEqualTo("LAG");

        when(clock.instant()).thenReturn(tuesday.atTime(until).toInstant(ZoneOffset.UTC));
        assertThat(accounting.getWeeklySummary(YEAR, teacher.getId())).singleElement().satisfies(row -> {
            assertThat(row.getPlannedHours()).isEqualTo(6);
            assertThat(row.getElapsedHours()).isEqualTo(4);
            assertThat(row.getConductedHours()).isZero();
            assertThat(row.getRemainingHours()).isEqualTo(2);
        });
        assertThat(loads.findById(load.getId()).orElseThrow().getReadHours()).isZero();
        timetable.autoDeductHours(YEAR);
        var week = accounting.getWeeklySummary(YEAR, teacher.getId()).getFirst();
        assertThat(week.getElapsedHours()).isEqualTo(4);
        assertThat(week.getConductedHours()).isEqualTo(4);
        assertThat(week.getRemainingHours()).isEqualTo(2);

        var october = months.findByTeacherLoadId(load.getId()).stream().filter(m -> m.getMonth() == 10).findFirst().orElseThrow();
        monthLedger.adjust(october.getId(), 5, "Ручной учёт", "test");
        assertThat(accounting.getMonthlySummary(YEAR, teacher.getId(), 10)).singleElement().satisfies(row -> {
            assertThat(row.getPlannedHours()).isEqualTo(6);
            assertThat(row.getElapsedHours()).isEqualTo(4);
            assertThat(row.getConductedHours()).isEqualTo(5);
            assertThat(row.getRemainingHours()).isEqualTo(2);
        });
        plan(loads.findById(load.getId()).orElseThrow(), 36, 36);
        LocalDate may = LocalDate.of(YEAR + 1, 5, 11).with(java.time.temporal.TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        timetable.createSchedule(load.getId(), may.getDayOfWeek(), GenerationGrid.start(0), GenerationGrid.end(0),
                "1", AcademicYearUtil.academicWeek(may, YEAR), YEAR, 2);
        var faculty = session(account("calendar@example.test", User.Role.TEACHER, teacher));
        mvc.perform(get("/api/hours/sverka/month").param("academicYear", String.valueOf(YEAR)).param("month", "5").session(faculty))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].remainingHours").value(2))
                .andExpect(jsonPath("$[0].elapsedHours").value(0)).andExpect(jsonPath("$[0].conductedHours").value(0));
        mvc.perform(get("/api/hours/sverka/month").param("academicYear", String.valueOf(YEAR)).param("month", "13").session(faculty))
                .andExpect(status().isBadRequest());
        assertThat(accounting.getMonthlySummary(YEAR, teacher.getId(), 7)).isEmpty();
    }

    @Test
    void semesterProgressDistinguishesUpcomingLessonsAndUndatedPracticeFromDeliveredHours() {
        plan(load, 0, 8);
        var spring = LocalDate.of(YEAR + 1, 3, 15).with(DayOfWeek.MONDAY);
        timetable.createSchedule(load.getId(), spring.getDayOfWeek(), GenerationGrid.start(0), GenerationGrid.end(0),
                "1", AcademicYearUtil.academicWeek(spring, YEAR), YEAR, 2);
        var future = accounting.progressToDate(YEAR, 2, teacher.getId()).get(load.getId());
        assertThat(future.status()).isEqualTo("LATER");
        assertThat(future.firstDate()).isEqualTo(spring);
        assertThat(future.plannedHours()).isEqualTo(8);
        assertThat(future.expectedHours()).isZero();
        assertThat(future.readHours()).isZero();

        Teacher specialist = newTeacher("Гришкин");
        var practice = newLoad(specialist, group, subjects.save(Discipline.builder().name("УП.01").build()));
        plan(practice, 0, 72);
        var undated = accounting.progressToDate(YEAR, 2, specialist.getId());
        assertThat(undated).containsOnlyKeys(practice.getId());
        assertThat(undated.get(practice.getId()).status()).isEqualTo("PRACTICE");
        assertThat(undated.get(practice.getId()).firstDate()).isNull();
        assertThat(availability.list(null, 2, YEAR)).filteredOn(row -> specialist.getId().equals(row.get("teacherId")))
                .singleElement().satisfies(row -> assertThat(row).containsEntry("semesterHours", 72)
                        .containsEntry("blockHours", 72).containsEntry("weeklyPairs", 0));
        var block = spring.plusWeeks(1);
        assertThat(eventService.loadOptions(group.getId(), YEAR)).filteredOn(o -> o.id().equals(practice.getId()))
                .singleElement().satisfies(o -> assertThat(o.blockType()).isEqualTo(SpecialEvent.Type.STUDY_PRACTICE));
        assertThatThrownBy(() -> eventService.assignEvent(SpecialEvent.Type.STUDY_PRACTICE, group.getId(), null,
                practice.getId(), MONDAY, MONDAY, YEAR, "Диспетчер")).hasMessageContaining("нет часов");
        eventService.assignEvent(SpecialEvent.Type.STUDY_PRACTICE, group.getId(), null,
                practice.getId(), block, block.plusDays(4), YEAR, "Диспетчер");
        assertThat(desk.upcoming(specialist, spring.atStartOfDay()).phase()).isEqualTo("NEXT_BLOCK");
        var ongoing = desk.upcoming(specialist, block.plusDays(1).atTime(10, 0));
        assertThat(ongoing.phase()).isEqualTo("CURRENT_BLOCK");
        assertThat(ongoing.block().disciplineName()).isEqualTo("УП.01");
        assertThat(ongoing.lesson()).isNull();
        assertThat(calendar.getRange(block, block, YEAR, specialist.getId(), null, false).events())
                .singleElement().satisfies(e -> assertThat(e.teacherId()).isEqualTo(specialist.getId()));
        assertThat(calendar.getRange(block, block, YEAR, teacher.getId(), null, false).events()).isEmpty();
        assertThat(accounting.progressToDate(YEAR, 2, specialist.getId()).get(practice.getId()).firstDate()).isEqualTo(block);

        when(clock.instant()).thenReturn(spring.atTime(18, 0).toInstant(ZoneOffset.UTC));
        timetable.autoDeductHours(YEAR);
        var delivered = accounting.progressToDate(YEAR, 2, teacher.getId()).get(load.getId());
        assertThat(delivered.expectedHours()).isEqualTo(2);
        assertThat(delivered.readHours()).isEqualTo(2);
        assertThat(delivered.status()).isEqualTo("ON_TRACK");
        assertThat(accounting.progressToDate(YEAR, 1, teacher.getId()).get(load.getId()).readHours()).isZero();
    }

    @Test
    void teacherPortalAndCalendarUseOnlyTheSignedInTeachersLoads() throws Exception {
        var other = newTeacher("Соседний преподаватель");
        var otherSubject = subjects.save(Discipline.builder().name("Чужая дисциплина").build());
        var otherLoad = newLoad(other, groups.save(StudyGroup.builder().name("Б").build()), otherSubject);
        pair(otherLoad, MONDAY, 0, "2");
        pair(load, MONDAY, 0, "1");
        var faculty = session(account("teacher@example.test", User.Role.TEACHER, teacher));
        for (var route : List.of("/dashboard", "/teacher-load")) {
            var page = mvc.perform(get(route).param("year", String.valueOf(YEAR)).param("semester", "1").session(faculty))
                    .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
            assertThat(page).contains("Иванов", "36 ч", "Кураторство", "Сверка часов")
                    .doesNotContain("Чужая дисциплина", "Соседний преподаватель", "href=\"/import\"", "href=\"/reports\"");
        }
        mvc.perform(get("/api/teachers/" + other.getId() + "/profile").session(faculty)).andExpect(status().isNotFound());
        mvc.perform(get("/api/teachers/" + other.getId() + "/period").param("year", "" + YEAR).param("semester", "1").session(faculty))
                .andExpect(status().isNotFound());
        mvc.perform(get("/api/schedule/range").param("from", MONDAY.toString()).param("to", MONDAY.toString())
                        .param("teacherId", other.getId().toString()).session(faculty))
                .andExpect(status().isOk()).andExpect(jsonPath("$.lessons.length()").value(1))
                .andExpect(jsonPath("$.lessons[0].actualTeacherName").value("Иванов"));
        mvc.perform(get("/api/loads/reconciliation").param("year", "" + YEAR).session(faculty))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].disciplineName").value("Математика"))
                .andExpect(jsonPath("$.length()").value(1));
        mvc.perform(get("/api/tarifications").session(faculty)).andExpect(status().isForbidden());
        mvc.perform(get("/api/special-events/loads").param("groupId", group.getId().toString())
                        .param("academicYear", "" + YEAR).session(faculty)).andExpect(status().isForbidden());
        mvc.perform(get("/reports").session(faculty)).andExpect(status().is3xxRedirection());
        var notice = notices.notifyTeacher(other, Notification.Type.SCHEDULE_CHANGED, "Перенос", "По обращению группы", null);
        mvc.perform(post("/api/notifications/" + notice.getId() + "/read").session(faculty)).andExpect(status().isNotFound());
        assertThat(notices.countUnreadForTeacher(other.getId())).isPositive();
        assertThat(mvc.perform(get("/login")).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).doesNotContain("SSO");
    }

    @Test
    void rejectedLoadEditDoesNotChangeHoursAndDetailsArePrivate() throws Exception {
        pair(load, MONDAY, 0, "1");
        var otherTeacher = newTeacher("Другой");
        var other = newLoad(otherTeacher, groups.save(StudyGroup.builder().name("Б").build()), subject);
        pair(other, MONDAY, 0, "2");
        assertThatThrownBy(() -> loadEdits.update(load.getId(), Map.of("teacherId", otherTeacher.getId(), "readHours", 12), "test"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(loads.findById(load.getId()).orElseThrow().getReadHours()).isZero();
        User owner = account("owner@example.test", User.Role.TEACHER, teacher);
        for (String prefix : List.of("/api/monthly/", "/api/loads/")) {
            mvc.perform(get(prefix + load.getId()).session(session(owner))).andExpect(status().isOk());
            mvc.perform(get(prefix + other.getId()).session(session(owner))).andExpect(status().isNotFound());
        }
    }

    @Test
    void swapShowsBothTeachersGapsAndPublishesOnlyTheSelectedDate() {
        var otherTeacher = newTeacher("Петров");
        var other = newLoad(otherTeacher, group, subject);
        var first = pair(load, MONDAY, 0, "1");
        var second = pair(other, MONDAY, 1, "2");
        pair(load, MONDAY, 2, "1");
        pair(other, MONDAY, 3, "2");
        String reason = "Совещание кафедры. ".repeat(14).substring(0, 240);
        var move = new OccurrenceEditService.Move(first.getId(), MONDAY, MONDAY, second.getStartTime(), "2", second.getId(), reason);
        var preview = editor.preview(move);
        assertThat(preview.changes()).hasSize(2);
        assertThat(preview.gaps()).containsExactly(new OccurrenceEditService.Gap("Иванов", 1, 0), new OccurrenceEditService.Gap("Петров", 1, 2));
        assertThat(instances.count()).isZero();
        assertThatThrownBy(() -> editor.publish(move, "stale", "test")).hasMessageContaining("изменилось");
        editor.publish(move, preview.version(), "test");
        for (var person : List.of(teacher, otherTeacher)) {
            assertThat(notices.findForTeacher(person.getId())).anySatisfy(n -> assertThat(n.getMessage())
                    .contains(reason, MONDAY.toString()));
        }
        var published = calendar.getRange(MONDAY, MONDAY, YEAR, null, group.getId(), false).lessons();
        assertThat(published).hasSize(4);
        assertThat(published.get(0).actualTeacherName()).isEqualTo("Петров");
        assertThat(published.get(1).actualTeacherName()).isEqualTo("Иванов");
        assertThatThrownBy(() -> editor.publish(move, preview.version(), "test")).hasMessageContaining("перенесена");
    }

    @Test
    void mayExportKeepsDatedLessonsAndBlocksInCompactPrintableGroupSheets() throws Exception {
        var may = LocalDate.of(YEAR + 1, 5, 11).with(java.time.temporal.TemporalAdjusters.nextOrSame(DayOfWeek.MONDAY));
        String longName = "Основы проектирования логистических систем и управления перевозками";
        var discipline = subjects.save(Discipline.builder().name(longName).build());
        var idle = groups.save(StudyGroup.builder().name("Группа без занятий").build());
        for (int i = 1; i <= 8; i++) {
            var g = groups.save(StudyGroup.builder().name("Группа " + i).course(2).studentCount(10).build());
            var l = newLoad(newTeacher("Преподаватель " + i), g, discipline);
            plan(l, 0, 36);
            if (i == 8) {
                events.save(SpecialEvent.builder().academicYear(YEAR).group(g).type(SpecialEvent.Type.STUDY_PRACTICE)
                        .teacherLoad(l).discipline(discipline).startDate(may).endDate(may).build());
            } else {
                timetable.createSchedule(l.getId(), may.getDayOfWeek(), GenerationGrid.start(0), GenerationGrid.end(0),
                        "Ауд. " + i, AcademicYearUtil.academicWeek(may, YEAR), YEAR, 2);
                if (i == 1) {
                    var custom = subjects.save(Discipline.builder().name("Консультация").build());
                    var specialTimeLoad = newLoad(l.getTeacher(), g, custom);
                    plan(specialTimeLoad, 0, 6);
                    timetable.createSchedule(specialTimeLoad.getId(), may.plusDays(1).getDayOfWeek(), LocalTime.of(16, 5), LocalTime.of(17, 0),
                            "Кабинет мастерской", AcademicYearUtil.academicWeek(may, YEAR), YEAR, 2);
                }
            }
        }
        try (var workbook = new XSSFWorkbook(new java.io.ByteArrayInputStream(export.exportMonth(YEAR, 5, "Колледж", "Директор", false, null, null)))) {
            assertThat(workbook.getNumberOfSheets()).isEqualTo(2);
            List<String> values = new ArrayList<>();
            for (var sheet : workbook) {
                assertThat(sheet.getPrintSetup().getLandscape()).isTrue();
                assertThat(sheet.getPrintSetup().getPaperSize()).isEqualTo(PrintSetup.A4_PAPERSIZE);
                assertThat(workbook.getPrintArea(workbook.getSheetIndex(sheet))).isNotBlank();
                assertThat(sheet.getColumnWidth(2)).isEqualTo(18 * 256);
                assertThat(sheet.getColumnWidth(3)).isEqualTo(7 * 256);
                assertThat(sheet.getDefaultRowHeightInPoints()).isEqualTo(15);
                for (var row : sheet) {
                    for (var cell : row) {
                        if (cell.getCellType() == CellType.STRING) values.add(cell.getStringCellValue());
                        if (cell.getCellType() == CellType.NUMERIC && DateUtil.isCellDateFormatted(cell)) {
                            assertThat(cell.getLocalDateTimeCellValue().toLocalDate().getMonth()).isEqualTo(Month.MAY);
                        }
                    }
                }
            }
            assertThat(values).contains(longName, "1", "Консультация", "Кабинет мастерской", "16:05–17:00",
                    "Учебная практика — " + longName).doesNotContain(idle.getName());
            assertThat(values.stream().filter(longName::equals).count()).isEqualTo(7);
        }
    }

    @Test
    void monthlyDownloadUsesCalendarMonthFiltersAndOptionalTeacherNames() throws Exception {
        LocalDate may = LocalDate.of(YEAR + 1, 5, 18).with(DayOfWeek.MONDAY);
        LocalDate april = may.minusWeeks(4);
        plan(load, 0, 8);
        var aprilSubject = subjects.save(Discipline.builder().name("Апрельская дисциплина").build());
        var aprilLoad = newLoad(teacher, group, aprilSubject);
        plan(aprilLoad, 0, 2);
        timetable.createSchedule(aprilLoad.getId(), april.getDayOfWeek(), GenerationGrid.start(0), GenerationGrid.end(0),
                "1", AcademicYearUtil.academicWeek(april, YEAR), YEAR, 2);
        timetable.createSchedule(load.getId(), may.getDayOfWeek(), GenerationGrid.start(0), GenerationGrid.end(0),
                "1", AcademicYearUtil.academicWeek(may, YEAR), YEAR, 2);

        var otherTeacher = newTeacher("Преподаватель другой группы");
        var otherGroup = groups.save(StudyGroup.builder().name("Другая группа").build());
        var otherSubject = subjects.save(Discipline.builder().name("История").build());
        var otherLoad = newLoad(otherTeacher, otherGroup, otherSubject);
        plan(otherLoad, 0, 2);
        timetable.createSchedule(otherLoad.getId(), may.getDayOfWeek(), GenerationGrid.start(0), GenerationGrid.end(0),
                "2", AcademicYearUtil.academicWeek(may, YEAR), YEAR, 2);
        events.save(SpecialEvent.builder().academicYear(YEAR).group(group).type(SpecialEvent.Type.STUDY_PRACTICE)
                .teacherLoad(load).discipline(subject).startDate(may.plusDays(1)).endDate(may.plusDays(1)).build());

        var admin = session(users.findByEmail(BOOTSTRAP).orElseThrow());
        var staff = session(account("download@example.test", User.Role.TEACHER, teacher));
        var mayExport = "/api/schedule/export/month?year=" + YEAR + "&month=5";
        mvc.perform(get("/schedule/month").session(staff)).andExpect(status().isOk())
                .andExpect(result -> assertThat(result.getResponse().getContentAsString(StandardCharsets.UTF_8))
                        .contains("Скачать месяц в Excel", "monthIncludeTeachers"));

        byte[] unnamed = mvc.perform(get(mayExport).session(admin)).andExpect(status().isOk())
                .andExpect(header().string("Content-Disposition", "attachment;filename=raspisanie_" + (YEAR + 1) + "-05.xlsx"))
                .andReturn().getResponse().getContentAsByteArray();
        assertThat(scheduleStrings(unnamed)).contains("Математика", "История", "Учебная практика — Математика")
                .noneMatch(cell -> cell.contains(teacher.getFullName()) || cell.contains(otherTeacher.getFullName())
                        || cell.contains(aprilSubject.getName()));

        byte[] named = mvc.perform(get(mayExport + "&includeTeachers=true&groupId=" + group.getId()).session(admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertThat(scheduleStrings(named)).contains("Математика\nИванов", "Учебная практика — Математика\nИванов")
                .noneMatch(cell -> cell.contains("История") || cell.contains(aprilSubject.getName()));

        byte[] personal = mvc.perform(get(mayExport + "&includeTeachers=true&teacherId=" + otherTeacher.getId()).session(staff))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        assertThat(scheduleStrings(personal)).contains("Математика\nИванов")
                .noneMatch(cell -> cell.contains(otherTeacher.getFullName()) || cell.contains("История"));
    }

    private List<String> scheduleStrings(byte[] export) throws Exception {
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(export))) {
            var values = new ArrayList<String>();
            for (var sheet : workbook) {
                for (var row : sheet) {
                    for (var cell : row) {
                        if (cell.getCellType() == CellType.STRING) values.add(cell.getStringCellValue());
                    }
                }
            }
            return values;
        }
    }

    @Test
    void studentTicketCanChangeOneRoomAndWidgetUsesActualClockBoundaries() throws Exception {
        var row = pair(load, MONDAY, 0, "1");
        var upcoming = desk.upcoming(teacher, MONDAY.atTime(7,55));
        assertThat(upcoming.phase()).isEqualTo("NEXT");
        assertThat(upcoming.seconds()).isEqualTo(300);
        assertThat(desk.upcoming(teacher, MONDAY.atTime(8,0)).phase()).isEqualTo("CURRENT");
        Long id = desk.report(new ScheduleDeskService.Report(row.getId(), MONDAY, group.getId(), "Аудитория закрыта"), null);
        var ticket = tickets.findById(id).orElseThrow();
        var preview = editor.preview(desk.roomChange(ticket, "2"));
        desk.close(id, "2", preview.version(), "dispatcher");
        desk.close(id, "2", preview.version(), "dispatcher");
        assertThat(tickets.findById(id).orElseThrow().getClosedAt()).isNotNull();
        assertThat(desk.upcoming(teacher, MONDAY.atTime(8,5)).lesson().classroom()).isEqualTo("2");
        assertThat(desk.upcoming(teacher, MONDAY.atTime(9,35)).phase()).isEqualTo("EMPTY");
        try (var workbook = new XSSFWorkbook(new java.io.ByteArrayInputStream(export.exportMonth(YEAR, 10, "Колледж", "", false, null, null)))) {
            List<String> printedRooms = new ArrayList<>();
            for (var sheet : workbook) {
                for (var r : sheet) {
                    if (r.getCell(2) != null && "Математика".equals(r.getCell(2).toString())) {
                        printedRooms.add(r.getCell(3).getStringCellValue());
                    }
                }
            }
            assertThat(printedRooms).containsExactly("2");
        }
    }

    @Test
    void bulletinInvitesEligibleTeachersAndOnlyOneConcurrentClaimWins() throws Exception {
        var row = pair(load, MONDAY, 0, "1");
        var alice = newTeacher("А");
        var bob = newTeacher("Б");
        newLoad(alice, group, subject);
        newLoad(bob, group, subject);
        var unrelated = newTeacher("В");
        sick.handleTeacherSickLeave(teacher.getId(), MONDAY, MONDAY);
        sick.handleTeacherSickLeave(teacher.getId(), MONDAY, MONDAY);
        assertThat(desk.board(unrelated).offers()).isEmpty();
        var a = desk.board(alice).offers();
        var b = desk.board(bob).offers();
        assertThat(a).hasSize(1);
        assertThat(b).hasSize(1);
        var faculty = session(account("candidate@example.test", User.Role.TEACHER, alice));
        mvc.perform(get("/api/substitutions/my-pending").session(faculty)).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].colleague").value("Иванов")).andExpect(jsonPath("$[0].status").value("PENDING"))
                .andExpect(jsonPath("$[0].lessonInstance").doesNotExist());
        try (var executor = Executors.newFixedThreadPool(2)) {
            var start = new CountDownLatch(1);
            var results = List.of(executor.submit(() -> claim(start, a.get(0).id(), alice)),
                    executor.submit(() -> claim(start, b.get(0).id(), bob)));
            start.countDown();
            assertThat(List.of(results.get(0).get(10, TimeUnit.SECONDS), results.get(1).get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(true, false);
        }
        var lesson = instances.findByScheduleIdAndLessonDate(row.getId(), MONDAY).orElseThrow();
        assertThat(desk.board(lesson.getActualTeacher()).helped()).isZero();
        when(clock.instant()).thenReturn(MONDAY.atTime(19, 0).toInstant(ZoneOffset.UTC));
        journal.confirmInstance(lesson.getId(), "test");
        assertThat(accounting.getWeeklySummary(YEAR, teacher.getId())).isEmpty();
        assertThat(accounting.getWeeklySummary(YEAR, lesson.getActualTeacher().getId())).singleElement()
                .satisfies(summary -> {
                    assertThat(summary.getPlannedHours()).isEqualTo(2);
                    assertThat(summary.getConductedHours()).isEqualTo(2);
                    assertThat(summary.getRemainingHours()).isZero();
                });
        assertThat(desk.board(lesson.getActualTeacher()).helped()).isOne();
        assertThat(desk.board(teacher).received()).isOne();
    }

    private boolean claim(CountDownLatch start, Long offer, Teacher who) throws InterruptedException {
        start.await();
        try { subs.acceptSubstitution(offer, who); return true; }
        catch (IllegalStateException closed) { return false; }
    }

    @Test
    void emptyTariffIsRejectedAndReusingFilenameCreatesIndependentVersion() throws Exception {
        var first = imports.importFile(file(36), YEAR, "Первый", "test");
        var empty = imports.importFile(file(null), YEAR, "Второй", "test");
        assertThat(empty.isApplied()).isFalse();
        assertThat(tariffs.count()).isOne();
        var second = imports.importFile(file(20), YEAR, "Второй", "test");
        assertThat(second.getTarificationId()).isNotEqualTo(first.getTarificationId());
        assertThat(loads.findByTarificationId(first.getTarificationId()).get(0).getPlannedHours()).isEqualTo(36);
        assertThat(loads.findByTarificationId(second.getTarificationId()).get(0).getPlannedHours()).isEqualTo(20);
    }

    @Test
    void tariffUpdateRequiresReviewedFileAndPreservesScheduledLoad() throws Exception {
        long target = imports.importFile(file(36), YEAR, "План", "test").getTarificationId();
        var original = loads.findByTarificationId(target).get(0);
        var row = pair(original, MONDAY, 1, "1");
        var revised = file(24);
        var comparison = imports.previewUpdate(revised, YEAR, target);
        assertThat(comparison.rows()).singleElement().satisfies(change -> {
            assertThat(change.oldAutumn()).isEqualTo(36);
            assertThat(change.newAutumn()).isEqualTo(24);
        });
        assertThatThrownBy(() -> imports.importFile(file(12), YEAR, null, "test", target, comparison.version()))
                .isInstanceOf(IllegalStateException.class);
        assertThat(imports.importFile(file(-1), YEAR, null, "test", target, comparison.version()).isApplied()).isFalse();
        assertThat(loads.findById(original.getId()).orElseThrow().getPlannedHours()).isEqualTo(36);
        assertThat(imports.importFile(revised, YEAR, null, "test", target, comparison.version()).isApplied()).isTrue();
        assertThat(loads.findById(original.getId()).orElseThrow().getFirstSemesterHours()).isEqualTo(24);
        assertThat(schedules.findById(row.getId()).orElseThrow().getTeacherLoad().getId()).isEqualTo(original.getId());
        assertThatThrownBy(() -> imports.importFile(revised, YEAR, null, "test", target, comparison.version()))
                .hasMessageContaining("изменились");
    }

    @Test
    void automaticCreditReopensTheFirstAvailableWeekAndKeepsManualCancellationsVisible() {
        when(clock.instant()).thenReturn(MONDAY.atTime(7, 0).toInstant(ZoneOffset.UTC));
        plan(load, 2, 0);
        timetable.scheduledAutoDeduct();
        var weekly = timetable.createSchedule(load.getId(), DayOfWeek.MONDAY, GenerationGrid.start(0),
                GenerationGrid.end(0), "1", null, YEAR, 1);
        weekly.setActiveFromWeek(AcademicYearUtil.academicWeek(MONDAY.minusWeeks(1), YEAR));
        schedules.save(weekly);
        LocalDate cancellationDate = MONDAY.plusWeeks(3).plusDays(1);
        var manual = pair(load, cancellationDate, 0, "1");
        journal.generateInstancesForDate(cancellationDate, YEAR);
        journal.cancelInstance(instances.findByScheduleIdAndLessonDate(manual.getId(), cancellationDate).orElseThrow().getId(),
                "Отмена диспетчером", "test");
        group.setMaxWeeklyPairs(1);
        groups.save(group);

        var waiting = newLoad(newTeacher("Ожидающий"), group, subject);
        plan(waiting, 2, 0);
        unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).semester(1)
                .teacherLoadId(waiting.getId()).hours(2).reason("Автосоставление: не хватило мест").build());

        timetable.scheduledAutoDeduct();

        assertThat(loads.findById(load.getId()).orElseThrow().getReadHours()).isEqualTo(2);
        assertThat(instances.findByScheduleIdAndLessonDate(weekly.getId(), MONDAY.minusWeeks(1)).orElseThrow().getStatus())
                .isEqualTo(LessonInstance.Status.CONFIRMED);
        assertThat(calendar.getRange(MONDAY, cancellationDate, YEAR, null, group.getId(), true).lessons())
                .hasSize(2).noneMatch(lesson -> lesson.scheduleId().equals(weekly.getId()))
                .anySatisfy(lesson -> {
                    assertThat(lesson.scheduleId()).isEqualTo(manual.getId());
                    assertThat(lesson.status()).isEqualTo("CANCELLED");
                    assertThat(lesson.note()).isEqualTo("Отмена диспетчером");
                });
        assertThat(calendar.getRange(MONDAY, MONDAY.plusDays(4), YEAR, waiting.getTeacher().getId(), null, true).lessons())
                .extracting(MonthLessonDto::date).containsExactly(MONDAY);
        assertThat(unresolved.findByAcademicYearOrderByOriginalDateAsc(YEAR)).isEmpty();
    }

    @Test
    void draftWithoutPlacedPairsCanPublishTheUnplacedLoadToItsSemesterQueue() {
        teacher.setForbiddenPairs("1,2,3,4,5");
        teachers.save(teacher);
        var request = new GenerationRequestDTO(YEAR, null, List.of(group.getId()), List.of(), null, false, 1);
        var draft = generator.generateDraft(request, "test");

        assertThat(draft.hasBlocking()).isFalse();
        assertThat(draft.successSchedule()).isEmpty();
        assertThat(draft.missingData()).extracting(MissingResourceRequest::code)
                .contains(MissingResourceRequest.Code.UNPLACED_LESSONS);
        assertThat(generator.latestDraft(YEAR)).hasValueSatisfying(result -> assertThat(result).containsEntry("sessionId", draft.sessionId()));
        assertThat(unresolved.findByAcademicYearOrderByOriginalDateAsc(YEAR)).isEmpty();

        var saved = generator.commit(draft.sessionId(), "test", generator.comparison(draft.sessionId()).version());
        assertThat(saved.persisted()).isTrue();
        assertThat(schedules.count()).isZero();
        assertThat(unresolved.findByAcademicYearOrderByOriginalDateAsc(YEAR)).singleElement().satisfies(item -> {
            assertThat(item.getTeacherLoadId()).isEqualTo(load.getId());
            assertThat(item.getSemester()).isOne();
            assertThat(item.getHours()).isPositive();
        });
        assertThat(generator.commit(draft.sessionId(), "test").persisted()).isTrue();
        assertThat(unresolved.findByAcademicYearOrderByOriginalDateAsc(YEAR)).hasSize(1);
    }

    @Test
    void draftIsReadOnlyUntilPublicationAndDetectsChangesSinceComparison() throws Exception {
        var request = new GenerationRequestDTO(YEAR, null, List.of(group.getId()), List.of(), null, true, 1);
        var draft = generator.generateDraft(request, "test");
        assertThat(draft.successSchedule()).isNotEmpty();
        assertThat(schedules.count()).isZero();
        var comparison = generator.comparison(draft.sessionId());
        assertThat(comparison.stale()).isFalse();
        assertThat(comparison.groups()).singleElement().satisfies(change -> {
            assertThat(change.before()).isZero();
            assertThat(change.after()).isEqualTo(draft.successSchedule().size());
            assertThat(change.teachers()).containsExactly(teacher.getFullName());
        });
        var second = newLoad(newTeacher("Другой"), groups.save(StudyGroup.builder().name("Б").build()), subject);
        timetable.createSchedule(second.getId(), DayOfWeek.FRIDAY, GenerationGrid.start(2), GenerationGrid.end(2), "2", null, YEAR, 1);
        assertThat(generator.comparison(draft.sessionId()).stale()).isTrue();
        assertThat(generator.commit(draft.sessionId(), "test", comparison.version()).persisted()).isFalse();
        assertThat(schedules.count()).isOne();
        assertThat(generator.comparison(draft.sessionId()).stale()).isFalse();
        var saved = generator.commit(draft.sessionId(), "test", generator.comparison(draft.sessionId()).version());
        assertThat(saved.persisted()).isTrue();
        long total = schedules.count();
        assertThat(total).isEqualTo(saved.successSchedule().size() + 1);
        generator.commit(draft.sessionId(), "test");
        assertThat(schedules.count()).isEqualTo(total);
        var admin = session(users.findByEmail(BOOTSTRAP).orElseThrow());
        var faculty = session(account("reviewer@example.test", User.Role.TEACHER, teacher));
        String prefix = "/api/schedule-generation/";
        mvc.perform(delete(prefix + draft.sessionId() + "/draft").session(admin)).andExpect(status().isConflict());
        var unpublished = generator.generateDraft(request, "test");
        String endpoint = prefix + unpublished.sessionId() + "/draft";
        mvc.perform(delete(endpoint).session(faculty)).andExpect(status().isForbidden());
        mvc.perform(delete(endpoint).session(admin)).andExpect(status().isNoContent());
        mvc.perform(delete(endpoint).session(admin)).andExpect(status().isNoContent());
        assertThatThrownBy(() -> generator.comparison(unpublished.sessionId())).hasMessageContaining("устарел");
        assertThat(schedules.count()).isEqualTo(total);
    }

    @Test
    void roomChangePreservesAcceptedSubstituteAndReleasesThePreviousRoom() {
        var row = pair(load, MONDAY, 0, "1");
        var colleague = newTeacher("Петров");
        newLoad(colleague, group, subject);
        var result = sick.handleTeacherSickLeave(teacher.getId(), MONDAY, MONDAY);
        assertThat(result.listedLessons()).isOne();
        var invitation = desk.board(colleague).offers().get(0);
        subs.acceptSubstitution(invitation.id(), colleague);
        Long id = desk.report(new ScheduleDeskService.Report(row.getId(), MONDAY, group.getId(), "Нужна другая аудитория"), colleague);
        var check = editor.preview(desk.roomChange(tickets.findById(id).orElseThrow(), "2"));
        desk.close(id, "2", check.version(), "dispatcher");
        assertThat(desk.upcoming(colleague, MONDAY.atTime(8,0)).lesson().classroom()).isEqualTo("2");
        assertThat(instances.findByScheduleIdAndLessonDate(row.getId(), MONDAY).orElseThrow().getStatus())
                .isEqualTo(LessonInstance.Status.REPLACED);
        var spare = newLoad(newTeacher("Другая"), groups.save(StudyGroup.builder().name("Б").build()), subject);
        assertThatThrownBy(() -> pair(spare, MONDAY, 0, "2")).hasMessageContaining("занят");
        pair(spare, MONDAY, 0, "1");
    }

    @Test
    void unresolvedEventRetainsOriginalSemesterWhenDispatcherChoosesADate() {
        var event = events.save(SpecialEvent.builder().group(group).type(SpecialEvent.Type.EXAM)
                .academicYear(YEAR).startDate(MONDAY).endDate(MONDAY).build());
        var missing = unresolved.save(UnresolvedReschedule.builder().specialEventId(event.getId()).teacherLoadId(load.getId())
                .academicYear(YEAR).originalDate(MONDAY).semester(1).hours(2).build());
        var spring = LocalDate.of(YEAR + 1, 3, 16).with(DayOfWeek.TUESDAY);
        assertThatThrownBy(() -> eventService.resolveManually(event.getId(), load.getId(), null, spring, 1, "2"))
                .hasMessageContaining("между семестрами");
        assertThatThrownBy(() -> timetable.createSchedule(load.getId(), DayOfWeek.TUESDAY, GenerationGrid.start(0), GenerationGrid.end(0),
                "1", AcademicYearUtil.academicWeek(spring, YEAR), YEAR, 2)).hasMessageContaining("семестре");
        assertThat(unresolved.existsById(missing.getId())).isTrue();
        var moved = eventService.resolveManually(event.getId(), load.getId(), MONDAY, MONDAY.plusDays(1), 1, "2");
        assertThat(moved.getRescheduledFromDate()).isEqualTo(MONDAY);
        assertThat(moved.getSemester()).isOne();
        assertThat(unresolved.existsById(missing.getId())).isFalse();
    }

    @Test
    void aSubstituteBusyDuringOnlyTheSecondHalfIsNotInvitedAndAnOldOfferIsRechecked() {
        timetable.createSchedule(load.getId(), MONDAY.getDayOfWeek(), GenerationGrid.start(0), GenerationGrid.end(1),
                "1", AcademicYearUtil.academicWeek(MONDAY, YEAR), YEAR, 1);
        var otherGroup = groups.save(StudyGroup.builder().name("Б").build());
        var busy = newTeacher("Занят");
        var free = newTeacher("Свободен");
        pair(newLoad(busy, otherGroup, subject), MONDAY, 1, "2");
        var freeLoad = newLoad(free, otherGroup, subject);
        sick.handleTeacherSickLeave(teacher.getId(), MONDAY, MONDAY);
        assertThat(desk.board(busy).offers()).isEmpty();
        var offer = desk.board(free).offers().get(0);
        assertThatThrownBy(() -> subs.declineSubstitution(offer.id(), busy)).hasMessageContaining("недоступна");
        timetable.createSchedule(freeLoad.getId(), MONDAY.getDayOfWeek(), LocalTime.of(9, 15), LocalTime.of(9, 30),
                "3", AcademicYearUtil.academicWeek(MONDAY, YEAR), YEAR, 1);
        assertThatThrownBy(() -> subs.acceptSubstitution(offer.id(), free)).hasMessageContaining("занят");
        subs.declineSubstitution(offer.id(), free);
        assertThat(desk.board(free).offers()).isEmpty();
    }

    @Test
    void reassigningALoadKeepsHistoryAndUpdatesTheUpcomingJournal() {
        var past = pair(load, MONDAY, 0, "1");
        var future = pair(load, MONDAY.plusWeeks(1), 0, "1");
        when(clock.instant()).thenReturn(MONDAY.plusDays(2).atStartOfDay().toInstant(ZoneOffset.UTC));
        journal.generateInstancesForDate(MONDAY, YEAR);
        var instance = instances.findByScheduleIdAndLessonDate(past.getId(), MONDAY).orElseThrow();
        journal.confirmInstance(instance.getId(), "test");
        journal.generateInstancesForDate(MONDAY.plusWeeks(1), YEAR);
        var replacement = newTeacher("Новый");
        loadEdits.update(load.getId(), Map.of("teacherId", replacement.getId(), "secondSemesterHours", 6), "test");
        var updated = loads.findById(load.getId()).orElseThrow();
        assertThat(updated.getFirstSemesterHours()).isEqualTo(36);
        assertThat(updated.getPlannedHours()).isEqualTo(42);
        var history = calendar.getRange(MONDAY, MONDAY, YEAR, teacher.getId(), null, false).lessons().get(0);
        assertThat(history.teacherId()).isEqualTo(teacher.getId());
        assertThat(history.actualTeacherId()).isEqualTo(teacher.getId());
        assertThat(instances.findByScheduleIdAndLessonDate(future.getId(), MONDAY.plusWeeks(1)).orElseThrow().getActualTeacher().getId())
                .isEqualTo(replacement.getId());
    }

    @Test
    void unplacedListAndExcelShowTheSemesterForTheSelectedYear() throws Exception {
        LocalDate march = LocalDate.of(YEAR + 1, 3, 10);
        var both = newLoad(teacher, group, subject);
        plan(both, 12, 12);
        var dated = unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).teacherLoadId(both.getId())
                .disciplineName("Перенос").groupName(group.getName()).teacherName(teacher.getFullName())
                .originalDate(march).originalStartTime(LocalTime.of(9, 40)).hours(2).reason("Экзамен").build());
        var weekly = unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).teacherLoadId(load.getId())
                .disciplineName("Недельная нагрузка").hours(4).reason("Автосоставление").build());
        unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).teacherLoadId(both.getId()).semester(2)
                .disciplineName("Второй семестр").hours(2).reason("Автосоставление").build());
        unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).teacherLoadId(both.getId())
                .disciplineName("Семестр неизвестен").reason("Старая запись").build());
        unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR).semester(2)
                .disciplineName("Недостающие часы").hours(6).reason("Пересчёт часов").build());
        unresolved.save(UnresolvedReschedule.builder().academicYear(YEAR + 1).semester(1)
                .disciplineName("Другой учебный год").hours(2).build());

        var admin = session(users.findByEmail(BOOTSTRAP).orElseThrow());
        var faculty = session(account("unplaced@example.test", User.Role.TEACHER, teacher));
        var api = "/api/special-events/unresolved";
        var list = mvc.perform(get(api).param("academicYear", String.valueOf(YEAR)).session(admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        Map<String, JsonNode> byName = new HashMap<>();
        json.readTree(list).forEach(item -> byName.put(item.get("disciplineName").asText(), item));
        assertThat(byName).hasSize(5).doesNotContainKey("Другой учебный год");
        assertThat(byName.get("Перенос").get("semester").asInt()).isEqualTo(2);
        assertThat(byName.get("Недельная нагрузка").get("semester").asInt()).isOne();
        assertThat(byName.get("Второй семестр").get("semester").asInt()).isEqualTo(2);
        assertThat(byName.get("Семестр неизвестен").get("semester").isNull()).isTrue();
        assertThat(byName.get("Недостающие часы").get("semester").asInt()).isEqualTo(2);

        var excel = mvc.perform(get(api + "/export").param("academicYear", String.valueOf(YEAR)).session(admin))
                .andExpect(status().isOk())
                .andExpect(header().string("Content-Type", "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                .andExpect(header().string("Content-Disposition",
                        org.hamcrest.Matchers.containsString("unplaced_lessons_" + YEAR + "-" + (YEAR + 1) + ".xlsx")))
                .andReturn().getResponse().getContentAsByteArray();
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(excel))) {
            var pairs = workbook.getSheet("Не вставшие пары");
            var hours = workbook.getSheet("Часы до плана");
            assertThat(pairs.getRow(0).getCell(0).getStringCellValue()).isEqualTo("Семестр");
            assertThat(pairs.getLastRowNum()).isEqualTo(4);
            var moved = pairs.getRow(1);
            assertThat(moved.getCell(0).getNumericCellValue()).isEqualTo(2);
            assertThat(moved.getCell(1).getLocalDateTimeCellValue().toLocalDate()).isEqualTo(march);
            assertThat(moved.getCell(2).getLocalDateTimeCellValue().toLocalTime()).isEqualTo(LocalTime.of(9, 40));
            assertThat(moved.getCell(3).getStringCellValue()).isEqualTo("Перенос");
            assertThat(DateUtil.isCellDateFormatted(moved.getCell(1))).isTrue();
            assertThat(hours.getLastRowNum()).isOne();
            assertThat(hours.getRow(1).getCell(0).getNumericCellValue()).isEqualTo(2);
            assertThat(hours.getRow(1).getCell(6).getNumericCellValue()).isEqualTo(6);
        }
        assertThat(unresolved.findById(dated.getId()).orElseThrow().getSemester()).isNull();
        assertThat(unresolved.findById(weekly.getId()).orElseThrow().getSemester()).isNull();
        mvc.perform(get(api + "/export").param("academicYear", String.valueOf(YEAR)).session(faculty))
                .andExpect(status().isForbidden());

        var empty = mvc.perform(get(api + "/export").param("academicYear", String.valueOf(YEAR + 2)).session(admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray();
        try (var workbook = new XSSFWorkbook(new ByteArrayInputStream(empty))) {
            assertThat(workbook.getNumberOfSheets()).isEqualTo(2);
            assertThat(workbook.getSheet("Не вставшие пары").getLastRowNum()).isZero();
        }
    }

    @Test
    void pagesExposeTheControlsForTheirRole() throws Exception {
        var admin = session(users.findByEmail(BOOTSTRAP).orElseThrow());
        var faculty = session(account("staff@example.test", User.Role.TEACHER, teacher));
        var dashboard = mvc.perform(get("/dashboard").session(faculty)).andExpect(status().isOk()).andReturn().getResponse();
        assertThat(dashboard.getContentAsString(java.nio.charset.StandardCharsets.UTF_8)).contains("deskUpcoming", "deskBoard", "data-feedback");
        assertThat(mvc.perform(get("/dashboard").session(admin)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString()).contains("deskTickets");
        assertThat(mvc.perform(get("/admin/pairs").session(admin)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString()).contains("deskPlanner");
        assertThat(mvc.perform(get("/student")).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString()).contains("data-feedback=\"student\"");
        assertThat(mvc.perform(get("/import").session(admin)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString()).contains("tarifTarget");
    }

    private MockMultipartFile file(Integer hours) throws Exception {
        try (var book = new XSSFWorkbook(); var bytes = new ByteArrayOutputStream()) {
            var sheet = book.createSheet("Часовка");
            var header = sheet.createRow(0);
            header.createCell(0).setCellValue("Преподаватель");
            header.createCell(1).setCellValue("Предмет");
            header.createCell(2).setCellValue("Часы");
            header.createCell(7).setCellValue("Всего по предмету");
            sheet.createRow(1).createCell(3).setCellValue("Файл-А");
            if (hours != null) {
                var row = sheet.createRow(5);
                row.createCell(0).setCellValue("Файл Иванова");
                row.createCell(1).setCellValue("Физика");
                row.createCell(3).setCellValue(hours);
            }
            book.write(bytes);
            return new MockMultipartFile("file", "hours.xlsx", "application/octet-stream", bytes.toByteArray());
        }
    }
}
