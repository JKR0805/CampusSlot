# CampusSlot — Production Deployment & Operations Guide

This guide covers deploying **CampusSlot** to a Linux server (on-premises campus VM, AWS EC2, DigitalOcean, Hetzner, etc.) with **Docker Compose + HTTPS**, as well as connecting to a managed PostgreSQL 16 database and handling day-2 operations (upgrades, backups, security hardening, and troubleshooting).

---

## 1. Production Architecture

```mermaid
flowchart LR
    U["Mobile & Desktop Browsers<br/>(HTTPS / Port 443)"] --> RP["TLS Reverse Proxy<br/>(Caddy or Host Nginx)"]
    RP -->|"127.0.0.1:3000"| WC["web-client<br/>(nginx:1.27-alpine)"]
    subgraph internal["Docker internal network (not publicly exposed)"]
        WC -->|"/api/*, /swagger-ui/*"| API["core-api<br/>(Java 21 / Spring Boot :8080)"]
        API -->|"X-Internal-Token"| AI["ai-parser<br/>(Python 3.12 / FastAPI :8000)"]
        API -->|"campus_app (DML) /<br/>campus_migrator (Flyway)"| DB[("PostgreSQL 16<br/>btree_gist + pgdata")]
    end
```

### Key Security Properties
- Only **ports `80` and `443`** are exposed to the network (for TLS termination and HTTP → HTTPS redirect).
- `postgres`, `core-api`, and `ai-parser` live exclusively on the private `internal` Docker network — none of them bind host ports.
- **HTTPS is required in production** for two reasons:
  1. `JWT_COOKIE_SECURE=true` marks the `HttpOnly; SameSite=Strict` refresh cookie as `Secure`.
  2. Mobile browsers only permit camera access (`navigator.mediaDevices.getUserMedia` for QR scanning on the Security Desk) over **HTTPS** (or `localhost`).

---

## 2. Server Sizing & Prerequisites

| Deployment Size | vCPU | RAM | Disk (SSD) |
| :--- | :---: | :---: | :---: |
| Single department / pilot (< 500 users) | 2 | 2 GB | 20 GB |
| Full campus (1,000–10,000 users) | 4 | 4–8 GB | 50 GB+ |

