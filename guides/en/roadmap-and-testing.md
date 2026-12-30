# Project Roadmap & Testing Strategy

**Language:** **English** | [Tiếng Việt](../vi/roadmap-and-testing.md) | [Documentation Hub](../README.md)

This page provides a high-level overview of **unieee**'s product milestones (`1.0.0` release and future directions), along with the project's testing strategy, coverage policy, automated E2E/load suites, and CI guardrails.

---

## 1. Project Roadmap Overview

| Milestone / Area | Key Capabilities | Status |
| :--- | :--- | :--- |
| **Infrastructure & Operations** | Podman/Docker Compose stacks (`core`, `hot-path`, `monitoring`), PostgreSQL 17 + PgBouncer, Redis 7.4 HA (Sentinels), Apache Kafka (KRaft), Keycloak 26.1 (OIDC + link-only SSO brokering), Nginx Reverse Proxy (3 TLS modes, cache lock, read/write split, Active–Standby failover), and `scripts/unieee.sh` lifecycle CLI (`prepare-registration`, `open-registration`, `close-registration`). | **Released (`1.0.0`)** |
| **Core Academic Platform & Policy Engine** | Spring Boot 4.1.3 + Java 25 Virtual Threads Modular Monolith (`catalog`, `account`, `registration`), PostgreSQL schema-per-bounded-context (`V001`–`V005`), fail-open Redis Read-Through Cache, credit-weighted GPA, non-seat-reserving wish surveys, multi-wave registration windows, configurable 6-rule Policy Engine with SHA-256 snapshots, and Single-Writer Gate Guard. | **Released (`1.0.0`)** |
| **Rust Hot Path & Live SSE Updates** | In-memory `enrollment-engine` (`#[repr(align(64))]`, 24-week Bitmask, local JWKS verify, zero-PG disk snapshot recovery, Hot Delta Sync), conflict-free chunked `UNNEST` `enrollment-writer` with crash-safe Kafka `unieee.enrollment.outcomes`, and `sse-gateway` real-time seat/outcome streaming. | **Released (`1.0.0`)** |
| **Read-Only AI Advisor & Observability** | Spring AI 2.0.3 `ai_advisor` (4 read-only `@Tool` functions, anti-IDOR/prompt-injection guardrails, deterministic Bitmask verification & offline fallback), Micrometer `/actuator/prometheus`, Rust `/metrics`, and auto-provisioned Prometheus + Grafana dashboards. | **Released (`1.0.0`)** |
| **Verification, E2E & Load Benchmarks** | Tiered JaCoCo & `cargo-llvm-cov` CI guardrails, automated 7-scenario E2E regression suite ([tests/e2e/](../../tests/e2e/run-e2e.sh)), and multi-device `k6` load & chaos failover benchmarks ([tests/load/](../../tests/load/run-benchmarks.sh)) supporting both edge `host-tls` and internal `unieee_app` HTTP (`--internal-http`). | **Released (`1.1.0`)** |
| **Fairness, Rate Limiting & Anti-Bot Readiness** | Per-service identity-aware Token Bucket rate limiters (`core-java`, `enrollment-engine`, `sse-gateway`), RFC 9457 `429`, isolated [compose.bench.yml](../../tests/load/compose.bench.yml) benchmark overlay with auto-restore, and bilingual [Rate Limiting & Anti-Bot Guide](./rate-limiting-and-anti-bot.md). | **Released (`1.1.0`)** |
| **Future Directions** | Dedicated web frontend portals (Student, Lecturer, Academic Admin), live Cloudflare Turnstile Gate Ticket & adaptive ALTCHA PoW challenge enforcement, multi-host / external managed cluster deployment profiles, and formal security auditing. | **Planned** |

---

## 2. Testing Strategy & Tiered Coverage Policy

Instead of applying a single flat coverage target that encourages trivial boilerplate tests on controllers, **unieee** enforces **tiered line-coverage thresholds** via **JaCoCo** (Java) and **`cargo-llvm-cov`** (Rust):

