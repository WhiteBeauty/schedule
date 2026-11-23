package com.karyakina.schedule.repository;

import com.karyakina.schedule.domain.ScheduleTicket;
import org.springframework.data.jpa.repository.*;
import jakarta.persistence.LockModeType;
import java.util.List;
import java.util.Optional;

public interface ScheduleTicketRepository extends JpaRepository<ScheduleTicket, Long> {
    List<ScheduleTicket> findByClosedAtIsNullOrderByCreatedAtAsc();

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select t from ScheduleTicket t where t.id = :id")
    Optional<ScheduleTicket> lockById(@org.springframework.data.repository.query.Param("id") Long id);
}
