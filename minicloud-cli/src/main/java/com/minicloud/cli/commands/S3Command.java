package com.minicloud.cli.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.cli.CliException;
import com.minicloud.cli.http.ApiClient;
import com.minicloud.cli.http.ApiResponse;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@Command(name = "s3", description = "Create buckets and move objects in and out of them.",
        subcommands = {S3Command.MakeBucket.class, S3Command.ListCmd.class, S3Command.Upload.class,
                S3Command.Download.class, S3Command.RemoveObject.class, S3Command.RemoveBucket.class})
public class S3Command {

    static final String BUCKETS = "/api/v1/storage/buckets";

    @Command(name = "mb", description = "Make a bucket.")
    static class MakeBucket extends BaseCommand {

        @Parameters(paramLabel = "BUCKET", description = "Bucket name, with or without s3://.")
        String bucket;

        @Option(names = "--retention-days", defaultValue = "0", paramLabel = "DAYS",
                description = "Delete objects older than this many days; 0 keeps them forever (default: ${DEFAULT-VALUE}).")
        int retentionDays;

        @Override
        protected void run() {
            String name = bucketName(bucket);
            String path = BUCKETS + "?name=" + ApiClient.encode(name) + "&retentionDays=" + retentionDays;
            JsonNode created = expectSuccess(api().post(path), "Creating bucket " + name).data();
            if (!printedAsJson(created)) {
                out().success("Bucket s3://" + name + " created.");
            }
        }
    }

    @Command(name = "ls", description = "List buckets, or the objects in one bucket.")
    static class ListCmd extends BaseCommand {

        @Parameters(paramLabel = "BUCKET", arity = "0..1", description = "Bucket to list; omit to list all buckets.")
        String bucket;

        @Override
        protected void run() {
            if (bucket == null) {
                listBuckets();
            } else {
                listObjects(bucketName(bucket));
            }
        }

        private void listBuckets() {
            JsonNode buckets = expectSuccess(api().get(BUCKETS), "Listing buckets").data();
            if (printedAsJson(buckets)) {
                return;
            }
            if (buckets.isEmpty()) {
                out().line("No buckets. Create one with: minicloud s3 mb my-bucket");
                return;
            }
            List<List<String>> rows = new ArrayList<>();
            for (JsonNode b : buckets) {
                rows.add(List.of(text(b, "name"), text(b, "objectCount"),
                        humanBytes(b.path("totalSizeBytes").asLong()), text(b, "createdAt")));
            }
            out().table("Buckets", List.of("NAME", "OBJECTS", "SIZE", "CREATED"), rows);
        }

        private void listObjects(String name) {
            JsonNode objects = expectSuccess(api().get(BUCKETS + "/" + ApiClient.encode(name) + "/objects"),
                    "Listing s3://" + name).data();
            if (printedAsJson(objects)) {
                return;
            }
            if (objects.isEmpty()) {
                out().line("s3://" + name + " is empty.");
                return;
            }
            List<List<String>> rows = new ArrayList<>();
            for (JsonNode o : objects) {
                rows.add(List.of(text(o, "objectKey"), humanBytes(o.path("sizeBytes").asLong()),
                        text(o, "contentType"), text(o, "lastModified")));
            }
            out().table("s3://" + name, List.of("KEY", "SIZE", "CONTENT TYPE", "LAST MODIFIED"), rows);
        }
    }

    @Command(name = "upload", aliases = "put", description = "Upload a local file and wait until it is stored.")
    static class Upload extends BaseCommand {

        @Parameters(index = "0", paramLabel = "BUCKET")
        String bucket;

        @Parameters(index = "1", paramLabel = "FILE")
        Path file;

        @Option(names = {"-k", "--key"}, description = "Object key (default: the file name).")
        String key;

        @Option(names = "--timeout", defaultValue = "120", paramLabel = "SECONDS",
                description = "How long to wait for the upload to finish (default: ${DEFAULT-VALUE}s).")
        long timeoutSeconds;

