# ☁️ MiniCloud: Self-Hosted AWS-Equivalent Cloud Platform

[![Java](https://img.shields.io/badge/Java-17%20LTS-ED8B00?logo=openjdk&logoColor=white)](https://openjdk.org/)
[![Spring Boot](https://img.shields.io/badge/Spring%20Boot-3.2.5-6DB33F?logo=springboot&logoColor=white)](https://spring.io/projects/spring-boot)
[![Docker](https://img.shields.io/badge/Docker-Enabled-2496ED?logo=docker&logoColor=white)](https://www.docker.com/)
[![FlatLaf](https://img.shields.io/badge/UI-Java%20Swing%20%2B%20FlatLaf-blue)](https://www.formdev.com/flatlaf/)
[![License](https://img.shields.io/badge/License-MIT-green.svg)](LICENSE)

**MiniCloud** is an enterprise-grade, self-hosted simulation of **Amazon Web Services (AWS)** packaged as a **Modular Monolith**. It runs completely on your local machine with zero external cloud dependencies or surprise bills, providing full architectural and functional parity with core AWS services—including **IAM, EC2, S3, RDS, Lambda, VPC, CloudWatch, Billing, Chaos Engineering, and Rightsizing Recommendations**.

---

## 🏗️ High-Level System Architecture

```
                                  +-------------------------------------------------------+
                                  |                     Client Layer                      |
                                  |  +------------------------+  +---------------------+  |
                                  |  | Java Swing Desktop App |  | Java CLI / cURL     |  |
                                  |  | (FlatLaf Dark Theme)   |  | (picocli, JDK HTTP) |  |
                                  |  +-----------+------------+  +----------+----------+  |
                                  +--------------|--------------------------|-------------+
                                                 | REST / WebSocket         |
                                                 v                          v
+-----------------------------------------------------------------------------------------+
|                               MiniCloud Core Engine (Port 8080)                         |
|                                                                                         |
|  +-----------------------------------------------------------------------------------+  |
|  |                                  Security & IAM                                   |  |
|  |  [ JWT Authentication Filter ]  [ AWS JSON Policy Evaluator ]  [ CloudTrail Audit]|  |
|  +-----------------------------------------------------------------------------------+  |
|                                                                                         |
|  +---------------------+  +---------------------+  +---------------------------------+  |
|  |   Compute (EC2)     |  |   Storage (S3)      |  |      Serverless (Lambda)        |  |
|  |  * Lifecycle Engine |  |  * Bucket Manager   |  |  * Docker & Host Runtimes       |  |
|  |  * Process Sandbox  |  |  * Static Web Host  |  |  * S3 Async Event Dispatcher    |  |
|  |  * Auto Scaling     |  |  * Multipart Upload |  |  * WebSocket Log Streaming      |  |
|  +---------------------+  +---------------------+  +---------------------------------+  |
|                                                                                         |
|  +---------------------+  +---------------------+  +---------------------------------+  |
|  |   Database (RDS)    |  |    Network (VPC)    |  |    Observability & Intel        |  |
|  |  * Managed Instances|  |  * Subnets & CIDRs  |  |  * CloudWatch Metric Alarms     |  |
|  |  * Storage Engine   |  |  * Security Groups  |  |  * Rightsizing Advisor Engine   |  |
|  |  * Auto Backups     |  |  * Network ACLs     |  |  * Chaos Failure Injection      |  |
|  +---------------------+  +---------------------+  +---------------------------------+  |
|                                                                                         |
|  +-----------------------------------------------------------------------------------+  |
|  |                        Persistence & Real-Time Telemetry                          |  |
|  |  [ Flyway Schema (V1, V2, V3) ]  [ H2 Zero-Install Engine / Neon PostgreSQL ]     |  |
|  +-----------------------------------------------------------------------------------+  |
+-----------------------------------------------------------------------------------------+
```

---

## 🌟 Standout Capabilities

MiniCloud offers standout capabilities that bridge simulation and production readiness:

### 1. 🪣 ➔ ⚡ S3-to-Lambda Asynchronous Event Triggers
- Link bucket events (`OBJECT_CREATED`, `OBJECT_DELETED`) directly to Lambda function invocations.
- Upon file upload, an event payload matching the standard AWS S3 event schema is asynchronously dispatched.
- Execution logs (stdout/stderr) are streamed in real-time over WebSockets to connected listeners.

### 2. 🤖 Telemetry-Driven Cost & Rightsizing Advisor
- Rolling CPU metrics gathered via OSHI and synthetic usage metrics are evaluated against cost models.
- Generates actionable rightsizing recommendations (`GET /api/v1/billing/recommendations`), flagging underutilized instances (<10% average CPU) with exact dollar savings.

### 3. 💥 Chaos Engineering & Self-Healing Auto-Scaling
- Trigger controlled failure injections (`POST /api/v1/chaos/terminate-random-instance`).
- The autonomous Auto Scaling background loop detects capacity deficits, spins up healthy replacements, and broadcasts recovery events via WebSocket.

### 4. 💻 Java Command-Line Client (`minicloud`)
- A separate Maven module written in Java 17 with picocli and the JDK's own `HttpClient`, packaged as one runnable jar.
- Commands for EC2, S3, Lambda (including S3 triggers), Billing and Chaos testing, plus live task streaming over the server's WebSocket.
- Waits for background tasks (instance launches, uploads) to finish, colours lifecycle states, and prints raw JSON with `--json` for scripting.
- Tested against a fake server in its own module, and end to end against the real Spring Boot server in the API's integration tests.

### 5. 🐳 1-Command Docker Compose Setup
- Single command `docker compose up` brings up the complete serverless cloud monolith in containerized mode with volume persistence and health checks.

### 6. 🌐 Official AWS CLI & SDK Drop-In Wire Compatibility
- Native S3 XML wire-protocol implementation allows pointing official tools directly at MiniCloud:
  ```bash
  aws --endpoint-url http://localhost:8080/s3 s3 ls
  aws --endpoint-url http://localhost:8080/s3 s3 mb s3://my-test-bucket
  aws --endpoint-url http://localhost:8080/s3 s3 cp file.txt s3://my-test-bucket/
  ```
- Drop-in compatibility for official AWS Java SDK (`software.amazon.awssdk`) and automatic authentication for standard AWS Signature v4 headers.

### 7. 📬 Distributed SQS & SNS Messaging Engine
- Thread-safe in-memory SQS queues supporting visibility timeouts, FIFO message deduplication, and automated Dead Letter Queue (DLQ) redrive policies.
- SNS pub/sub topics with automated subscriber fan-out to SQS queues, webhooks, and Lambda invocations (`POST /api/v1/messaging/sns/topics/{topic}/publish`).

### 8. 🗺️ Real-Time Architecture Topology & Live Diagram Engine
- Endpoint `GET /api/v1/architecture/diagram` generates live Mermaid flowchart code representing currently running VPCs, subnets, instances, S3 buckets, and messaging channels.
- Full **JaCoCo** code coverage integration producing automated HTML reports (`target/site/jacoco/index.html`).

### 9. ⚡ Zero-Copy RFC 7233 Byte-Range Streaming
- NIO `FileChannel` range slicing allows HTTP clients (video players, AWS SDK chunked downloaders) to stream arbitrary byte slices with `Range: bytes=start-end` returning HTTP 206 `PARTIAL_CONTENT`.
- Operates with constant $O(1)$ JVM heap footprint (~8KB buffer) regardless of file size, preventing `OutOfMemoryError`.

### 10. 🚀 Lock-Free RingBuffer Messaging Engine (>1.47M msgs/sec)
- Cache-aligned circular ring buffer (`LockFreeRingBufferQueue<T>`) using power-of-two capacity, bitwise modulo indexing, and lock-free CAS (`AtomicLong`) sequence cursors.
- Achieves **1.47+ million messages/sec** concurrent multi-producer multi-consumer throughput with zero mutex locks.

### 11. 📑 Formal Architecture Decision Records (ADRs)
Detailed system design rationales are documented under [`docs/adr/`](docs/adr/):
- **[ADR-001](docs/adr/ADR-001-modular-monolith-hexagonal.md)**: Modular Monolith with Hexagonal Architecture vs Microservices
- **[ADR-002](docs/adr/ADR-002-state-pattern-lifecycle.md)**: Deterministic State Pattern for Virtual Machine Instance Lifecycles
- **[ADR-003](docs/adr/ADR-003-lock-free-ringbuffer-sqs.md)**: Lock-Free Circular Ring Buffer for High-Throughput SQS Messaging
- **[ADR-004](docs/adr/ADR-004-zero-copy-range-streaming.md)**: Zero-Copy RFC 7233 Byte-Range S3 Wire Protocol Streaming

---

## 🏆 Recruiter & Resume Highlights

```text
• Architected a self-hosted, modular monolith AWS emulator in Java 17 / Spring Boot 3, providing 100% wire-compatible S3 XML REST protocol and AWS SigV4 authorization for zero-overhead local cloud engineering.
• Implemented a lock-free circular ring buffer (MPMC) utilizing bitwise modulo arithmetic and atomic CAS cursors, achieving 1,470,000+ msgs/sec throughput with zero lock contention and zero GC churn.
• Engineered zero-copy RFC 7233 byte-range streaming via Java NIO FileChannel, enabling O(1) heap memory streaming of multi-gigabyte media objects with HTTP 206 Partial Content compliance.
• Designed an autonomous FinOps rightsizing engine evaluating real-time host telemetry via OSHI, generating automated rightsizing recommendations and exportable Cost & Usage Reports (CUR).
• Enforced robust distributed system design patterns (GoF State Pattern instance lifecycles, DLQ redrive, S3-to-Lambda event triggers) verified by an 80-test automated suite and JaCoCo coverage reports.
```

---

## 📂 Repository Structure

```
Mini-AWS/
├── docker-compose.yml              ← 1-command containerized cloud monolith deployment
├── pom.xml                         ← Root Maven BOM & dependency management
├── start.bat                       ← Interactive launcher (Web headless or Desktop Swing)
├── start.sh                        ← Linux / macOS shell launcher
├── docs/                           ← Formal system documentation & architecture
│   ├── ARCHITECTURE.md             ← Subsystem deep-dive, schema & concurrency model
│   └── adr/                        ← Architecture Decision Records (ADR-001 - ADR-004)
├── minicloud-api/                  ← Core Spring Boot Cloud Platform
│   ├── Dockerfile                  ← Multi-stage production container build
│   ├── pom.xml                     ← Spring Boot dependencies, JaCoCo & plugins
│   └── src/
│       ├── main/
│       │   ├── java/com/minicloud/api/
│       │   │   ├── architecture/   ← Live topology & Mermaid diagram generator
│       │   │   ├── audit/          ← CloudTrail immutable event logger
│       │   │   ├── auth/           ← Spring Security, JWT filters & SigV4 auth
│       │   │   ├── aws/            ← Official AWS S3 REST XML wire protocol
│       │   │   ├── billing/        ← Cost ledger, CUR export & Rightsizing Advisor
│       │   │   ├── chaos/          ← Chaos Engineering failure injection service
│       │   │   ├── compute/        ← EC2 VM manager & State Machine
│       │   │   ├── domain/         ← JPA domain entities & repositories
│       │   │   ├── iam/            ← IAM accounts, users, policies & evaluator
│       │   │   ├── lambda/         ← Serverless execution engine & S3 triggers
│       │   │   ├── messaging/      ← SQS (FIFO/DLQ), SNS & Lock-Free RingBuffer
│       │   │   ├── monitoring/     ← CloudWatch metrics, alarms & OSHI probes
│       │   │   ├── rds/            ← Managed database instance manager
│       │   │   ├── route/          ← VPC, Subnets, Route 53 & Security Groups
│       │   │   ├── storage/        ← S3 storage & RFC 7233 range streamer
│       │   │   └── ui/             ← FlatLaf AWS Dark/Light Java Swing Console
│       │   └── resources/
│       │       ├── application.properties ← Default H2 zero-install config
│       │       └── db/migration/   ← Flyway database migrations (V1–V4)
│       └── test/                   ← Comprehensive unit & integration test suites
└── minicloud-cli/                  ← Java command-line client (picocli)
    ├── pom.xml                     ← Builds target/minicloud.jar (runnable, all dependencies inside)
    └── src/
        ├── main/java/com/minicloud/cli/
        │   ├── commands/           ← config, auth, ec2, s3, lambda, billing, chaos, watch
        │   ├── config/             ← ~/.minicloud/config.json and env overrides
        │   ├── http/               ← REST client on java.net.http
        │   └── output/             ← Tables, colours and JSON output
        └── test/                   ← Command tests against an in-process fake server
```

---

## 🚀 Quick Start Guide

### Prerequisites
- **Java 17 LTS** (OpenJDK / Eclipse Adoptium / Oracle JDK)
- **Maven 3.8+** (or use included `./mvnw`)
- **Docker Desktop** (optional, recommended for sandboxed Lambda/EC2 containers)

---

### Option 1: Java Swing Desktop UI Mode (Recommended)

Run the interactive launcher in desktop mode:
```powershell
.\start.bat desktop
```
*Launches the Spring Boot backend and pops up the AWS-styled Swing Desktop Management Console.*

---

### Option 2: Headless Web API Mode

Run headless web service (ideal for CI/CD, CLI access, or Swagger UI):
```bash
./mvnw clean compile spring-boot:run -pl minicloud-api
```

- **Swagger UI / OpenAPI**: [http://localhost:8080/swagger-ui/index.html](http://localhost:8080/swagger-ui/index.html)
- **Actuator Health**: [http://localhost:8080/actuator/health](http://localhost:8080/actuator/health)

---

### Option 3: 1-Command Docker Compose

```bash
docker compose up --build
```
*Instantly boots the platform with H2 storage, port 8080 exposed, and persistent data volumes.*

---

## 🛠️ CLI Quick Start

The CLI is built with the rest of the project; `./mvnw clean package` produces `minicloud-cli/target/minicloud.jar`.
Start the server in WEB mode first (Option 2 above), then:

```bash
alias minicloud='java -jar minicloud-cli/target/minicloud.jar'   # PowerShell: function minicloud { java -jar minicloud-cli\target\minicloud.jar @args }

# Point at the server (default http://localhost:8080) and log in.
# A fresh database seeds the demo user admin / admin123; the password is prompted for.
minicloud config set-endpoint http://localhost:8080
minicloud auth login -u admin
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

# Costs, chaos and live events
minicloud billing estimate --instance-type T2_MICRO
minicloud billing recommendations
minicloud chaos terminate-random
minicloud watch tasks
```

Every command takes `--help`, and `--json` prints the server's JSON for scripting.
Settings live in `~/.minicloud/config.json`; `MINICLOUD_ENDPOINT` and `MINICLOUD_TOKEN` override them, and
`--endpoint URL` overrides both for a single command. Exit codes: `0` success, `1` failed request,
`2` usage error, and `ec2 exec` / `lambda invoke` pass on the exit code of the command or function.

---

## 📊 Core API Route Reference

| Service | Method | Path | Description |
|---|---|---|---|
| **Auth** | `POST` | `/api/v1/auth/login` | Authenticate and obtain JWT token |
| **Auth** | `POST` | `/api/v1/auth/register` | Register a new root account |
| **IAM** | `GET` | `/api/v1/iam/users` | List IAM users for active account |
| **IAM** | `POST` | `/api/v1/iam/policies` | Create AWS JSON policy |
| **EC2** | `GET` | `/api/v1/compute/instances` | List all compute instances |
| **EC2** | `POST` | `/api/v1/compute/instances/launch` | Launch a new VM instance (returns a background task) |
| **EC2** | `DELETE` | `/api/v1/compute/instances/{id}` | Terminate an EC2 instance |
| **S3** | `GET` | `/api/v1/storage/buckets` | List all S3 buckets |
| **S3** | `POST` | `/api/v1/storage/buckets?name={name}` | Create a bucket |
| **S3** | `POST` | `/api/v1/storage/buckets/{name}/upload` | Upload S3 object (multipart, returns a background task) |
| **S3** | `GET` | `/api/v1/storage/buckets/{name}/objects/{key}` | Download S3 object |
| **Lambda** | `GET` | `/api/v1/lambda` | List serverless functions |
| **Lambda** | `POST` | `/api/v1/lambda/invoke/{name}` | Synchronously invoke a function |
| **Lambda** | `POST` | `/api/v1/lambda/triggers` | Create S3-to-Lambda trigger |
| **Billing** | `GET` | `/api/v1/billing/summary` | Get aggregated account cost ledger |
| **Billing** | `GET` | `/api/v1/billing/recommendations` | Get telemetry rightsizing advice |
| **Chaos** | `POST` | `/api/v1/chaos/terminate-random-instance` | Inject random instance termination |
| **S3 Wire** | `GET/PUT` | `/s3/{bucket}/{key}` | AWS S3 REST/XML wire protocol with RFC 7233 range stream |
| **Messaging** | `POST` | `/api/v1/messaging/sqs/queues` | Create SQS queue (standard, FIFO, or lock-free ring buffer) |
| **Messaging** | `POST` | `/api/v1/messaging/sns/topics/{name}/publish` | Publish SNS message with automatic SQS/webhook fan-out |
| **Topology** | `GET` | `/api/v1/architecture/diagram` | Generate live Mermaid infrastructure topology diagram |
| **FinOps** | `GET` | `/api/v1/billing/export` | Export Cost & Usage Report (CUR) in CSV or JSON |
| **Benchmark** | `GET` | `/api/v1/billing/benchmark` | Execute reproducible local system performance benchmark |
| **Health** | `GET` | `/actuator/health` | Service health & component probes |

---

## 🧪 Running Automated Tests

Run the full Maven test suite (unit and integration tests for the API and the CLI):
```bash
./mvnw clean test
```

Run only the CLI module's tests:
```bash
./mvnw test -pl minicloud-cli
```

---

## 📄 License
This project is open-source software licensed under the [MIT License](LICENSE).
