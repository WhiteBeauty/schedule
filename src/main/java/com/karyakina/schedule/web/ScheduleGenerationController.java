package com.karyakina.schedule.web;

import com.karyakina.schedule.domain.User;
import com.karyakina.schedule.dto.GenerationRequestDTO;
import com.karyakina.schedule.dto.GenerationResultDTO;
import com.karyakina.schedule.dto.MissingResourceRequest;
import com.karyakina.schedule.dto.RescheduleResultDTO;
import com.karyakina.schedule.dto.ResolutionDecision;
import com.karyakina.schedule.dto.ScheduleGenerationResultDto;
import com.karyakina.schedule.repository.UserRepository;
import com.karyakina.schedule.service.ScheduleGeneratorService;
import com.karyakina.schedule.service.ScheduleWriteLock;
import com.karyakina.schedule.service.SickLeaveReschedulingService;
import com.karyakina.schedule.util.AcademicYearUtil;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/schedule-generation")
@RequiredArgsConstructor
@Slf4j
public class ScheduleGenerationController {

    private final ScheduleGeneratorService generatorService;
    private final SickLeaveReschedulingService sickLeaveService;
    private final UserRepository userRepository;
    private final com.karyakina.schedule.service.AfterSaveService afterSaveService;

    @PostMapping("/run")
    public ResponseEntity<GenerationResultDTO> run(@RequestBody(required = false) GenerationRequestDTO request,
                                                   Authentication authentication) {
        User admin = requireAdmin(authentication);
        if (admin == null) {
            return forbidden();
        }
        GenerationRequestDTO effective = request != null ? request
                : GenerationRequestDTO.forYear(AcademicYearUtil.getCurrentAcademicYearStart(), false);
        return ResponseEntity.ok(generatorService.generateDraft(effective, adminDisplayName(admin)));
    }

