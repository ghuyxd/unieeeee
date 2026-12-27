// Steady register load, through Nginx by default. Each response is logged so the runner can compute the outage and lost writes.
import http from "k6/http";
import { SharedArray } from "k6/data";
import exec from "k6/execution";

const students = new SharedArray("students", () => JSON.parse(open("/work/bench-context.json")).students);
const sections = __ENV.SECTIONS.split(",").map(Number);
const offset = Number(__ENV.OFFSET || 0);

export const options = {
  scenarios: {
    steady: {
      executor: "constant-arrival-rate", rate: Number(__ENV.RATE), timeUnit: "1s",
      duration: __ENV.DURATION, preAllocatedVUs: 200, maxVUs: 1500,
    },
  },
};

export default function () {
  const n = offset + exec.scenario.iterationInTest;
  const student = students[n % students.length];
  // ROTATE needs a section count coprime with the student count, or pairs repeat.
  const sectionId = sections[(__ENV.ROTATE ? n : Math.floor(n / students.length)) % sections.length];
  const started = Date.now();
  const res = http.post(`${__ENV.URL || "http://proxy:8080"}/api/v1/enrollments/register`, JSON.stringify({ sectionId, action: "REGISTER" }), {
    headers: { Authorization: `Bearer ${student.token}`, "Content-Type": "application/json", "Idempotency-Key": `f-${n}` },
    timeout: "15s",
  });
  const eventId = res.status === 202 ? res.json("eventId") : "";
  console.log(`R|${started}|${Date.now()}|${res.status}|${eventId}`);
}
