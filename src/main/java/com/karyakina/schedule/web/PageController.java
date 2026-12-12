package com.karyakina.schedule.web;

import com.karyakina.schedule.domain.Teacher;
import com.karyakina.schedule.domain.User;
import com.karyakina.schedule.dto.DashboardMetricsDto;
import com.karyakina.schedule.repository.TeacherRepository;
import com.karyakina.schedule.repository.TeacherLoadRepository;
import com.karyakina.schedule.repository.UserRepository;
import com.karyakina.schedule.service.NotificationService;
import com.karyakina.schedule.service.OverviewService;
import com.karyakina.schedule.service.TeacherLoadService;
import com.karyakina.schedule.util.AcademicYearUtil;
import lombok.RequiredArgsConstructor;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.time.LocalDate;
import java.time.Clock;
import java.util.Comparator;
import java.util.List;
import com.karyakina.schedule.service.HourAccountingService;
import com.karyakina.schedule.service.HourAccountingService.LoadProgress;
import com.karyakina.schedule.service.MonthScheduleService;
import com.karyakina.schedule.repository.CuratorshipRepository;

@Controller
@RequiredArgsConstructor
public class PageController {

    private final TeacherLoadService teacherLoadService;
    private final UserRepository userRepository;
    private final TeacherRepository teacherRepository;
    private final TeacherLoadRepository teacherLoadRepository;
    private final OverviewService overviewService;
    private final HourAccountingService accounting;
    private final MonthScheduleService calendar;
    private final CuratorshipRepository curators;
    private final NotificationService notificationService;
    private final Clock clock;

    @GetMapping("/")
    public String redirect() {
        return "redirect:/dashboard";
    }

    private void addUserChrome(Model model, User user, String activeNav) {
        String name;
        if (user.getTeacher() != null) {
            name = user.getTeacher().getFullName();
        } else {
            String first = user.getFirstName() != null ? user.getFirstName() : "";
            String last = user.getLastName() != null ? user.getLastName() : "";
            name = (last + " " + first).trim();
            if (name.isEmpty()) name = user.getUsername();
        }
        model.addAttribute("currentUserName", name);
        model.addAttribute("currentUserInitials", initialsOf(name));
        model.addAttribute("currentUserRoleLabel", user.getRole() == User.Role.ADMIN ? "Администратор" : "Преподаватель");
        model.addAttribute("activeNav", activeNav);
        model.addAttribute("isAdmin", user.getRole() == User.Role.ADMIN);
        model.addAttribute("mustChangePassword", Boolean.TRUE.equals(user.getMustChangePassword()));
    }

    private String initialsOf(String fullName) {
        if (fullName == null || fullName.isBlank()) return "??";
        String[] parts = fullName.trim().split("\\s+");
        if (parts.length == 1) return parts[0].substring(0, Math.min(2, parts[0].length())).toUpperCase();
        return ("" + parts[0].charAt(0) + parts[1].charAt(0)).toUpperCase();
    }

