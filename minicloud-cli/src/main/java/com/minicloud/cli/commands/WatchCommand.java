package com.minicloud.cli.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.cli.CliException;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.IOException;
import java.net.URI;
import java.net.http.WebSocket;
import java.time.Duration;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

@Command(name = "watch", description = "Follow what the platform is doing, live.",
        subcommands = {WatchCommand.Tasks.class, WatchCommand.Metrics.class})
public class WatchCommand {

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss");

    @Command(name = "tasks", description = {
            "Stream background task updates (launches, uploads, database creation)",
            "over the server's WebSocket. Stops on Ctrl+C, --max-events or --timeout."})
    static class Tasks extends BaseCommand {

        @Option(names = "--max-events", defaultValue = "0", paramLabel = "N",
                description = "Stop after N updates; 0 means no limit (default: ${DEFAULT-VALUE}).")
        int maxEvents;

        @Option(names = "--timeout", defaultValue = "0", paramLabel = "SECONDS",
                description = "Stop after this long; 0 means never (default: ${DEFAULT-VALUE}).")
        long timeoutSeconds;

        @Override
        protected void run() throws Exception {
            URI uri = webSocketUri(api().endpoint(), "/ws-events/tasks");
            BlockingQueue<Event> events = new LinkedBlockingQueue<>();

            String token = api().token();
            if (token == null || token.isBlank()) {
                throw new CliException("Not logged in. Run: minicloud auth login -u <username>");
            }
            WebSocket socket;
            try {
                socket = cli().httpClient().newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        // The server only streams to authenticated sessions, and only their own account's tasks.
                        .header("Authorization", "Bearer " + token)
                        .buildAsync(uri, new QueueingListener(events))
                        .join();
            } catch (CompletionException e) {
                throw new CliException("Could not open " + uri + ": " + rootMessage(e));
            }

            if (!json) {
                out().note("Watching tasks on " + uri + " (Ctrl+C to stop)");
            }
            long deadline = timeoutSeconds > 0 ? System.nanoTime() + TimeUnit.SECONDS.toNanos(timeoutSeconds) : Long.MAX_VALUE;
            int received = 0;
            try {
                while (maxEvents == 0 || received < maxEvents) {
                    long waitNanos = Math.min(deadline - System.nanoTime(), TimeUnit.SECONDS.toNanos(1));
                    if (waitNanos <= 0) {
                        break;
                    }
                    Event event = events.poll(waitNanos, TimeUnit.NANOSECONDS);
                    if (event == null) {
                        continue;
                    }
                    if (event.closed()) {
                        throw new CliException("The server closed the event stream: " + event.text());
                    }
                    received++;
                    printTask(event.text());
                }
            } finally {
                socket.sendClose(WebSocket.NORMAL_CLOSURE, "done").exceptionally(ignored -> null);
            }
        }

        private void printTask(String message) throws IOException {
            JsonNode task = cli().mapper().readTree(message);
            if (json) {
                // One compact JSON object per line, so the stream can be piped into other tools.
                out().line(cli().mapper().writeValueAsString(task));
                return;
            }
            String status = text(task, "status");
            out().line(String.format("%s  %s %-14s %4s  %s",
                    LocalTime.now().format(CLOCK),
                    out().state(status) + " ".repeat(Math.max(0, 10 - status.length())),
                    text(task, "type"),
                    task.path("progress").asInt() + "%",
                    text(task, "description")));
        }
    }

    @Command(name = "metrics", description = "Print live server metrics every few seconds.")
    static class Metrics extends BaseCommand {

        @Option(names = {"-i", "--interval"}, defaultValue = "2", paramLabel = "SECONDS",
                description = "Seconds between samples (default: ${DEFAULT-VALUE}).")
        long intervalSeconds;

        @Option(names = {"-c", "--count"}, defaultValue = "0", paramLabel = "N",
                description = "Stop after N samples; 0 means until Ctrl+C (default: ${DEFAULT-VALUE}).")
        int count;

        @Override
        protected void run() throws InterruptedException {
            if (!json) {
                out().line(String.format("%-8s  %6s  %6s  %7s  %9s  %8s", "TIME", "CPU", "HEAP", "THREADS", "DISK", "UPTIME"));
            }
            for (int sample = 0; count == 0 || sample < count; sample++) {
                if (sample > 0) {
                    Thread.sleep(TimeUnit.SECONDS.toMillis(Math.max(1, intervalSeconds)));
                }
                JsonNode m = expectSuccess(api().get("/api/v1/monitoring/metrics/current"), "Reading metrics").data();
                if (json) {
                    out().line(m.toString());
                    continue;
                }
                out().line(String.format("%-8s  %5.1f%%  %5.1f%%  %7d  %6.1f GB  %8s",
                        LocalTime.now().format(CLOCK),
                        m.path("cpuUsage").asDouble(),
                        m.path("heapUsedPercent").asDouble(),
                        m.path("activeThreads").asInt(),
                        m.path("diskUsedGb").asDouble(),
                        Duration.ofSeconds(m.path("uptimeSeconds").asLong()).toString().substring(2).toLowerCase()));
            }
        }
    }

    /** http://host:port/... becomes ws://host:port/path; https becomes wss. */
    static URI webSocketUri(String endpoint, String path) {
        URI base = URI.create(endpoint);
        String scheme = "https".equalsIgnoreCase(base.getScheme()) ? "wss" : "ws";
        String prefix = base.getRawPath() == null ? "" : base.getRawPath().replaceAll("/+$", "");
        return URI.create(scheme + "://" + base.getRawAuthority() + prefix + path);
    }

    private static String rootMessage(Throwable e) {
        Throwable root = e;
        while (root.getCause() != null) {
            root = root.getCause();
        }
        return root.getMessage() != null ? root.getMessage() : root.getClass().getSimpleName();
    }

    private record Event(String text, boolean closed) {
    }

    /** Joins fragmented text frames into whole messages and hands them to the command's thread. */
    private static final class QueueingListener implements WebSocket.Listener {

        private final BlockingQueue<Event> events;
        private final StringBuilder partial = new StringBuilder();

        QueueingListener(BlockingQueue<Event> events) {
            this.events = events;
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                events.add(new Event(partial.toString(), false));
                partial.setLength(0);
            }
            webSocket.request(1);
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            events.add(new Event("code " + statusCode + (reason == null || reason.isBlank() ? "" : " (" + reason + ")"), true));
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            events.add(new Event(error.getMessage() != null ? error.getMessage() : error.toString(), true));
        }
    }
}
