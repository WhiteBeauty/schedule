package com.karyakina.schedule.web;

import com.karyakina.schedule.domain.*;
import com.karyakina.schedule.repository.*;
import com.karyakina.schedule.service.*;
import com.karyakina.schedule.service.generator.GenerationGrid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import java.time.*;
import java.util.*;

@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class ScheduleDeskController {
    private final ScheduleDeskService desk;
    private final OccurrenceEditService edits;
    private final UserRepository users;
    private final ScheduleTicketRepository tickets;

    private User user(Authentication auth) {
        return users.findByEmail(auth.getName()).orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
    }

    private User admin(Authentication auth) {
        User u = user(auth);
        if (u.getRole() != User.Role.ADMIN) throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        return u;
    }

    private Teacher teacher(Authentication auth) {
        return Optional.ofNullable(user(auth).getTeacher()).orElseThrow(() -> new ResponseStatusException(HttpStatus.FORBIDDEN));
    }

    @GetMapping("/desk/next")
    public ScheduleDeskService.Upcoming next(Authentication auth) { return desk.upcoming(teacher(auth), LocalDateTime.now()); }

    @GetMapping("/desk/board")
    public ScheduleDeskService.Board board(Authentication auth) { return desk.board(teacher(auth)); }

    @GetMapping("/desk/my-lessons")
    public Object mine(@RequestParam LocalDate date, Authentication auth) { return desk.lessons(teacher(auth), date); }

    @PostMapping("/public/tickets")
    public Map<String, Long> publicTicket(@RequestBody ScheduleDeskService.Report report) { return Map.of("id", desk.report(report, null)); }

    @PostMapping("/desk/tickets")
    public Map<String, Long> teacherTicket(@RequestBody ScheduleDeskService.Report report, Authentication auth) {
        return Map.of("id", desk.report(report, teacher(auth)));
    }

    @GetMapping("/desk/tickets")
    public List<ScheduleTicket> tickets(Authentication auth) { admin(auth); return tickets.findByClosedAtIsNullOrderByCreatedAtAsc(); }

    @GetMapping("/desk/tickets/{id}/room-preview")
    public Object roomPreview(@PathVariable Long id, @RequestParam String room, Authentication auth) {
        admin(auth);
        var ticket = tickets.findById(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        return edits.preview(desk.roomChange(ticket, room));
    }

    public record Resolution(String room, String version) {}

    @PostMapping("/desk/tickets/{id}/close")
    public void close(@PathVariable Long id, @RequestBody Resolution action, Authentication auth) {
        desk.close(id, action.room(), action.version(), admin(auth).getEmail());
    }

    @GetMapping("/desk/slots")
    public Object slots(Authentication auth) { admin(auth); return GenerationGrid.TIME_SLOTS; }

    @PostMapping("/desk/moves/preview")
    public Object preview(@RequestBody OccurrenceEditService.Move move, Authentication auth) { admin(auth); return edits.preview(move); }

    @PostMapping("/desk/moves/publish")
    public Object publish(@RequestBody OccurrenceEditService.Move move, @RequestParam String version, Authentication auth) {
        return edits.publish(move, version, admin(auth).getEmail());
    }

    @ExceptionHandler({IllegalStateException.class, IllegalArgumentException.class})
    @ResponseStatus(HttpStatus.CONFLICT)
    public Map<String, String> conflict(RuntimeException e) { return Map.of("error", e.getMessage()); }
}
