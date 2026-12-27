// One account floods register while other students each send a normal request.
import http from "k6/http";
import { SharedArray } from "k6/data";
import exec from "k6/execution";
import { Counter, Trend } from "k6/metrics";

const students = new SharedArray("students", () => JSON.parse(open("/work/bench-context.json")).students);
const sections = __ENV.SECTIONS.split(",").map(Number);
const spamVus = Number(__ENV.SPAM_VUS);
const normalMs = new Trend("normal_ms", true);
const count = { normal: {}, spam: {} };
for (const who of ["normal", "spam"]) for (const s of [202, 409, 422, 429]) count[who][s] = new Counter(`${who}_${s}`);
const failed = new Counter("unexpected");

http.setResponseCallback(http.expectedStatuses(202, 409, 422, 429));
const scenarios = {
  normal: { executor: "constant-arrival-rate", rate: 200, timeUnit: "1s", duration: "20s", preAllocatedVUs: 100, maxVUs: 400, exec: "normal" },
};
if (spamVus) scenarios.spam = { executor: "constant-vus", vus: spamVus, duration: "20s", exec: "spam" };
export const options = { scenarios };

function register(student, sectionId, key, who) {
  const res = http.post("http://enrollment-engine:8081/api/v1/enrollments/register", JSON.stringify({ sectionId, action: "REGISTER" }), {
    headers: { Authorization: `Bearer ${student.token}`, "Content-Type": "application/json", "Idempotency-Key": key },
  });
  (count[who][res.status] || failed).add(1);
  return res;
}
export function normal() {
  const n = exec.scenario.iterationInTest;
  normalMs.add(register(students[1 + n], sections[0], `n-${n}`, "normal").timings.duration);
}
export function spam() {
  register(students[0], sections[1], `s-${__VU}-${__ITER}`, "spam");
}
