# CampusSlot — Campus Resource Booking & Governance Platform

A backend-focused room, lab, and lab-seat reservation system built with **Java 21, Spring Boot 3.3, PostgreSQL 16 (`btree_gist`), Flyway, and a stateless Python 3.12 FastAPI query parser**.

It enforces strict RBAC across 5 roles (`STUDENT`, `CLUB_LEAD`, `FACULTY`, `SECURITY`, `ADMIN`), hierarchical concurrency (whole lab vs. individual seat), race-free idempotency, club approval workflows, faculty preemption, XXE-hardened XSD timetable imports, DB-enforced audit immutability, and HMAC-signed QR reservation passes with a Security Desk verification workflow.

---

## Architecture

| Component | Stack | Role |
| :--- | :--- | :--- |
| **`core-api`** | Java 21, Spring Boot 3.3, Spring Security, JPA / Hibernate 6, Flyway, ZXing, springdoc-openapi | Owns PostgreSQL; enforces RBAC, locking, workflows, QR passes, timetable import, audit log; calls `ai-parser` with a 2s timeout and keyword fallback |
| **`ai-parser`** | Python 3.12, FastAPI, Pydantic v2, `tzdata` | Stateless `POST /v1/parse-search` translating natural-language queries to validated JSON filters (internal Docker network only, protected by `X-Internal-Token`) |
| **`postgres`** | PostgreSQL 16 (`btree_gist`) | GiST temporal exclusion constraints, composite FK ensuring `LAB_SEAT` parents are `LAB`s, immutability triggers on `audit_events`, split roles (`campus_migrator` vs least-privilege `campus_app`) |
| **`web-client`** | HTML, CSS, vanilla JS, `nginx:1.27-alpine` | Same-origin reverse proxy to `core-api` (`/api/`, `/swagger-ui/`); in-memory JWT access tokens + `HttpOnly; SameSite=Strict` rotating refresh cookie |

See [docs/PLAN.md](docs/PLAN.md) for the full design specification.

---

## Quickstart (Docker Compose)

```bash
cp .env.example .env
docker compose up -d --build
```

Open:
- **Demo Web Client:** `http://localhost:3000`
- **Swagger UI:** `http://localhost:3000/swagger-ui.html`
- **OpenAPI JSON:** `http://localhost:3000/v3/api-docs`

### Seeded Demo Accounts (password: `Campus@123`)

| Role | Email | Capabilities |
| :--- | :--- | :--- |
| `STUDENT` | `student@campus.edu`, `student2@campus.edu` | Books `LAB_SEAT` / `STUDY_ROOM` (max 2 active, 2h max, 7d ahead), views own QR pass |
| `CLUB_LEAD` | `clublead@campus.edu` | Books rooms with mandatory `purpose` (routes to `PENDING_APPROVAL`) |
| `FACULTY` | `faculty@campus.edu` | Books rooms (`CONFIRMED`), approves/rejects club requests, atomically preempts student seat bookings on labs |
| `SECURITY` | `security@campus.edu` | Views live room occupancy with full reserver identity & verifies/checks in QR passes or manual codes (read-only on bookings) |
| `ADMIN` | `admin@campus.edu` | Resource/user management, XML timetable imports, batch cancellations, security inspection, keyset-paginated audit log |

---

## Key Engineering Highlights

1. **Split-Role Least-Privilege PostgreSQL + Append-Only Audit Log**
   - `db/init/01-init-roles.sh` creates `campus_migrator` (Flyway DDL owner) and `campus_app` (runtime DML only).
   - `campus_app` has no DDL rights, no `DELETE` on business tables, and only `SELECT, INSERT` on `audit_events` — reinforced by `BEFORE UPDATE OR DELETE` and `BEFORE TRUNCATE` triggers raising SQLState `42501`.
   - `AuditEvent` is annotated `@Immutable` and `AuditService` runs with `Propagation.MANDATORY` so audit rows commit/rollback atomically with the mutation they record.
2. **Hierarchical Concurrency & Race-Free Idempotency**
   - Same-resource overlaps are blocked by PostgreSQL `EXCLUDE USING gist (resource_id WITH =, tstzrange(start_time, end_time, '[)') WITH &&)`.
   - Cross-resource mutual exclusion (whole `LAB` vs. child `LAB_SEAT`) locks the parent `LAB` row `FOR UPDATE`, with strict global lock ordering (`users` → sorted `resources`).
   - `Idempotency-Key` claims use `INSERT ... ON CONFLICT DO NOTHING RETURNING id` so concurrent duplicates serialize on the unique index; payload mismatches return `422`.
3. **`SECURITY` Role & Cryptographic QR Verification**
   - Confirming or approving a booking mints a `qr_nonce` (retained even after cancellation/preemption so revoked passes report `BOOKING_CANCELLED` / `BOOKING_PREEMPTED` rather than "forged").
   - Passes contain a constant-time HMAC-SHA256 token (`CS1.<bookingId>.<nonce>.<sig>`), an 8-char manual fallback code, and a server-rendered SVG QR image (`com.google.zxing`).
   - Scanning a child `LAB_SEAT` pass at its parent `LAB` door is accepted; `SECURITY` can inspect live occupancy campus-wide and record check-ins atomically.
4. **XXE-Hardened XSD Timetable Import**
   - Validates XML payloads (max 1 MB) against classpath `xsd/timetable.xsd` with `disallow-doctype-decl=true`, external DTD/schema/entity access disabled.
   - Uses `bookings_id_seq INCREMENT BY 50` with Hibernate JDBC batching and rolls back the entire import on any intra-XML or DB conflict.
5. **Fault-Tolerant Smart Search**
   - `core-api` calls `ai-parser` over HTTP/1.1 with a strict timeout budget (`<= 2s`). Any timeout, 5xx, malformed JSON, or connection failure falls back seamlessly to keyword matching with `fallbackUsed: true`.

---

## Reproducible Verification

### Core API (Java 21 + Testcontainers PostgreSQL 16 + WireMock)
```bash
cd core-api
./mvnw -B test
```

### AI Query Parser (Python 3.12 + `uv` + Pytest)
```bash
cd ai-parser
uv sync
uv run pytest -v
```

### Load Testing (k6)
```bash
k6 run -e BASE_URL=http://localhost:3000 load-tests/seat-contention.js
k6 run -e BASE_URL=http://localhost:3000 load-tests/lab-vs-seat-contention.js
k6 run -e BASE_URL=http://localhost:3000 load-tests/mixed-workload.js
```

### Measured Verification Results (Local Testcontainers Run)
- **Zero double-booking (50-thread same-seat race):** `1 × 201 Created`, `49 × 409 Conflict`, `0` overlapping active DB rows.
- **Hierarchical mutual exclusion (20-thread lab vs. seat race):** Strict mutual exclusion verified with `0` cross-level overlaps.
- **Audit immutability & DDL denial (`campus_app`):** `UPDATE`, `DELETE`, `TRUNCATE` on `audit_events` and `CREATE/DROP TABLE` all rejected with PostgreSQL SQLState `42501`.
- **Hibernate N+1 elimination (`N = 20` pending approvals):** `41` SQL statements (naive lazy traversal) → **`1`** SQL statement (`JOIN FETCH`).
- **AI parser accuracy:** `21 / 21` golden Pytest cases passing (including relative-date ambiguity warnings, invalid/>8h ranges, prompt-injection/XSS resilience, and `X-Internal-Token` enforcement).
- **Fault tolerance (WireMock):** 3000 ms delayed parser, HTTP 503, and malformed JSON all trigger `fallbackUsed: true` within the timeout budget.
