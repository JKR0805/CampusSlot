# CampusSlot — Campus Resource Booking & Governance Platform

A backend-focused room, lab, and lab-seat reservation system built with **Java 21, Spring Boot 3.3, PostgreSQL 16 (`btree_gist`), Flyway, and a stateless Python 3.12 FastAPI query parser**.

It enforces strict RBAC across 6 roles (`STUDENT`, `CLUB_REP`, `FACULTY`, `LAB_INCHARGE`, `SECURITY`, `ADMIN`), 09:00–18:00 IST operating hours, hierarchical concurrency (whole lab vs. individual seat), race-free idempotency, multi-session club accounts, lab in-charge and admin approval workflows, lab in-charge preemption, XXE-hardened XSD timetable imports, DB-enforced audit immutability, physical room lock tracking, check-out, and HMAC-signed QR reservation passes.

---

## Architecture

| Component | Stack | Role |
| :--- | :--- | :--- |
| **`core-api`** | Java 21, Spring Boot 3.3, Spring Security, JPA / Hibernate 6, Flyway, ZXing, springdoc-openapi | Owns PostgreSQL; enforces RBAC, locking, workflows, QR passes, timetable import, audit log; calls `ai-parser` with a 2s timeout and keyword fallback |
| **`ai-parser`** | Python 3.12, FastAPI, Pydantic v2, `tzdata` | Stateless `POST /v1/parse-search` translating natural-language queries to validated JSON filters (internal Docker network only, protected by `X-Internal-Token`) |
| **`postgres`** | PostgreSQL 16 (`btree_gist`) | GiST temporal exclusion constraints, composite FK ensuring `LAB_SEAT` parents are `LAB`s, immutability triggers on `audit_events`, split roles (`campus_migrator` vs least-privilege `campus_app`) |
| **`web-client`** | HTML, CSS, vanilla JS, `nginx:1.27-alpine` | Same-origin reverse proxy to `core-api` (`/api/`, `/swagger-ui/`); in-memory JWT access tokens + `HttpOnly; SameSite=Strict` rotating refresh cookie |

See [docs/PLAN.md](docs/PLAN.md) for the full design specification and [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) for the production deployment, HTTPS, backup, and operations guide.

---

## Prerequisites & Environment Setup (`.env`)

### 1. Install Prerequisites

| Tool | Required For | Windows (`winget`) | macOS (`brew`) / Linux |
| :--- | :--- | :--- | :--- |
| **Docker Desktop** | `docker compose` stack & Testcontainers integration tests | `winget install Docker.DockerDesktop` | `brew install --cask docker` (or Docker Engine on Linux) |
| **JDK 21** | Running `core-api` / Maven tests locally *(Maven itself is bundled via `./mvnw`)* | `winget install EclipseAdoptium.Temurin.21.JDK` | `brew install --cask temurin@21` |
| **`uv`** | Managing Python 3.12 + dependencies for `ai-parser` | `winget install astral-sh.uv` | `curl -LsSf https://astral.sh/uv/install.sh \| sh` |
| **`k6`** *(optional)* | Running contention & mixed-load scripts in `load-tests/` | `winget install k6.k6` | `brew install k6` |

*(If you only want to run the app with Docker Compose, **Docker Desktop** is all you need.)*

### 2. Generate `.env` with Fresh Random Secrets

All secrets in `.env` are **self-generated local values** — you do not need any external API keys, cloud accounts, or OpenAI/Gemini tokens (the included `ai-parser` runs deterministically with zero external calls).

**Windows PowerShell (1 command):**
```powershell
function New-Secret([int]$bytes) {
  $b = New-Object byte[] $bytes
  [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b)
  ([Convert]::ToBase64String($b) -replace '[+/=]', '')
}
@"
POSTGRES_DB=campusslot
POSTGRES_USER=postgres
POSTGRES_PASSWORD=$(New-Secret 24)
CAMPUS_MIGRATOR_PASSWORD=$(New-Secret 24)
CAMPUS_APP_PASSWORD=$(New-Secret 24)
JWT_SECRET=$(New-Secret 48)
JWT_COOKIE_SECURE=false
AI_PARSER_INTERNAL_TOKEN=$(New-Secret 24)
CAMPUSSLOT_TIMEZONE=Asia/Kolkata
CAMPUSSLOT_ALLOWED_EMAIL_DOMAINS=vnrvjiet.in
"@ | Set-Content -Encoding ascii .env
```

