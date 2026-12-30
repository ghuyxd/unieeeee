# Bộ Benchmark Cô lập Cụm Rust Hot Path (`tests/load-rust/`)

**Ngôn ngữ:** [English](./README.md) | **Tiếng Việt** | [Quay lại README gốc](../../README.vi.md)

Bộ benchmark **cô lập hoàn toàn** dành riêng cho **cụm dịch vụ Rust Hot Path** (`enrollment-engine`, `enrollment-writer`, `sse-gateway`) cùng tầng dữ liệu tối thiểu (`PostgreSQL 17`, `PgBouncer`, `Redis 7.4`, `Apache Kafka 3.9 KRaft` và `jwks-server` tĩnh gọn nhẹ).

> [!IMPORTANT]
> **Lưu ý Phạm vi — Chỉ Benchmark Stack Rust Cô lập (Chưa tính Java / Keycloak / Nginx):**
> Bộ benchmark này **chỉ đo riêng cụm Rust Hot Path** (`enrollment-engine`, `enrollment-writer`, `sse-gateway`, `PostgreSQL + PgBouncer`, `Kafka`, `Redis`), **không bao gồm** Spring Boot `core-java`, Keycloak hay Nginx Reverse Proxy / TLS termination. Để kiểm thử toàn bộ hệ thống end-to-end (có `core-java`, Keycloak và Nginx), hãy dùng [tests/load/run-benchmarks.sh](../load/run-benchmarks.sh).

---

## 1. Kiến trúc & Cơ chế Cô lập

- **Không sửa API hay mã nguồn gốc:** Dùng nguyên trạng Dockerfile (`services/rust-enrollment/Dockerfile`), các file Flyway SQL (`V002`–`V006`) và cấu hình PgBouncer (`infra/pgbouncer/`) ở chế độ chỉ đọc (`:ro`).
- **Không cần Keycloak hay Core-Java:** [seed_isolated.py](./seed_isolated.py) sinh cặp khóa RSA-2048 tạm thời trong `.work/`, phục vụ `.work/jwks.json` qua container `nginx:1.27-alpine` (~10 MB, `jwks-server`), tự ký JWT `RS256` kèm claim `student_id` + role `STUDENT` và nạp thẳng dữ liệu mẫu vào PostgreSQL.
- **Không xung đột với stack chính:** Chạy bằng Compose project riêng (`unieee-rust-bench`), mạng bridge riêng (`bench_net`), mở cổng loopback nội bộ (`127.0.0.1:18081`) cho `oha` chạy trực tiếp trên máy host và tự động `down -v` dọn sạch sau khi hoàn tất.

```text
  Host CLI: oha ─────────► 127.0.0.1:18081 ──┐
                                              ▼
  Container: k6 (HTTP) ──────────────────► enrollment-engine (:8081) ──► Kafka ──► enrollment-writer (:8082) ──► PgBouncer ──► PostgreSQL 17
                                                    │                                        │
                                                    └─────── Redis Pub/Sub (tentative / confirmed) ────────┘
                                                                        │
  Container: asyncio sse_bench.py ───────► sse-gateway (:8083) ◄────────┘
  (100 .. 5,000+ kết nối SSE đồng thời: 70% /api/v1/sse/sections + 30% /api/v1/sse/me)
```

---

## 2. Công cụ Phụ thuộc & Yêu cầu Môi trường

