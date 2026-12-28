package com.campusslot.booking;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface BookingRepository extends JpaRepository<Booking, Long> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("SELECT b FROM Booking b JOIN FETCH b.resource r LEFT JOIN FETCH r.parent WHERE b.id = :id")
    Optional<Booking> findByIdWithResourceForUpdate(@Param("id") Long id);

    @Query("""
            SELECT b FROM Booking b
            JOIN FETCH b.resource r
            LEFT JOIN FETCH r.parent
            JOIN FETCH b.user u
            WHERE b.id = :id
            """)
    Optional<Booking> findByIdWithResourceAndUser(@Param("id") Long id);

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("""
            SELECT b FROM Booking b
            JOIN FETCH b.resource r
            LEFT JOIN FETCH r.parent
            JOIN FETCH b.user u
            WHERE b.id = :id
            """)
    Optional<Booking> findByIdWithResourceAndUserForUpdate(@Param("id") Long id);

    @Query("""
            SELECT b FROM Booking b
            JOIN FETCH b.resource r
            LEFT JOIN FETCH r.parent
            JOIN FETCH b.user u
            WHERE b.status = com.campusslot.booking.BookingStatus.PENDING_APPROVAL
              AND b.startTime > :now
            ORDER BY b.startTime ASC, b.id ASC
            """)
    List<Booking> findPendingApprovals(@Param("now") Instant now);

    @Query("""
            SELECT b FROM Booking b
            JOIN FETCH b.resource r
            LEFT JOIN FETCH r.parent
            WHERE b.user.id = :userId
              AND (:status IS NULL OR b.status = :status)
              AND (:from IS NULL OR b.endTime > :from)
              AND (:to IS NULL OR b.startTime < :to)
            ORDER BY b.startTime DESC, b.id DESC
            """)
    List<Booking> findMyBookings(
            @Param("userId") Long userId,
            @Param("status") BookingStatus status,
            @Param("from") Instant from,
            @Param("to") Instant to,
            org.springframework.data.domain.Pageable pageable
    );

    @Query("""
            SELECT COUNT(b) FROM Booking b
            WHERE b.user.id = :userId
              AND (:status IS NULL OR b.status = :status)
              AND (:from IS NULL OR b.endTime > :from)
              AND (:to IS NULL OR b.startTime < :to)
            """)
    long countMyBookings(
            @Param("userId") Long userId,
            @Param("status") BookingStatus status,
            @Param("from") Instant from,
            @Param("to") Instant to
    );

    @Query("""
            SELECT b FROM Booking b
            WHERE b.status = com.campusslot.booking.BookingStatus.PENDING_APPROVAL
              AND b.startTime > :now
            ORDER BY b.startTime ASC, b.id ASC
            """)
    List<Booking> findPendingApprovalsNaive(@Param("now") Instant now);
}
