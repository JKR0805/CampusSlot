# CampusSlot - Campus Resource Booking & Governance Platform

[![CI/CD](https://github.com/JKR0805/CampusSlot/actions/workflows/ci.yml/badge.svg)](https://github.com/JKR0805/CampusSlot/actions/workflows/ci.yml)

A backend-focused campus room, lab, and workstation reservation platform built with **Java 21, Spring Boot 3.3, PostgreSQL 16 (`btree_gist`), Flyway, Bucket4j, and a stateless Python 3.12 FastAPI query parser**.

CampusSlot enforces strict RBAC across 6 roles (`STUDENT`, `CLUB_REP`, `FACULTY`, `LAB_INCHARGE`, `SECURITY`, `ADMIN`), 9:00 AM - 6:00 PM IST operating hours, database-enforced temporal exclusion constraints, parent-lab hierarchical row locking, race-free idempotency, multi-session club accounts, Lab In-Charge approvals with Admin override, XXE-hardened XSD timetable imports, DB-enforced append-only audit immutability, physical room lock tracking, check-in/check-out, and HMAC-signed QR access passes.

See [docs/PLAN.md](docs/PLAN.md) for the design specification, [docs/DEPLOYMENT.md](docs/DEPLOYMENT.md) for the production HTTPS/backup runbook, and [docs/LOAD_TESTS.md](docs/LOAD_TESTS.md) for k6 contention baselines.

---

## System Architecture & CI/CD Pipeline

```mermaid
flowchart LR
    subgraph Client["Web Client (Mobile-First)"]
        UI["Vanilla HTML/CSS/JS<br/>nginx:1.27-alpine (:3000)<br/>Rate Limit + X-Request-Id"]
    end

    subgraph Runtime["Docker Internal Network"]
        API["core-api<br/>Java 21 / Spring Boot 3.3 (:8080)<br/>Bucket4j + JWT + Actuator Probes"]
        AI["ai-parser<br/>Python 3.12 / FastAPI (:8000)<br/>X-Internal-Token + Graceful SIGTERM"]
        DB[("PostgreSQL 16.6 (btree_gist)<br/>EXCLUDE USING gist + FOR UPDATE<br/>campus_migrator vs campus_app")]
    end

    subgraph CICD["GitHub Actions CI/CD"]
        J1["Java 21 + Testcontainers<br/>50-thread race, N+1, WireMock, E2E"]
        J2["Python 3.12<br/>Ruff + 24 Golden Parser Tests"]
        J3["Buildx Image Builds<br/>+ Compose Validation"]
        DEP["Gated main Deploy<br/>+ /actuator/health/readiness Smoke"]
    end

    UI -->|"/api/*, /actuator/health"| API
    API -->|"HTTP/1.1 <= 2s timeout<br/>fallback -> keyword search"| AI
    API -->|"Transactional DML + Audit"| DB
    J1 --> DEP
    J2 --> DEP
    J3 --> DEP
```

---

## Relational Data Model

```mermaid
erDiagram
    USERS ||--o{ BOOKINGS : creates
    USERS ||--o{ REFRESH_TOKENS : owns
    USERS ||--o{ RESOURCES : "incharge_user_id (LAB only)"
    RESOURCES ||--o{ RESOURCES : "parent_id (LAB -> LAB_SEAT)"
    RESOURCES ||--o{ BOOKINGS : "resource_id (GiST no-overlap)"
    BOOKINGS ||--o{ AUDIT_EVENTS : "append-only ledger (42501)"
    USERS ||--o{ IDEMPOTENCY_KEYS : scopes

    USERS {
        bigint id PK
        varchar email UK
        varchar role "STUDENT|CLUB_REP|FACULTY|LAB_INCHARGE|SECURITY|ADMIN"
        boolean active
    }
    RESOURCES {
        bigint id PK
        bigint parent_id FK "Composite FK -> LAB only"
        varchar code UK
        varchar resource_type "CLASSROOM|LAB|SEMINAR_HALL|LAB_SEAT"
        bigint incharge_user_id FK
        varchar lock_status "LOCKED|UNLOCKED"
        text[] amenities
    }
    BOOKINGS {
        bigint id PK
        bigint resource_id FK "EXCLUDE USING gist (resource_id, tstzrange)"
        bigint user_id FK
        timestamptz start_time
        timestamptz end_time
        varchar status "HELD|PENDING_APPROVAL|CONFIRMED|COMPLETED|..."
        uuid qr_nonce "HMAC-SHA256 pass nonce"
        timestamptz checked_in_at
        timestamptz checked_out_at
    }
    REFRESH_TOKENS {
        bigint id PK
        bigint user_id FK
        uuid family_id "Isolated multi-session family"
        varchar token_hash UK
        timestamptz revoked_at
    }
    IDEMPOTENCY_KEYS {
        bigint id PK
        bigint user_id FK
        varchar key_value
        varchar request_hash
        int response_status
    }
    AUDIT_EVENTS {
        bigint id PK
        bigint booking_id FK
        bigint actor_id
        varchar actor_role
        varchar action
        varchar from_status
        varchar to_status
        timestamptz created_at
    }
```

---

## Prerequisites & Environment Setup (`.env`)

| Tool | Required For | Windows (`winget`) | macOS (`brew`) / Linux |
| :--- | :--- | :--- | :--- |
| **Docker Desktop** | `docker compose` stack & Testcontainers integration tests | `winget install Docker.DockerDesktop` | `brew install --cask docker` |
| **JDK 21** | Running `core-api` / Maven tests locally *(Maven bundled via `./mvnw`)* | `winget install EclipseAdoptium.Temurin.21.JDK` | `brew install --cask temurin@21` |
| **`uv`** | Python 3.12 + Ruff + Pytest for `ai-parser` | `winget install astral-sh.uv` | `curl -LsSf https://astral.sh/uv/install.sh \| sh` |
| **`k6`** *(optional)* | Contention & mixed-load scripts in `load-tests/` | `winget install k6.k6` | `brew install k6` |

### Generate `.env` (Required - Fail-Fast Secrets)

All secrets are self-generated local values (no external API keys required). `core-api` fails startup immediately if `JWT_SECRET` (< 32 bytes or placeholder), `AI_PARSER_INTERNAL_TOKEN`, or DB passwords are missing outside the `test` profile.

**Windows PowerShell:**
```powershell
function New-Secret([int]$bytes) {
  $b = New-Object byte[] $bytes
  [System.Security.Cryptography.RandomNumberGenerator]::Create().GetBytes($b)
  ([Convert]::ToBase64String($b) -replace '[+/=]', '')
}
@"
SPRING_PROFILES_ACTIVE=demo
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

**macOS / Linux Bash:**
```bash
cat > .env <<EOF
SPRING_PROFILES_ACTIVE=demo
POSTGRES_DB=campusslot
POSTGRES_USER=postgres
POSTGRES_PASSWORD=$(openssl rand -hex 24)
CAMPUS_MIGRATOR_PASSWORD=$(openssl rand -hex 24)
CAMPUS_APP_PASSWORD=$(openssl rand -hex 24)
JWT_SECRET=$(openssl rand -base64 48 | tr -d '\n')
JWT_COOKIE_SECURE=false
AI_PARSER_INTERNAL_TOKEN=$(openssl rand -hex 24)
CAMPUSSLOT_TIMEZONE=Asia/Kolkata
CAMPUSSLOT_ALLOWED_EMAIL_DOMAINS=vnrvjiet.in
EOF
```

---

## Reproducible Verification Runbook

### 1. Start the Full Local Stack (Seeded Demo Mode)
```bash
docker compose up -d --build
```
Open:
- **Web Client:** `http://localhost:3000` (displays the Public Demo banner when `SPRING_PROFILES_ACTIVE=demo`)
- **Readiness Probe:** `http://localhost:3000/actuator/health/readiness`
- **Swagger UI:** `http://localhost:3000/swagger-ui.html`

> **Profile Isolation:** Demo users, sample rooms/labs, and the 12-hour automatic demo reset run **only** when `SPRING_PROFILES_ACTIVE=demo`. Default production startup (`SPRING_PROFILES_ACTIVE=prod` or unset) ships with zero seeded demo accounts.

### 2. Run the Full Java 21 + Testcontainers PostgreSQL 16 + WireMock + E2E Suite
```bash
cd core-api
./mvnw -B test
```
Executes all unit tests, Flyway `V1`–`V4` migrations, 50-thread same-seat race, 20-thread lab-vs-seat hierarchical mutual exclusion, Hibernate `JOIN FETCH` N+1 proof (`1` SQL query vs `> 20` naive), WireMock parser timeout/503/malformed fallbacks, XXE rejection, audit immutability (`42501`), and the full multi-role E2E lifecycle suite.

### 3. Run the Python 3.12 Query Parser Lint & Golden Test Suite
```bash
cd ai-parser
uv sync
uv run ruff check .
uv run pytest -v
```

### 4. Run the k6 Contention & Mixed-Workload Scripts
See [docs/LOAD_TESTS.md](docs/LOAD_TESTS.md) for commands and the baseline recording template:
```bash
k6 run -e BASE_URL=http://localhost:3000 load-tests/seat-contention.js
k6 run -e BASE_URL=http://localhost:3000 load-tests/lab-vs-seat-contention.js
k6 run -e BASE_URL=http://localhost:3000 load-tests/mixed-workload.js
```

---

## Seeded Public Demo Accounts (`SPRING_PROFILES_ACTIVE=demo`, password: `Campus@123`)

| Role | Email | Capabilities |
| :--- | :--- | :--- |
| `STUDENT` | `student@vnrvjiet.in`, `student2@vnrvjiet.in` | Selects a workstation inside a grouped lab (`LAB_SEAT` only, max 2 active, 2h max, 9:00 AM - 6:00 PM) -> requires parent `LAB_INCHARGE` approval; views read-only Empty Classrooms |
| `CLUB_REP` | `roboticsclub@vnrvjiet.in` | Shared club account with isolated multi-session refresh token families; books `CLASSROOM`, `LAB`, `SEMINAR_HALL` with mandatory `purpose` -> requires `LAB_INCHARGE` (for labs) or `ADMIN` approval |
| `FACULTY` | `faculty@vnrvjiet.in` | Books `CLASSROOM`, `LAB`, `SEMINAR_HALL` with mandatory `purpose` -> requires `LAB_INCHARGE` (for labs) or `ADMIN` approval |
| `LAB_INCHARGE` | `cselabincharge@vnrvjiet.in`, `ecelabincharge@vnrvjiet.in` | Approves/rejects whole-lab and workstation seat requests for their assigned lab, preempts student seats in their lab, views all current bookings for their lab |
| `SECURITY` | `security@vnrvjiet.in` | Dedicated Security Desk only: verifies QR passes / manual codes, records check-in (auto-unlocks door) & check-out (releases remaining slot + optional door lock), toggles physical room door locks |
| `ADMIN` | `admin@vnrvjiet.in` | Full Admin Console (users, rooms/labs, maintenance blocks, XML timetable imports, audit log), overrides Lab In-Charge decisions, views all campus bookings, read-only QR inspection |

---

## Branch Protection Setup (`main`)

In GitHub (**Settings → Branches → Branch protection rules** for `main`), require the following status checks from `.github/workflows/ci.yml` before merge:
- `Java 21 Build, Flyway & Testcontainers Suite`
- `Python 3.12 Query Parser Lint & Pytest`
- `Container Builds & Docker Compose Validation`

---

## Verified Capabilities (Test-Grounded)
- **Temporal Integrity & Concurrency:** Verified via Testcontainers PostgreSQL 16.6 (`btree_gist` exclusion constraint + parent-lab `FOR UPDATE` locking) under 50-thread same-seat contention, 20-thread lab-vs-seat contention, same-user double-booking rejection, and concurrent duplicate `Idempotency-Key` serialization.
- **Query Performance:** Verified via Hibernate statistics (`findPendingApprovals` executes `1` SQL query with `JOIN FETCH` vs `> 20` naive queries for 20 pending approvals).
- **Fault Tolerance & Observability:** Verified via WireMock (delayed, 503, and malformed `ai-parser` responses fall back to keyword search within budget), Actuator `/actuator/health/liveness` and `/actuator/health/readiness` probes (keeping readiness `UP` when `ai-parser` is degraded), and `X-Request-Id` cross-service correlation.
- **Security & Immutability:** Verified via least-privilege `campus_app` DB role (`42501` on DDL and `audit_events` `UPDATE`/`DELETE`/`TRUNCATE`), fail-fast startup secret validation, Bucket4j + Nginx rate limiting, XXE-hardened XSD validation, and constant-time HMAC-SHA256 QR verification.
