package com.karyakina.schedule.service;

import com.karyakina.schedule.component.DataInitializer;
import com.karyakina.schedule.domain.*;
import com.karyakina.schedule.dto.GenerationRequestDTO;
import com.karyakina.schedule.repository.*;
import com.karyakina.schedule.service.generator.GenerationGrid;
import com.karyakina.schedule.util.AcademicYearUtil;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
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

import java.io.ByteArrayOutputStream;
import java.sql.DriverManager;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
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
    @Autowired LoadEditService loadEdits;
    @Autowired LessonInstanceService journal;
    @Autowired LessonInstanceRepository instances;
    @Autowired MonthlyRecordRepository months;
    @Autowired MonthScheduleService calendar;
    @Autowired OccurrenceEditService editor;
    @Autowired ScheduleDeskService desk;
    @Autowired ScheduleExportService export;
    @Autowired SpecialEventService eventService;
    @Autowired SpecialEventRepository events;
    @Autowired UnresolvedRescheduleRepository unresolved;
    @Autowired ScheduleGeneratorService generator;
    @Autowired ScheduleTicketRepository tickets;
    @Autowired SickLeaveReschedulingService sick;
    @Autowired SubstitutionService subs;
    @Autowired TarificationImportService imports;
    @Autowired TarificationRepository tariffs;
    @Autowired CuratorshipRepository curators;
    @Autowired DataInitializer initializer;
    @Autowired MockMvc mvc;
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
        var move = new OccurrenceEditService.Move(first.getId(), MONDAY, MONDAY, second.getStartTime(), "2", second.getId());
        var preview = editor.preview(move);
        assertThat(preview.changes()).hasSize(2);
        assertThat(preview.gaps()).containsExactly(new OccurrenceEditService.Gap("Иванов", 1, 0), new OccurrenceEditService.Gap("Петров", 1, 2));
        assertThat(instances.count()).isZero();
        assertThatThrownBy(() -> editor.publish(move, "stale", "test")).hasMessageContaining("изменилось");
        editor.publish(move, preview.version(), "test");
        var published = calendar.getRange(MONDAY, MONDAY, YEAR, null, group.getId(), false).lessons();
        assertThat(published).hasSize(4);
        assertThat(published.get(0).actualTeacherName()).isEqualTo("Петров");
        assertThat(published.get(1).actualTeacherName()).isEqualTo("Иванов");
        assertThatThrownBy(() -> editor.publish(move, preview.version(), "test")).hasMessageContaining("перенесена");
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
        try (var workbook = new XSSFWorkbook(new java.io.ByteArrayInputStream(export.exportMonth(YEAR, 10, "Колледж", "")))) {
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
        journal.confirmInstance(lesson.getId(), "test");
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
    void draftIsReadOnlyUntilPublicationAndDetectsChangesSinceComparison() {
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
