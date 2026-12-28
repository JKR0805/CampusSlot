# Campus Resource Booking & Governance Platform (`CampusSlot`)

A backend-focused room, lab, and lab-seat reservation system for students, club leads, faculty, and administrators. The core Java service enforces role-based access control (RBAC), hierarchical concurrency (whole lab vs. individual seat), approval workflows, XML timetable imports, and an immutable audit trail. A small, stateless Python FastAPI service translates natural-language availability queries into structured JSON filters.

---

## 1. System Architecture & Service Boundaries

| Component | Stack | Responsibilities | Explicit Boundaries |
| :--- | :--- | :--- | :--- |
| **Core API (`core-api`)** | Java 21, Spring Boot 3.3+, Spring Security, Spring Data JPA / Hibernate 6, Flyway, springdoc-openapi (Swagger UI), PostgreSQL 16 | Auth, RBAC, resource catalog, two-phase booking holds, parent-child locking, approvals, preemption, XML timetable import, audit logging | Sole owner of PostgreSQL; calls `ai-parser` over the internal Docker network with a 2-second total timeout and falls back to keyword search on any failure |
| **AI Query Parser (`ai-parser`)** | Python 3.12, FastAPI, Pydantic v2 | Single stateless endpoint (`POST /v1/parse-search`) turning plain-text queries into validated search filter JSON | Zero DB access, zero user/RBAC awareness, zero state; not exposed publicly (internal network only, plus a shared-secret `X-Internal-Token` header) |
| **Database** | PostgreSQL 16 (`btree_gist` extension) | Relational storage, GiST temporal exclusion constraints, DB-enforced immutability on `audit_events` | Split DB roles: `campus_migrator` (table owner, DDL/Flyway) and `campus_app` (runtime least privilege, never owns tables) |
| **Demo Client (`web-client`)** | Minimal HTML, CSS, vanilla JS (Fetch API), served by an `nginx` container | Lightweight UI for course lab demos (login, calendar slot picker, approval queue, smart search, audit viewer) | `nginx` reverse-proxies `/api/*` to `core-api` so the client is same-origin (no CORS); all validation and authorization enforced server-side in `core-api` |

### Cross-Cutting Conventions

* **Time:** All timestamps are stored as `TIMESTAMPTZ` and mapped to `java.time.Instant` (UTC). A single configured campus zone (`campusslot.timezone=Asia/Kolkata`) is used to interpret calendar dates (e.g., `?date=YYYY-MM-DD`), timetable wall-clock times, and the `reference_datetime` sent to `ai-parser`.
* **Enums:** Stored as `VARCHAR(32)` with `CHECK (... IN (...))` constraints and mapped with `@Enumerated(EnumType.STRING)` (no native PG enums, which are awkward to evolve with Flyway and to validate with Hibernate).
* **Errors:** RFC 9457 (formerly 7807) `ProblemDetail` responses with a stable machine-readable `code` property (e.g., `BOOKING_CONFLICT`, `HOLD_EXPIRED`, `QUOTA_EXCEEDED`, `IDEMPOTENCY_KEY_REUSED`, `INVALID_STATE_TRANSITION`, `PREEMPTION_SET_CHANGED`).
* **Transactions:** All booking writes run at PostgreSQL's default `READ COMMITTED` isolation. This is deliberate: after a `FOR UPDATE` lock is granted, each subsequent statement takes a fresh snapshot and therefore sees rows committed by the previous lock holder. (Under `REPEATABLE READ` the post-lock overlap checks would read a stale snapshot.)

### Syllabus Alignment (Without Compromising Resume Stack)

* **Units I & II (HTML/CSS/JS/AJAX/XML):** `web-client` uses `fetch()` for dynamic availability/booking updates; `core-api` validates admin-uploaded semester timetables in XML against an XSD schema (`javax.xml.validation.SchemaFactory`; JAXP keeps the `javax.*` namespace even in Jakarta EE / Spring Boot 3).
* **Units III & IV (Servlets/Tomcat/Auth/MVC/JDBC):** Spring Boot runs on embedded Apache Tomcat with `DispatcherServlet`, strict Controller -> Service -> Repository MVC layering, Spring Security auth filters, and PostgreSQL JDBC.
* **Unit V (Hibernate/ORM/Annotations/HQL):** JPA entity mappings, self-referencing parent-child resource hierarchy, `@Version` optimistic locking, custom JPQL/HQL queries, and `JOIN FETCH` tuning to eliminate N+1 queries.
* **Week 14 (Deployment):** Multi-container `docker-compose.yml` plus cloud deployment (Render / Railway / AWS EC2).

---

## 2. Database Schema & Concurrency Design

### Core Tables (Managed via Flyway, `hibernate.ddl-auto=validate`)

Flyway connects as `campus_migrator` (`spring.flyway.user`); the application datasource connects as `campus_app`.

1. **`users`**
   * `id` (`BIGSERIAL PK`), `email` (`VARCHAR(254) NOT NULL`), `password_hash` (`VARCHAR(100) NOT NULL`, BCrypt), `full_name` (`VARCHAR(120) NOT NULL`), `role` (`VARCHAR(32) NOT NULL DEFAULT 'STUDENT'`, `CHECK (role IN ('STUDENT','CLUB_LEAD','FACULTY','SECURITY','ADMIN'))`), `department` (`VARCHAR(64) NULL`), `active` (`BOOLEAN NOT NULL DEFAULT true`), `created_at` (`TIMESTAMPTZ NOT NULL DEFAULT now()`).
   * Case-insensitive uniqueness: `CREATE UNIQUE INDEX users_email_lower_uq ON users (lower(email));` (emails are also normalized to lowercase on write).