**macOS / Linux Bash (1 command):**
```bash
cat > .env <<EOF
POSTGRES_DB=campusslot
POSTGRES_USER=postgres
POSTGRES_PASSWORD=$(openssl rand -hex 20)
CAMPUS_MIGRATOR_PASSWORD=$(openssl rand -hex 20)
CAMPUS_APP_PASSWORD=$(openssl rand -hex 20)
JWT_SECRET=$(openssl rand -base64 48 | tr -d '\n')
JWT_COOKIE_SECURE=false
AI_PARSER_INTERNAL_TOKEN=$(openssl rand -hex 24)
CAMPUSSLOT_TIMEZONE=Asia/Kolkata
CAMPUSSLOT_ALLOWED_EMAIL_DOMAINS=vnrvjiet.in
EOF
```

### 3. `.env` Variable Reference

| Variable | Constraint / Default | Purpose |
| :--- | :--- | :--- |
| `POSTGRES_DB` | `campusslot` | Database name created on first Postgres container boot |
| `POSTGRES_USER` | `postgres` | Superuser role used once by `db/init/01-init-roles.sh` |
| `POSTGRES_PASSWORD` | Random string | Superuser password (re-changing after first boot requires `docker compose down -v`) |
| `CAMPUS_MIGRATOR_PASSWORD` | Random string | Password for `campus_migrator` (runs Flyway DDL migrations) |
| `CAMPUS_APP_PASSWORD` | Random string | Password for `campus_app` (least-privilege runtime DB role) |
| `JWT_SECRET` | **>= 32 bytes** | Signs HS256 access tokens and derives the HMAC key for QR reservation passes |
| `JWT_COOKIE_SECURE` | `false` locally, **`true` in HTTPS prod** | Sets the `Secure` attribute on the `HttpOnly` refresh cookie |
| `AI_PARSER_INTERNAL_TOKEN` | Random string | Shared `X-Internal-Token` secret between `core-api` and internal-only `ai-parser` |
| `CAMPUSSLOT_TIMEZONE` | IANA TZ (`Asia/Kolkata`) | Interprets daily schedules, timetable wall-clock times, and relative dates in `ai-parser` |
| `CAMPUSSLOT_ALLOWED_EMAIL_DOMAINS` | Comma-separated (`vnrvjiet.in, etc`) | Domains permitted for self-registration via `POST /api/v1/auth/register` |

---

## Quickstart (Docker Compose)

```bash
docker compose up -d --build
```

Open:
- **Demo Web Client:** `http://localhost:3000`
- **Swagger UI:** `http://localhost:3000/swagger-ui.html`
- **OpenAPI JSON:** `http://localhost:3000/v3/api-docs`

### Seeded Demo Accounts (password: `Campus@123`)

| Role | Email | Capabilities |
| :--- | :--- | :--- |
| `STUDENT` | `student@vnrvjiet.in`, `student2@vnrvjiet.in` | Selects a workstation inside a grouped lab (`LAB_SEAT` only, max 2 active, 2h max, 7d ahead, 09:00–18:00) → requires parent `LAB_INCHARGE` approval; views read-only Empty Classrooms |
| `CLUB_REP` | `roboticsclub@vnrvjiet.in` | Shared single club account supporting multiple concurrent login sessions; books `CLASSROOM`, `LAB`, `SEMINAR_HALL` with mandatory `purpose` → requires `ADMIN` approval |
| `FACULTY` | `faculty@vnrvjiet.in` | Books `CLASSROOM`, `LAB`, `SEMINAR_HALL` with mandatory `purpose` → requires `ADMIN` approval (cannot approve/reject or preempt) |
| `LAB_INCHARGE` | `cselabincharge@vnrvjiet.in`, `ecelabincharge@vnrvjiet.in` | Approves/rejects `STUDENT` seat requests for their assigned lab, preempts student seats in their lab when needed, and books rooms (Admin-approved) |
| `SECURITY` | `security@vnrvjiet.in` | Dedicated Security Desk only (no Explore/Bookings): verifies QR passes / manual codes, records check-in (auto-unlocks door) & check-out (releases remaining slot + optional door lock), toggles physical room lock status, inspects live occupancy |
| `ADMIN` | `admin@vnrvjiet.in` | Full Admin Console: users, rooms/labs (with Lab In-Charge assignment & auto-seat generation), maintenance blocks, XML timetable imports (`faculty` label), all approvals, security desk, and keyset-paginated audit log |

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
