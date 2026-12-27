#!/usr/bin/env python3
"""Targeted experiments on the isolated Rust stack. Needs Docker; never touches the main stack.

    python3 run.py engine|spread|control|failover|spammer|cart|sse|shared-ip [--out DIR]

engine    5,000 students race for one 50-seat section; then an accept-only concurrency curve; then a cohort-restricted section
spread    accept-only load spread over 20 sections
control   the same registrations done with PostgreSQL row locks (row-lock.sql through pgbench)
failover  kill the active engine under steady load behind the production health-check script
spammer   one account floods while others register, with the rate limiter off and on
cart      2,000 students send 7 sections at once, against clicking them one by one
shared-ip many students behind one IP send a 7-section cart through the per-IP limit of Nginx
sse       seat-update delay seen by 20 streams while up to 5,000 others are open
"""
import argparse
import json
import os
import re
import statistics
import subprocess
import sys
import threading
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parent
WORK = ROOT / ".work"
P = "unieee-rust-bench-"
STUDENTS = 5000
OPS = "x-internal-ops-token: bench-internal-ops-token"
HOT = range(1, 6)          # 50 seats each
OPEN = range(6, 27)        # one seat per student
RESTRICTED = 26


def sh(*cmd, check=True, stdin=None):
    done = subprocess.run([str(c) for c in cmd], capture_output=True, text=True, input=stdin)
    if check and done.returncode:
        raise RuntimeError(f"{' '.join(map(str, cmd))[:300]}\n{done.stdout[-1500:]}\n{done.stderr[-1500:]}")
    return done.stdout


def compose(*args, files=(), env=None):
    cmd = ["env", *(f"{k}={v}" for k, v in (env or {}).items()), "docker", "compose", "-f", ROOT / "compose.rust-bench.yml"]
    for f in files:
        cmd += ["-f", f]
    return sh(*cmd, *args)


def psql(sql):
    return sh("docker", "exec", "-i", P + "postgres", "psql", "-U", "unieee", "-d", "unieee", "-qtA", "-v", "ON_ERROR_STOP=1", stdin=sql).strip()


def curl(container, url, *args):
    return sh("docker", "exec", container, "curl", "-fsS", *args, url, check=False)


def wait(what, ready, timeout=120):
    deadline = time.monotonic() + timeout
    while time.monotonic() < deadline:
        if ready():
            return
        time.sleep(0.2)
    raise RuntimeError(f"timed out waiting for {what}")


def start(services, files=(), env=None, extra_sql=""):
    compose("down", "-v", "--remove-orphans", files=files)
    compose("up", "-d", "--wait", "postgres", files=files)
    sh(sys.executable, ROOT / "seed_isolated.py", "--runtime", "docker", "--work-dir", WORK, "--students", STUDENTS,
       "--hot-sections", len(HOT), "--hot-cap", 50, "--normal-sections", len(OPEN), "--normal-cap", STUDENTS,
       "--churn-sections", 1)
    # Lift the credit cap so one student can take part in every round.
    psql("UPDATE registration.enrollment_policies SET max_credits = 200;" + extra_sql + "ANALYZE;")
    if services:
        compose("up", "-d", *services, files=files, env=env)
        for name in services:
            if name.startswith("enrollment-engine"):
                box = P + name.replace("enrollment-", "")
                wait(box, lambda: '"ready":true' in curl(box, "http://127.0.0.1:8081/readyz"))
        wait("writer", lambda: curl(P + "writer", "http://127.0.0.1:8082/readyz"))


def k6(script, out, **env):
    args = []
    for key, value in env.items():
        args += ["-e", f"{key}={value}"]
    summary = out / "k6.json"
    log = out / "k6.log"
    log.unlink(missing_ok=True)
    sh("docker", "run", "--rm", "--user", f"{os.getuid()}:{os.getgid()}", "--network", "unieee-rust-bench_bench_net", "--ulimit", "nofile=65536:65536",
             "-v", f"{HERE}:/s:ro", "-v", f"{WORK}:/work:ro", "-v", f"{out}:/out", *args, "docker.io/grafana/k6:latest", "run", "--quiet",
             "--summary-trend-stats=med,p(95),p(99),max", "--summary-export=/out/k6.json", "--log-format=raw", "--log-output=file=/out/k6.log", f"/s/{script}", check=False)
    data = json.loads(summary.read_text())["metrics"]
    summary.unlink()
    return data