2. **`resources`** (Self-referencing hierarchy)
   * `id` (`BIGSERIAL PK`), `parent_id` (`BIGINT NULL`), `code` (`VARCHAR(32) UNIQUE NOT NULL`, e.g., `CSE-LAB-302`, `CSE-LAB-302-S14`), `name` (`VARCHAR(120) NOT NULL`), `resource_type` (`VARCHAR(32) NOT NULL`, `CHECK (resource_type IN ('CLASSROOM','SEMINAR_HALL','LAB','LAB_SEAT','STUDY_ROOM'))`), `capacity` (`INT NOT NULL CHECK (capacity > 0)`), `amenities` (`TEXT[] NOT NULL DEFAULT '{}'`), `active` (`BOOLEAN NOT NULL DEFAULT true`).
   * **Integrity checks:**
     * Only seats have parents: `CHECK ((resource_type = 'LAB_SEAT') = (parent_id IS NOT NULL))`.
     * A seat holds one person: `CHECK (resource_type <> 'LAB_SEAT' OR capacity = 1)`.
     * **A seat's parent must be a `LAB`** (a plain `CHECK` cannot look at another row, so use a composite FK):

```sql
ALTER TABLE resources ADD CONSTRAINT resources_id_type_uq UNIQUE (id, resource_type);
ALTER TABLE resources ADD COLUMN parent_type VARCHAR(32)
  GENERATED ALWAYS AS (CASE WHEN parent_id IS NOT NULL THEN 'LAB' END) STORED;
ALTER TABLE resources ADD CONSTRAINT resources_parent_is_lab_fk
  FOREIGN KEY (parent_id, parent_type) REFERENCES resources (id, resource_type);
```

   * `amenities` values come from a fixed canonical vocabulary shared with `ai-parser` (e.g., `projector`, `computers`, `whiteboard`, `smart_board`, `air_conditioning`, `video_conferencing`, `sound_system`). Mapped in Hibernate 6 as `List<String>` with `@JdbcTypeCode(SqlTypes.ARRAY)`; amenity filtering uses `amenities @> :required` (native query or Hibernate 6.4+ `array_contains_all`) backed by a GIN index.
   * Resources are never hard-deleted (bookings reference them); "delete" = `active = false`.

3. **`bookings`**
   * `id` (`BIGINT PK`, from sequence `bookings_id_seq INCREMENT BY 50` - see Hibernate note below), `resource_id` (`BIGINT NOT NULL REFERENCES resources(id)`), `user_id` (`BIGINT NOT NULL REFERENCES users(id)`; for academic blocks this is the importing admin), `start_time` (`TIMESTAMPTZ NOT NULL`), `end_time` (`TIMESTAMPTZ NOT NULL`), `status` (`VARCHAR(32) NOT NULL`, `CHECK (status IN ('HELD','PENDING_APPROVAL','CONFIRMED','REJECTED','CANCELLED','EXPIRED','PREEMPTED','ACADEMIC_BLOCK'))`), `hold_expires_at` (`TIMESTAMPTZ NULL`), `purpose` (`TEXT NULL`), `import_batch_id` (`UUID NULL`, set only for `ACADEMIC_BLOCK` rows), `qr_nonce` (`UUID NULL`, minted when entering `CONFIRMED` and retained so revoked/preempted passes are recognized), `checked_in_at` (`TIMESTAMPTZ NULL`), `checked_in_by` (`BIGINT NULL REFERENCES users(id)`), `version` (`BIGINT NOT NULL DEFAULT 0`), `created_at` (`TIMESTAMPTZ NOT NULL DEFAULT now()`), `updated_at` (`TIMESTAMPTZ NOT NULL DEFAULT now()`).
   * **Time validity check:** `CHECK (start_time < end_time)`.
   * **Hold consistency check:** `CHECK (status <> 'HELD' OR hold_expires_at IS NOT NULL)`.
   * **Same-resource non-overlap constraint (PostgreSQL `btree_gist`):**
     Using `tstzrange(start_time, end_time, '[)')` keeps Hibernate mappings simple (`java.time.Instant`) while enforcing half-open intervals at the database layer so adjacent bookings (such as 14:00-15:00 and 15:00-16:00) do not conflict. This constraint is the last line of defense for **same-resource** overlaps; **cross-resource** (lab vs. seat) exclusion is enforced by the locking protocol below.

```sql
-- btree_gist is created once by the superuser init script (see Phase 1);
-- the migration only asserts it exists.
CREATE EXTENSION IF NOT EXISTS btree_gist;

ALTER TABLE bookings
ADD CONSTRAINT no_overlapping_active_bookings
EXCLUDE USING gist (
  resource_id WITH =,
  tstzrange(start_time, end_time, '[)') WITH &&
)
WHERE (status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK'));
```

   * The exclusion constraint's GiST index also serves the lock-protocol overlap queries (`resource_id = ? AND tstzrange(start_time, end_time, '[)') && ?`). Additional indexes: `(user_id, status, end_time)` for quotas and `/bookings/me`; partial `(hold_expires_at) WHERE status = 'HELD'` for the sweeper; partial `(start_time) WHERE status = 'PENDING_APPROVAL'` for the approval queue; `resources (parent_id)`.

