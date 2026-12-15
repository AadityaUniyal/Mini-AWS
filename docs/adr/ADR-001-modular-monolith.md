# ADR-001: One modular process instead of microservices

## Status
Accepted

## Context
MiniCloud imitates about ten AWS services (IAM, EC2, S3, Lambda, RDS, VPC, SQS/SNS, CloudWatch, billing)
and has to run on an ordinary laptop with a single command.

There were two obvious ways to build it:

1. **One service per process** (for example a Docker Compose file with a container per service). This
   mirrors AWS more literally, but every service then needs its own startup, configuration, network port
   and copy of the shared code, and many features cross services: an S3 upload starts a Lambda function,
   which writes logs and billing records.
2. **One process with no internal structure.** Easy to start, but the services end up reading each other's
   tables and become hard to change or test on their own.

## Decision
Build one Spring Boot application, split by package into modules: `iam`, `compute`, `storage`, `lambda`,
`rds`, `messaging`, `route`, `monitoring`, `billing`, `chaos`, `aws`.

- Each module has its own controller, service and entities, and other modules use it through its service.
- When the caller should not wait, modules publish Spring application events instead of calling directly.
  Examples: `S3ObjectCreatedEvent` (handled by the Lambda trigger dispatcher) and the instance lifecycle
  events in `compute/event/` (`InstanceStartedEvent`, `InstanceStoppedEvent`, ...).
- One database (H2 by default, PostgreSQL optionally), with the schema owned by Flyway migrations.

## Consequences

Positive:
- One `java -jar` (or one container) runs everything; there are no ports or service discovery to configure.
- Cross-service features are plain method calls or events, which are easy to follow in a debugger and to
  test with `@SpringBootTest`.
- Module boundaries are visible in the package layout, which keeps a later split possible.

Negative:
- A crash or memory leak in one module takes the whole platform down.
- The boundaries are a convention, not enforced: nothing stops one package from using another's
  repository directly. A tool such as ArchUnit could check this in the tests.
- Modules cannot be scaled or deployed separately.