def count(metrics, name):
    return int(metrics.get(name, {}).get("count", 0))


def trend(metrics, name):
    t = metrics.get(name)
    return {k: round(t[v], 2) for k, v in (("p50", "med"), ("p95", "p(95)"), ("p99", "p(99)"), ("max", "max"))} if t else None


def confirmed(sections):
    return int(psql(f"SELECT count(*) FROM registration.enrollments WHERE status='CONFIRMED' AND section_id IN ({','.join(map(str, sections))})"))


def shot(out, sections, vus, **env):
    """One k6 round, then wait until PostgreSQL holds every accepted registration."""
    m = k6("one-shot.js", out, SECTIONS=",".join(map(str, sections)), VUS=vus, STUDENTS=env.pop("STUDENTS", STUDENTS), **env)
    accepted = count(m, "status_202")
    wait("writer drain", lambda: confirmed(sections) >= accepted, 60)
    time.sleep(0.5)
    seconds = m["http_reqs"]["count"] / m["http_reqs"]["rate"]
    ids = ",".join(map(str, sections))
    db_span = float(psql("SELECT extract(epoch FROM max(created_at)-min(created_at)) FROM registration.enrollment_events "
                         f"WHERE section_id IN ({ids})") or 0)
    return {
        "vus": vus, "requests": count(m, "http_reqs"), "seconds": round(seconds, 2), "requests_per_s": round(m["http_reqs"]["rate"]),
        "accepted": accepted, "accepted_per_s": round(accepted / seconds),
        "statuses": {k[7:]: int(v["count"]) for k, v in m.items() if k.startswith("status_") and v["count"]},
        "accepted_ms": trend(m, "accepted_ms"), "rejected_ms": trend(m, "rejected_ms"),
        "db_confirmed": confirmed(sections), "db_write_span_s": round(db_span, 2),
    }


def invariants(out, engine="engine"):
    sh(sys.executable, ROOT / "verify_invariants_isolated.py", "--runtime", "docker", "--context", WORK / "bench-context.json",
       "--engine-container", P + engine, "--output", out / "invariants.json", check=False)
    return json.loads((out / "invariants.json").read_text())


CORE = ["pgbouncer", "redis", "kafka", "kafka-init", "jwks-server", "enrollment-engine", "enrollment-writer"]


def run_engine(out):
    # Half the students belong to K2023, whose curriculum has the same courses, so only the cohort rule separates them.
    start(CORE, extra_sql=f"""
        INSERT INTO catalog.curricula (id, major_id, cohort_code, name) SELECT gen_random_uuid(), id, 'K2023', 'Other cohort' FROM catalog.majors;
        INSERT INTO catalog.curriculum_courses (id, curriculum_id, course_id, recommended_semester)
          SELECT gen_random_uuid(), c.id, k.id, 1 FROM catalog.curricula c CROSS JOIN catalog.courses k WHERE c.cohort_code = 'K2023';
        UPDATE account.students SET cohort_code = 'K2023' WHERE right(student_code, 1)::int % 2 = 0;
        UPDATE catalog.course_sections SET allowed_cohorts = '["K2024"]' WHERE id = {RESTRICTED};""")
    result = {"race_50_seats": [shot(out, [s], 200) for s in HOT]}
    free = iter(OPEN)
    shot(out, [next(free)], 50)  # warm-up
    result["accept_curve"] = [shot(out, [next(free)], v) for _ in range(3) for v in (10, 50, 100, 200, 400)]
    result["cohort_rule"] = shot(out, [RESTRICTED], 200)
    result["cohort_rule"]["wrong_cohort_in_db"] = int(psql(
        "SELECT count(*) FROM registration.enrollments e JOIN account.students s ON s.id = e.student_id "
        f"WHERE e.section_id = {RESTRICTED} AND s.cohort_code <> 'K2024'"))
    result["invariants"] = invariants(out)
    return result


def run_spread(out):
    start(CORE)
    # The first five rounds warm the stack up; read the last five.
    result = {"rounds": []}
    before = 0
    for r in range(10):
        row = shot_spread(out, r, before)
        before += row["accepted"]
        result["rounds"].append(row)
    result["invariants"] = invariants(out)
    return result