4. **`idempotency_keys`**
   * `id` (`BIGSERIAL PK`), `user_id` (`BIGINT NOT NULL REFERENCES users(id)`), `idempotency_key` (`VARCHAR(128) NOT NULL`), `request_hash` (`CHAR(64) NOT NULL`, SHA-256 hex of method + path + canonical JSON body), `response_status` (`INT NULL`), `response_body` (`JSONB NULL`), `created_at` (`TIMESTAMPTZ NOT NULL DEFAULT now()`), `expires_at` (`TIMESTAMPTZ NOT NULL`, `created_at + 24h`).
   * `UNIQUE (user_id, idempotency_key)`.
   * **Protocol (race-free):** As the *first* statement of the booking transaction, run `INSERT ... ON CONFLICT (user_id, idempotency_key) DO NOTHING RETURNING id`. If a concurrent request with the same key is in flight, PostgreSQL blocks this insert on the unique index until the other transaction finishes, so duplicates serialize instead of racing.
     * Row inserted -> proceed; before commit, `UPDATE` the row with `response_status` / `response_body`.
     * Conflict, same `request_hash` -> return the stored response verbatim.
     * Conflict, different `request_hash` -> `422 Unprocessable Entity` (`IDEMPOTENCY_KEY_REUSED`).
     * If the business operation fails (e.g., `409 BOOKING_CONFLICT`), the transaction rolls back and so does the key row, so the client may retry with the same key.
   * A daily scheduled job deletes rows past `expires_at`.

5. **`audit_events`** (Append-only)
   * `id` (`BIGSERIAL PK`), `booking_id` (`BIGINT NULL REFERENCES bookings(id)`), `actor_id` (`BIGINT NULL REFERENCES users(id)`, null for `SYSTEM`), `actor_role` (`VARCHAR(32) NOT NULL`, includes `SYSTEM`), `action` (`VARCHAR(64) NOT NULL`), `from_status` (`VARCHAR(32) NULL`), `to_status` (`VARCHAR(32) NULL`), `reason` (`TEXT NULL`), `metadata` (`JSONB NOT NULL DEFAULT '{}'`, e.g., `targetUserId` for role changes, `resourceId` for resource CRUD, `importBatchId` + row counts for imports), `created_at` (`TIMESTAMPTZ NOT NULL DEFAULT now()`).
   * Index: `(booking_id, id)`, `(actor_id, id)`, `(action, id)` to support filtered keyset pagination.
   * **Database-enforced immutability.** Note that `REVOKE ... FROM PUBLIC` alone is *not* enough: if `ALTER DEFAULT PRIVILEGES` granted `campus_app` DML on all new tables, it would still be able to `UPDATE`/`DELETE`. Revoke from `campus_app` explicitly, then grant only what is needed:

```sql
REVOKE ALL ON TABLE audit_events FROM PUBLIC, campus_app;
GRANT SELECT, INSERT ON TABLE audit_events TO campus_app;
GRANT USAGE ON SEQUENCE audit_events_id_seq TO campus_app;

-- Defense in depth: also blocks the owner/migrator from rewriting history.
CREATE FUNCTION audit_events_immutable() RETURNS trigger LANGUAGE plpgsql AS $$
BEGIN
  RAISE EXCEPTION 'audit_events is append-only' USING ERRCODE = '42501';
END $$;
CREATE TRIGGER audit_events_no_update_delete
  BEFORE UPDATE OR DELETE ON audit_events
  FOR EACH ROW EXECUTE FUNCTION audit_events_immutable();
CREATE TRIGGER audit_events_no_truncate
  BEFORE TRUNCATE ON audit_events
  FOR EACH STATEMENT EXECUTE FUNCTION audit_events_immutable();
```

Even a bug in application code (or an accidental migration) cannot `UPDATE`, `DELETE`, or `TRUNCATE` historical audit rows.

6. **`refresh_tokens`**
   * `id` (`BIGSERIAL PK`), `user_id` (`BIGINT NOT NULL REFERENCES users(id)`), `token_hash` (`CHAR(64) UNIQUE NOT NULL`, SHA-256 of the opaque token), `expires_at` (`TIMESTAMPTZ NOT NULL`), `revoked_at` (`TIMESTAMPTZ NULL`), `replaced_by_id` (`BIGINT NULL REFERENCES refresh_tokens(id)`), `created_at` (`TIMESTAMPTZ NOT NULL DEFAULT now()`).
   * Supports rotation on refresh, revocation on logout, and reuse detection (presenting an already-rotated token revokes the whole chain).

**Runtime privileges for `campus_app`:** `SELECT, INSERT, UPDATE` on `users`, `resources`, `bookings`, `refresh_tokens`; additionally `DELETE` on `idempotency_keys` and `refresh_tokens` (cleanup jobs); `SELECT, INSERT` only on `audit_events`; `USAGE, SELECT` on the required sequences. No `DELETE` on business tables, no DDL.