| Architectural Tier | Minimum Line Coverage | `1.0.0` Verified Actual | Scope | Testing Approach |
| :--- | :--- | :--- | :--- | :--- |
| **Core Business Logic & Security** | **`>= 90%`** *(target 90%–95%)* | Java: `94.8%–100%` across domains/security/guardrails<br>Rust: `93.8%–99.0%` across core crates & `*::core` | Java: `common.security`, `*.internal.domain*` (Rich Entities & `@Embeddable` VOs), `registration.internal.service.policy*`, `ai_advisor.internal.guardrail*`, `ai_advisor.internal.bitmask*`.<br>Rust: `unieee-domain`, `unieee-events`, `unieee-cacheline`, `enrollment-engine::core`, `enrollment-writer::core`, `sse-gateway::core`. | Focused JUnit 5 / Cargo unit tests and property-based tests (`proptest`) covering boundary values, state transitions, multi-university policy variants, multi-thread CAS concurrency, and security guardrails. |
| **Edge, Infrastructure & Integration** | **`>= 65%`** *(target 65%–75%)* | Java total: **`92.2%`** (`4224/4581` lines)<br>Rust total: **`86.4%`** (`8784/10163` lines; `*::edge` `69.7%–78.8%`) | Java: `controller`, `config`, `exception`, `outbox`, `cache`, `delta`, repositories, CRUD services.<br>Rust: `enrollment-engine::edge`, `enrollment-writer::edge`, `sse-gateway::edge`, and workspace total. | End-to-end `@ApplicationModuleTest` + `MockMvc` + Testcontainers PostgreSQL and Axum integration tests verifying SQL constraints, migrations, RBAC, SSE streams, metrics endpoints, and RFC 9457 `application/problem+json` error payloads. |

*(Java DTO records, MapStruct generated mappers, `@MappedSuperclass` base entities, `*Properties` classes, and `UnieeeApplication` are excluded from JaCoCo ratio noise.)*

---

## 3. Automated E2E Regression & Multi-Device `k6` Benchmarks (`tests/`)

> [!IMPORTANT]
> **On-Demand Only (Excluded from CI):** Neither the full live-stack E2E script nor the `k6` load benchmarks run inside GitHub Actions ([ci.yml](../../.github/workflows/ci.yml)), so CI stays fast and deterministic across runner sizes while operators and contributors run load/chaos tests explicitly on their target hardware.

### 3.1 Automated 7-Scenario E2E Regression Suite ([tests/e2e/run-e2e.sh](../../tests/e2e/run-e2e.sh))

Runs end-to-end against the full Compose stack with Python 3 stdlib ([e2e_suite.py](../../tests/e2e/e2e_suite.py)), saving JSON reports to `tests/e2e/results/`:
1. **Academic Setup & Non-Seat-Reserving Wish Survey:** Verifies curriculum/prerequisites/sections setup and confirms wish surveys never alter seat counts.
2. **Preload & Open Gate:** Executes `prepare-registration` -> `open-registration`, enforces `409 REGISTRATION_GATE_OPEN`, validates cohort wave rejection (`WINDOW_COHORT_NOT_ALLOWED`), `/api/v1/public/*`, `/enrollments/seats`, and `/enrollments/me`.
3. **Register, Rule Blocks & Live SSE:** Verifies `202 RESERVED -> CONFIRMED`, `Idempotency-Key` dedup, blocks on tuition debt / prerequisites / schedule overlap (Bitmask) / credit limit, plus `section_seat_changed` and `enrollment_confirmed` SSE frames.
4. **Drop -> SSE Release -> Re-book:** Drops a full section, observes SSE seat release, and confirms another student re-books the released seat.
5. **PostgreSQL Constraint Rejection & Revert:** Lowers `max_capacity` in PostgreSQL beneath RAM state, verifies writer rejection -> `unieee.enrollment.outcomes` sync restores RAM seat & removes student slot, and personal SSE delivers `enrollment_reverted`.
6. **Read-Only AI Advisor & Metrics Probes:** Confirms `ai_advisor` schedule options are bitmask-verified (`zeroSeatMutation`), blocks IDOR/prompt injection, checks lecturer roster, and inspects `/actuator/prometheus` & Rust `/metrics`.
7. **Close Registration & Reconciliation:** Executes `close-registration`, drains Kafka `commands` & `outcomes` lag to `0`, asserts `0|0|0` reconciliation, and stops `hot-path`.

