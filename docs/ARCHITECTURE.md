# MiniCloud architecture

This document walks through how MiniCloud is put together, one subsystem at a time. The
[README](../README.md) covers how to run it; the [ADRs](adr/) explain why the main design choices were made.

## The big picture

MiniCloud is one Spring Boot 3.2 application (Java 17) split into packages, one per AWS-like service. Every
package follows the same shape:

```
controller  →  service  →  repository (Spring Data JPA)  →  H2 or PostgreSQL
 (REST/JSON)   (rules,       (entities in domain/)
               state, I/O)
```

Services call each other directly, or publish Spring application events when the caller should not wait
(for example, an S3 upload publishes an event that the Lambda trigger dispatcher handles in the background).

The same process can also open a Swing desktop console (`--mode=DESKTOP`). The console is just another
client: it logs in and calls the REST API over HTTP like the CLI does.

## Request path and security

Every HTTP request passes through these filters, in order:

1. **`CorrelationIdFilter`** gives the request an id that appears in every log line it causes.
2. **`RateLimitFilter`** keeps one token bucket per client IP (120 API calls, 15 logins per minute by
   default). `X-Forwarded-For` is only believed when the direct caller is a configured trusted proxy.
3. **`JwtFilter`** authenticates the caller:
   - `Authorization: Bearer <jwt>`: the token is checked with the server's HMAC key
     (`auth/JwtUtil`).
   - `Authorization: AWS4-HMAC-SHA256 ...`: an AWS Signature V4 request (`auth/SigV4Verifier`). The server
     looks up the access key, decrypts its stored secret (`auth/SecretCipher`, AES-256-GCM), rebuilds the
     canonical request, and compares signatures in constant time. The signed `host` header and a 15-minute
     clock window are required.
4. **Spring Security** then requires a login for everything except login, health, Swagger and public website
   hosting, and `@PreAuthorize` checks roles on admin-only endpoints. Failures return JSON (or S3-style XML
   under `/s3`) with `401` for "not logged in" and `403` for "not allowed".

Every lookup of another object (bucket, instance, function, user, key) ends in
`SecurityUtils.validateAccountOwnership`, which rejects any caller from a different account with `403`.
Root and `ADMIN` mean "administrator of this account"; they give no access to other accounts.

Keys and the first admin password are created on first start by `auth/ServerSecrets` and kept in
`minicloud-data/secrets/`, so no secret is written in the source code.

## Subsystems

### IAM (`iam/`)
- Every tenant has a 12-digit account id. The first user of an account is its root user; others are IAM users.
- `PolicyEvaluator` reads AWS-style JSON policies (`Effect`, `Action`, `Resource`, with wildcards). An
  explicit `Deny` always wins over an `Allow`.
- Access keys: the id is public, the secret is shown once, then stored both as a BCrypt hash and encrypted
  (so signatures can be verified).
- Important actions are written to the audit log (`monitoring_audit_logs`) by `audit/AuditService`.

### EC2 (`compute/`)
- `InstanceStateMachine` allows only valid moves between `PENDING`, `RUNNING`, `STOPPING`, `STOPPED` and
  `TERMINATED`; anything else is rejected ([ADR-002](adr/ADR-002-instance-state-machine.md)).
- `RuntimeFactory` picks where an instance runs. With `minicloud.execution.mode=AUTO` (the default) it uses
  Docker (`alpine` containers) if `docker info` succeeds, otherwise a local process. `LOCAL`, `DOCKER` and
  `MOCK` force one choice.
- Commands sent to an instance go through `CommandSanitizer` first.
- `SecurityGroupController` manages security groups and their rules.

### Storage / S3 (`storage/`, `aws/`)
- Objects are files under `minicloud-data/storage/`; bucket and object metadata (size, ETag, content type)
  live in `s3_buckets` and `storage_objects`. Every path is checked to stay inside the storage root.
- Downloads with a `Range` header return `206 Partial Content`. The file is streamed through a bounded
  `InputStream`, so memory use does not grow with file size
  ([ADR-004](adr/ADR-004-byte-range-streaming.md)).
- `AwsS3WireController` maps the path-style S3 XML API (`/s3/{bucket}/{key}`) onto the same storage service.
- `WebsiteController` serves a bucket as a static website under `/site/`.