**Hibernate ID note:** Hibernate silently disables JDBC insert batching for `IDENTITY`/`BIGSERIAL` IDs. Because timetable imports insert hundreds of rows, `Booking` uses `@SequenceGenerator(sequenceName = "bookings_id_seq", allocationSize = 50)` matching `INCREMENT BY 50`, together with `hibernate.jdbc.batch_size=50` and `hibernate.order_inserts=true`.

### Concurrency & Locking Protocol

1. **Global Lock Ordering (Deadlock Prevention):**
   Whenever a transaction needs both a user quota lock (for students) and one or more resource locks, it acquires locks in strict order:
   * First: `SELECT id FROM users WHERE id = :userId FOR UPDATE` (only when enforcing `STUDENT` active-booking quotas).
   * Second: `SELECT id FROM resources WHERE id IN (:lockTargetIds) ORDER BY id ASC FOR UPDATE`, where each resource maps to `lockTargetId = (parent_id != null) ? parent_id : id` (duplicates removed). Sorting IDs ascending prevents deadlocks during batch XML timetable imports or multi-room writes.
   * Third (only after the above): row-level writes to `bookings` and inserts into `audit_events`.
   * Transactions that touch only an existing booking row (confirm, cancel, approve, reject, sweeper) lock just that row (`SELECT ... FOR UPDATE` or `FOR UPDATE SKIP LOCKED`) and never acquire user/resource locks afterwards, so they cannot form a cycle with the ordering above.

2. **Parent-Child Mutual Exclusion (Whole Lab vs. Seat):**
   Because both a whole-lab booking and any seat booking inside that lab lock the **parent lab row**, requests targeting the same lab serialize cleanly while other labs execute concurrently. After acquiring the locks:
   * Step A: Expire stale holds (`status = 'HELD' AND hold_expires_at <= now()`) overlapping the target window on the lock target and its child seats, via `UPDATE ... SET status = 'EXPIRED', version = version + 1, updated_at = now() ... RETURNING id`. `HOLD_EXPIRED` audit rows are written **only for the IDs returned**, so a concurrent sweeper run can never produce duplicate audit rows. This removes the race window between hold expiry and the background sweeper (an expired-but-unswept hold would otherwise still trip the exclusion constraint).
   * Step B (Booking a `LAB_SEAT`): Verify zero active overlapping bookings on the seat itself (for a clean `409` with conflict details) and on `parent_id`. Insert the seat booking (same-seat races are also caught by the GiST exclusion constraint, mapped to `409 BOOKING_CONFLICT`).
   * Step C (Booking a `LAB`): Verify zero active overlapping bookings on the lab itself or any child seat (`parent_id = lab.id`). Insert the lab booking. If the only conflicts are student seat bookings and the caller is `FACULTY`/`ADMIN`, the `409` response lists them and points to `preempt-and-book`.
   * Step D (Any other room): Verify zero active overlapping bookings on the room, then insert.

3. **Confirm vs. Expiry Race:**
   `confirm` locks the booking row (`SELECT ... FOR UPDATE`), then requires `status = 'HELD' AND hold_expires_at > now()` and that the caller is the owner. If the hold has expired, it marks it `EXPIRED` (with audit) and returns `409 HOLD_EXPIRED`. The row lock plus `@Version` make confirm, cancel, Step A, and the sweeper mutually consistent.

4. **Background Sweeper:**
   A `@Scheduled(fixedDelay = 30s)` job, in batches of 500:
   * Marks idle expired holds `EXPIRED` (`... WHERE id IN (SELECT id FROM bookings WHERE status = 'HELD' AND hold_expires_at <= now() ORDER BY id LIMIT 500 FOR UPDATE SKIP LOCKED) RETURNING id`) and appends `HOLD_EXPIRED` events.
   * Marks `PENDING_APPROVAL` requests whose `start_time` has passed as `EXPIRED` and appends `APPROVAL_EXPIRED` events.
   * Both bulk updates bump `version` and `updated_at` explicitly, since JPQL/native bulk updates bypass Hibernate's `@Version` and `@UpdateTimestamp` handling.

---

## 3. RBAC, Quotas, & Booking State Machine

### Role Permissions Matrix

| Role | Bookable Resource Types | On Confirm | Quotas & Special Rules |
| :--- | :--- | :--- | :--- |
| **`STUDENT`** | `LAB_SEAT`, `STUDY_ROOM` | `CONFIRMED` | Max 2 active bookings (`HELD`/`CONFIRMED` with `end_time > now()`), max 2 hours per booking, start at most 7 days ahead; can cancel only own bookings |
| **`CLUB_LEAD`** | `CLASSROOM`, `SEMINAR_HALL`, `LAB`, `STUDY_ROOM` | `PENDING_APPROVAL` | Must provide non-empty `purpose` when creating the hold; cannot approve or reject any request (including their own); can cancel own bookings |
| **`FACULTY`** | All non-seat rooms (`CLASSROOM`, `SEMINAR_HALL`, `LAB`, `STUDY_ROOM`) | `CONFIRMED` | Can approve/reject `PENDING_APPROVAL` club requests; can **preempt** overlapping `STUDENT` seat bookings when booking a lab (mandatory `reason`) |
| **`SECURITY`** | None (inspection & verification only) | N/A | Can inspect live room occupancy with full reserver identity and verify/check in reservations via HMAC-signed QR token or manual code; cannot create bookings, approve requests, or preempt |
| **`ADMIN`** | All resources | `CONFIRMED` | Full resource management (create/update/deactivate), XML timetable import (creates `ACADEMIC_BLOCK` rows), user role management, can cancel any booking, can approve/reject, preempt, inspect occupancy/verify QR, read access to global audit log |