    @GetMapping("/draft")
    public ResponseEntity<?> draft(@RequestParam(name = "academicYear", required = false) Integer academicYear,
                                   Authentication authentication) {
        if (requireAdmin(authentication) == null) {
            return ResponseEntity.status(403).build();
        }
        int year = academicYear != null ? academicYear : AcademicYearUtil.getCurrentAcademicYearStart();
        return generatorService.latestDraft(year)
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @org.springframework.web.bind.annotation.DeleteMapping("/{sessionId}/draft")
    public ResponseEntity<Void> discard(@PathVariable String sessionId, Authentication authentication) {
        if (requireAdmin(authentication) == null) return ResponseEntity.status(403).build();
        return generatorService.discardDraft(sessionId) ? ResponseEntity.noContent().build() : ResponseEntity.status(409).build();
    }

    @PostMapping("/{sessionId}/resolve")
    public ResponseEntity<GenerationResultDTO> resolve(@PathVariable String sessionId,
                                                       @RequestBody(required = false) List<ResolutionDecision> decisions,
                                                       Authentication authentication) {
        User admin = requireAdmin(authentication);
        if (admin == null) {
            return forbidden();
        }
        return ResponseEntity.ok(generatorService.applyDecisions(sessionId,
                decisions == null ? List.of() : decisions, adminDisplayName(admin)));
    }

    @GetMapping("/{sessionId}/comparison")
    public ResponseEntity<?> comparison(@PathVariable String sessionId, Authentication authentication) {
        if (requireAdmin(authentication) == null) return forbidden();
        return ResponseEntity.ok(generatorService.comparison(sessionId));
    }

    @ScheduleWriteLock.Guarded
    @PostMapping("/{sessionId}/commit")
    public ResponseEntity<GenerationResultDTO> commit(@PathVariable String sessionId,
                                                      @RequestParam String version, Authentication authentication) {
        User admin = requireAdmin(authentication);
        if (admin == null) {
            return forbidden();
        }
        GenerationResultDTO result = generatorService.commit(sessionId, adminDisplayName(admin), version);
        if (result.persisted() && result.metrics().getOrDefault("savedPairs", 0) > 0) {
            int year = result.metrics().getOrDefault("academicYear", AcademicYearUtil.getCurrentAcademicYearStart());
            int semester = result.metrics().getOrDefault("semester", AcademicYearUtil.getCurrentSemester());
            afterSaveService.submit("Сохранение автосоставления, " + semester + " семестр", sessionId, year,
                    List.of(semester), null);
        }
        return ResponseEntity.ok(result);
    }

    @GetMapping("/after-save")
    public ResponseEntity<?> afterSave(Authentication authentication) {
        if (requireAdmin(authentication) == null) {
            return ResponseEntity.status(403).build();
        }
        return afterSaveService.latest()
                .<ResponseEntity<?>>map(ResponseEntity::ok)
                .orElseGet(() -> ResponseEntity.noContent().build());
    }

    @PostMapping("/sick-leave")
    public ResponseEntity<RescheduleResultDTO> sickLeave(@RequestBody Map<String, Object> body,
                                                         Authentication authentication) {
        User admin = requireAdmin(authentication);
        if (admin == null) {
            return ResponseEntity.status(403).build();
        }
        Long teacherId = parseLong(body.get("teacherId"));
        LocalDate start = parseDate(body.get("startDate"));
        LocalDate end = parseDate(body.get("endDate"));
        if (teacherId == null || start == null || end == null) {
            return ResponseEntity.ok(RescheduleResultDTO.failed(teacherId, start, end,
                    MissingResourceRequest.technical(
                            "Укажите преподавателя и период отсутствия в формате ГГГГ-ММ-ДД.")));
        }
        return ResponseEntity.ok(sickLeaveService.handleTeacherSickLeave(teacherId, start, end));
    }

    @PostMapping("/preview")
    public ResponseEntity<ScheduleGenerationResultDto> preview(
            @RequestParam(name = "academicYear", required = false) Integer academicYear,
            Authentication authentication) {
        User admin = requireAdmin(authentication);
        if (admin == null) {
            return ResponseEntity.status(403).build();
        }
        int year = academicYear != null ? academicYear : AcademicYearUtil.getCurrentAcademicYearStart();
        return ResponseEntity.ok(generatorService.legacyResult(generatorService.generateDraft(GenerationRequestDTO.forYear(year, false), adminDisplayName(admin))));
    }

    @PostMapping("/apply")
    public ResponseEntity<ScheduleGenerationResultDto> apply(
            @RequestParam(name = "academicYear", required = false) Integer academicYear,
            @RequestParam(required = false) String sessionId, @RequestParam(required = false) String version,
            Authentication authentication) {
        User admin = requireAdmin(authentication);
        if (admin == null) {
            return ResponseEntity.status(403).build();
        }
        int year = academicYear != null ? academicYear : AcademicYearUtil.getCurrentAcademicYearStart();
        var result = sessionId == null || version == null
                ? generatorService.generateDraft(GenerationRequestDTO.forYear(year, false), adminDisplayName(admin))
                : generatorService.commit(sessionId, adminDisplayName(admin), version);
        return ResponseEntity.ok(generatorService.legacyResult(result));
    }

    @ExceptionHandler(ScheduleWriteLock.Busy.class)
    public ResponseEntity<GenerationResultDTO> busy(ScheduleWriteLock.Busy error) {
        return ResponseEntity.status(409).body(new GenerationResultDTO(null, GenerationResultDTO.Status.FAILED, false,
                List.of(), List.of(), List.of(error.getMessage()), java.util.Map.of("busy", 1)));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<GenerationResultDTO> handleAny(Exception e) {
        log.error("Ошибка в модуле автосоставления", e);
        return ResponseEntity.ok(GenerationResultDTO.failed(null, MissingResourceRequest.technical(
                "Запрос не выполнен: " + e.getClass().getSimpleName()
                        + (e.getMessage() == null ? "" : ": " + e.getMessage())
                        + ". Данные не изменены.")));
    }

    private ResponseEntity<GenerationResultDTO> forbidden() {
        return ResponseEntity.status(403).body(GenerationResultDTO.failed(null,
                MissingResourceRequest.technical("Автосоставление доступно только администратору.")));
    }

    private String adminDisplayName(User user) {
        String first = user.getFirstName();
        String last = user.getLastName();
        if (first != null && !first.isBlank()) {
            return last != null && !last.isBlank() ? first + " " + last : first;
        }
        return user.getUsername();
    }

    private User requireAdmin(Authentication authentication) {
        if (authentication == null || authentication.getName() == null) {
            return null;
        }
        User user = userRepository.findByEmail(authentication.getName()).orElse(null);
        return user != null && user.getRole() == User.Role.ADMIN ? user : null;
    }

    private Long parseLong(Object value) {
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

    private LocalDate parseDate(Object value) {
        if (value == null) {
            return null;
        }
        try {
            return LocalDate.parse(String.valueOf(value).trim());
        } catch (Exception ignored) {
            return null;
        }
    }
}