### Lambda (`lambda/`)
- A function's code is a file in a bucket. `LambdaExecutionService` copies it to a temporary folder and runs
  it with the matching runtime: `PythonLambdaRuntime`, `NodeLambdaRuntime`, `JavaLambdaRuntime`,
  `BashLambdaRuntime` or `DockerLambdaRuntime`. Creating a function with any other runtime is rejected
  with `400` and the list of supported runtimes; nothing falls back to Python.
- All process runtimes share `ProcessLambdaRuntime`: it writes the payload to stdin and reads stdout and
  stderr on their own threads while the process runs, so a function with a lot of output cannot fill the
  pipe and hang. A function that runs past its timeout is killed and reported with exit code `124`.
- The invocation succeeds only if the process exits with code `0`; stdout, stderr, duration and status are
  saved in `lambda_invocation_logs`.
- `s3_lambda_triggers` links a bucket event (`OBJECT_CREATED`, `OBJECT_DELETED`) to a function. On upload,
  an AWS-style S3 event JSON is built and the function is invoked asynchronously as a background task.

### RDS (`rds/`)
- Creating a database instance starts a real H2 TCP server on its own port, so you can connect to it with
  any JDBC client (`jdbc:h2:tcp://localhost:<port>/<db>`).

### Networking (`route/`)
- VPCs and subnets (`vpc_networks`, `vpc_subnets`) with CIDR address allocation (`VpcAddressAllocator`,
  `CidrMatcher`), network ACLs, Route 53 style hosted zones and records.
- `ProxyService` forwards requests to registered targets and health-checks them every 30 seconds.

### Messaging (`messaging/`)
- `SqsService`: standard and FIFO queues in memory, visibility timeouts (checked every second),
  deduplication and dead-letter queues.
- `LockFreeRingBufferQueue`: a bounded multi-producer, multi-consumer queue that uses `AtomicLong`
  cursors and compare-and-swap instead of locks ([ADR-003](adr/ADR-003-lock-free-ring-buffer.md)).
- `SnsService`: topics that fan out to queues, webhooks and functions.

### Monitoring (`monitoring/`, `websocket/`)
- Host metrics are read with OSHI and saved every 60 seconds (`system_metrics`); `/api/v1/monitoring`
  returns live JVM and host numbers.
- `AlarmEvaluator` checks alarms every 30 seconds; `AutoScalingService` replaces missing instances
  (interval `minicloud.autoscaling.eval-interval-ms`, default 60 seconds).
- Two WebSocket feeds: `/ws-events/tasks` (background task progress, filtered to the user's account) and
  `/ws-events/metrics`.

### Billing (`billing/`) and benchmarks (`benchmark/`)
- `BillingService` prices running resources every minute from an instance-type price table and produces
  summaries, rightsizing advice (instances under 10% average CPU) and CSV/JSON exports.
- `PlatformBenchmark` times real operations on the running server (JWT, SigV4, AES-GCM, queue, disk) and
  reports throughput and latency percentiles. Only one benchmark runs at a time.

## Background work

| What | How | Default |
|---|---|---|
| Long API operations (launch, invoke, trigger) | `@Async` tasks, progress in `background_tasks` | pool of 4–8 threads |
| Scheduled loops (metrics, billing, alarms, scaling, queue timeouts) | `@Scheduled` | 2 scheduler threads |
| Database connections | HikariCP | at most 5 |
| Cached lookups | Caffeine | 500 entries, 5 minutes |

On shutdown Spring waits up to 15 seconds for running work to finish.

## Database and migrations

Flyway creates and upgrades the schema at startup from `minicloud-api/src/main/resources/db/migration/`;
Hibernate runs in `validate` mode, so the entities and the migrations must agree.

| Migration | What it does |
|---|---|
| `V1__initial_schema.sql` | Core tables: IAM, compute, storage, Lambda, RDS, VPC, billing |
| `V2__…`, `V3__…` | Empty (`SELECT 1`): their changes were folded into V1. The files stay so databases that already applied them still pass Flyway validation |
| `V4__align_schema_with_entities.sql` | Brings the tables in line with the JPA entities |
| `V5__encrypted_access_key_secrets.sql` | Stores access-key secrets encrypted for SigV4 checks |

The default database is an H2 file (`minicloud-data/db/`). The `postgres` profile
(`application-postgres.properties`) switches to PostgreSQL with the same migrations.