**Rules for all roles:** `start_time` must be in the future; `end_time - start_time <= 8h` (2h for students); start at most 90 days ahead (7 days for students); target resource must be `active`; at most 3 concurrent `HELD` bookings per non-student user (students are already bounded by their quota), to stop hold-spamming that blocks slots.

**Preemption scope:** Only bookings that are (a) on child seats of the target lab, (b) owned by a `STUDENT`, and (c) in `HELD` or `CONFIRMED` state may be preempted. Any other overlap (the lab itself, an academic block, a pending club request, or a seat booking by a non-student) makes `preempt-and-book` fail with `409`.

### Allowed State Transitions

All transitions are owner-checked where relevant, and every transition writes its audit event **in the same transaction** (`AuditService` uses the caller's transaction, never `REQUIRES_NEW`, so a rolled-back mutation leaves no audit row and vice versa).

| From | To | Trigger / Actor | Side Effects (Same Transaction) |
| :--- | :--- | :--- | :--- |
| *(new)* | `HELD` | Any role, for a resource type it may book (`POST /bookings/holds`) | Sets `hold_expires_at = now() + 5m`, writes `HOLD_CREATED` |
| `HELD` | `CONFIRMED` | Owner who is `STUDENT`, `FACULTY`, or `ADMIN`, before `hold_expires_at` | Clears `hold_expires_at`, writes `BOOKING_CONFIRMED` |
| `HELD` | `PENDING_APPROVAL` | Owner who is `CLUB_LEAD`, before `hold_expires_at` | Clears `hold_expires_at`, writes `APPROVAL_REQUESTED` |
| `HELD` | `EXPIRED` | On-demand check (Step A / confirm) or sweeper | Writes `HOLD_EXPIRED` (`actor_role = 'SYSTEM'`) |
| `HELD` / `PENDING_APPROVAL` / `CONFIRMED` | `CANCELLED` | Booking owner (only before `start_time`) or `ADMIN` (any time before `end_time`) | Writes `BOOKING_CANCELLED` |
| `PENDING_APPROVAL` | `CONFIRMED` | `FACULTY` or `ADMIN`, only before `start_time` | Writes `CLUB_APPROVED` with approver ID |
| `PENDING_APPROVAL` | `REJECTED` | `FACULTY` or `ADMIN` (mandatory `reason`) | Writes `CLUB_REJECTED` with reason |
| `PENDING_APPROVAL` | `EXPIRED` | Sweeper, once `start_time` passes without a decision | Writes `APPROVAL_EXPIRED` (`actor_role = 'SYSTEM'`) |
| `HELD` / `CONFIRMED` (student seat) | `PREEMPTED` | `FACULTY` or `ADMIN` via `preempt-and-book` (mandatory `reason`) | Writes one `BOOKING_PREEMPTED` per affected booking |
| *(new)* | `CONFIRMED` | `FACULTY` or `ADMIN` via `preempt-and-book` (no hold phase) | Inserted in the same transaction as the preemptions, writes `BOOKING_CONFIRMED` |
| *(new)* | `ACADEMIC_BLOCK` | `ADMIN` via XML import | Inserts expanded semester blocks after XSD validation, writes one `TIMETABLE_IMPORTED` summary event |
| `ACADEMIC_BLOCK` | `CANCELLED` | `ADMIN` (single block, or whole batch via `import_batch_id`) | Writes `ACADEMIC_BLOCK_CANCELLED` |

`REJECTED`, `CANCELLED`, `EXPIRED`, and `PREEMPTED` are terminal. Any other transition returns `409 INVALID_STATE_TRANSITION`.

---

## 4. REST API Contract (`core-api`)

### Auth
Decision: short-lived JWT access tokens for API calls plus a rotating opaque refresh token in a cookie. API calls carry `Authorization: Bearer ...`, so they are not CSRF-exposed; the refresh cookie is `HttpOnly; Secure; SameSite=Strict; Path=/api/v1/auth`.
* `POST /api/v1/auth/register` (always creates a `STUDENT`; email domain must match the configured campus allowlist; role upgrades only via `ADMIN`)
* `POST /api/v1/auth/login` (BCrypt verify, rejects `active = false`; returns a 15-minute access token in the body and sets the 7-day refresh cookie)
* `POST /api/v1/auth/refresh` (rotates the refresh token; reuse of a rotated token revokes the chain)
* `POST /api/v1/auth/logout` (revokes the current refresh token and clears the cookie)

The `web-client` keeps the access token in memory only (not `localStorage`).

### Resources & Search
* `GET /api/v1/resources`
  Query params: `type`, `minCapacity`, `amenity` (repeatable, all must match), `start`, `end`, `availableOnly`, `bookableOnly` (default `true`: hides types the caller's role cannot book; `false` browses the full directory read-only), `page`, `size`. `availableOnly=true` requires both `start` and `end`, and for labs also excludes those with child-seat conflicts.
* `POST /api/v1/resources/smart-search`
  Body: `{ "query": "lab with 30 PCs and projector next Tuesday 2 to 4 pm" }` (max 500 chars).
  Behavior: Calls `ai-parser` `/v1/parse-search` with the query, `reference_datetime = now()` in the campus zone, and `timezone`. Validates returned fields against allowed enums and the amenity vocabulary, enforces caller RBAC visibility, runs the JPA availability query, and returns `{ "parsedFilters": {...}, "warnings": [...], "fallbackUsed": false, "results": [...] }`. If `ai-parser` times out (2 s total, connect + read), is unreachable, returns any non-2xx status, or returns a body that fails validation, it falls back to keyword matching on resource name/code/amenities with `fallbackUsed: true`.
* `GET /api/v1/resources/{id}/schedule?date=YYYY-MM-DD` (date interpreted in the campus zone; returns active blocks and open intervals for that day; for labs, includes child-seat occupancy; booker identities shown only to `ADMIN`, the booking's owner, or `FACULTY` for club requests)

### Bookings
* `POST /api/v1/bookings/holds` (requires `Idempotency-Key` header; body `{ "resourceId", "startTime", "endTime", "purpose" }`; returns `201 Created` or `409 Conflict` with conflict details)
* `POST /api/v1/bookings/{id}/confirm` (owner only; moves to `CONFIRMED` or, for `CLUB_LEAD`, `PENDING_APPROVAL`)
* `POST /api/v1/bookings/{id}/cancel` (owner or `ADMIN`; optional `{ "reason": "..." }`)
* `GET /api/v1/bookings/{id}/qr-pass` (booking owner or `ADMIN`; `CONFIRMED` bookings only; returns HMAC-signed `qrToken`, 8-char `manualCode`, and standalone `<svg>` QR image)
* `GET /api/v1/bookings/me` (paginated, filterable by `status` and `from`/`to`)

### Security Occupancy & QR Verification
* `GET /api/v1/security/occupancy/active?at=...&type=...` (`SECURITY`, `ADMIN`; lists active reservations overlapping `at` with full reserver identity and check-in status)
* `GET /api/v1/security/rooms/{resourceId}/occupancy?at=...` and `GET /api/v1/security/rooms/by-code/{code}/occupancy?at=...` (`SECURITY`, `ADMIN`; returns current occupants including child seats for labs, plus next 12 hours upcoming)
* `POST /api/v1/security/verify-qr` (`SECURITY`, `ADMIN`; verifies `qrToken` or `(bookingId, manualCode)` via constant-time HMAC-SHA256, checks status/`expectedResourceId` (child seat passes match parent lab)/time window with 15m check-in grace, optionally records check-in, and appends `QR_VERIFIED`, `BOOKING_CHECKED_IN`, or `QR_VERIFICATION_FAILED` audit events)

### Faculty Approvals & Preemption
* `GET /api/v1/approvals/pending` (`FACULTY`, `ADMIN`; ordered by `start_time`)
* `POST /api/v1/approvals/{bookingId}/approve` (`FACULTY`, `ADMIN`)
* `POST /api/v1/approvals/{bookingId}/reject` (`FACULTY`, `ADMIN`, body: `{ "reason": "..." }`)
* `POST /api/v1/bookings/preempt-and-book` (`FACULTY`, `ADMIN`; requires `Idempotency-Key`; body: `{ "resourceId", "startTime", "endTime", "purpose", "preemptionReason", "expectedPreemptedBookingIds": [...] }`). Locks the lab, runs Step A, and computes the actual preemptable set. If it differs from `expectedPreemptedBookingIds` (e.g., a new student booking appeared after the faculty member viewed the conflicts), it returns `409 PREEMPTION_SET_CHANGED` with the current set, so a client can never preempt bookings the user did not see.

### Admin & Audit
* `POST /api/v1/admin/resources` (`ADMIN`)
* `PATCH /api/v1/admin/resources/{id}` (`ADMIN`; update name/capacity/amenities or set `active = false`; deactivation returns `409` if future active bookings exist; deactivating a lab also deactivates its seats)
* `PATCH /api/v1/admin/users/{id}/role` (`ADMIN`, audited; an admin cannot demote themselves if they are the last active admin)
* `PATCH /api/v1/admin/users/{id}/active` (`ADMIN`, audited; deactivation revokes the user's refresh tokens)
* `POST /api/v1/admin/timetables/import` (`ADMIN`, `Content-Type: application/xml`, max 1 MB; validated against `timetable.xsd`; expands weekly slots into concrete `ACADEMIC_BLOCK` rows; single transaction with sorted room locks; any conflict rolls back the whole import and returns `409` with the full conflict list)
* `DELETE /api/v1/admin/timetables/{importBatchId}` (`ADMIN`; cancels all future blocks of that batch, audited; rows are status-changed, not deleted)
* `GET /api/v1/admin/audit-events` (`ADMIN`, keyset-paginated via `beforeId` + `limit` (max 100), ordered by `id DESC`, filterable by `bookingId`, `actorId`, `action`)

### Timetable XML Shape (validated by `timetable.xsd`)

```xml
<timetable semesterStart="2027-01-04" semesterEnd="2027-04-30" timezone="Asia/Kolkata">
  <slot room="CSE-LAB-302" day="MON" start="09:00" end="11:00" course="CS301" />
  <slot room="SEM-HALL-1" day="WED" start="14:00" end="15:00" course="HS201" />
  <exclusion date="2027-01-26" reason="Republic Day" />
</timetable>
```

* Wall-clock times are converted to `Instant` using the declared zone; exclusion dates are skipped.
* `room` must reference an active non-seat resource (labs are blocked as a whole, which also blocks their seats via the locking protocol).
* **XXE hardening:** the parser sets `XMLConstants.FEATURE_SECURE_PROCESSING`, `disallow-doctype-decl = true`, and empty `ACCESS_EXTERNAL_DTD` / `ACCESS_EXTERNAL_SCHEMA`; the XSD is loaded from the classpath only.

---

## 5. Python AI Service Design (`ai-parser`)

Keep this service focused, small, and easy to test.

### Endpoints
* `GET /health` -> `{ "status": "ok" }`
* `POST /v1/parse-search` (requires `X-Internal-Token`)

### Strict Pydantic Contracts

All response fields except `warnings` are nullable (omitted information stays `null`, never guessed). `resource_type` is one of the `core-api` enums, `amenities` is restricted to the shared canonical vocabulary, and unknown terms are reported in `warnings` rather than dropped silently. `core-api` maps the snake_case fields to its camelCase `parsedFilters`.

Relative-date convention (documented and covered by tests): "this <weekday>" = next occurrence within the current week (or today), "next <weekday>" = that weekday in the following calendar week. Because "next Tuesday" is commonly ambiguous, the parser always emits an `ambiguous_relative_date` warning for it.

```json
// Request  (reference_datetime is Monday, 28 Dec 2026)
{
  "query": "quiet lab with 30 PCs and projector next Tuesday 2 to 4 pm",
  "reference_datetime": "2026-12-28T10:00:00+05:30",
  "timezone": "Asia/Kolkata"
}

// Response
{
  "resource_type": "LAB",
  "min_capacity": 30,
  "amenities": ["projector", "computers"],
  "start_time": "2027-01-05T14:00:00+05:30",
  "end_time": "2027-01-05T16:00:00+05:30",
  "warnings": [
    "unrecognized_term: quiet",
    "ambiguous_relative_date: 'next Tuesday' interpreted as 2027-01-05, not 2026-12-29"
  ]
}
```

### Implementation Options (Pick One)
* **Option A (Deterministic Local Parser, Zero API Cost):** Rule-based extractor + synonym map (for `resource_type` and `amenities`) + `dateparser` / regex for relative dates and time ranges. Fast (typically single-digit milliseconds), zero external keys, 100% deterministic in CI.
* **Option B (Single Structured-Output LLM Call):** One constrained JSON-schema call to a fast model (e.g., Gemini Flash) at temperature 0, strictly validated by Pydantic v2 with post-checks (`end_time > start_time`, max duration 8 hours, whitelisted amenities). The provider call gets an internal budget of **1.5 seconds** (strictly less than `core-api`'s 2-second timeout); on provider error, timeout, or validation failure it falls back to the Option A parser, so `ai-parser` itself still answers in time. CI tests mock the provider so they stay deterministic.

---

## 6. Repository Layout

```text
campus-slot/
├── core-api/
│   ├── pom.xml
│   ├── Dockerfile
│   └── src/
│       ├── main/
│       │   ├── java/com/campusslot/
│       │   │   ├── auth/          # SecurityFilterChain, JWT + refresh tokens, RBAC
│       │   │   ├── resource/      # Entities, parent-child queries, search
│       │   │   ├── booking/       # Locking, holds, state machine, idempotency, sweeper
│       │   │   ├── approval/      # Club approvals, faculty preemption
│       │   │   ├── timetable/     # XSD validation, hardened XML parser, batch import
│       │   │   ├── audit/         # AuditService, keyset pagination queries
│       │   │   ├── ai/            # RestClient wrapper, timeout, fallback
│       │   │   └── common/        # ProblemDetail exception handler, DTOs, clock/timezone config
│       │   └── resources/
│       │       ├── db/migration/  # Flyway SQL (V1..Vn)
│       │       └── xsd/           # timetable.xsd
│       └── test/                  # JUnit 5 + Testcontainers integration tests
├── ai-parser/
│   ├── pyproject.toml
│   ├── Dockerfile
│   ├── app/
│   │   ├── main.py
│   │   ├── schemas.py
│   │   ├── vocabulary.py          # Canonical resource types + amenity synonyms
│   │   └── parser.py
│   └── tests/                     # Pytest golden-case parsing suite
├── web-client/                    # Minimal HTML/CSS/JS demo client + nginx.conf
├── db/init/                       # Superuser init script: roles, btree_gist, default privileges
├── load-tests/                    # k6 contention and mixed-load scripts
├── .github/workflows/ci.yml       # Maven test + Pytest on push/PR
├── docker-compose.yml
└── README.md
```

---

## 7. Phased Build Roadmap

### Phase 1: Foundation, Schema, & RBAC (Days 1-5)
* Set up `docker-compose.yml` (PostgreSQL 16, `core-api`, `ai-parser`, `nginx` + `web-client`) with `db/init/` run as the superuser to: create `campus_migrator` and `campus_app`, `CREATE EXTENSION btree_gist`, and grant `campus_app` only `CONNECT` and schema `USAGE`. Secrets (DB passwords, JWT signing key, internal token) come from environment variables / `.env`, never committed.
* Write Flyway migrations: `users`, `resources` (with parent-is-lab composite FK), `bookings` (with `btree_gist` exclusion constraint and indexes), `idempotency_keys`, `audit_events` (with `REVOKE`/`GRANT` and immutability triggers), `refresh_tokens`, explicit per-table grants for `campus_app`, and seed data (sample labs, seats, rooms, one account per role).
* Implement Spring Security auth (register/login/refresh/logout), BCrypt hashing, role annotations (`@PreAuthorize`), and `ProblemDetail` global error handling.
* Implement resource management and structured availability search.
* **Exit check:** App boots with `hibernate.ddl-auto=validate` as `campus_app`; Swagger UI works; RBAC tests confirm role boundaries; a test confirms `campus_app` cannot run DDL.

### Phase 2: Concurrency Engine, Workflows, & Audit Trail (Days 6-12)
* Implement two-phase hold + confirm flow with the `Idempotency-Key` insert-first protocol and hash validation.
* Implement parent-child `FOR UPDATE` lock ordering, on-demand expired-hold sweep (Step A), confirm-vs-expiry handling, and the `@Scheduled` sweeper (holds + stale approvals).
* Implement state machine transitions, quotas and general booking rules, club approval/rejection flow, and atomic faculty `preempt-and-book` with `expectedPreemptedBookingIds`.
* Wire the transactional `AuditService` into every mutation and add keyset-paginated `GET /api/v1/admin/audit-events`.
* **Exit check:** Testcontainers suite passes for concurrent same-seat races, concurrent lab-vs-seat races, concurrent duplicate `Idempotency-Key` requests, confirm racing the sweeper, a student hitting the quota from two parallel requests, and DB-level rejection of `UPDATE`/`DELETE`/`TRUNCATE` on `audit_events`.

### Phase 3: XML Timetable Import, Hibernate Tuning, & FastAPI Parser (Days 13-18)
* Write `timetable.xsd` and `POST /api/v1/admin/timetables/import` with hardened parsing, weekly-slot expansion, JDBC-batched inserts, sorted room locks, and transactional rollback on invalid XML or conflicts (include an XXE payload test).
* Enable Hibernate SQL logging/statistics in a test profile; fix any N+1 queries on resource/schedule/audit/approval endpoints using `JOIN FETCH` or DTO projections and record query counts.
* Build `ai-parser` (`POST /v1/parse-search`) with Pydantic validation and 15-20 Pytest cases (relative dates incl. the "next weekday" convention, ambiguous queries, invalid ranges, unknown amenities, prompt-injection attempts).
* Integrate `RestClient` in `core-api` with a 2-second timeout and fallback behavior; test fallback with WireMock (delayed response, 5xx, malformed body) and by stopping the `ai-parser` container in an integration test.
* **Exit check:** Full end-to-end smart search works when `ai-parser` is up and degrades cleanly when `ai-parser` is down.

### Phase 4: Load Testing, Minimal Demo UI, CI, & Deployment (Days 19-24)
* Write k6 contention script (50 concurrent virtual users, each a distinct seeded student with its own `Idempotency-Key`, targeting the same seat; plus a lab-vs-seat variant) and a mixed read/write script; capture actual throughput, p95 latency, and zero double-booking assertions.
* Build a minimal single-page HTML/CSS/JS client covering login, availability search, hold/confirm countdown, club approval queue, and audit log viewer.
* Add GitHub Actions CI running Maven tests (with Testcontainers; Docker is available on `ubuntu-latest` runners) and Pytest.
* Deploy containers to a cloud host and document architecture, trade-offs, and measured test results in `README.md`. Before choosing a managed Postgres, confirm the provider allows `btree_gist` and creating a second login role; otherwise run Postgres as a container (e.g., on EC2) so the split-role design is preserved.

---

## 8. Verification Plan (Resume Evidence to Collect)

Every resume bullet should come directly from reproducible tests in the repo:

1. **Zero double-booking proof:** JUnit + Testcontainers concurrency tests (50 threads, distinct users, on one seat; simultaneous whole-lab and child-seat requests) plus k6 contention output showing `1 x 201 Created`, `49 x 409 Conflict`, and a verification query returning 0 overlapping active pairs in PostgreSQL, covering both same-resource overlaps and lab-vs-child-seat overlaps.
2. **Audit immutability proof:** Automated integration test connecting as `campus_app` and asserting that `UPDATE audit_events`, `DELETE FROM audit_events`, and `TRUNCATE audit_events` fail with PostgreSQL `insufficient_privilege` (`42501`).
3. **Hibernate N+1 elimination proof:** Test assertions using Hibernate `Statistics.getPrepareStatementCount()` comparing naive lazy loading vs. optimized `JOIN FETCH` / DTO projection queries.
4. **Fault-tolerance proof:** Integration test killing `ai-parser` or injecting timeouts via WireMock and asserting `smart-search` responds within the timeout budget (2 s + local query time) with `fallbackUsed: true`.
5. **Parser accuracy proof:** Pytest suite covering normal, edge-case, and adversarial natural-language queries against strict Pydantic output assertions.
6. **Idempotency proof:** Integration test firing the same `Idempotency-Key` concurrently and asserting exactly one booking row and identical responses, plus a reused key with a different payload returning `422`.
