# ADR-002: A transition table for the instance lifecycle

## Status
Accepted

## Context
An EC2-style instance moves through `PENDING → RUNNING → STOPPING → STOPPED → TERMINATED`, plus `FAILED`
when its process or container dies. Requests arrive from the REST API, the CLI, the auto-scaling loop and
the chaos endpoint, sometimes at the same time.

If each caller just sets the `state` field, nothing stops impossible moves, for example restarting a
`TERMINATED` instance whose process and files have already been cleaned up.

## Decision
Keep every allowed move in one place: `compute/InstanceStateMachine`, a table of
`Map<InstanceState, Set<InstanceState>>`.

- `ComputeService` calls `validateTransition(from, to)` before changing an instance's state.
- An illegal move throws `IllegalStateException`, which `GlobalExceptionHandler` turns into
  `409 Conflict` with a message listing the moves that are allowed.
- `TERMINATED` has no outgoing moves. A move to the same state is accepted, so repeated requests are harmless.
- Side effects (starting or stopping the process or container, publishing lifecycle events) happen in
  `ComputeService` after the check passes.

The alternative was the GoF State pattern, with one class per state. That pays off when each state carries
a lot of its own behaviour. Here the states differ mainly in which moves they allow, so a table is shorter
and easy to unit test (`InstanceStateMachineTest` checks the allowed and forbidden moves).

## Consequences

Positive:
- One small class documents the whole lifecycle and has its own unit tests.
- Callers get a clear `409` instead of a silently corrupted instance.

Negative:
- The check and the state change are separate steps. Two requests that both pass the check at the same
  moment can still race; a version column (optimistic locking) on the instance would close that gap.
- Behaviour per state lives in `ComputeService`, so a new state with complex behaviour would make that class
  grow.