        @Override
        protected void run() throws IOException {
            if (!Files.isRegularFile(file)) {
                throw new CliException("No such file: " + file);
            }
            String name = bucketName(bucket);
            String objectKey = key != null ? key : file.getFileName().toString();
            long size = Files.size(file);

            JsonNode task = expectSuccess(api().postFile(BUCKETS + "/" + ApiClient.encode(name) + "/upload", file, objectKey),
                    "Uploading " + file.getFileName()).data();
            JsonNode finished = TaskWaiter.waitForSuccess(api(), task.path("id").asText(),
                    Duration.ofSeconds(timeoutSeconds), "Upload of " + objectKey);
            if (!printedAsJson(finished)) {
                out().success("Uploaded " + file.getFileName() + " to s3://" + name + "/" + objectKey + " (" + humanBytes(size) + ").");
            }
        }
    }

    @Command(name = "download", aliases = "get", description = "Download an object to a local file.")
    static class Download extends BaseCommand {

        @Parameters(index = "0", paramLabel = "BUCKET")
        String bucket;

        @Parameters(index = "1", paramLabel = "KEY")
        String key;

        @Option(names = {"-o", "--output"}, paramLabel = "PATH",
                description = "Where to save it: a file, or a directory to save into (default: the key's file name here).")
        Path output;

        @Override
        protected void run() throws IOException {
            String name = bucketName(bucket);
            ApiResponse response = expectSuccess(api().get(objectPath(name, key)), "Downloading s3://" + name + "/" + key);

            Path target = output != null ? output : Path.of(fileNameOf(key));
            if (Files.isDirectory(target)) {
                target = target.resolve(fileNameOf(key));
            }
            Path parent = target.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.write(target, response.body());
            if (!printedAsJson(Map.of("bucket", name, "key", key, "path", target.toAbsolutePath().toString(),
                    "sizeBytes", response.body().length))) {
                out().success("Saved s3://" + name + "/" + key + " to " + target + " (" + humanBytes(response.body().length) + ").");
            }
        }

        private static String fileNameOf(String key) {
            String trimmed = key.endsWith("/") ? key.substring(0, key.length() - 1) : key;
            int slash = trimmed.lastIndexOf('/');
            return slash >= 0 ? trimmed.substring(slash + 1) : trimmed;
        }
    }

    @Command(name = "rm", description = "Delete an object.")
    static class RemoveObject extends BaseCommand {

        @Parameters(index = "0", paramLabel = "BUCKET")
        String bucket;

        @Parameters(index = "1", paramLabel = "KEY")
        String key;

        @Override
        protected void run() {
            String name = bucketName(bucket);
            expectSuccess(api().delete(objectPath(name, key)), "Deleting s3://" + name + "/" + key);
            if (!printedAsJson(Map.of("bucket", name, "key", key, "deleted", true))) {
                out().success("Deleted s3://" + name + "/" + key);
            }
        }
    }

    @Command(name = "rb", description = "Remove an empty bucket.")
    static class RemoveBucket extends BaseCommand {

        @Parameters(paramLabel = "BUCKET")
        String bucket;

        @Override
        protected void run() {
            String name = bucketName(bucket);
            expectSuccess(api().delete(BUCKETS + "/" + ApiClient.encode(name)), "Removing bucket " + name);
            if (!printedAsJson(Map.of("bucket", name, "deleted", true))) {
                out().success("Bucket s3://" + name + " removed.");
            }
        }
    }

    /** Object keys may contain slashes; each segment is encoded on its own so the slashes survive. */
    static String objectPath(String bucket, String key) {
        StringBuilder path = new StringBuilder(BUCKETS).append('/').append(ApiClient.encode(bucket)).append("/objects");
        for (String segment : key.split("/", -1)) {
            path.append('/').append(ApiClient.encode(segment));
        }
        return path.toString();
    }
}
