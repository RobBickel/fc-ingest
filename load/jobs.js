// k6 smoke for fc-ingest's status API and origin (CLAUDE.md §6). Ingest's real capacity is encode time, recorded in
// CAPACITY.md; this guards the HTTP surface the admin polls. DURATION=10m for the nightly run.
import http from "k6/http";
import { check } from "k6";

const base = __ENV.BASE ?? "http://localhost:8098";
const H = { headers: { Authorization: `Bearer ${__ENV.TOKEN ?? "dev-only-admin-token-change-me-0123456789"}` } };
export const options = {
  vus: 10, duration: __ENV.DURATION ?? "1m",
  thresholds: { http_req_failed: ["rate<0.01"], checks: ["rate>0.99"] },
};
export default function () {
  check(http.get(`${base}/v1/jobs?limit=50`, H), { "jobs 200": (r) => r.status === 200 });
  check(http.get(`${base}/health`), { "health 200": (r) => r.status === 200 });
}