**Software needed on the server (Ubuntu 24.04 LTS recommended):**
- Docker Engine + Docker Compose v2 (`docker compose version`)
- Caddy (recommended for zero-config Let's Encrypt HTTPS) **or** Nginx + Certbot
- A DNS `A` record pointing your campus subdomain (e.g., `slots.vnrvjiet.in`) to the server's IP

### Install Docker & Caddy (Ubuntu 24.04)

```bash
# 1. Install Docker Engine + Compose plugin
curl -fsSL https://get.docker.com | sudo sh
sudo usermod -aG docker $USER
# Log out and back in so docker group membership takes effect

# 2. Install Caddy (automatic Let's Encrypt TLS)
sudo apt-get update
sudo apt-get install -y debian-keyring debian-archive-keyring apt-transport-https curl
curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/gpg.key' | sudo gpg --dearmor -o /usr/share/keyrings/caddy-stable-archive-keyring.gpg
curl -1sLf 'https://dl.cloudsmith.io/public/caddy/stable/debian.deb.txt' | sudo tee /etc/apt/sources.list.d/caddy-stable.list
sudo apt-get update && sudo apt-get install -y caddy

# 3. Firewall (allow SSH, HTTP, HTTPS only)
sudo ufw allow OpenSSH
sudo ufw allow 80/tcp
sudo ufw allow 443/tcp
sudo ufw enable
```

---

## 3. Clone & Configure `.env`

```bash
sudo mkdir -p /opt/campusslot
sudo chown $USER:$USER /opt/campusslot
git clone <your-repo-url> /opt/campusslot
cd /opt/campusslot
```

Generate a fresh production `.env` with cryptographically random secrets:

```bash
cat > .env <<EOF
POSTGRES_DB=campusslot
POSTGRES_USER=postgres
POSTGRES_PASSWORD=$(openssl rand -hex 24)
CAMPUS_MIGRATOR_PASSWORD=$(openssl rand -hex 24)
CAMPUS_APP_PASSWORD=$(openssl rand -hex 24)
JWT_SECRET=$(openssl rand -base64 48 | tr -d '\n')
JWT_COOKIE_SECURE=true
AI_PARSER_INTERNAL_TOKEN=$(openssl rand -hex 24)
CAMPUSSLOT_TIMEZONE=Asia/Kolkata
CAMPUSSLOT_ALLOWED_EMAIL_DOMAINS=vnrvjiet.in
EOF
chmod 600 .env
```

> **Important notes on `.env`:**
> - **Never commit `.env`** (already listed in `.gitignore`).
> - **`JWT_SECRET` must be at least 32 bytes** and **kept stable** across restarts: rotating `JWT_SECRET` invalidates all active sessions and existing HMAC-signed QR passes.
> - **`JWT_COOKIE_SECURE=true`** is mandatory when serving over HTTPS. If you temporarily test over plain `http://` without TLS, browsers will silently drop `Secure` cookies unless `JWT_COOKIE_SECURE=false`.
> - **`POSTGRES_PASSWORD` / `CAMPUS_*_PASSWORD`** are applied when the `pgdata` volume is initialized on first boot. Changing them later requires updating the roles inside PostgreSQL with `ALTER ROLE`.

---

## 4. Production Compose Override (`docker-compose.prod.yml`)

Create `/opt/campusslot/docker-compose.prod.yml` so `web-client` only binds to `127.0.0.1:3000` (behind Caddy) and all containers get log rotation + memory limits:

```yaml
services:
  postgres:
    logging:
      driver: "json-file"
      options:
        max-size: "20m"
        max-file: "5"
    deploy:
      resources:
        limits:
          memory: 1g

  ai-parser:
    logging:
      driver: "json-file"
      options:
        max-size: "10m"
        max-file: "3"
    deploy:
      resources:
        limits:
          memory: 512m

  core-api:
    environment:
      JAVA_TOOL_OPTIONS: "-XX:MaxRAMPercentage=75.0 -XX:+UseG1GC"
      JWT_COOKIE_SECURE: "true"
    logging:
      driver: "json-file"
      options:
        max-size: "20m"
        max-file: "5"
    deploy:
      resources:
        limits:
          memory: 1536m

  web-client:
    ports: !override
      - "127.0.0.1:3000:80"
    logging:
      driver: "json-file"
      options:
        max-size: "10m"
        max-file: "3"
```

Start the stack:

```bash
cd /opt/campusslot
docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d --build
docker compose ps
```

Verify all 4 services report `healthy` / `running`:

```bash
curl -fsS http://127.0.0.1:3000/api/v1/auth/refresh -i | head -n 5
# Expected: HTTP/1.1 401 (proves nginx -> core-api proxy is live)
```

---

## 5. Configure HTTPS with Caddy

Replace `/etc/caddy/Caddyfile` with your domain (e.g. `slots.vnrvjiet.in`):

```caddyfile
slots.vnrvjiet.in {
    encode gzip zstd

    header {
        Strict-Transport-Security "max-age=31536000; includeSubDomains"
        X-Content-Type-Options "nosniff"
        X-Frame-Options "DENY"
        Referrer-Policy "strict-origin-when-cross-origin"
        Permissions-Policy "camera=(self), microphone=(), geolocation=()"
    }

    # Optional: disable public Swagger UI in production
    @swagger path /swagger-ui* /v3/api-docs*
    respond @swagger 404

    reverse_proxy 127.0.0.1:3000
}
```

Reload Caddy:

```bash
sudo systemctl reload caddy
sudo systemctl status caddy
```

Caddy automatically obtains and renews a Let's Encrypt TLS certificate. Open `https://slots.vnrvjiet.in` — mobile camera QR scanning on the Security Desk will now work on iOS/Android/Chrome!

---

## 6. First-Time Production Hardening (Mandatory)

Flyway migrations `V2`–`V4` seed demo accounts with password `Campus@123` so local demos work out of the box. **Immediately after first boot in production:**

1. Sign in as `admin@vnrvjiet.in` (`Campus@123`).
2. Open **Admin → Users** and **create your real institutional Admin account** (e.g. `itadmin@vnrvjiet.in`) with a strong password.
3. Sign out and sign back in as your new real Admin account.
4. **Deactivate all seeded demo accounts** (`admin@vnrvjiet.in`, `student@vnrvjiet.in`, `student2@vnrvjiet.in`, `roboticsclub@vnrvjiet.in`, `faculty@vnrvjiet.in`, `cselabincharge@vnrvjiet.in`, `ecelabincharge@vnrvjiet.in`, `security@vnrvjiet.in`).
5. Create real accounts for your **Lab In-Charges**, **Security Desk staff**, **Club Reps**, and **Faculty** (students can self-register with `@vnrvjiet.in` emails).
6. Open **Admin → Rooms & Labs**, add your real campus Classrooms, Labs (with Lab In-Charge + workstation seat counts), and Seminar Halls, and deactivate the seeded sample rooms.
7. Open **Admin → Timetable XML** to import your current semester timetable (including the optional `faculty` attribute so the Security Desk displays the lecturer and course name).

---

## 7. Option B: Using a Managed PostgreSQL 16 Database (AWS RDS / Neon / Supabase)

If you prefer a managed PostgreSQL 16 instance instead of the bundled `postgres` container:

1. Ensure the database supports the **`btree_gist`** extension (supported on AWS RDS Postgres 16, Supabase, Neon, Cloud SQL).
2. Connect once as the master/superuser and run the equivalent of `db/init/01-init-roles.sh`:
   ```sql
   CREATE EXTENSION IF NOT EXISTS btree_gist;

   CREATE ROLE campus_migrator LOGIN PASSWORD '<strong_migrator_password>';
   CREATE ROLE campus_app      LOGIN PASSWORD '<strong_app_password>';

   GRANT CONNECT ON DATABASE campusslot TO campus_migrator, campus_app;
   GRANT USAGE, CREATE ON SCHEMA public TO campus_migrator;
   GRANT USAGE ON SCHEMA public TO campus_app;

   ALTER DEFAULT PRIVILEGES FOR ROLE campus_migrator IN SCHEMA public
     GRANT SELECT, INSERT, UPDATE ON TABLES TO campus_app;
   ALTER DEFAULT PRIVILEGES FOR ROLE campus_migrator IN SCHEMA public
     GRANT USAGE, SELECT ON SEQUENCES TO campus_app;
   ```
3. In `docker-compose.prod.yml`, remove the `postgres` dependency from `core-api` and set:
   ```yaml
   SPRING_DATASOURCE_URL: "jdbc:postgresql://<db-host>:5432/campusslot?sslmode=require"
   SPRING_FLYWAY_URL: "jdbc:postgresql://<db-host>:5432/campusslot?sslmode=require"
   ```
4. Start only `ai-parser`, `core-api`, and `web-client`:
   ```bash
   docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d --build ai-parser core-api web-client
   ```
   Flyway will run `V1`–`V4` automatically using `campus_migrator`, and runtime queries will execute as least-privilege `campus_app`.

---

## 8. Day-2 Operations Runbook

### Upgrading CampusSlot (Zero Data Loss)

```bash
cd /opt/campusslot
git pull origin main
docker compose -f docker-compose.yml -f docker-compose.prod.yml up -d --build
```

- Flyway automatically runs any new `V*__*.sql` migrations on startup.
- **NEVER run `docker compose down -v` in production** — the `-v` flag deletes the `pgdata` volume!

### Automated Daily PostgreSQL Backups

Create `/opt/campusslot/backup.sh`:

```bash
#!/usr/bin/env bash
set -euo pipefail
BACKUP_DIR="/opt/campusslot/backups"
mkdir -p "$BACKUP_DIR"
STAMP=$(date -u +"%Y%m%dT%H%M%SZ")
FILE="$BACKUP_DIR/campusslot-$STAMP.sql.gz"

docker exec campusslot-postgres-1 pg_dump -U postgres -d campusslot --format=plain --no-owner | gzip > "$FILE"
# Retain 30 days of local backups
find "$BACKUP_DIR" -name "campusslot-*.sql.gz" -mtime +30 -delete
echo "Backup written: $FILE"
```

Schedule daily at 2:00 AM IST via `crontab -e`:

```cron
0 2 * * * /opt/campusslot/backup.sh >> /var/log/campusslot-backup.log 2>&1
```

*(Sync `/opt/campusslot/backups/` off-site to S3 / Backblaze B2 / institutional storage using `rclone` or `aws s3 sync`.)*

### Restoring from a Backup

```bash
# Stop core-api so no writes occur during restore
docker compose stop core-api

# Recreate empty database and restore
docker exec -i campusslot-postgres-1 psql -U postgres -c "DROP DATABASE IF EXISTS campusslot;"
docker exec -i campusslot-postgres-1 psql -U postgres -c "CREATE DATABASE campusslot;"
gunzip -c /opt/campusslot/backups/campusslot-<TIMESTAMP>.sql.gz | docker exec -i campusslot-postgres-1 psql -U postgres -d campusslot

# Start core-api again
docker compose start core-api
```

### Inspecting Logs & Health

```bash
# Container status & healthchecks
docker compose ps

# Follow core-api logs
docker compose logs -f --tail=200 core-api

# Check internal health endpoints
docker exec campusslot-core-api-1 wget -qO- http://127.0.0.1:8080/actuator/health
docker exec campusslot-ai-parser-1 python -c "import urllib.request; print(urllib.request.urlopen('http://127.0.0.1:8000/health').read().decode())"
```

---

## 9. Troubleshooting Quick Reference

| Symptom | Cause | Fix |
| :--- | :--- | :--- |
| Users signed out immediately on refresh (`401` on `/api/v1/auth/refresh`) | `JWT_COOKIE_SECURE=true` over plain HTTP, or reverse proxy not forwarding `X-Forwarded-Proto` | Serve via HTTPS (Caddy) or set `JWT_COOKIE_SECURE=false` for local HTTP-only testing |
| Security Desk camera QR scan says unavailable | Browser blocks `getUserMedia` / `BarcodeDetector` on non-HTTPS origins | Serve over HTTPS and allow `camera=(self)` in `Permissions-Policy` header |
| Smart Search falls back to keyword search (`ai_parser_unavailable_fallback_used`) | `AI_PARSER_INTERNAL_TOKEN` mismatch or `ai-parser` container unhealthy | Verify `AI_PARSER_INTERNAL_TOKEN` in `.env` and check `docker compose logs ai-parser` |
| Existing QR passes fail with `INVALID_SIGNATURE` after redeploy | `JWT_SECRET` was changed | Restore original `JWT_SECRET` in `.env` (QR HMAC keys are derived from `JWT_SECRET`) |
| `400 OUTSIDE_OPERATING_HOURS` at unexpected times | `CAMPUSSLOT_TIMEZONE` mismatch | Ensure `CAMPUSSLOT_TIMEZONE=Asia/Kolkata` in `.env` |
| Flyway fails on boot with checksum mismatch | An already-applied `V1`–`V4` migration file was edited | Never edit applied migrations; always add a new `V5__*.sql` migration |
