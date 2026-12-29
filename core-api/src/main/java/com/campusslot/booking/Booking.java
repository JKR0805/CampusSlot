package com.campusslot.booking;

import com.campusslot.auth.User;
import com.campusslot.resource.Resource;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.FetchType;
import jakarta.persistence.GeneratedValue;
import jakarta.persistence.GenerationType;
import jakarta.persistence.Id;
import jakarta.persistence.JoinColumn;
import jakarta.persistence.ManyToOne;
import jakarta.persistence.SequenceGenerator;
import jakarta.persistence.Table;
import jakarta.persistence.Version;

import java.time.Instant;
import java.util.UUID;

@Entity
@Table(name = "bookings")
public class Booking {

    @Id
    @GeneratedValue(strategy = GenerationType.SEQUENCE, generator = "bookings_seq")
    @SequenceGenerator(name = "bookings_seq", sequenceName = "bookings_id_seq", allocationSize = 50)
    private Long id;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "resource_id", nullable = false)
    private Resource resource;

    @Column(name = "resource_id", insertable = false, updatable = false)
    private Long resourceId;

    @ManyToOne(fetch = FetchType.LAZY, optional = false)
    @JoinColumn(name = "user_id", nullable = false)
    private User user;

    @Column(name = "user_id", insertable = false, updatable = false)
    private Long userId;

    @Column(name = "start_time", nullable = false)
    private Instant startTime;

    @Column(name = "end_time", nullable = false)
    private Instant endTime;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 32)
    private BookingStatus status;

    @Column(name = "hold_expires_at")
    private Instant holdExpiresAt;

    @Column(name = "purpose")
    private String purpose;

    @Column(name = "import_batch_id")
    private UUID importBatchId;

    @Column(name = "qr_nonce")
    private UUID qrNonce;

    @Column(name = "checked_in_at")
    private Instant checkedInAt;

    @Column(name = "checked_in_by")
    private Long checkedInBy;

    @Column(name = "checked_out_at")
    private Instant checkedOutAt;

    @Column(name = "checked_out_by")
    private Long checkedOutBy;

    @Column(name = "organizer_label", length = 160)
    private String organizerLabel;

    @Version
    @Column(name = "version", nullable = false)
    private long version;

    @Column(name = "created_at", nullable = false, updatable = false)
    private Instant createdAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;

    protected Booking() {}

    public Booking(
            Resource resource,
            User user,
            Instant startTime,
            Instant endTime,
            BookingStatus status,
            Instant holdExpiresAt,
            String purpose,
            UUID importBatchId,
            Instant now
    ) {
        this.resource = resource;
        this.resourceId = resource.getId();
        this.user = user;
        this.userId = user.getId();
        this.startTime = startTime;
        this.endTime = endTime;
        this.status = status;
        this.holdExpiresAt = holdExpiresAt;
        this.purpose = purpose;
        this.importBatchId = importBatchId;
        this.createdAt = now;
        this.updatedAt = now;
    }

    public Long getId() { return id; }
    public Resource getResource() { return resource; }
    public Long getResourceId() { return resourceId != null ? resourceId : resource.getId(); }
    public User getUser() { return user; }
    public Long getUserId() { return userId != null ? userId : user.getId(); }
    public Instant getStartTime() { return startTime; }
    public Instant getEndTime() { return endTime; }
    public BookingStatus getStatus() { return status; }
    public Instant getHoldExpiresAt() { return holdExpiresAt; }
    public String getPurpose() { return purpose; }
    public UUID getImportBatchId() { return importBatchId; }
    public UUID getQrNonce() { return qrNonce; }
    public Instant getCheckedInAt() { return checkedInAt; }
    public Long getCheckedInBy() { return checkedInBy; }
    public Instant getCheckedOutAt() { return checkedOutAt; }
    public Long getCheckedOutBy() { return checkedOutBy; }
    public String getOrganizerLabel() { return organizerLabel; }
    public void setOrganizerLabel(String organizerLabel) { this.organizerLabel = organizerLabel; }
    public long getVersion() { return version; }
    public Instant getCreatedAt() { return createdAt; }
    public Instant getUpdatedAt() { return updatedAt; }

    public void assignQrNonceIfAbsent() {
        if (this.qrNonce == null) {
            this.qrNonce = UUID.randomUUID();
        }
    }

    public void markCheckedIn(Long securityUserId, Instant now) {
        this.checkedInAt = now;
        this.checkedInBy = securityUserId;
        this.updatedAt = now;
    }

    public void markCheckedOut(Long securityUserId, Instant now) {
        this.status = BookingStatus.COMPLETED;
        this.holdExpiresAt = null;
        this.checkedOutAt = now;
        this.checkedOutBy = securityUserId;
        this.updatedAt = now;
    }

    public void transitionTo(BookingStatus newStatus, Instant newHoldExpiresAt, Instant now) {
        this.status = newStatus;
        this.holdExpiresAt = newHoldExpiresAt;
        this.updatedAt = now;
    }
}
