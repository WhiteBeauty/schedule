package com.karyakina.schedule.repository;

import com.karyakina.schedule.domain.User;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.Optional;

@Repository
public interface UserRepository extends JpaRepository<User, Long> {
    Optional<User> findByUsername(String username);
    Optional<User> findByEmail(String email);
    boolean existsByUsername(String username);
    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true, clearAutomatically = true)
    @org.springframework.data.jpa.repository.Query("update User u set u.teacher = null where u.role = :role and u.teacher is not null")
    int detachTeacherProfiles(@org.springframework.data.repository.query.Param("role") User.Role role);

    @org.springframework.data.jpa.repository.Modifying(flushAutomatically = true, clearAutomatically = true)
    @org.springframework.data.jpa.repository.Query("delete from User u where u.role <> :role")
    int deleteExceptRole(@org.springframework.data.repository.query.Param("role") User.Role role);

    boolean existsByRole(User.Role role);
    boolean existsByEmail(String email);
    Optional<User> findByTeacherId(Long teacherId);
}