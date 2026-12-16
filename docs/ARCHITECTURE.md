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

Every lookup of another object (bucket, instance, function, trigger, database, route, user, key) ends in
`SecurityUtils.validateAccountOwnership`, which rejects any caller from a different account with `403`.
Root and `ADMIN` mean "administrator of this account"; they give no access to other accounts. Names that
are unique only inside an account (Lambda functions, routes) are always looked up together with the
caller's account, so two accounts can both have a function called `hello` without ever reaching each other's.

Browsers may call the API only from the origins in `minicloud.cors.allowed-origins` (localhost by default),
and credentials mode is off: authentication is a header, never a cookie.

Keys and the first admin password are created on first start by `auth/ServerSecrets` and kept in
`minicloud-data/secrets/`, so no secret is written in the source code.

## Subsystems

### IAM (`iam/`)
- Every tenant has a 12-digit account id. The first user of an account is its root user; others are IAM users.
- `PolicyEvaluator` evaluates AWS-style JSON policies: an explicit `Deny` in any attached or inline policy
  wins, then any `Allow`, otherwise the request is denied. It supports `Action`/`NotAction`,
  `Resource`/`NotResource`, `*` and `?` wildcards (everything else literal), policy variables such as
  `${aws:username}`, and the `String*`, `IpAddress`/`NotIpAddress` (CIDR, IPv4 and IPv6), `Bool`, `Date*` and
  `Numeric*` condition operators with `IfExists`. Context keys come from the request: `aws:SourceIp` is the
  client address, plus `aws:CurrentTime`, `aws:EpochTime`, `aws:SecureTransport`, `aws:username`,
  `aws:userid`, `aws:PrincipalAccount`. It fails closed: an unparseable policy or an unknown condition
  operator on a `Deny` counts as a deny. `validate` refuses such documents when an inline policy is saved.
- `IamAuthorizer.require(action, resource)` is called at the top of every S3 (REST and wire), EC2, Lambda,
  RDS, SQS/SNS and Auto Scaling handler. The account's root user and calls the server makes itself
  (scheduled jobs) are not checked; a denied call is audited and answered with `403`.
- Access keys: the id is public, the secret is shown once, then stored both as a BCrypt hash and encrypted
  (so signatures can be verified).
- Important actions are written to the audit log (`monitoring_audit_logs`) by `audit/AuditService`.

### EC2 (`compute/`)
- `InstanceStateMachine` allows only valid moves between `PENDING`, `RUNNING`, `STOPPING`, `STOPPED` and
  `TERMINATED`; anything else is rejected ([ADR-002](adr/ADR-002-instance-state-machine.md)).
- Start, stop and terminate first claim the instance with a compare-and-set `UPDATE ... WHERE state = ?`
  that commits at once (`STOPPED -> PENDING`, `RUNNING -> STOPPING`, `-> TERMINATED`), and only then touch
  a process or container. A second request for the same instance finds it `PENDING` or `STOPPING` and gets
  `409`. Without this, eight simultaneous start requests launched eight processes, seven of them untracked
  (`InstanceStateRaceIntegrationTest` checks it). Starting a running instance or stopping a stopped one
  changes nothing, as on AWS.
- IAM policies are evaluated for the caller, not for the user who launched the instance.
- `InstanceHealthMonitor` checks every `RUNNING` instance (`minicloud.compute.health-check-interval-ms`,
  default 10 s; `minicloud.compute.health-check.enabled`). A process that exited with status 0 makes the
  instance `STOPPED`, any other exit or a vanished process `FAILED`, and an `InstanceFailedEvent` is
  published. For a live process, `InstanceCpuSampler` measures CPU time used since the last check
  (including child processes) and publishes an `InstanceCpuSampledEvent`.
- `LocalProcessRuntime.exec` reads stdout and stderr on their own threads while the command runs, so
  output larger than the pipe buffer cannot block it; each stream keeps at most `maxOutputBytes`.
- `RuntimeFactory` picks where a new instance runs. With `minicloud.execution.mode=AUTO` (the default) it
  uses Docker if the daemon answers (`DockerClient.isAvailable`, cached for 30 s), otherwise a local
  process; `LOCAL`, `DOCKER` and `MOCK` force one choice. The choice is saved in `runtime_type`, and every
  later action goes to that runtime (`RuntimeFactory.forInstance`), so a container is never checked as a
  process because Docker was briefly unreachable.
