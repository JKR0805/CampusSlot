# Reproducible Load-Test Baseline (k6)

CampusSlot includes three k6 scripts in [`load-tests/`](../load-tests/) to reproduce contention and mixed-workload latency baselines on demand.

## Prerequisites
1. Start the full stack locally (with `RATE_LIMIT_ENABLED=false` in `.env` during load benchmarks so synthetic 50-VU bursts from `127.0.0.1` measure PostgreSQL locking throughput rather than IP throttling):
   ```bash
   RATE_LIMIT_ENABLED=false docker compose up -d --build
   ```
2. Install [k6](https://k6.io/docs/get-started/installation/).

## Commands

### 1. 50-VU Same-Seat Contention (`seat-contention.js`)
Proves that 50 concurrent students racing for the exact same `LAB_SEAT` and time window produce **exactly 1 `HTTP 201`** and **49 `HTTP 409`** with zero overlapping rows in PostgreSQL.
```bash
k6 run -e BASE_URL=http://localhost:3000 -e SEAT_CODE=CSE-LAB-302-S01 load-tests/seat-contention.js
```

### 2. 20-VU Hierarchical Lab vs. Child-Seat Contention (`lab-vs-seat-contention.js`)
Proves strict mutual exclusion between whole-`LAB` holds and child `LAB_SEAT` holds under parent-row locking (`FOR UPDATE`).
```bash
k6 run -e BASE_URL=http://localhost:3000 -e LAB_CODE=CSE-LAB-302 load-tests/lab-vs-seat-contention.js
```

### 3. Mixed 80/20 Read/Write Workload (`mixed-workload.js`)
Measures p50/p95/p99 latency under 15 sustained virtual users running 80% resource availability reads and 20% hold → confirm → cancel writes.
```bash
k6 run -e BASE_URL=http://localhost:3000 load-tests/mixed-workload.js
```

## Post-Run PostgreSQL Integrity Verification
After running contention scripts, verify zero overlapping active intervals exist:
```sql
SELECT COUNT(*) AS overlapping_pairs
FROM bookings b1
JOIN bookings b2 ON b1.id < b2.id AND b1.resource_id = b2.resource_id
WHERE b1.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK', 'MAINTENANCE_BLOCK')
  AND b2.status IN ('HELD', 'PENDING_APPROVAL', 'CONFIRMED', 'ACADEMIC_BLOCK', 'MAINTENANCE_BLOCK')
  AND tstzrange(b1.start_time, b1.end_time, '[)') && tstzrange(b2.start_time, b2.end_time, '[)');
-- Expected: 0
```

## Baseline Recording Template

Record each local/staging run in this table for reproducible comparison:

| Run Date | Environment (CPU / RAM / OS) | Script | VUs | `201 Created` | `409 Conflict` | `http_req_duration` p50 | p95 | p99 | Overlapping DB Rows |
| :--- | :--- | :--- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| _YYYY-MM-DD_ | _e.g. 8 vCPU / 16 GB / Docker Desktop_ | `seat-contention.js` | 50 | 1 | 49 | _ms_ | _ms_ | _ms_ | 0 |
| _YYYY-MM-DD_ | _e.g. 8 vCPU / 16 GB / Docker Desktop_ | `lab-vs-seat-contention.js` | 20 | _lab XOR seats_ | _n_ | _ms_ | _ms_ | _ms_ | 0 |
| _YYYY-MM-DD_ | _e.g. 8 vCPU / 16 GB / Docker Desktop_ | `mixed-workload.js` | 15 | _n_ | _n_ | _ms_ | _ms_ | _ms_ | 0 |