| Thành phần | Mục đích | Cách cài đặt |
| :--- | :--- | :--- |
| **`oha`** *(CLI phát tải HTTP viết bằng Rust, đã test trên `1.17.0`)* | **Kịch bản 05** (chạy **trực tiếp trên máy host**, không qua Docker/Podman) | `cargo install oha` *(hoặc `brew install oha`, `pacman -S oha`, hoặc tải binary từ [hatoo/oha](https://github.com/hatoo/oha/releases))* |
| **Podman** *(ưu tiên)* hoặc **Docker** + Compose plugin | Chạy hạ tầng cô lập, cụm Rust, `grafana/k6` và `python:3.12-alpine` | Cài qua trình quản lý gói hệ điều hành |
| **Python 3** (`3.10+`, tùy chọn `cryptography`, tự fallback `openssl`) | Chạy [seed_isolated.py](./seed_isolated.py), [verify_invariants_isolated.py](./verify_invariants_isolated.py), [collect_rust_report.py](./collect_rust_report.py) | Có sẵn trên hầu hết hệ thống Linux/macOS |

> **Lưu ý:** Nếu máy chưa cài `oha`, chạy `--scenario all` sẽ bỏ qua Kịch bản 05 kèm cảnh báo và vẫn chạy `01`–`04`; nếu chỉ định `--scenario 05`, hệ thống bắt buộc phải có `oha` trong `PATH`.

---

## 3. Các Kịch bản Benchmark (`01`–`05`)

1. **`01-engine-read-rps` (`k6` trong mạng nội bộ):** Đo trần RPS đọc trực tiếp từ RAM trên `enrollment-engine` (`70% GET /api/v1/enrollments/seats`, `30% GET /api/v1/enrollments/me`).
2. **`02-engine-write-contention` (`k6` trong mạng nội bộ):** Đo tranh chấp ghi lock-free CAS (`80% POST /register`, `15% POST /drop`, `5% GET /status/{eventId}`), tách rõ request `202` với từ chối nghiệp vụ hợp lệ (`409`/`422`), độ trễ đẩy Kafka và batch commit PostgreSQL của `enrollment-writer`.
3. **`03-sse-concurrency-fanout` (`asyncio` + `k6` churn driver):** Mở đồng thời `N` kết nối SSE dài hạn (`70% /api/v1/sse/sections/{termId}` + `30% /api/v1/sse/me`) bằng [sse_bench.py](./sse_bench.py) kết hợp luồng `REGISTER`/`DROP` liên tục (`03-sse-write-driver.js`) để đo số kết nối đồng thời, handshake latency, tốc độ fan-out (`ev/s`), độ trễ lan truyền và slow-consumer drops.
4. **`04-fullstack-mixed-peak` (`k6` + `asyncio` SSE):** Chạy đồng thời đọc, ghi/hủy tranh chấp, kiểm tra trạng thái và SSE ở tải đỉnh trên toàn stack Rust; sau đó drain Kafka lag về `0`, kiểm tra trùng lịch Bitmask 20 tuần, đối soát 3 chiều PostgreSQL (`0|0|0`) và đối chiếu khớp 100% RAM == PostgreSQL.
5. **`05-oha-host-native` (`oha` CLI chạy trực tiếp trên host -> `127.0.0.1:18081`):** Dùng CLI `oha` (viết bằng Rust) chạy trực tiếp trên máy thật không qua container cho cả `05a-oha-read` (`GET /seats` + `GET /me`) và `05b-oha-write` (`POST /register`).

---

## 4. Preset Cấu hình & Cách chạy

| Preset | Sinh viên | VUs (`k6` Đọc/Ghi/Hỗn hợp) | Kết nối SSE Đồng thời | Concurrency `oha` Host | Thời lượng |
| :--- | ---: | ---: | ---: | ---: | ---: |
| `smoke` | 200 | 20 | 100 | 50 | 15s |
| `laptop` | 1,000 | 60 | 500 | 100 | 30s (`oha`: 20s) |
| `workstation` | 2,500 | 150 | 2,000 | 200 | 45s (`oha`: 30s) |
| `stress` | 5,000 | 300 | 5,000 | 400 | 60s (`oha`: 45s) |

```bash
# 1. Kiểm tra nhanh mức smoke (~1-2 phút, tự dọn sạch container/volume khi thoát)
./tests/load-rust/run-rust-bench.sh --profile smoke

# 2. Chạy đầy đủ cấu hình laptop (k6 + 500 SSE đồng thời + oha CLI trực tiếp trên host)
./tests/load-rust/run-rust-bench.sh --profile laptop

# 3. Chạy riêng kịch bản oha CLI hoặc thử tải kết nối SSE quy mô lớn
./tests/load-rust/run-rust-bench.sh --profile laptop --scenario 05 --oha-concurrency 200
./tests/load-rust/run-rust-bench.sh --profile workstation --scenario 03 --sse-connections 3000

# 4. Chạy benchmark khi BẬT cơ chế Token Bucket rate limiting ở từng service
./tests/load-rust/run-rust-bench.sh --profile laptop --rate-limit on
```

Báo cáo Markdown và JSON tự động xuất tại `tests/load-rust/results/<run-id>-report.{md,json}`.

Kết quả ở mục 5 đến từ một kịch bản khác, trong đó mỗi thí nghiệm là một tham số. Kịch bản này cần lệnh `docker` và ghi kết quả vào `tests/load-rust/results/exp-<tên>/result.json`:

```bash
python3 tests/load-rust/experiments/run.py engine   # engine|spread|control|failover|spammer|cart|sse|shared-ip
```

---

## 5. Kết quả Thực nghiệm (`experiments/run.py`)

### Môi trường và cách đo

Các thí nghiệm được chạy ngày 28/12/2026 trên một máy tính xách tay phổ thông, trong đó mọi dịch vụ và bộ phát tải cùng chạy trong container trên máy này.

| Mục | Giá trị |
| :--- | :--- |
| Máy | AMD Ryzen 5 PRO 5650U, 6 nhân 12 luồng, 23 GB RAM, SSD NVMe |
| Công cụ | `k6` để tạo tải HTTP, `pgbench` cho nhóm đối chứng, chương trình Python cho kênh SSE |
| Dữ liệu | 5.000 sinh viên ảo, 5 lớp 50 chỗ và 21 lớp 5.000 chỗ |
| Phạm vi | Cụm Rust, PostgreSQL 17 + PgBouncer, Kafka 3.9 và Redis 7.4; chưa bao gồm `core-java`, Keycloak và TLS. Chỉ `failover` và `shared-ip` đi qua Nginx |

Mỗi thí nghiệm chạy hai lần độc lập, trình bày dưới dạng lần 1 / lần 2. Riêng phép dò thông lượng tối đa chạy một lượt, và kịch bản của phép dò này chưa có trong repo.

### Tính đúng khi tranh chỗ (`engine`)

5.000 người ảo cùng tranh một lớp 50 chỗ, trong đó 200 người gửi cùng lúc, lặp lại trên 5 lớp ở mỗi lần đo. Cả 10 lượt đều có đúng 50 người được nhận, cơ sở dữ liệu ghi đúng 50 dòng, và mỗi lượt xong trong 0,14 đến 0,34 giây. Với lớp giới hạn khóa, 2.500 người đúng khóa được nhận và 2.500 người còn lại bị từ chối. Chương trình quét dữ liệu cho kết quả 0 lớp vượt sĩ số, 0 trường hợp trùng môn, 0 trường hợp trùng lịch, và sĩ số trong RAM khớp với cơ sở dữ liệu.

### Tốc độ so với cách làm trong PostgreSQL (`engine`, `spread`, `control`)

Bảng dưới đây ghi số đăng ký thành công mỗi giây. Hai cách làm trong PostgreSQL chạy bằng `pgbench`, bỏ qua tầng HTTP và bước xác thực, đồng thời không chờ ghi đĩa (`synchronous_commit = off`), vì Kafka trong hệ thống cũng xác nhận lệnh trước khi dữ liệu xuống đĩa.

| Cách làm | Một lớp, 10 kết nối | Một lớp, 100 kết nối | 20 lớp, 100 kết nối |
| :--- | ---: | ---: | ---: |
| Khóa dòng (`SELECT … FOR UPDATE`) | 813 / 801 | 496 / 499 | 2.914 / 2.917 |
| `UPDATE` có điều kiện | 5.348 / 5.125 | 2.174 / 2.170 | 3.110 / 3.250 |
| **Cụm Rust** | 3.763 / 3.732 | **23.319 / 22.318** | **19.390 / 19.908** |

Khi 100 kết nối dồn vào một lớp, cụm Rust nhanh gấp 45 đến 47 lần khóa dòng và gấp 10 đến 11 lần `UPDATE` có điều kiện. Khi rải ra 20 lớp, cụm Rust vẫn cao hơn cả hai cách trên 6 lần. Ở mức 10 kết nối, `UPDATE` có điều kiện nhanh hơn, vì vậy lợi ích của thiết kế thể hiện khi nhiều người cùng tranh chỗ.

Số của cụm Rust tính tới lúc trả lời `202`, khi chỗ đã được giữ và lệnh đã nằm trong Kafka. Ở phía sau, writer ghi xuống PostgreSQL 3.200 đến 3.700 đăng ký mỗi giây.

### Khả năng chịu lỗi (`failover`)

Kịch bản gửi đều 300 yêu cầu mỗi giây, sau 12 giây thì tắt đột ngột máy chính, lặp lại 5 lượt ở mỗi lần đo.

| Chỉ số | Lần 1 | Lần 2 |
| :--- | ---: | ---: |
| Thời gian gián đoạn, trung vị | 3,7 giây | 3,4 giây |
| Thấp nhất – cao nhất | 3,3 – 3,9 giây | 3,3 – 3,5 giây |
| Đăng ký đã báo nhận | 49.672 | 49.570 |
| Trong đó thất lạc | 0 | 0 |

Riêng bước đưa máy dự phòng lên chỉ mất khoảng 0,17 giây, phần lớn thời gian còn lại dành cho việc dò để chắc chắn máy chính đã ngừng. Sinh viên bấm đúng lúc gián đoạn sẽ nhận lỗi và cần bấm lại, còn mọi chỗ đã báo nhận đều được giữ trọn.

### Độ trễ của sĩ số trên màn hình (`sse`)

`k6` tạo ra 1.000 đăng ký mỗi giây, trong khi 20 kết nối riêng đo khoảng thời gian từ lúc sĩ số đổi tới lúc nhận được tin.

| Số kết nối đang mở | Trung vị (ms) | 95% số tin tới trong (ms) |
| ---: | ---: | ---: |
| 500 | 28 / 47 | 39 / 62 |
| 2.000 | 33 / 52 | 48 / 70 |
| 5.000 | 48 / 70 | 78 / 101 |

Khi số kết nối tăng 10 lần, độ trễ trung vị chỉ tăng chưa tới 2 lần, đồng thời mọi kết nối đều được duy trì tới hết phép đo.

### Sự công bằng (`spammer`, `cart`, `shared-ip`)

- **Gửi dồn:** tài khoản dùng 50 luồng giữ được tối đa một chỗ, trong khi người dùng bình thường được nhận đầy đủ và 95% yêu cầu của họ xong trong 3 mili giây.
- **Gửi cả giỏ:** 2.000 sinh viên cùng gửi giỏ 7 lớp, toàn bộ 14.000 lượt đăng ký được nhận trong 2,2 đến 2,8 giây, so với gần 27 giây khi bấm từng lớp.
- **Chung địa chỉ mạng:** ở mức mặc định của Nginx là 25 yêu cầu mỗi giây cho một địa chỉ, chỉ 1 trong 5 sinh viên chung địa chỉ gửi được trọn giỏ 7 lớp, còn từ 20 người trở lên thì không ai gửi được. Ở mức 1.000 yêu cầu mỗi giây, mọi sinh viên trong các nhóm 5, 20 và 100 người đều gửi được trọn giỏ, nhóm 500 người đạt 432 đến 470. Vì vậy cần nâng mức này cho những nơi như ký túc xá, còn việc chống gửi dồn do hạn mức theo tài khoản đảm nhận.

### Thông lượng tối đa

Tải được tăng thêm 1.000 yêu cầu mỗi giây ở từng bước cho tới khi chạm ngưỡng, sau đó giảm dần để tìm mức ổn định và chạy giữ tải 20 giây để xác nhận. Một mức tải được tính là đạt khi 95% yêu cầu xong trong 500 mili giây, 99% xong trong 1 giây và tỷ lệ lỗi dưới 0,5%.

| Loại tải | Mức duy trì | 95% xong trong | Lỗi |
| :--- | ---: | ---: | ---: |
| Chỉ ghi (đăng ký và hủy) | khoảng 21.300 yêu cầu/giây | 63 ms | 0 |
| 60% đọc, 40% ghi | khoảng 20.000 yêu cầu/giây | 57 ms | 0 |

Độ trễ vẫn thấp hơn nhiều so với ngưỡng đặt ra. Giới hạn nằm ở bộ xử lý của máy đo, vốn phải chia cho cả bộ phát tải: khi ghi khoảng 17.700 yêu cầu mỗi giây, engine dùng trung bình chưa tới 2 trong số 12 luồng, trong khi `k6` dùng gần 4 luồng.
