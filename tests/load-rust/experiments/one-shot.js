// FIRST skips students. STOP_ON_429 gives up on the rest of the cart, as the web cart does.
// Every student sends each section in SECTIONS once, or just one of them when SPREAD is set. PACE_MS > 0 adds a human-like pause between clicks.
import http from "k6/http";
import { sleep } from "k6";
import { SharedArray } from "k6/data";
import { Counter, Trend } from "k6/metrics";

const students = new SharedArray("students", () => JSON.parse(open("/work/bench-context.json")).students);
const sections = __ENV.SECTIONS.split(",").map(Number);
const vus = Number(__ENV.VUS);
const total = Number(__ENV.STUDENTS);
const spread = __ENV.SPREAD ? Number(__ENV.SPREAD) : null;
const first = Number(__ENV.FIRST || 0);
const paceMs = Number(__ENV.PACE_MS || 0);
const url = `${__ENV.ENGINE_URL || "http://enrollment-engine:8081"}/api/v1/enrollments/register`;

const accepted = new Trend("accepted_ms", true);
const rejected = new Trend("rejected_ms", true);
const statuses = {};
for (const s of [0, 202, 403, 409, 422, 429, 500, 502, 503, 504]) statuses[s] = new Counter(`status_${s}`);
const complete = new Counter("students_complete");
const other = new Counter("status_other");

http.setResponseCallback(http.expectedStatuses(202, 403, 409, 422, 429));
export const options = {
  scenarios: {
    shot: { executor: "per-vu-iterations", vus, iterations: Math.ceil(total / vus), maxDuration: "3m" },
  },
};

export default function () {
  const index = (__VU - 1) + __ITER * vus;
  if (index >= total) return;
  const student = students[first + index];
  if (paceMs) sleep((Math.random() * paceMs) / 1000);
  const targets = spread === null ? sections : [sections[(index + spread) % sections.length]];
  let got = 0;
  for (const [position, sectionId] of targets.entries()) {
    if (position && paceMs) sleep((paceMs * (0.5 + Math.random())) / 1000);
    const res = http.post(url, JSON.stringify({ sectionId, action: "REGISTER" }), {
      headers: {
        Authorization: `Bearer ${student.token}`,
        "Content-Type": "application/json",
        "Idempotency-Key": `x-${student.code}-${sectionId}`,
      },
    });
    (statuses[res.status] || other).add(1);
    (res.status === 202 ? accepted : rejected).add(res.timings.duration);
    if (res.status === 202) got++;
    if (res.status === 429 && __ENV.STOP_ON_429) break;
  }
  if (got === targets.length) complete.add(1);
}