- `DockerComputeRuntime` runs an instance as `docker run -d` in `alpine:3.20` with `--memory`/`--cpus` from
  its `InstanceType`, `--pids-limit` and `no-new-privileges`, and publishes `instance_port` on a free
  `127.0.0.1` port (`host_port`). Stop is `docker stop` and start is `docker start` of the same container,
  so its files survive; terminate is `docker rm -f`; Chaos Monkey uses `docker kill` (exit 137, so the
  health check sees a crash). Status comes from `docker inspect`, CPU from `docker stats`, and `exec` is
  `docker exec`.
- `DockerClient` wraps the `docker` CLI: it finds the binary even when it is not on `PATH`, puts the
  binary's folder on the child's `PATH` (Docker Desktop's credential helper lives there), drains output
  on separate threads with a size cap, enforces timeouts, and pulls an image once under a per-image lock.
  On Windows it quotes every argument by the C runtime's rules, because `ProcessBuilder` does not escape
  double quotes inside an argument and `sh -c 'echo "a b"'` would reach the container split apart.
- Commands for a local-process instance go through `CommandSanitizer`, which refuses shell operators,
  because they run on the host. In a container the command runs in the container's own `sh`, so pipes,
  `&&` and redirects work there, as they would on an EC2 instance.
- `SecurityGroupController` manages security groups and their rules.

### Storage / S3 (`storage/`, `aws/`)
- Objects are files under `minicloud-data/storage/`; bucket and object metadata (size, ETag, content type)
  live in `s3_buckets` and `storage_objects`. Every path is checked to stay inside the storage root.
- Downloads with a `Range` header return `206 Partial Content`. The file is streamed through a bounded
  `InputStream`, so memory use does not grow with file size
  ([ADR-004](adr/ADR-004-byte-range-streaming.md)).
- `AwsS3WireController` maps the path-style S3 XML API (`/s3/{bucket}/{key}`) onto the same storage service.
  As on S3, `PutObject` needs an existing bucket (`NoSuchBucket`), `DeleteBucket` refuses a bucket that still
  holds objects (`409 BucketNotEmpty`), and listings come in UTF-8 key order, paged with `marker` (v1) or
  `continuation-token` (v2, `list-type=2`).
- A bucket's object count and total size are recounted from `storage_objects` after every write and
  delete, so overwriting a key does not inflate them.
- `WebsiteController` serves a bucket as a static website under `/api/v1/site/{bucket}/` without a login,
  once its owner has turned website hosting on. Only the owner can turn it on.
- A public-read bucket can be listed and downloaded by other accounts; uploads and deletes always need the
  owner.

### Lambda (`lambda/`)
- A function's code is a file in a bucket. `LambdaExecutionService` copies it to a temporary folder and runs
  it with the matching runtime: `PythonLambdaRuntime`, `NodeLambdaRuntime`, `JavaLambdaRuntime`,
  `BashLambdaRuntime` or `DockerLambdaRuntime`. Creating a function with any other runtime is rejected
  with `400` and the list of supported runtimes; nothing falls back to Python.
- All process runtimes share `ProcessLambdaRuntime`: it writes the payload to stdin and reads stdout and
  stderr on their own threads while the process runs, so a function with a lot of output cannot fill the
  pipe and hang. A function that runs past its timeout is killed and reported with exit code `124`.
- `LambdaIsolation` (`minicloud.lambda.isolation`: `AUTO`, `DOCKER`, `PROCESS`) decides whether the same
  runtimes run in containers. In a container the code's folder is mounted read-only at `/var/task`, the
  function runs as the owner of its code rather than root (on Linux), the
  root is read-only with a small `/tmp`, there is no network, all capabilities are dropped, and memory,
  CPU and process count are limited. Environment variables are passed as `-e NAME` with the value in the
  docker client's environment, so they never appear on a command line. On a timeout the container is
  removed by name. The result records which isolation was used.
- `LambdaExecutionService` retries timeouts once and keeps a circuit breaker per function, so one function
  that keeps failing does not block the others.
- The invocation succeeds only if the process exits with code `0`; stdout, stderr, duration and status are
  saved in `lambda_invocation_logs`.
- `s3_lambda_triggers` links a bucket event (`OBJECT_CREATED`, `OBJECT_DELETED`) to a function. On upload,
  an AWS-style S3 event JSON is built and the function is invoked asynchronously as a background task.
  A trigger can only join a bucket and a function of the same account, and the function is looked up in
  the bucket's account.

### RDS (`rds/`)
- Creating a database instance creates an H2 database owned by the master user, then starts an H2 TCP
  server for it on its own port, so any JDBC client can connect with
  `jdbc:h2:tcp://localhost:<port>/<db>` and the master user's name and password.
- The database checks the password itself; MiniCloud stores only a BCrypt hash of it. There is no `sa`
  user with an empty password.
- The server accepts connections from this machine only (no `-tcpAllowOthers`) and cannot be asked to
  create new databases (no `-ifNotExists`, which H2 documents as a way to run code on the host).
- Each instance has its own folder under `minicloud-data/rds/<account>/<instance-id>/`, which is deleted
  with the instance.

### Networking (`route/`)
- VPCs and subnets (`vpc_networks`, `vpc_subnets`), security groups and network ACLs. `CidrMatcher`
  matches IPv4 and IPv6 literals (an IPv4-mapped IPv6 client counts as IPv4) and never resolves names.
  The proxy checks the subnet's network ACL (rules in number order, first match wins) and the target's
  security group (any ingress rule covering protocol, port and source CIDR) against the real client address.
- `Route53Service`: hosted zones per account; A, AAAA, CNAME, TXT and MX records are validated (the value
  must fit the type, the name must be inside the zone, a CNAME cannot share its name). `resolve` answers
  from the most specific zone, prefers exact names over `*.` wildcards, follows CNAME chains (8 hops at
  most) and returns `NOERROR`, `NODATA` or `NXDOMAIN`. A proxy target whose host is in one of the route
  owner's zones is resolved there first.
- `ProxyService` is a small application load balancer. `POST /routes` registers a target with a host
  pattern or a path prefix; requests to `/proxy/...` are forwarded to the caller's own matching route, and
  targets are health-checked every 30 seconds.
- `ProxyTargetPolicy` guards against server-side request forgery. Targets on link-local addresses
  (including the `169.254.169.254` metadata service), the unspecified address, multicast and MiniCloud's own
  port are refused when the route is created and again on every request. The host is resolved once and the
  proxy connects to that address, so DNS rebinding cannot swap it. Redirects are returned to the client,
  not followed, and the caller's `Authorization` and `Cookie` headers are never forwarded.

### Messaging (`messaging/`)
- `SqsService`: per-account queues in memory. FIFO queues need a message group id, deliver each group in
  send order and hold back a group while one of its messages is in flight; a repeated deduplication id
  (or, without one, the same body) within 5 minutes is dropped and answered with the first message's id.
  Visibility timeouts are checked every second: an expired message returns to its place in the queue, or
  goes to the dead-letter queue (same account, same kind) after `maxReceiveCount` receives.
- `LockFreeRingBufferQueue`: a bounded multi-producer, multi-consumer queue that uses `AtomicLong`
  cursors and compare-and-swap instead of locks ([ADR-003](adr/ADR-003-lock-free-ring-buffer.md)).
- `SnsService`: per-account topics that fan out to `sqs` queues, `lambda` functions (with an SNS event)
  and `http` endpoints (the SNS JSON envelope, sent to the address `ProxyTargetPolicy` checked). Publish
  reports how many deliveries succeeded and failed. ARNs of other accounts are refused.

### Monitoring (`monitoring/`, `websocket/`)
- Host metrics are read with OSHI and saved every 60 seconds (`system_metrics`); `/api/v1/monitoring`
  returns live JVM and host numbers.
- `AlarmEvaluator` checks alarms every 30 seconds. `system_metrics` rows hold real host RAM and disk
  totals, JVM heap, process uptime and the number of API requests and 5xx answers since the last row
  (`RequestCounter`).
- `AutoScalingService` (`/api/v1/autoscaling/groups`, table `auto_scaling_groups`) keeps each group between
  its min and max size. Every `minicloud.autoscaling.eval-interval-ms` (default 15 s) it health-checks the
  members, terminates unhealthy ones, launches instances up to the desired capacity and terminates the
  newest extras; it scales out by one when the members' average measured CPU is above the group's
  threshold and in by one after a run of low samples. Every action is kept in the group's activity log.
- `ChaosService` kills the process tree of a random running instance of the caller (or of one group),
  then runs the health check and the group's reconcile at once and reports whether a replacement came up.
- Two WebSocket feeds: `/ws-events/tasks` (background task progress, filtered to the user's account) and
  `/ws-events/metrics`.

### Billing (`billing/`) and benchmarks (`benchmark/`)
- `BillingService` prices running resources every minute from an instance-type price table and produces
  summaries, rightsizing advice and CSV/JSON exports. Rightsizing uses each instance's own CPU samples
  from the health monitor (the last 60); an instance under 10% average gets a smaller type suggested, and an
  instance that has not been measured yet gets no advice.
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
| `V6__auto_scaling_groups.sql` | Auto Scaling groups, and the group an instance belongs to |
| `V7__instance_runtime_and_ports.sql` | The runtime that launched each instance, its port and the published host port |

The default database is an H2 file (`minicloud-data/db/`). The `postgres` profile
(`application-postgres.properties`) switches to PostgreSQL with the same migrations.
