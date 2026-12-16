# MiniCloud

[![CI](https://github.com/AadityaUniyal/Mini-AWS/actions/workflows/ci.yml/badge.svg)](https://github.com/AadityaUniyal/Mini-AWS/actions/workflows/ci.yml)
![Java 17](https://img.shields.io/badge/Java-17-ED8B00?logo=openjdk&logoColor=white)
![Spring Boot 3.2](https://img.shields.io/badge/Spring%20Boot-3.2.5-6DB33F?logo=springboot&logoColor=white)
[![License: MIT](https://img.shields.io/badge/License-MIT-green.svg)](LICENSE)

MiniCloud is a small, self-hosted imitation of a few AWS services, written in Java 17 with Spring Boot.
It runs as one process on your own machine: you can launch "instances", store files in "buckets", run
functions when a file is uploaded, and watch costs and metrics, all without a cloud account.

It is a learning project. It copies the *ideas* of AWS (accounts, IAM users, access keys, signed requests,
instance lifecycles, event triggers) closely enough to explore them, but it is not a drop-in replacement for
AWS and is not meant to run in production.

---

## Contents

1. [What it can do](#what-it-can-do)
2. [How it is built](#how-it-is-built)
3. [Running it](#running-it)
4. [Using the command-line client](#using-the-command-line-client)
5. [Using the AWS CLI against MiniCloud](#using-the-aws-cli-against-minicloud)
6. [Security and configuration](#security-and-configuration)
7. [Measuring performance](#measuring-performance)
8. [Tests](#tests)
9. [Project layout](#project-layout)
10. [Design notes and limits](#design-notes-and-limits)

---

## What it can do

| Area | What MiniCloud actually does | REST base path |
|---|---|---|
| **IAM** | Accounts, root and IAM users, access keys. JSON policies are enforced on every S3, EC2, Lambda, RDS, SQS/SNS and Auto Scaling call: explicit deny wins, `*`/`?` wildcards, `NotAction`/`NotResource`, policy variables, and `IpAddress`, `String*`, `Date*`, `Numeric*`, `Bool` conditions (with `IfExists`) checked against the real request | `/api/v1/iam`, `/api/v1/auth` |
| **EC2** | Instances move through a state machine (`PENDING → RUNNING → STOPPING → STOPPED → TERMINATED`). Each runs as a Docker `alpine` container when Docker is available (CPU and memory limits from its instance type, an optional port published on `127.0.0.1`), otherwise as a local process. Stop and start keep the container and its files; terminate removes it. A health monitor marks an instance `FAILED` when its process or container dies and samples its CPU use (`docker stats` for containers). You can run commands inside it. | `/api/v1/compute/instances` |
| **S3** | Buckets and objects stored on disk with metadata in the database, byte-range downloads (HTTP 206), static website hosting | `/api/v1/storage`, `/api/v1/site` |
| **S3 wire API** | A path-style subset of the real S3 XML API, authenticated with AWS Signature Version 4: `BucketNotEmpty`, `NoSuchBucket`, and sorted, paged listings (`ListObjects` markers and `ListObjectsV2` continuation tokens) | `/s3` |
| **Lambda** | Functions in Python, Node.js, Java or Bash run in a throw-away container of their language's image when Docker is available (read-only, no network, no capabilities, memory/CPU/process limits), otherwise as local processes; the `DOCKER` runtime runs a shell handler in `alpine`. Any other runtime is rejected with `400`. Can be triggered by S3 uploads | `/api/v1/lambda` |
| **RDS** | Each "database instance" is a real H2 database server on its own local TCP port; only its master user can log in | `/api/v1/rds` |
| **VPC / networking** | VPCs, subnets with CIDR allocation, security groups and network ACLs that the reverse proxy enforces against the real client address (IPv4 and IPv6) | `/api/v1/vpc`, `/api/v1/networking/nacls`, `/routes`, `/proxy` |
| **Route 53** | Hosted zones with validated A, AAAA, CNAME, TXT and MX records; a resolver that follows CNAME chains and wildcards and answers `NXDOMAIN`/`NODATA`; proxy targets in your zones resolve through it | `/api/v1/route53` |
| **SQS / SNS** | Per-account standard and FIFO queues (ordered message groups, 5-minute deduplication), visibility timeouts, dead-letter queues; topics that fan out to queues, Lambda functions and HTTP endpoints | `/api/v1/messaging` |
| **CloudWatch** | Host metrics (via OSHI) and request counts, alarms, log groups and streams, audit log, live task and metric feeds over WebSocket | `/api/v1/monitoring`, `/ws-events/**` |
| **Auto Scaling** | Groups with min/desired/max capacity that launch real instances, replace unhealthy ones, and scale out and in on the members' measured CPU | `/api/v1/autoscaling/groups` |
| **Billing** | Cost estimates per instance type, usage summaries, CSV/JSON cost export, and rightsizing advice from each instance's own measured CPU (no data, no advice) | `/api/v1/billing` |
| **Chaos** | Kill a random instance's real process and check that its Auto Scaling group replaces it | `/api/v1/chaos` |

There are three ways to use it: a **Swing desktop console**, the **REST API** (with Swagger UI), and the
**`minicloud` command-line client**, which is also written in Java.

---

## How it is built

```
          Swing desktop console          minicloud CLI          AWS CLI (S3 only)
                    │                          │                        │
                    └───────── HTTP + JWT ─────┘                 HTTP + SigV4
                                   │                                    │
 ┌──────────────────────────── one Spring Boot process ─────────────────┴─────────────────┐
 │  Security filters: JWT or SigV4 check  →  rate limit per IP  →  role checks            │
 │                                                                                        │
 │  REST controllers ──► services: iam · compute · storage · lambda · rds · messaging ·   │
 │                                 route (VPC/DNS) · monitoring · billing · chaos         │
 │                                                                                        │
 │  Background work: @Async tasks, @Scheduled loops (metrics, alarms, auto scaling),      │
 │                   WebSocket broadcasts of task progress and metrics                    │
 │                                                                                        │
 │  Storage: H2 file database (or PostgreSQL) managed by Flyway · files on local disk     │
 └────────────────────────────────────────────────────────────────────────────────────────┘
```

- **One process, many modules.** Each AWS-like service is its own Java package with its own controller,
  service and entities. They talk through method calls and Spring events, not over the network. Why this
  was chosen over microservices is in [ADR-001](docs/adr/ADR-001-modular-monolith.md).
- **Two start modes.** `WEB` runs only the server (headless). `DESKTOP` also opens the Swing console, which
  talks to the same server over HTTP.
- **Database.** An H2 file database by default, or PostgreSQL with `--spring.profiles.active=postgres`.
  The schema is created and upgraded by Flyway migrations (`V1` to `V7`); Hibernate only validates it.
- **Long operations are tasks.** Launching an instance or invoking a function returns a task id at once;
  progress is saved in the database and pushed to `/ws-events/tasks`.

A tour of each subsystem is in [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md).

### Java and Spring Boot in this project

Where each language and framework feature is used, so you can find it in the code:

| Feature | Where |
|---|---|
| Records, a sealed interface, switch expressions, text blocks, pattern matching for `instanceof` | `DockerClient.Result`, `SigV4Verifier.Result` (sealed, two records), `RuntimeFactory`, `RealTimeDbService` |
| `ProcessBuilder` / `ProcessHandle`: child processes, process trees, CPU time | `LocalProcessRuntime`, `ProcessLambdaRuntime`, `InstanceCpuSampler` |
| Concurrency: `CompletableFuture`, executors, `Semaphore`, `ReentrantLock`, atomics, a lock-free ring buffer | `ProcessLambdaRuntime` (pipe readers), `LambdaExecutionService` (50 calls per account), `DockerClient` (one pull per image), `LockFreeRingBufferQueue` |
| Cryptography from the JDK: HMAC-SHA256, AES-GCM | `SigV4Verifier` (AWS Signature V4), `SecretCipher` |
| `java.net.http.HttpClient` | the CLI, SNS HTTP delivery, the reverse proxy (`ProxyService`) |
| Swing | the desktop console (`DESKTOP` mode) |
| Spring MVC, Bean Validation, a global `@RestControllerAdvice` | every `*Controller`, `GlobalExceptionHandler` |
| Spring Security: JWT and AWS SigV4 authentication, rate limiting and correlation ids as filters in one chain | `SecurityConfig`, `JwtFilter`, `SigV4Authenticator`, `RateLimitFilter`, `CorrelationIdFilter` |
| Spring Data JPA: optimistic locking (`@Version`), compare-and-set `@Modifying` queries | `Instance`, `InstanceRepository.compareAndSetState` |
| Flyway migrations with Hibernate in `validate` mode | `db/migration/V1`–`V7` |
| Application events and `@EventListener` | instance lifecycle and CPU events → `RightsizingAdvisorService`, task updates → `TaskWebSocketHandler` |
| `@Scheduled` loops | health checks, metrics, alarms, Auto Scaling |
| WebSockets | live task progress and metrics (`/ws-events/...`) |
| Spring Boot Actuator with custom health indicators | `HealthIndicators` (storage, Docker daemon) |
| Resilience4j: a retry and a circuit breaker per function | `LambdaExecutionService` |
| Profiles and externalised configuration | `application.properties`, `application-postgres.properties`, `@Profile("!test")` |
| JUnit 5 with real servers: `@SpringBootTest(RANDOM_PORT)`, `@EnabledIf`, `@TempDir` | `src/test/...`, including the Docker tests |

---

## Running it

**You need:** Java 17. Maven is not required; the included wrapper (`mvnw`) downloads it.
**Optional:** Docker. With Docker running, EC2 instances run in containers and Lambda functions in
containers of their language's image; without it both run as local processes. See [Docker](#docker) below.

**1. Build** (compiles everything and runs all tests; add `-DskipTests` to skip them):

```bash
./mvnw clean package          # Windows: .\mvnw.cmd clean package
```

This produces two runnable jars: `minicloud-api/target/minicloud-api-1.0.0.jar` (the server) and
`minicloud-cli/target/minicloud.jar` (the CLI).

**2. Start the server**

```bash
java -jar minicloud-api/target/minicloud-api-1.0.0.jar                 # WEB mode: server only
java -jar minicloud-api/target/minicloud-api-1.0.0.jar --mode=DESKTOP  # server + Swing console
```

Data is kept in `./minicloud-data/` under the folder you start it from: the database, uploaded files,
generated keys and logs.

**3. Log in.** The first start creates the user `admin` with a random password and saves it to
`minicloud-data/secrets/initial-admin-password.txt`. To choose the password yourself, set
`MINICLOUD_ADMIN_PASSWORD` before the first start.

Then open:

- Swagger UI (every endpoint, with "try it out"): <http://localhost:8080/swagger-ui.html>
- Health check: <http://localhost:8080/actuator/health>

**With Docker Compose** (no Java needed on the host):

```bash
docker compose up --build
```

The compose file keeps the database, files and keys in `./minicloud-data/` on the host.

### Docker

MiniCloud drives Docker through the `docker` command-line client (`DockerClient`). It finds the client on
`PATH` or in the usual Docker Desktop folders (`%LOCALAPPDATA%\Programs\DockerDesktop\resources\bin`,
`C:\Program Files\Docker\Docker\resources\bin`, `/usr/local/bin`, ...); set `MINICLOUD_DOCKER_BINARY`
to use another one. Images are pulled the first time they are needed.

| Setting | Values | Default |
|---|---|---|
| `MINICLOUD_EXECUTION_MODE` (`minicloud.execution.mode`) | `AUTO`, `DOCKER`, `LOCAL`, `MOCK` | `AUTO`: Docker if the daemon answers |
| `MINICLOUD_LAMBDA_ISOLATION` (`minicloud.lambda.isolation`) | `AUTO`, `DOCKER`, `PROCESS` | `AUTO`: containers if the daemon answers |
| `MINICLOUD_DOCKER_BINARY` (`minicloud.docker.binary`) | path to `docker` | found automatically |

- **EC2 instances** run in `alpine:3.20` as `minicloud-ec2-<id>`, with `--memory` and `--cpus` from the
  instance type (t2.micro 1 vCPU / 1 GiB up to m5.xlarge 4 vCPU / 16 GiB, capped at the CPUs Docker has),
  a process limit and `no-new-privileges`. Launch with `"port": 80` and the port is published on a free
  `127.0.0.1` port, returned as `hostPort`. The runtime is recorded per instance, so an instance launched
  in Docker is always stopped, checked and terminated in Docker.
- **Lambda functions** run as `docker run --rm -i` in `python:3.12-alpine`, `node:20-alpine`, `bash:5.2`
  or `eclipse-temurin:17-jdk-alpine` (on Linux as the code's owner, not root), with the code's folder mounted read-only at `/var/task`, a read-only
  root, `/tmp` as the only writable place, no network, all capabilities dropped, and memory, CPU and
  process limits. A function that times out has its container removed.

```bash
# Launch a web server in a container and reach it
curl -X POST localhost:8080/api/v1/compute/instances/launch -H "Authorization: Bearer $TOKEN" \
     -H "Content-Type: application/json" \
     -d '{"name":"web","type":"t2.small","port":80,"command":"echo \"read l; echo HTTP/1.0 200 OK; echo; echo hi\" > /tmp/h && nc -lk -p 80 -e sh /tmp/h"}'
curl localhost:8080/api/v1/compute/instances -H "Authorization: Bearer $TOKEN"   # shows hostPort
curl 127.0.0.1:<hostPort>/                                                       # hi
```

---

## Using the command-line client

```bash
alias minicloud='java -jar minicloud-cli/target/minicloud.jar'
# PowerShell: function minicloud { java -jar minicloud-cli\target\minicloud.jar @args }

minicloud config set-endpoint http://localhost:8080
minicloud auth login -u admin            # asks for the password
minicloud auth whoami

# EC2: launch, list, run a command inside, terminate
minicloud ec2 launch --name test-vm --type T2_MICRO
minicloud ec2 list
minicloud ec2 exec <instance-id> hostname
minicloud ec2 terminate <instance-id>

# S3: make a bucket, upload, list, download
minicloud s3 mb my-bucket
minicloud s3 upload my-bucket README.md
minicloud s3 ls my-bucket
minicloud s3 download my-bucket README.md -o copy-of-readme.md

# Lambda: upload code, register, invoke, run on every upload
minicloud lambda create --name hello --runtime PYTHON --bucket my-bucket --code-file hello.py
minicloud lambda invoke hello --payload '{"name":"MiniCloud"}'
minicloud lambda trigger add my-bucket hello
minicloud lambda logs hello

# Costs, chaos, live events and benchmarks
minicloud billing estimate --instance-type T2_MICRO
minicloud billing recommendations
minicloud autoscaling create web --min 2 --max 4
minicloud chaos terminate-random --asg web
minicloud watch tasks
minicloud bench server
```

Every command has `--help`, and `--json` prints the server's raw JSON for scripts. Settings are stored in
`~/.minicloud/config.json`; the environment variables `MINICLOUD_ENDPOINT` and `MINICLOUD_TOKEN` override
them. Exit codes: `0` success, `1` failed request, `2` usage error; `ec2 exec` and `lambda invoke` return the
exit code of the command or function they ran.

---

## Using the AWS CLI against MiniCloud

The `/s3` endpoint speaks a path-style subset of the S3 XML protocol. Requests must be signed with a
MiniCloud access key, exactly as they would be for AWS:

```bash
# 1. Create an access key (the secret is shown only once)
curl -s -X POST http://localhost:8080/api/v1/iam/access-keys -H "Authorization: Bearer $TOKEN"

# 2. Give it to the AWS CLI
export AWS_ACCESS_KEY_ID=<keyId> AWS_SECRET_ACCESS_KEY=<secretKey> AWS_DEFAULT_REGION=us-east-1

# 3. Point the AWS CLI at MiniCloud
aws --endpoint-url http://localhost:8080/s3 s3 mb s3://demo-bucket
aws --endpoint-url http://localhost:8080/s3 s3 ls
```

Implemented operations: list buckets, create, head and delete a bucket, list objects, and put, get (with
`Range`), head and delete an object. Not implemented: virtual-host style URLs, multipart upload, presigned
URLs and per-chunk streaming signatures.

---

## Security and configuration

- **Every API call needs a login.** A request without a valid `Authorization: Bearer <jwt>` gets `401`;
  a logged-in user without the right role gets `403`. WebSocket feeds (`/ws-events/**`) need the same
  header, and each user only sees their own account's tasks and metrics.
- **Accounts are isolated.** Every account owner is the administrator (root) of their own account only.
  Reading, changing or deleting another account's buckets, websites, instances, functions, triggers,
  databases, routes, users, keys, VPCs, log streams, alarms, tasks, audit logs, DNS zones, queues and
  topics returns `403` (or `404`), over both the REST API and the S3 API. Queue, topic and function names
  are per account, as on AWS; S3 bucket names are global, so a taken name returns `409`.
  `CrossAccountAccessIntegrationTest` and `AccountIsolationIntegrationTest` cover this.
- **IAM users get only what their policies allow.** The account's root user may do anything; every other
  user is checked against their attached and inline policies on each call, with the request's client
  address as `aws:SourceIp`. A policy that cannot be parsed, or a condition the evaluator does not know,
  counts as a deny, and such policies are refused with `400` when they are saved.
  `PolicyEvaluatorTest` and `IamEnforcementIntegrationTest` cover this.
- **No request forgery through the proxy.** Routes cannot point at the cloud metadata address, other
  link-local or multicast addresses, or MiniCloud itself, and redirects are not followed.
- **Browsers only from allowed origins.** CORS and WebSocket handshakes accept the origins in
  `MINICLOUD_CORS_ORIGINS` (localhost by default).
- **S3 wire requests are verified, not trusted.** The server recomputes the AWS Signature V4 from the stored
  access-key secret, checks that the `host` header was signed, and rejects requests more than 15 minutes
  old. Access-key secrets are stored encrypted with AES-256-GCM, because checking a signature needs the
  original secret (a one-way hash would not work).
- **No built-in passwords or keys.** The JWT signing key, the encryption master key and the first admin
  password are generated on first start into `minicloud-data/secrets/` (owner-only on POSIX file systems).
  Back that folder up together with the database: without `master.key`, stored access keys stop working.
- **Rate limits.** 120 API requests and 15 login attempts per minute per client IP. The `X-Forwarded-For`
  header is ignored unless the request comes from a proxy you list as trusted, so a client cannot fake its IP.
- **H2 web console** is off by default because it gives full database access.

All settings can be changed with environment variables:

| Variable | Default | What it does |
|---|---|---|
| `MINICLOUD_ADMIN_PASSWORD` | random, saved to the secrets folder | Password of the first `admin` user |
| `MINICLOUD_SECRETS_DIR` | `./minicloud-data/secrets` | Where generated keys and the first password are kept |
| `MINICLOUD_JWT_SECRET` | generated | Key that signs login tokens (32+ bytes) |
| `MINICLOUD_MASTER_KEY` | generated | Base64 AES key that encrypts access-key secrets |
| `MINICLOUD_API_RATE_LIMIT` / `MINICLOUD_AUTH_RATE_LIMIT` | `120` / `15` | Requests per minute per IP |
| `MINICLOUD_TRUSTED_PROXIES` | empty | Comma-separated proxy IPs allowed to set `X-Forwarded-For` |
| `MINICLOUD_CORS_ORIGINS` | `http://localhost:*,http://127.0.0.1:*` | Web origins allowed to call the API from a browser |
| `MINICLOUD_H2_CONSOLE` | `false` | Turn on `/h2-console` for local debugging |
| `MINICLOUD_MODE` | `WEB` | `WEB` or `DESKTOP` (same as `--mode=`) |

---

## Measuring performance

Numbers depend on the machine, so MiniCloud measures them instead of quoting them.

- **`minicloud bench server`** asks the server to time its own building blocks: issuing and checking a JWT,
  checking a SigV4 signature, AES-GCM encrypt + decrypt, a queue offer + poll, and a 4 KiB file
  write/read/delete. Each gets a warm-up, then every operation is timed on its own; the report gives
  operations per second and p50/p95/p99/max latency (`GET /api/v1/billing/benchmark`, admin only).
- **`minicloud bench http`** load-tests one endpoint end to end over HTTP from several threads and reports
  requests per second, latency percentiles and status codes. Raise the rate limit first
  (`MINICLOUD_API_RATE_LIMIT=1000000`), or you will be measuring the limiter.
- **`LockFreeRingBufferTest`** pushes 200,000 messages through the lock-free queue with 4 producer and 4
  consumer threads and prints the throughput (roughly 1 to 1.5 million messages per second on a laptop).

---

## Tests

```bash
./mvnw clean test                 # everything
./mvnw test -pl minicloud-cli     # only the CLI
```

282 tests in 42 classes: 254 in the server, 28 in the CLI. On a machine without the language images
pulled, 4 Docker function tests are skipped, and the host Bash test is skipped where `bash` cannot run; with no Docker at all,
the Docker test classes are skipped and everything else still runs.

- **Unit tests** cover the instance state machine, the ring buffer, billing maths, the SigV4 verifier (checked
  against the example signatures in AWS's own documentation), encryption, rate limiting and the benchmark.
- **Integration tests** start the real Spring Boot server on a random port, many of them on an empty database
  built only by the Flyway migrations. They cover the 401/403 rules, signed and forged S3 requests,
  multi-tenant isolation, IAM policy enforcement, SQS/SNS semantics, S3 listing and counters, Route 53
  resolution, Auto Scaling with chaos and self-healing on real processes, and the CLI driving the real server.
- **Docker tests** (`DockerRuntimeIntegrationTest`, `LambdaContainerTest`) run against a real Docker daemon
  and are skipped when there is none: container limits, a published port answering HTTP, stop/start keeping
  files, chaos `docker kill` and replacement, CPU from `docker stats`, and the function sandbox. The language
  image tests run when the image is present (`docker pull python:3.12-alpine`, ...). Other tests always use
  local processes (set in the Surefire configuration).
- **CI** (GitHub Actions) builds and tests every push on Ubuntu with JDK 17, with Docker available and the
  function images pulled first, so the Docker tests run there too; then it builds the Docker image.

---

## Project layout

```
Mini-AWS/
├── pom.xml                      parent Maven build (two modules)
├── docker-compose.yml           run the server in a container
├── docs/
│   ├── ARCHITECTURE.md          tour of each subsystem
│   └── adr/                     why the main design choices were made
├── minicloud-api/               the server (Spring Boot) and the Swing console
│   ├── Dockerfile
│   └── src/main/
│       ├── java/com/minicloud/api/
│       │   ├── auth/            JWT, SigV4 check, rate limiting, key handling
│       │   ├── iam/ compute/ storage/ lambda/ rds/ messaging/ route/
│       │   ├── monitoring/ billing/ chaos/ benchmark/ architecture/
│       │   ├── aws/             S3 XML wire protocol
│       │   ├── websocket/       live task feed
│       │   ├── domain/          JPA entities and repositories
│       │   ├── config/          Spring configuration, startup, first-run data
│       │   └── ui/              Swing desktop console (FlatLaf)
│       └── resources/
│           ├── application.properties
│           └── db/migration/    Flyway migrations V1–V5
└── minicloud-cli/               the `minicloud` command-line client (picocli)
    └── src/main/java/com/minicloud/cli/
        ├── commands/            config, auth, ec2, s3, lambda, billing, chaos, watch, bench
        ├── config/              ~/.minicloud/config.json and environment overrides
        ├── http/                REST client on java.net.http
        └── output/              tables, colours and JSON output
```

---

## Design notes and limits

The reasoning behind the main decisions is written up as Architecture Decision Records:

- [ADR-001](docs/adr/ADR-001-modular-monolith.md): one modular process instead of microservices
- [ADR-002](docs/adr/ADR-002-instance-state-machine.md): a state machine for the instance lifecycle
- [ADR-003](docs/adr/ADR-003-lock-free-ring-buffer.md): a lock-free ring buffer for the message queue
- [ADR-004](docs/adr/ADR-004-byte-range-streaming.md): streaming byte ranges without loading whole files

Known limits:

- It imitates AWS behaviour; it does not reproduce every AWS API, error code or edge case.
- Containers are not virtual machines: they share the host's kernel. Without Docker, instances and
  functions are plain host processes with no isolation at all. Only run code you trust.
- All instances share Docker's default network; VPCs, subnets and security groups are records, not real
  network isolation.
- SQS queues and SNS topics live in memory and are lost on restart. SNS delivers to `sqs`, `lambda` and
  `http` subscriptions; `https`, email and SMS are refused rather than faked.
- One server only: there is no clustering or replication.

---

## License

[MIT](LICENSE)
