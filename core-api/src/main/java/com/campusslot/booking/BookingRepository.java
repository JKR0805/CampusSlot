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
            LEFT JOIN FETCH r.parent p
            JOIN FETCH b.user u
            WHERE b.status = com.campusslot.booking.BookingStatus.PENDING_APPROVAL
              AND b.startTime > :now
              AND b.user.id <> :inchargeUserId
              AND (
                  (r.resourceType = com.campusslot.resource.ResourceType.LAB AND r.inchargeUserId = :inchargeUserId)
                  OR (r.resourceType = com.campusslot.resource.ResourceType.LAB_SEAT AND p.inchargeUserId = :inchargeUserId)
              )
            ORDER BY b.startTime ASC, b.id ASC
            """)
    List<Booking> findPendingApprovalsForIncharge(@Param("inchargeUserId") Long inchargeUserId, @Param("now") Instant now);

    @Query("""
            SELECT b FROM Booking b
            JOIN FETCH b.resource r
            LEFT JOIN FETCH r.parent p
            JOIN FETCH b.user u
            WHERE b.status IN (
                com.campusslot.booking.BookingStatus.CONFIRMED,
                com.campusslot.booking.BookingStatus.REJECTED
            )
              AND b.endTime > :now
            ORDER BY b.updatedAt DESC, b.id DESC
            """)
    List<Booking> findRecentDecisionsForAdmin(@Param("now") Instant now);

    @Query("""
            SELECT b FROM Booking b
            WHERE b.status = com.campusslot.booking.BookingStatus.PENDING_APPROVAL
              AND b.startTime > :now
            ORDER BY b.startTime ASC, b.id ASC
            """)
    List<Booking> findPendingApprovalsNaive(@Param("now") Instant now);
}
