# ADR-004: Streaming byte ranges without loading whole files

## Status
Accepted

## Context
S3 clients often ask for part of an object with an HTTP `Range: bytes=start-end` header (RFC 7233): video
players seek, and download tools fetch large files in pieces.

The simplest implementation reads the whole object into a `byte[]` and slices it. That makes memory use grow
with file size: a few large downloads at once can exhaust the JVM heap, and the client waits for the whole
file to be read before receiving the first byte.

## Decision
`StorageService.openObjectRangeStream(path, start, length)` returns an `InputStream` that:

1. opens the file and skips to `start`;
2. wraps it in a `FilterInputStream` that stops after exactly `length` bytes.

`AwsS3WireController` returns that stream as an `InputStreamResource` with status `206 Partial Content` and
the `Content-Range`, `Accept-Ranges` and `Content-Length` headers. Spring copies the stream to the socket
through a small fixed buffer, so only that buffer is ever in memory.

The path is checked to be inside the storage root before the file is opened.

## Consequences

Positive:
- Memory use per download stays the same whatever the file size, and bytes start flowing immediately.
- It uses only `java.io` and Spring MVC types and is easy to read.

Negative:
- It is not zero-copy: bytes still pass through a JVM buffer. Zero-copy would need `FileChannel.transferTo`
  straight to the socket, which Spring MVC's `InputStreamResource` does not do.
- Only single ranges are supported (`bytes=0-499`, `bytes=500-`); multi-range requests are not.
