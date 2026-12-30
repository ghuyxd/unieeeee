# Isolated Rust Hot Path Full-Stack Benchmark (`tests/load-rust/`)

**Language:** **English** | [Tiếng Việt](./README.vi.md) | [Back to Root README](../../README.md)

An **isolated full-stack benchmark suite** specifically targeting the **Rust Hot Path cluster** (`enrollment-engine`, `enrollment-writer`, `sse-gateway`) and its minimal data plane (`PostgreSQL 17`, `PgBouncer`, `Redis 7.4`, `Apache Kafka 3.9 KRaft`, and a lightweight static `jwks-server`).

> [!IMPORTANT]
> **Scope Notice — Isolated Rust Stack Only (Excludes Java / Keycloak / Nginx):**
> This benchmark suite measures **only the Rust Hot Path stack** (`enrollment-engine`, `enrollment-writer`, `sse-gateway`, `PostgreSQL + PgBouncer`, `Kafka`, `Redis`). It **does NOT include** the Spring Boot `core-java` service, Keycloak, or Nginx Reverse Proxy/TLS termination. For full-stack edge-to-core testing (including `core-java`, Keycloak, and Nginx), use [tests/load/run-benchmarks.sh](../load/run-benchmarks.sh).

---

## 1. Architecture & Isolation Design

- **Zero API / Production Code Changes:** Uses the exact production Dockerfiles (`services/rust-enrollment/Dockerfile`), Flyway SQL migrations (`V002`–`V006`), and PgBouncer configuration (`infra/pgbouncer/`) read-only.
- **No Keycloak / No Core-Java:** [seed_isolated.py](./seed_isolated.py) generates an ephemeral RSA-2048 keypair in `.work/`, serves `.work/jwks.json` via an ~10 MB `nginx:1.27-alpine` container (`jwks-server`), mints signed RS256 student JWTs (`student_id` + `STUDENT` role), and bulk-seeds PostgreSQL directly.
- **Zero Conflict with Main Stack:** Uses a separate Compose project (`unieee-rust-bench`), an isolated bridge network (`bench_net`), a loopback-only engine port (`127.0.0.1:18081` for host-native `oha`), and automatic `down -v` cleanup on exit.

```text
  Host CLI: oha ─────────► 127.0.0.1:18081 ──┐
                                              ▼
  Container: k6 (HTTP) ──────────────────► enrollment-engine (:8081) ──► Kafka ──► enrollment-writer (:8082) ──► PgBouncer ──► PostgreSQL 17
                                                    │                                        │
                                                    └─────── Redis Pub/Sub (tentative / confirmed) ────────┘
                                                                        │
  Container: asyncio sse_bench.py ───────► sse-gateway (:8083) ◄────────┘
  (100 .. 5,000+ concurrent streams: 70% /api/v1/sse/sections + 30% /api/v1/sse/me)
```

---

## 2. Dependencies & Prerequisites