### 3.2 Multi-Device `k6` Load Benchmarks ([tests/load/run-benchmarks.sh](../../tests/load/run-benchmarks.sh))

Supports hardware-scaled presets (`BENCH_PROFILE=smoke|laptop|workstation|stress`), custom overrides (`VUS`, `DURATION`, `TARGET_RPS`, `HOT_SECTIONS`, `HOT_SECTION_CAP`, `STUDENT_COUNT`), native `k6` or `grafana/k6` container execution (`--runner local|container`), two target network paths (`--network-mode host-tls|internal-http`, or shorthand `--internal-http`), configurable SSE probe placement (`--sse-mode auto|host|internal`), isolated rate-limit lift overlay ([compose.bench.yml](../../tests/load/compose.bench.yml) via `--disable-rate-limit` / backwards-compatible `--bench-nginx` with automatic `EXIT` restoration), optional Prometheus remote-write (`--prometheus-rw`), post-run bitmask + `0|0|0` reconciliation ([verify_invariants.py](../../tests/load/verify_invariants.py)), and Markdown/JSON SLO reports ([collect_report.py](../../tests/load/collect_report.py)):

- **`host-tls` (Default):** Targets `https://127.0.0.1:${UNIEEE_HTTPS_PORT:-8443}` to measure full end-to-end throughput including edge TLS termination.
- **`--internal-http` (`--network-mode internal-http`):** Attaches both `grafana/k6` and an internal `python:3.12-alpine` `sse_probe.py` container directly to the isolated `unieee_app` container network, targeting Nginx's internal non-TLS listener `http://reverse-proxy:8088` and streaming `k6` remote-write metrics directly to `http://prometheus:9090/api/v1/write` without opening any unencrypted HTTP ports on the host.

```bash
# Start core + loopback monitoring (Prometheus :9090 + Grafana :3000)
./scripts/unieee.sh up --monitoring

# Edge TLS benchmark suite (automatically disables & restores all service + Nginx rate limits)
./tests/load/run-benchmarks.sh --profile laptop --scenario all --disable-rate-limit --close-after

# Internal HTTP benchmark inside unieee_app (eliminates TLS termination overhead; keeps zero host HTTP ports)
./tests/load/run-benchmarks.sh --profile laptop --scenario all --internal-http --disable-rate-limit --close-after

# Intentional chaos Active-engine kill drill during Mixed Peak-Hour (verifies standby promote + zero drift)
./tests/load/run-benchmarks.sh --profile smoke --scenario 04 --chaos engine --disable-rate-limit --close-after
```

### 3.3 Isolated Rust Hot Path Full-Stack Benchmark ([tests/load-rust/](../../tests/load-rust/README.md))

> [!IMPORTANT]
> **Scope Disclaimer — Isolated Rust Stack Only (Excludes Java / Keycloak / Nginx):**
> The isolated suite in `tests/load-rust/` evaluates **only the Rust Hot Path stack** (`enrollment-engine`, `enrollment-writer`, `sse-gateway`, `PostgreSQL 17 + PgBouncer`, `Kafka 3.9 KRaft`, `Redis 7.4`, and a lightweight static `jwks-server`). It **does NOT include** Spring Boot `core-java`, Keycloak, or Nginx Reverse Proxy/TLS termination, and it leaves all original project APIs untouched.

