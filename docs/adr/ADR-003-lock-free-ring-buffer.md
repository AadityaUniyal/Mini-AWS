# ADR-003: A lock-free ring buffer for the message queue

## Status
Accepted

## Context
The SQS imitation needs a queue that many threads write to and read from at once. The standard choices in
`java.util.concurrent` work, but `ArrayBlockingQueue` uses one lock for both ends, and
`LinkedBlockingQueue` allocates a node object per message. This project also exists to explore how
lock-free structures work, so writing one was part of the goal.

## Decision
Implement `messaging/LockFreeRingBufferQueue<T>`, a bounded multi-producer, multi-consumer queue:

- The capacity is rounded up to a power of two, so a sequence number maps to a slot with `sequence & mask`
  instead of a division.
- Slots live in an `AtomicReferenceArray<T>`; the write and read positions are `AtomicLong` counters that
  threads move forward with compare-and-swap (CAS). No thread ever holds a lock.
- When a CAS loses a race, the thread retries after `Thread.onSpinWait()`.
- `offer` returns `false` when the buffer is full and `poll` returns `null` when it is empty, so callers
  decide how to handle backpressure.

## Consequences

Positive:
- `LockFreeRingBufferTest` sends 200,000 messages through 4 producer and 4 consumer threads and checks that
  all of them are consumed. On a Windows laptop it measures roughly 1 to 1.5 million messages per
  second; the number varies from run to run, and the test only asserts more than 50,000 per second so it is
  stable on slow CI machines.
- No locks means no deadlocks and no thread parking inside the queue.

Negative:
- The capacity is fixed when the queue is created.
- Spinning uses CPU while threads contend; under heavy contention a blocking queue can be kinder to the
  rest of the machine.
- Lock-free code is harder to review than a lock. The concurrency test reduces the risk but cannot prove
  the absence of every race.