SPREAD = list(OPEN)[:20]


def shot_spread(out, round_no, before):
    m = k6("one-shot.js", out, SECTIONS=",".join(map(str, SPREAD)), VUS=100, STUDENTS=STUDENTS, SPREAD=round_no)
    accepted, seconds = count(m, "status_202"), m["http_reqs"]["count"] / m["http_reqs"]["rate"]
    wait("writer drain", lambda: confirmed(SPREAD) >= before + accepted, 60)
    return {"vus": 100, "accepted": accepted, "accepted_per_s": round(accepted / seconds), "accepted_ms": trend(m, "accepted_ms")}


def pgbench(function, clients, first, sections=1, offset=0, total=STUDENTS):
    psql("ALTER SEQUENCE bench_student RESTART")
    # Prepared statements and no HTTP layer: the best case for the control group.
    script = f"SELECT {function}(n, {first} + (n + {offset}) % {sections}) FROM nextval('bench_student') n;"
    sh("docker", "exec", "-i", P + "postgres", "sh", "-c", "rm -rf /tmp/b && mkdir /tmp/b && cat > /tmp/b/s.sql", stdin=script)
    text = sh("docker", "exec", "-w", "/tmp/b", P + "postgres", "pgbench", "-n", "-M", "prepared", "-U", "unieee", "-d", "unieee",
              "-c", clients, "-j", min(4, clients), "-t", total // clients, "-l", "-f", "/tmp/b/s.sql")
    log = sh("docker", "exec", P + "postgres", "sh", "-c", "cat /tmp/b/pgbench_log.*")
    ms = sorted(int(line.split()[2]) / 1000 for line in log.splitlines())
    tps = next(float(l.split()[2]) for l in text.splitlines() if l.startswith("tps"))
    ids = range(first, first + sections)
    return {"function": function, "clients": clients, "requests": len(ms), "requests_per_s": round(tps),
            "ms": {k: round(ms[min(len(ms) - 1, int(len(ms) * q))], 2) for k, q in (("p50", .5), ("p95", .95), ("p99", .99), ("max", 1))},
            "db_confirmed": confirmed(ids)}


def run_control(out):
    """fsync_on waits for the disk on every commit. fsync_off matches Kafka here, which acknowledges before the disk does."""
    start([])
    psql((HERE / "row-lock.sql").read_text())
    reset = "TRUNCATE registration.enrollments, registration.enrollment_events; UPDATE catalog.course_sections SET enrolled_count = 0; ANALYZE;"
    result = {}
    for mode, setting, total in (("fsync_on", "on", 1000), ("fsync_off", "off", STUDENTS)):
        psql(f"ALTER ROLE unieee SET synchronous_commit = {setting}")
        for fn in ("bench_for_update", "bench_conditional"):
            psql(reset)
            free = iter(OPEN)
            pgbench(fn, 50, next(free), total=total)
            rows = {"race_50_seats": [pgbench(fn, 100, s) for s in HOT],
                    "accept_curve": [pgbench(fn, c, next(free), total=total) for _ in range(3) for c in (10, 50, 100)]}
            psql(reset)
            rows["spread_20_sections"] = [pgbench(fn, 100, SPREAD[0], 20, r, total) for r in range(3)]
            result[f"{fn}_{mode}"] = rows
    return result


def role(box):
    raw = curl(box, "http://127.0.0.1:8081/readyz")
    return json.loads(raw).get("role") if '"ready":true' in raw else None


def run_failover(out):
    files = [HERE / "compose.failover.yml"]
    start(CORE + ["enrollment-engine-standby", "proxy"], files=files)
    boxes = [P + "engine", P + "engine-standby"]
    time.sleep(3)
    rounds = []
    for r in range(5):
        wait("one active and one standby", lambda: sorted(str(role(b)) for b in boxes) == ["ACTIVE", "STANDBY"])
        time.sleep(2)
        victim = next(b for b in boxes if role(b) == "ACTIVE")
        killed = {}

        def kill():
            time.sleep(12)
            killed["at"] = time.time() * 1000
            sh("docker", "kill", victim)

        t = threading.Thread(target=kill)
        t.start()
        k6("failover.js", out, SECTIONS=",".join(map(str, OPEN)), RATE=300, DURATION="35s", OFFSET=r * 20000)
        t.join()
        rows = [l.split("|") for l in (out / "k6.log").read_text().splitlines() if l.startswith("R|")]
        rows = [(int(a), int(b), int(c), d) for _, a, b, c, d in rows]
        ok = sorted(b for _, b, c, _ in rows if c == 202)
        gap, resumed = max((y - x, y) for x, y in zip(ok, ok[1:]))
        bad = [x for x in rows if x[2] != 202]
        ids = [d for *_, d in rows if d]
        survivor = next(b for b in boxes if b != victim)
        values = ",".join(f"('{i}'::uuid)" for i in ids)
        missing = lambda: int(psql(f"SELECT count(*) FROM (VALUES {values}) v(id) LEFT JOIN registration.enrollment_events e ON e.event_id = v.id AND e.status = 'CONFIRMED' WHERE e.event_id IS NULL"))
        wait_ok = True
        try:
            wait("accepted events stored", lambda: missing() == 0, 30)
        except RuntimeError:
            wait_ok = False
        rounds.append({
            "victim": victim, "requests": len(rows), "accepted": len(ids), "not_accepted": len(bad),
            "statuses": {str(s): sum(x[2] == s for x in rows) for s in sorted({x[2] for x in rows})},
            "longest_gap_without_202_ms": gap, "kill_to_first_202_after_gap_ms": round(resumed - killed["at"]),
            "accepted_but_missing_in_db": 0 if wait_ok else missing(), "survivor_role": role(survivor),
        })
        sh("docker", "start", victim)
    wait("rejoin", lambda: sorted(str(role(b)) for b in boxes) == ["ACTIVE", "STANDBY"])
    over = int(psql("SELECT count(*) FROM catalog.course_sections WHERE enrolled_count > max_capacity"))
    ram = {b: json.loads(curl(b, "http://127.0.0.1:8081/internal/preload-summary", "-H", OPS))["totalEnrolledSeats"] for b in boxes}
    return {"rounds": rounds, "overbooked_sections": over, "ram_seats": ram,
            "db_seats": int(psql("SELECT sum(enrolled_count) FROM catalog.course_sections"))}


def run_spammer(out):
    result = {}
    for limiter in ("false", "true"):
        start(CORE, env={"BENCH_RATE_LIMIT_ENABLED": limiter})
        shot(out, [HOT[0]], 50)
        free = iter(OPEN)
        for spam in (0, 50):
            rows = []
            for _ in range(3):
                m = k6("spammer.js", out, SECTIONS=f"{next(free)},{RESTRICTED}", SPAM_VUS=spam)
                rows.append({"normal_ms": trend(m, "normal_ms"), **{k: int(v["count"]) for k, v in m.items() if k.startswith(("normal_", "spam_", "unexpected")) and "count" in v and v["count"]}})
            result[f"limiter_{'on' if limiter == 'true' else 'off'}_spam_vus_{spam}"] = rows
    return result


def run_cart(out):
    result = {}
    for name, pace in (("cart_all_at_once", 0), ("one_click_every_3s", 3000)):
        start(CORE, env={"BENCH_RATE_LIMIT_ENABLED": "true"})
        shot(out, [HOT[0]], 50, STUDENTS=500)
        result[name] = shot(out, list(OPEN)[:7], 2000, STUDENTS=2000, PACE_MS=pace)
        result[name]["invariants"] = invariants(out)
    return result


def ip_limit():
    """The enrollment rate and burst that the main stack uses."""
    proxy = ROOT.parents[1] / "infra/reverse-proxy"
    rate = re.search(r"zone=enroll_limit:\S+ rate=(\S+);", (proxy / "nginx.conf").read_text())[1]
    burst = re.search(r"zone=enroll_limit burst=(\d+)", (proxy / "snippets/unieee-routes.conf").read_text())[1]
    return rate, burst


def run_shared_ip(out):
    result = {}
    conf = WORK / "proxy-limited.conf"
    for rate, burst in (ip_limit(), ("1000r/s", "2000")):
        text = (HERE / "proxy.conf.template").read_text()
        text = text.replace("location /api/v1/enrollments/ {", f"location /api/v1/enrollments/ {{\n        limit_req zone=ip burst={burst} nodelay;")
        WORK.mkdir(exist_ok=True)
        conf.write_text(f"limit_req_zone $binary_remote_addr zone=ip:10m rate={rate};\nlimit_req_status 429;\n" + text)
        env = {"BENCH_RATE_LIMIT_ENABLED": "true", "BENCH_PROXY_CONF": conf}
        start(CORE + ["enrollment-engine-standby", "proxy"], files=[HERE / "compose.failover.yml"], env=env)
        time.sleep(3)
        rows, first = [], 0
        for _ in range(3):
            for people in (5, 20, 100, 500):
                m = k6("one-shot.js", out, SECTIONS=",".join(map(str, list(OPEN)[:7])), VUS=people, STUDENTS=people, FIRST=first,
                       ENGINE_URL="http://proxy:8080", STOP_ON_429=1)
                first += people
                rows.append({"students": people, "got_whole_cart": count(m, "students_complete"), "accepted": count(m, "status_202"),
                             "blocked_429": count(m, "status_429"), "requests": count(m, "http_reqs"), "accepted_ms": trend(m, "accepted_ms")})
                time.sleep(4)  # let the bucket refill
        result[f"rate_{rate}_burst_{burst}"] = rows
    return result


def run_sse(out):
    start(CORE + ["sse-gateway"])
    net = ["--network", "unieee-rust-bench_bench_net", "--ulimit", "nofile=65536:65536", "-v", f"{WORK}:/work:ro"]
    rows = []
    for r, (streams, rate) in enumerate((n, q) for n in (500, 2000, 5000) for q in (300, 1000)):
        drain = subprocess.Popen(["docker", "run", "--rm", *net, "-v", f"{HERE}:/s:ro", "docker.io/library/python:3.12-alpine",
                                  "python3", "-u", "/s/sse_drain.py", str(streams), "24"], stdout=subprocess.PIPE, text=True)
        if drain.stdout.readline().strip() != "ready":
            raise RuntimeError("drain did not start")
        probe = threading.Thread(target=sh, args=(
            "docker", "run", "--rm", "--user", f"{os.getuid()}:{os.getgid()}", *net, "-v", f"{ROOT}:/b:ro", "-v", f"{out}:/out",
            "docker.io/library/python:3.12-alpine", "python3", "/b/sse_bench.py", "--context", "/work/bench-context.json",
            "--connections", 20, "--hold-seconds", 18, "--output", "/out/probe.json"))
        probe.start()
        time.sleep(1)
        m = k6("failover.js", out, SECTIONS=",".join(map(str, OPEN)), RATE=rate, DURATION="15s", OFFSET=r * 16000, ROTATE=1,
               URL="http://enrollment-engine:8081")
        probe.join()
        seen = json.loads((out / "probe.json").read_text())
        rows.append({"streams": streams, "registrations_per_s": rate, "sent": count(m, "http_reqs"),
                     "seat_delay_ms": seen["seatPropagationLatencyMs"], "seat_samples": seen["sectionSeatEventsReceived"],
                     "personal_delay_ms": seen["personalPropagationLatencyMs"], "personal_samples": seen["personalConfirmedReceived"],
                     "probe_resyncs": seen["resyncRequiredEvents"], **json.loads(drain.communicate()[0])})
        print(json.dumps(rows[-1]), flush=True)
    return {"rows": rows, "gateway_metrics": curl(P + "sse", "http://127.0.0.1:8083/metrics").splitlines()}


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("experiment", choices=("engine", "spread", "control", "failover", "spammer", "cart", "sse", "shared-ip"))
    parser.add_argument("--out", type=Path, default=ROOT / "results")
    args = parser.parse_args()
    out = (args.out / f"exp-{args.experiment}").resolve()
    out.mkdir(parents=True, exist_ok=True)
    WORK.mkdir(exist_ok=True)
    try:
        result = globals()["run_" + args.experiment.replace("-", "_")](out)
    finally:
        compose("down", "-v", "--remove-orphans", files=[HERE / "compose.failover.yml"])
    (out / "result.json").write_text(json.dumps(result, indent=1) + "\n")
    print(json.dumps(result, indent=1))


if __name__ == "__main__":
    main()
