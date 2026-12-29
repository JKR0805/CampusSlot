// k6 hierarchical contention: faculty whole-lab holds vs. student child-seat holds
// Run: k6 run -e BASE_URL=http://localhost:3000 -e LAB_CODE=CSE-LAB-302 load-tests/lab-vs-seat-contention.js
import http from "k6/http";
import { check } from "k6";
import { Counter } from "k6/metrics";

const labWins = new Counter("lab_wins_201");
const seatWins = new Counter("seat_wins_201");

export const options = {
  scenarios: {
    lab_vs_seat: {
      executor: "per-vu-iterations",
      vus: 20,
      iterations: 1,
      maxDuration: "30s",
    },
  },
};

const BASE_URL = __ENV.BASE_URL || "http://localhost:3000";
const LAB_CODE = __ENV.LAB_CODE || "CSE-LAB-302";

export function setup() {
  const facultyLogin = http.post(`${BASE_URL}/api/v1/auth/login`, JSON.stringify({
    email: "faculty@vnrvjiet.in", password: "Campus@123",
  }), { headers: { "Content-Type": "application/json" } });
  const facultyToken = facultyLogin.json("accessToken");

  const runId = Date.now();
  const studentTokens = [];
  for (let i = 1; i <= 10; i++) {
    const email = `k6.lvs.${runId}.${i}@vnrvjiet.in`;
    const password = "LoadUser@123";
    http.post(`${BASE_URL}/api/v1/auth/register`, JSON.stringify({
      email, password, fullName: `LvS Student ${i}`, department: "CSE",
    }), { headers: { "Content-Type": "application/json" } });
    const l = http.post(`${BASE_URL}/api/v1/auth/login`, JSON.stringify({ email, password }), {
      headers: { "Content-Type": "application/json" },
    });
    studentTokens.push(l.json("accessToken"));
  }

  const res = http.get(`${BASE_URL}/api/v1/resources?bookableOnly=false&size=100`, {
    headers: { Authorization: `Bearer ${facultyToken}` },
  });
  const items = res.json("items");
  const lab = items.find((r) => r.code === LAB_CODE);
  const seats = items.filter((r) => r.parentId === lab.id);
  const d = new Date(Date.now() + 4 * 24 * 3600 * 1000);
  // 11:00 IST = 05:30 UTC (inside 09:00-18:00 IST campus operating hours)
  const start = new Date(Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate(), 5, 30, 0, 0));
  const end = new Date(start.getTime() + 3600 * 1000);
  return { facultyToken, studentTokens, labId: lab.id, seatIds: seats.map((s) => s.id), startTime: start.toISOString(), endTime: end.toISOString(), runId };
}

export default function (data) {
  const isFaculty = __VU <= 10;
  const token = isFaculty ? data.facultyToken : data.studentTokens[__VU - 11];
  const resourceId = isFaculty ? data.labId : data.seatIds[(__VU - 11) % data.seatIds.length];

  const resp = http.post(`${BASE_URL}/api/v1/bookings/holds`, JSON.stringify({
    resourceId,
    startTime: data.startTime,
    endTime: data.endTime,
    purpose: isFaculty ? "Load test lab session" : undefined,
  }), {
    headers: {
      "Content-Type": "application/json",
      Authorization: `Bearer ${token}`,
      "Idempotency-Key": `k6-lvs-${data.runId}-${__VU}`,
    },
  });
  if (resp.status === 201) {
    if (isFaculty) labWins.add(1);
    else seatWins.add(1);
  }
  check(resp, { "status is 201 or 409": (r) => r.status === 201 || r.status === 409 });
}