- **Required Dependency for Scenario 05 (Host-Native CLI):** [`oha`](https://github.com/hatoo/oha) (`cargo install oha`, tested on `oha 1.17.0`) runs directly on the host machine (outside Docker/Podman) targeting `127.0.0.1:18081`.

```bash
# Full isolated Rust benchmark (k6 + 500 concurrent asyncio SSE + host-native oha CLI)
./tests/load-rust/run-rust-bench.sh --profile laptop
```

The measurements below come from `tests/load-rust/experiments/run.py`, where each experiment is one argument (named in the headings).

#### Environment and Method

The experiments ran on 28 December 2026 on an ordinary laptop, with every service and the load generator in containers on the same machine.

| Item | Value |
| :--- | :--- |
| Machine | AMD Ryzen 5 PRO 5650U, 6 cores / 12 threads, 23 GB RAM, NVMe SSD |
| Tools | `k6` for HTTP load, `pgbench` for the PostgreSQL control group, a Python client for SSE |
| Data | 5,000 virtual students, 5 sections with 50 seats and 21 sections with 5,000 seats |
| Scope | Rust cluster, PostgreSQL 17 + PgBouncer, Kafka 3.9 and Redis 7.4; no `core-java`, Keycloak or TLS. Only `failover` and `shared-ip` pass through Nginx |

Each experiment ran twice, and `a / b` means run 1 / run 2. The maximum-throughput sweep ran once, and its script is not in this repository yet.

#### Correctness Under Contention (`engine`)

5,000 students raced for one 50-seat section, 200 at a time, on 5 sections per run. All 10 rounds accepted exactly 50 students, stored exactly 50 rows and finished in 0.14 to 0.34 seconds. In a section restricted to one cohort, the 2,500 eligible students were accepted and the other 2,500 were rejected. The invariant check found 0 overbooked sections, 0 duplicate courses and 0 schedule conflicts, and the seat counts in RAM matched the database.

#### Speed Against PostgreSQL (`engine`, `spread`, `control`)

The table shows successful registrations per second. The two PostgreSQL approaches run through `pgbench` without HTTP or authentication and without waiting for the disk (`synchronous_commit = off`), because Kafka also acknowledges a command before it reaches the disk.

| Approach | One section, 10 connections | One section, 100 connections | 20 sections, 100 connections |
| :--- | ---: | ---: | ---: |
| Row lock (`SELECT … FOR UPDATE`) | 813 / 801 | 496 / 499 | 2,914 / 2,917 |
| Conditional `UPDATE` | 5,348 / 5,125 | 2,174 / 2,170 | 3,110 / 3,250 |
| **Rust cluster** | 3,763 / 3,732 | **23,319 / 22,318** | **19,390 / 19,908** |

With 100 connections on one section, the Rust cluster is 45 to 47 times faster than row locks and 10 to 11 times faster than a conditional `UPDATE`. Spread over 20 sections, it is still more than 6 times faster than both. With only 10 connections the conditional `UPDATE` is faster, so the design pays off when many students compete.

The Rust rate counts the `202` answer, when the seat is held and Kafka has the command. The writer then stores 3,200 to 3,700 registrations per second in PostgreSQL.

#### Failover (`failover`)

The active engine was killed after 12 seconds of steady load at 300 requests per second, 5 times per run.

| Measure | Run 1 | Run 2 |
| :--- | ---: | ---: |
| Interruption, median | 3.7 s | 3.4 s |
| Lowest – highest | 3.3 – 3.9 s | 3.3 – 3.5 s |
| Acknowledged registrations | 49,672 | 49,570 |
| Of these, lost | 0 | 0 |

Promoting the standby takes only about 0.17 seconds. Most of the remaining time goes to confirming that the active engine is down. A student who clicks during the interruption gets an error and has to try again, but no acknowledged seat is lost.

#### Seat-Count Delay (`sse`)

`k6` made 1,000 registrations per second while 20 extra streams measured the time from a seat change to its arrival.

| Open streams | Median (ms) | 95% within (ms) |
| ---: | ---: | ---: |
| 500 | 28 / 47 | 39 / 62 |
| 2,000 | 33 / 52 | 48 / 70 |
| 5,000 | 48 / 70 | 78 / 101 |

With 10 times more streams, the median delay less than doubles. No stream was dropped.

#### Fairness (`spammer`, `cart`, `shared-ip`)

- **Flooding:** an account with 50 threads held at most one seat. The other students were all accepted, and 95% of their requests finished within 3 ms.
- **Whole cart:** 2,000 students sent 7 sections each, and all 14,000 registrations were accepted in 2.2 to 2.8 seconds, against almost 27 seconds when clicking sections one by one.
- **Shared IP address:** with the default Nginx limit of 25 requests per second per address, only 1 of 5 students behind one address completed a 7-section cart, and none did in groups of 20 or more. At 1,000 requests per second, everyone in groups of 5, 20 and 100 did, and 432 to 470 students did in the group of 500. Raise this limit for places such as dormitories; the per-account limit still stops flooding.

#### Maximum Throughput

The load rose by 1,000 requests per second per step until it missed the target, then dropped to a stable level that was held for 20 seconds. The target was 95% within 500 ms, 99% within 1 second and fewer than 0.5% errors.

| Load | Sustained rate | 95% within | Errors |
| :--- | ---: | ---: | ---: |
| Writes only (register and drop) | about 21,300 requests/s | 63 ms | 0 |
| 60% reads, 40% writes | about 20,000 requests/s | 57 ms | 0 |

The latency stays far below the target. The limit was the CPU of the machine, which the load generator shares: at about 17,700 writes per second, the engine used fewer than 2 of the 12 threads on average, while `k6` used almost 4.

---

## 4. Continuous Integration Guardrails ([ci.yml](../../.github/workflows/ci.yml))

Every Pull Request into `dev` or `main` must pass **3 GitHub Actions jobs**:
1. **Infra, Scripts & Guardrails:**
   - Rejects any tracked secret files (`.env`, `*.pem`, `*.key`, `*.crt`, `*.p12`) or local-only workspace files.
   - Validates shell script syntax (`bash -n` / `sh -n`), including `20-enrollment-healthcheck.sh`, `tests/e2e/run-e2e.sh`, `tests/load/run-benchmarks.sh`, and `tests/load-rust/run-rust-bench.sh` *(without executing `k6` or `oha` in CI)*, plus `python3 -m py_compile` on `tests/load-rust/*.py`.
   - Validates Keycloak realm integrity (`registrationAllowed == false`, `accessTokenLifespan` in `1800..3600s`, all 3 roles, `unieee-first-broker-login-link-only` flow without `idp-create-user-if-unique`, and `UserProfileProvider` declaring admin-only editable `student_id` & `lecturer_id`), Nginx cache lock / read-write split / `:8089 stub_status` / failover config, Grafana JSON dashboards, and `compose.hotpath.yml` (`unieee.enrollment.outcomes`).
   - Validates all Compose configuration overlays (`compose.base.yml`, `compose.hotpath.yml`, `compose.monitoring.yml` standalone & combined `--profile hot-path`, `compose.letsencrypt.yml`, `compose.cloudflared.yml` quick & named, `tests/load/compose.bench.yml`, and `tests/load-rust/compose.rust-bench.yml`).
   - Verifies that all relative links in `README.md` and `README.vi.md` resolve cleanly.
2. **Spring Boot 4.1.3 Core & Modulith:**
   - Runs `./gradlew check --no-daemon` on Java 25 against real Testcontainers PostgreSQL, enforcing `ModularityVerificationTest` and JaCoCo tiered coverage rules.
3. **Rust Hot Path Workspace:**
   - Runs `cargo fmt --all -- --check`, `cargo clippy --workspace --all-targets -- -D warnings`, `cargo test --workspace`, and `cargo llvm-cov --workspace --json` verified by `python3 ci/check_coverage.py`.
