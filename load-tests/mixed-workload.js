// k6 mixed workload: 80% reads (resources/schedule), 20% hold->confirm->cancel writes
// Run: k6 run -e BASE_URL=http://localhost:3000 load-tests/mixed-workload.js
import http from "k6/http";
import { check, sleep } from "k6";

export const options = {
  stages: [
    { duration: "10s", target: 15 },
    { duration: "20s", target: 15 },
    { duration: "5s", target: 0 },
  ],
  thresholds: {
    http_req_duration: ["p(95)<500"],
    http_req_failed: ["rate<0.02"],
  },
};

const BASE_URL = __ENV.BASE_URL || "http://localhost:3000";

export function setup() {
  const login = http.post(`${BASE_URL}/api/v1/auth/login`, JSON.stringify({
    email: "admin@vnrvjiet.in", password: "Campus@123",
  }), { headers: { "Content-Type": "application/json" } });
  const token = login.json("accessToken");
  const res = http.get(`${BASE_URL}/api/v1/resources?type=CLASSROOM&size=10`, {
    headers: { Authorization: `Bearer ${token}` },
  });
  return { token, roomIds: res.json("items").map((r) => r.id) };
}

export default function (data) {
  const auth = { headers: { Authorization: `Bearer ${data.token}`, "Content-Type": "application/json" } };
  if (Math.random() < 0.8) {
    const r = http.get(`${BASE_URL}/api/v1/resources?type=LAB`, auth);
    check(r, { "list ok": (x) => x.status === 200 });
  } else {
    const roomId = data.roomIds[__VU % data.roomIds.length];
    const d = new Date(Date.now() + (5 + __VU) * 24 * 3600 * 1000);
    const hourOffset = (__ITER % 6); // 10:00..15:00 IST = 04:30..09:30 UTC
    const start = new Date(Date.UTC(d.getUTCFullYear(), d.getUTCMonth(), d.getUTCDate(), 4 + hourOffset, 30, 0, 0));
    const end = new Date(start.getTime() + 3600 * 1000);
    const hold = http.post(`${BASE_URL}/api/v1/bookings/holds`, JSON.stringify({
      resourceId: roomId, startTime: start.toISOString(), endTime: end.toISOString(),
    }), { headers: { ...auth.headers, "Idempotency-Key": `mix-${__VU}-${__ITER}-${Date.now()}` } });
    if (hold.status === 201) {
      const id = hold.json("id");
      http.post(`${BASE_URL}/api/v1/bookings/${id}/confirm`, null, auth);
      http.post(`${BASE_URL}/api/v1/bookings/${id}/cancel`, null, auth);
    }
  }
  sleep(0.2);
}
