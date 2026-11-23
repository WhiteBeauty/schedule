package com.karyakina.schedule.repository;

import com.karyakina.schedule.domain.Tarification;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;

@Repository
public interface TarificationRepository extends JpaRepository<Tarification, Long> {

    @org.springframework.data.jpa.repository.Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
    @org.springframework.data.jpa.repository.Query("select t from Tarification t where t.id = :id")
    java.util.Optional<Tarification> lockById(@org.springframework.data.repository.query.Param("id") Long id);

    List<Tarification> findAllByOrderByImportedAtDesc();

    List<Tarification> findByAcademicYearOrderByImportedAtDesc(Integer academicYear);
}
