// k6 contention test: 50 distinct students racing for the exact same lab seat
// Run: k6 run -e BASE_URL=http://localhost:3000 -e SEAT_CODE=CSE-LAB-302-S01 load-tests/seat-contention.js
import http from "k6/http";
import { check } from "k6";
import { Counter } from "k6/metrics";

const createdCount = new Counter("holds_created_201");
const conflictCount = new Counter("holds_conflict_409");

export const options = {
  scenarios: {
    same_seat_race: {
      executor: "per-vu-iterations",
      vus: 50,
      iterations: 1,
      maxDuration: "30s",
    },
  },
  thresholds: {
    holds_created_201: ["count==1"],
    holds_conflict_409: ["count==49"],
  },
};

const BASE_URL = __ENV.BASE_URL || "http://localhost:3000";
const SEAT_CODE = __ENV.SEAT_CODE || "CSE-LAB-302-S01";

export function setup() {
  const tokens = [];
  const runId = Date.now();
  for (let i = 1; i <= 50; i++) {
    const email = `k6.seat.${runId}.${i}@vnrvjiet.in`;
    const password = "LoadUser@123";
    http.post(`${BASE_URL}/api/v1/auth/register`, JSON.stringify({
      email, password, fullName: `Load Student ${i}`, department: "CSE",
    }), { headers: { "Content-Type": "application/json" } });
    const login = http.post(`${BASE_URL}/api/v1/auth/login`, JSON.stringify({ email, password }), {
      headers: { "Content-Type": "application/json" },
    });
    tokens.push(login.json("accessToken"));
  }
  const res = http.get(`${BASE_URL}/api/v1/resources?bookableOnly=false&size=100`, {
    headers: { Authorization: `Bearer ${tokens[0]}` },
  });
  const seat = res.json("items").find((r) => r.code === SEAT_CODE);
  const d = new Date(Date.now() + 3 * 24 * 3600 * 1000);
  // 10:00 IST = 04:30 UTC (inside 09:00-18:00 IST campus operating hours)
  const start = new Date(Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate(), 4, 30, 0, 0));
  const end = new Date(start.getTime() + 3600 * 1000);
  return { tokens, resourceId: seat.id, startTime: start.toISOString(), endTime: end.toISOString(), runId };
}

export default function (data) {
  const token = data.tokens[__VU - 1];
  const resp = http.post(`${BASE_URL}/api/v1/bookings/holds`, JSON.stringify({
    resourceId: data.resourceId,
    startTime: data.startTime,
    endTime: data.endTime,
  }), {
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${token}`,
      "Idempotency-Key": `k6-seat-${data.runId}-${__VU}`,
    },
  });
  if (resp.status === 201) createdCount.add(1);
  if (resp.status === 409) conflictCount.add(1);
  check(resp, { "status is 201 or 409": (r) => r.status === 201 || r.status === 409 });
}