    private void facultyPeriod(Model model, User user, int year, Integer selected) {
        int term = selected == null ? AcademicYearUtil.getCurrentSemester() : selected;
        if (term != 1 && term != 2) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.BAD_REQUEST);
        var own = user.getTeacher() == null ? List.<LoadProgress>of()
                : accounting.progressToDate(year, term, user.getTeacher().getId()).values().stream()
                    .filter(l -> l.plannedHours() > 0 || l.readHours() > 0)
                    .sorted(Comparator.comparing(LoadProgress::discipline)
                            .thenComparing(LoadProgress::groupName)).toList();
        model.addAttribute("myLoads", own);
        int planned = own.stream().mapToInt(LoadProgress::plannedHours).sum();
        int conducted = own.stream().mapToInt(LoadProgress::readHours).sum();
        model.addAttribute("planned", planned);
        model.addAttribute("conducted", conducted);
        model.addAttribute("remaining", Math.max(0, planned - conducted));
        model.addAttribute("pendingBlockHours", own.stream().filter(l -> l.status().equals("PRACTICE")).mapToInt(l -> l.plannedHours()).sum());
        model.addAttribute("semester", term);
        model.addAttribute("currentAcademicYear", year + "/" + (year + 1));
        model.addAttribute("year", year);
    }

    @GetMapping("/dashboard")
    public String dashboard(Model model, Authentication authentication, @RequestParam(required = false) Integer semester,
                            @RequestParam(name = "year", required = false) Integer yearParam) {
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));

        Integer year = yearParam != null ? yearParam : AcademicYearUtil.getCurrentAcademicYearStart();

        addUserChrome(model, user, "dashboard");
        model.addAttribute("currentAcademicYear", AcademicYearUtil.getAcademicYearString());
        model.addAttribute("defaultYear", AcademicYearUtil.getCurrentAcademicYearStart());
        model.addAttribute("year", year);
        model.addAttribute("currentSemester", AcademicYearUtil.getCurrentSemester());

        if (user.getRole() != User.Role.ADMIN) {
            facultyPeriod(model, user, year, semester);
            Teacher teacher = user.getTeacher();
            LocalDate today = LocalDate.now(clock);
            model.addAttribute("today", today);
            var entries = teacher == null ? null : calendar.getRange(today, today, null, teacher.getId(), null, false);
            model.addAttribute("todayLessons", entries == null ? List.of() : entries.lessons().stream()
                    .filter(l -> teacher.getId().equals(l.actualTeacherId())).toList());
            model.addAttribute("todayBlocks", entries == null ? List.of() : entries.events());
            model.addAttribute("myGroups", teacher == null ? List.of() : curators.findByTeacherId(teacher.getId()).stream()
                    .map(c -> c.getGroup().getName()).distinct().sorted().toList());
            return "faculty-dashboard";
        }
        DashboardMetricsDto metrics = overviewService.buildDashboardMetrics(year);
        model.addAttribute("metrics", metrics);
        model.addAttribute("todayLabel", java.time.format.DateTimeFormatter
                .ofPattern("d MMMM, EEEE", new java.util.Locale("ru"))
                .format(LocalDate.now()));

        java.util.List<com.karyakina.schedule.domain.Notification> notifications = user.getRole() == User.Role.ADMIN
                ? notificationService.findForAdmins()
                : (user.getTeacher() != null ? notificationService.findForTeacher(user.getTeacher().getId()) : java.util.Collections.emptyList());
        model.addAttribute("notifications", notifications.stream().limit(4).toList());

        return "dashboard";
    }

    @GetMapping("/schedule")
    public String schedule(Model model, Authentication authentication,
                           @RequestParam(name = "year", required = false) Integer yearParam) {
        Teacher teacher = getTeacherFromAuth(authentication);
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));

        Integer year = yearParam != null ? yearParam : AcademicYearUtil.getCurrentAcademicYearStart();

        addUserChrome(model, user, "schedule");
        model.addAttribute("year", year);
        model.addAttribute("currentAcademicYear", AcademicYearUtil.getAcademicYearString());
        model.addAttribute("teacherId", teacher != null ? teacher.getId() : null);
        return "schedule";
    }

    @GetMapping("/teacher-load")
    public String teacherLoad(Model model, Authentication authentication, @RequestParam(required = false) Integer semester,
                              @RequestParam(name = "year", required = false) Integer yearParam) {
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));

        Integer year = yearParam != null ? yearParam : AcademicYearUtil.getCurrentAcademicYearStart();

        addUserChrome(model, user, "teacher-load");
        model.addAttribute("year", year);
        model.addAttribute("currentAcademicYear", AcademicYearUtil.getAcademicYearString());
        if (user.getRole() != User.Role.ADMIN) {
            facultyPeriod(model, user, year, semester);
            return "faculty-load";
        }
        model.addAttribute("summary", overviewService.buildTeacherLoadSummary(year));
        return "teacher-load";
    }

    @GetMapping("/import")
    public String importPage(Model model, Authentication authentication,
                             @RequestParam(name = "year", required = false) Integer yearParam,
                             @RequestParam(name = "type", required = false, defaultValue = "tarification") String type) {
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));
        if (user.getRole() != User.Role.ADMIN) {
            return "redirect:/dashboard";
        }

        Integer year = yearParam != null ? yearParam : AcademicYearUtil.getCurrentAcademicYearStart();

        addUserChrome(model, user, "import");
        model.addAttribute("year", year);
        model.addAttribute("importType", "load".equals(type) ? "load" : "tarification");
        model.addAttribute("currentAcademicYear", AcademicYearUtil.getAcademicYearString());
        return "import";
    }

    @GetMapping("/reports")
    public String reports(Model model, Authentication authentication,
                          @RequestParam(name = "year", required = false) Integer yearParam) {
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));

        Integer year = yearParam != null ? yearParam : AcademicYearUtil.getCurrentAcademicYearStart();

        if (user.getRole() != User.Role.ADMIN) return "redirect:/time-sync";
        addUserChrome(model, user, "reports");
        model.addAttribute("year", year);
        model.addAttribute("currentAcademicYear", AcademicYearUtil.getAcademicYearString());
        model.addAttribute("currentSemester", AcademicYearUtil.getCurrentSemester());
        model.addAttribute("departmentHours", overviewService.buildDepartmentHours(year));
        model.addAttribute("productivity", teacherLoadService.calculateProductivity(year));
        model.addAttribute("examsConducted", overviewService.countConductedExams(year));
        return "reports";
    }

    @GetMapping("/settings")
    public String settings(Model model, Authentication authentication) {
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));

        addUserChrome(model, user, "settings");
        model.addAttribute("currentAcademicYear", AcademicYearUtil.getAcademicYearString());
        model.addAttribute("currentLogin", user.getUsername());
        model.addAttribute("currentEmail", user.getEmail() != null && user.getEmail().contains("@") ? user.getEmail() : null);
        return "settings";
    }

    @GetMapping("/time-sync")
    public String timeSync(Authentication authentication, Model model) {
        Teacher teacher = getTeacherFromAuth(authentication);
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));
        addUserChrome(model, user, "time-sync");
        model.addAttribute("teacherId", teacher != null ? teacher.getId() : null);
        model.addAttribute("currentAcademicYear", AcademicYearUtil.getAcademicYearString());
        model.addAttribute("defaultYear", AcademicYearUtil.getCurrentAcademicYearStart());
        return "time-sync";
    }

    @GetMapping("/schedule/month")
    public String scheduleMonth(Model model, Authentication authentication,
                                 @RequestParam(name = "year", required = false) Integer yearParam,
                                 @RequestParam(name = "month", required = false) Integer monthParam) {
        Teacher teacher = getTeacherFromAuth(authentication);
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));

        LocalDate today = LocalDate.now(clock);
        int calendarYear = yearParam != null ? yearParam : today.getYear();
        int calendarMonth = monthParam != null ? monthParam : today.getMonthValue();

        addUserChrome(model, user, "schedule-month");
        model.addAttribute("calendarYear", calendarYear);
        model.addAttribute("calendarMonth", calendarMonth);
        model.addAttribute("currentAcademicYear", AcademicYearUtil.getAcademicYearString());
        model.addAttribute("teacherId", teacher != null ? teacher.getId() : null);
        return "schedule-month";
    }

    @GetMapping("/curatorship")
    public String curatorship(Authentication authentication, Model model) {
        Teacher teacher = getTeacherFromAuth(authentication);
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));

        addUserChrome(model, user, user.getRole() == User.Role.ADMIN ? "settings" : "curatorship");
        model.addAttribute("teacherId", teacher != null ? teacher.getId() : null);
        model.addAttribute("currentAcademicYear", AcademicYearUtil.getAcademicYearString());
        model.addAttribute("defaultYear", AcademicYearUtil.getCurrentAcademicYearStart());

        if (user.getRole() == User.Role.ADMIN) {
            return "curatorship-admin";
        }

        return "curatorship";
    }

    @GetMapping("/teachers")
    public String teachers(Model model, Authentication authentication) {
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));
        addUserChrome(model, user, user.getRole() == User.Role.ADMIN ? "settings" : "teacher-load");
        model.addAttribute("defaultYear", AcademicYearUtil.getCurrentAcademicYearStart());
        model.addAttribute("year", AcademicYearUtil.getCurrentAcademicYearStart());
        return user.getRole() == User.Role.ADMIN ? "admin-teachers" : "redirect:/teacher-load";
    }

    @GetMapping("/monthly")
    public String monthly(Authentication authentication, Model model,
                          @RequestParam(name = "year", required = false) Integer yearParam) {
        User user = userRepository.findByEmail(authentication.getName()).orElseThrow();
        LocalDate today = LocalDate.now(clock);
        int currentYear = AcademicYearUtil.academicYearOf(today);
        int year = yearParam != null ? yearParam : currentYear;
        var years = new java.util.TreeSet<>(Comparator.<Integer>reverseOrder());
        if (user.getRole() == User.Role.ADMIN) {
            years.addAll(teacherLoadRepository.findAcademicYears());
        } else if (user.getTeacher() != null) {
            years.addAll(teacherLoadRepository.findAcademicYearsForTeacher(user.getTeacher().getId()));
        }
        years.add(currentYear + 1);
        years.add(currentYear);
        years.add(year);
        LocalDate monday = today.with(java.time.temporal.TemporalAdjusters.previousOrSame(java.time.DayOfWeek.MONDAY));

        addUserChrome(model, user, user.getRole() == User.Role.ADMIN ? "settings" : "time-sync");
        model.addAttribute("selectedYear", year);
        model.addAttribute("reportYears", years);
        model.addAttribute("currentMonth", today.getMonthValue());
        model.addAttribute("weekStart", monday);
        model.addAttribute("weekEnd", monday.plusDays(4));
        return "monthly";
    }

    @GetMapping("/productivity")
    public String productivity(Authentication authentication, Model model,
                               @RequestParam(name = "year", required = false) Integer yearParam) {
        Teacher teacher = getTeacherFromAuth(authentication);
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));

        Integer year = yearParam != null ? yearParam : AcademicYearUtil.getCurrentAcademicYearStart();

        addUserChrome(model, user, "reports");
        model.addAttribute("year", year);
        model.addAttribute("teacherId", teacher != null ? teacher.getId() : null);
        model.addAttribute("currentAcademicYear", AcademicYearUtil.getAcademicYearString());
        return "productivity";
    }

    @GetMapping("/admin/schedule")
    public String adminSchedule(Model model, Authentication authentication,
                                @RequestParam(name = "year", required = false) Integer yearParam) {
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));
        if (user.getRole() != User.Role.ADMIN) {
            return "redirect:/dashboard";
        }

        Integer year = yearParam != null ? yearParam : AcademicYearUtil.getCurrentAcademicYearStart();

        addUserChrome(model, user, "settings");
        model.addAttribute("year", year);
        model.addAttribute("currentAcademicYear", AcademicYearUtil.getAcademicYearString());
        return "admin-schedule";
    }

    @GetMapping("/admin/teachers")
    public String adminTeachers(Model model, Authentication authentication,
                                @RequestParam(name = "year", required = false) Integer yearParam) {
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));
        if (user.getRole() != User.Role.ADMIN) {
            return "redirect:/dashboard";
        }

        Integer year = yearParam != null ? yearParam : AcademicYearUtil.getCurrentAcademicYearStart();

        addUserChrome(model, user, "teacher-load");
        model.addAttribute("year", year);
        model.addAttribute("currentAcademicYear", AcademicYearUtil.getAcademicYearString());
        return "admin-teachers";
    }

    @GetMapping("/admin/users")
    public String adminUsers(Model model, Authentication authentication) {
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));
        if (user.getRole() != User.Role.ADMIN) {
            return "redirect:/dashboard";
        }

        addUserChrome(model, user, "settings");
        model.addAttribute("currentUserId", user.getId());
        model.addAttribute("currentAcademicYear", AcademicYearUtil.getAcademicYearString());
        return "admin-users";
    }

    @GetMapping("/admin/pairs")
    public String adminPairs(Model model, Authentication authentication,
                             @RequestParam(name = "year", required = false) Integer yearParam) {
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));
        if (user.getRole() != User.Role.ADMIN) {
            return "redirect:/dashboard";
        }

        Integer year = yearParam != null ? yearParam : AcademicYearUtil.getCurrentAcademicYearStart();

        addUserChrome(model, user, "settings");
        model.addAttribute("year", year);
        model.addAttribute("currentAcademicYear", AcademicYearUtil.getAcademicYearString());
        return "admin-pairs";
    }

    @GetMapping("/admin/import")
    public String adminImport(Authentication authentication) {
        return "redirect:/import?type=load";
    }

    @GetMapping("/admin/tarification-import")
    public String adminTarificationImport(Authentication authentication) {
        return "redirect:/import?type=tarification";
    }

    @GetMapping("/notifications")
    public String notifications(Model model, Authentication authentication) {
        User user = userRepository.findByEmail(authentication.getName())
                .orElseThrow(() -> new RuntimeException("User not found"));
        Teacher teacher = user.getTeacher();

        addUserChrome(model, user, "notifications");
        model.addAttribute("teacherId", teacher != null ? teacher.getId() : null);
        model.addAttribute("currentAcademicYear", AcademicYearUtil.getAcademicYearString());
        return "notifications";
    }

    private Teacher getTeacherFromAuth(Authentication authentication) {
        String email = authentication.getName();
        User user = userRepository.findByEmail(email)
                .orElseThrow(() -> new RuntimeException("User not found: " + email));

        if (user.getRole() == User.Role.ADMIN) {
            return null;
        }

        Teacher teacher = user.getTeacher();
        if (teacher == null) {
            throw new RuntimeException("Teacher profile not found for user: " + email);
        }
        return teacher;
    }
}