| Dependency | Required For | Installation |
| :--- | :--- | :--- |
| **`oha`** *(Rust HTTP load generator CLI, tested on `1.17.0`)* | **Scenario 05** (runs directly on the host machine, **not** inside Docker/Podman) | `cargo install oha` *(or `brew install oha`, `pacman -S oha`, or prebuilt binary from [hatoo/oha](https://github.com/hatoo/oha/releases))* |
| **Podman** *(preferred)* or **Docker** + Compose plugin | Isolated backing services, Rust services, `grafana/k6`, and `python:3.12-alpine` containers | System package manager |
| **Python 3** (`3.10+`, `cryptography` optional, falls back to `openssl`) | [seed_isolated.py](./seed_isolated.py), [verify_invariants_isolated.py](./verify_invariants_isolated.py), [collect_rust_report.py](./collect_rust_report.py) | Preinstalled on most Linux/macOS systems |

> **Note:** If `oha` is missing from `PATH`, `--scenario all` skips Scenario 05 with a warning while Scenarios `01`–`04` still run; passing `--scenario 05` explicitly requires `oha` to be installed.

---

## 3. Benchmark Scenarios (`01`–`05`)

1. **`01-engine-read-rps` (`k6` in-network):** Direct RAM read throughput ceiling against `enrollment-engine` (`70% GET /api/v1/enrollments/seats`, `30% GET /api/v1/enrollments/me`).
2. **`02-engine-write-contention` (`k6` in-network):** Lock-free CAS write contention (`80% POST /register`, `15% POST /drop`, `5% GET /status/{eventId}`), measuring `202` accepted vs valid business rejections (`409`/`422`), Kafka publish latency, and `enrollment-writer` PostgreSQL batch commits.
3. **`03-sse-concurrency-fanout` (`asyncio` + `k6` churn driver):** Opens `N` simultaneous persistent SSE streams (`70% /api/v1/sse/sections/{termId}` + `30% /api/v1/sse/me`) via [sse_bench.py](./sse_bench.py) paired with continuous `REGISTER`/`DROP` churn (`03-sse-write-driver.js`) to measure concurrent connections held, handshake latency, event delivery rate (`ev/s`), propagation lag, and slow-consumer drops.
4. **`04-fullstack-mixed-peak` (`k6` + `asyncio` SSE):** Concurrent hot reads, contended writes/drops, status polling, and live SSE streams stressing the entire Rust pipeline simultaneously, followed by Kafka lag drain to `0`, 20-week Bitmask conflict verification, `0|0|0` PostgreSQL 3-way reconciliation, and `RAM == PostgreSQL` parity verification.
5. **`05-oha-host-native` (`oha` CLI directly on host -> `127.0.0.1:18081`):** Runs the Rust-based `oha` CLI natively on the host without container overhead for both `05a-oha-read` (`GET /seats` + `GET /me`) and `05b-oha-write` (`POST /register`).

---

## 4. Hardware Presets & Usage

| Preset | Students | k6 Read/Write/Mixed VUs | Concurrent SSE Streams | Host `oha` Concurrency | Duration |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `smoke` | 200 | 20 | 100 | 50 | 15s |
| `laptop` | 1,000 | 60 | 500 | 100 | 30s (`oha`: 20s) |
| `workstation` | 2,500 | 150 | 2,000 | 200 | 45s (`oha`: 30s) |
| `stress` | 5,000 | 300 | 5,000 | 400 | 60s (`oha`: 45s) |

```bash
# 1. Quick smoke check (~1-2 minutes, cleans up automatically on exit)
./tests/load-rust/run-rust-bench.sh --profile smoke

# 2. Full laptop benchmark (k6 + 500 concurrent SSE + host-native oha)
./tests/load-rust/run-rust-bench.sh --profile laptop

# 3. Run only the host-native oha CLI scenario or high-concurrency SSE scale test
./tests/load-rust/run-rust-bench.sh --profile laptop --scenario 05 --oha-concurrency 200
./tests/load-rust/run-rust-bench.sh --profile workstation --scenario 03 --sse-connections 3000

# 4. Benchmark with per-service Token Bucket rate limiting enabled
./tests/load-rust/run-rust-bench.sh --profile laptop --rate-limit on
```

Generated Markdown and JSON reports are saved to `tests/load-rust/results/<run-id>-report.{md,json}`.

The results in section 5 come from a second script, where each argument is one experiment. It needs the `docker` command and writes to `tests/load-rust/results/exp-<name>/result.json`:

```bash
python3 tests/load-rust/experiments/run.py engine   # engine|spread|control|failover|spammer|cart|sse|shared-ip
```

---

## 5. Measured Results (`experiments/run.py`)

### Environment and Method

The experiments ran on 28 December 2026 on an ordinary laptop, with every service and the load generator in containers on the same machine.

| Item | Value |
| :--- | :--- |
| Machine | AMD Ryzen 5 PRO 5650U, 6 cores / 12 threads, 23 GB RAM, NVMe SSD |
| Tools | `k6` for HTTP load, `pgbench` for the PostgreSQL control group, a Python client for SSE |
| Data | 5,000 virtual students, 5 sections with 50 seats and 21 sections with 5,000 seats |
| Scope | Rust cluster, PostgreSQL 17 + PgBouncer, Kafka 3.9 and Redis 7.4; no `core-java`, Keycloak or TLS. Only `failover` and `shared-ip` pass through Nginx |

Each experiment ran twice, and `a / b` means run 1 / run 2. The maximum-throughput sweep ran once, and its script is not in this repository yet.

### Correctness Under Contention (`engine`)

5,000 students raced for one 50-seat section, 200 at a time, on 5 sections per run. All 10 rounds accepted exactly 50 students, stored exactly 50 rows and finished in 0.14 to 0.34 seconds. In a section restricted to one cohort, the 2,500 eligible students were accepted and the other 2,500 were rejected. The invariant check found 0 overbooked sections, 0 duplicate courses and 0 schedule conflicts, and the seat counts in RAM matched the database.

### Speed Against PostgreSQL (`engine`, `spread`, `control`)

The table shows successful registrations per second. The two PostgreSQL approaches run through `pgbench` without HTTP or authentication and without waiting for the disk (`synchronous_commit = off`), because Kafka also acknowledges a command before it reaches the disk.

| Approach | One section, 10 connections | One section, 100 connections | 20 sections, 100 connections |
| :--- | ---: | ---: | ---: |
| Row lock (`SELECT … FOR UPDATE`) | 813 / 801 | 496 / 499 | 2,914 / 2,917 |
| Conditional `UPDATE` | 5,348 / 5,125 | 2,174 / 2,170 | 3,110 / 3,250 |
| **Rust cluster** | 3,763 / 3,732 | **23,319 / 22,318** | **19,390 / 19,908** |

With 100 connections on one section, the Rust cluster is 45 to 47 times faster than row locks and 10 to 11 times faster than a conditional `UPDATE`. Spread over 20 sections, it is still more than 6 times faster than both. With only 10 connections the conditional `UPDATE` is faster, so the design pays off when many students compete.

The Rust rate counts the `202` answer, when the seat is held and Kafka has the command. The writer then stores 3,200 to 3,700 registrations per second in PostgreSQL.

### Failover (`failover`)

The active engine was killed after 12 seconds of steady load at 300 requests per second, 5 times per run.

| Measure | Run 1 | Run 2 |
| :--- | ---: | ---: |
| Interruption, median | 3.7 s | 3.4 s |
| Lowest – highest | 3.3 – 3.9 s | 3.3 – 3.5 s |
| Acknowledged registrations | 49,672 | 49,570 |
| Of these, lost | 0 | 0 |

Promoting the standby takes only about 0.17 seconds. Most of the remaining time goes to confirming that the active engine is down. A student who clicks during the interruption gets an error and has to try again, but no acknowledged seat is lost.

### Seat-Count Delay (`sse`)

`k6` made 1,000 registrations per second while 20 extra streams measured the time from a seat change to its arrival.

| Open streams | Median (ms) | 95% within (ms) |
| ---: | ---: | ---: |
| 500 | 28 / 47 | 39 / 62 |
| 2,000 | 33 / 52 | 48 / 70 |
| 5,000 | 48 / 70 | 78 / 101 |

With 10 times more streams, the median delay less than doubles. No stream was dropped.

### Fairness (`spammer`, `cart`, `shared-ip`)

- **Flooding:** an account with 50 threads held at most one seat. The other students were all accepted, and 95% of their requests finished within 3 ms.
- **Whole cart:** 2,000 students sent 7 sections each, and all 14,000 registrations were accepted in 2.2 to 2.8 seconds, against almost 27 seconds when clicking sections one by one.
- **Shared IP address:** with the default Nginx limit of 25 requests per second per address, only 1 of 5 students behind one address completed a 7-section cart, and none did in groups of 20 or more. At 1,000 requests per second, everyone in groups of 5, 20 and 100 did, and 432 to 470 students did in the group of 500. Raise this limit for places such as dormitories; the per-account limit still stops flooding.

### Maximum Throughput

The load rose by 1,000 requests per second per step until it missed the target, then dropped to a stable level that was held for 20 seconds. The target was 95% within 500 ms, 99% within 1 second and fewer than 0.5% errors.

| Load | Sustained rate | 95% within | Errors |
| :--- | ---: | ---: | ---: |
| Writes only (register and drop) | about 21,300 requests/s | 63 ms | 0 |
| 60% reads, 40% writes | about 20,000 requests/s | 57 ms | 0 |

The latency stays far below the target. The limit was the CPU of the machine, which the load generator shares: at about 17,700 writes per second, the engine used fewer than 2 of the 12 threads on average, while `k6` used almost 4.
