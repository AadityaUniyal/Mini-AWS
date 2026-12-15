package com.minicloud.cli.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.cli.CliException;
import com.minicloud.cli.http.ApiClient;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Command(name = "ec2", description = "Launch and manage compute instances.",
        subcommands = {Ec2Command.ListInstances.class, Ec2Command.Launch.class, Ec2Command.Describe.class,
                Ec2Command.Start.class, Ec2Command.Stop.class, Ec2Command.Terminate.class, Ec2Command.Exec.class})
public class Ec2Command {

    private static final String BASE = "/api/v1/compute/instances";

    @Command(name = "list", description = "List instances that are not terminated.")
    static class ListInstances extends BaseCommand {

        @Override
        protected void run() {
            JsonNode instances = expectSuccess(api().get(BASE), "Listing instances").data();
            if (printedAsJson(instances)) {
                return;
            }
            if (instances.isEmpty()) {
                out().line("No instances. Launch one with: minicloud ec2 launch --name web-1");
                return;
            }
            List<List<String>> rows = new ArrayList<>();
            for (JsonNode i : instances) {
                rows.add(List.of(text(i, "id"), text(i, "name"), text(i, "type"), out().state(text(i, "state")),
                        text(i, "privateIp"), text(i, "publicIp"), text(i, "pid"), uptime(i.path("uptimeSeconds").asLong())));
            }
            out().table("Instances", List.of("ID", "NAME", "TYPE", "STATE", "PRIVATE IP", "PUBLIC IP", "PID", "UPTIME"), rows);
        }
    }

    @Command(name = "launch", description = "Launch a new instance and wait until it is running.")
    static class Launch extends BaseCommand {

        @Option(names = {"-n", "--name"}, description = "Instance name (default: a generated one).")
        String name;

        @Option(names = {"-t", "--type"}, defaultValue = "T2_MICRO",
                description = "Instance type: T2_MICRO, T2_SMALL, T2_MEDIUM, ... (default: ${DEFAULT-VALUE}).")
        String type;

        @Option(names = {"-c", "--command"},
                description = "Workload the instance runs (default on the server: sleep 3600).")
        String command;

        @Option(names = "--security-group", paramLabel = "ID", description = "Security group ID.")
        String securityGroupId;

        @Option(names = "--subnet", paramLabel = "ID", description = "Subnet ID (default: the account's first subnet).")
        String subnetId;

        @Option(names = "--no-wait", description = "Return as soon as the launch is accepted.")
        boolean noWait;

        @Option(names = "--timeout", defaultValue = "60", paramLabel = "SECONDS",
                description = "How long to wait for the launch (default: ${DEFAULT-VALUE}s).")
        long timeoutSeconds;

        @Override
        protected void run() {
            String instanceName = name != null ? name : "instance-" + UUID.randomUUID().toString().substring(0, 8);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("name", instanceName);
            body.put("type", type);
            if (command != null) {
                body.put("command", command);
            }
            if (securityGroupId != null) {
                body.put("securityGroupId", securityGroupId);
            }
            String path = BASE + "/launch" + (subnetId != null ? "?subnetId=" + ApiClient.encode(subnetId) : "");
            JsonNode task = expectSuccess(api().postJson(path, body), "Launch").data();
            String taskId = task.path("id").asText();

            if (noWait) {
                if (!printedAsJson(task)) {
                    out().success("Launch of " + instanceName + " accepted (task " + taskId + ").");
                }
                return;
            }

            TaskWaiter.waitForSuccess(api(), taskId, Duration.ofSeconds(timeoutSeconds), "Launch of " + instanceName);
            JsonNode instance = findByName(instanceName);
            if (printedAsJson(instance)) {
                return;
            }
            out().success("Launched " + instanceName);
            printInstance(this, instance);
        }

        private JsonNode findByName(String instanceName) {
            for (JsonNode i : expectSuccess(api().get(BASE), "Listing instances").data()) {
                if (instanceName.equals(i.path("name").asText())) {
                    return i;
                }
            }
            throw new CliException("Launch finished but " + instanceName + " is not in the instance list.");
        }
    }

    @Command(name = "describe", description = "Show one instance.")
    static class Describe extends BaseCommand {

        @Parameters(paramLabel = "INSTANCE_ID")
        String id;

        @Override
        protected void run() {
            JsonNode instance = expectSuccess(api().get(BASE + "/" + ApiClient.encode(id)), "Describe").data();
            if (!printedAsJson(instance)) {
                printInstance(this, instance);
            }
        }
    }

    @Command(name = "start", description = "Start a stopped instance.")
    static class Start extends BaseCommand {

        @Parameters(paramLabel = "INSTANCE_ID")
        String id;

        @Override
        protected void run() {
            JsonNode instance = expectSuccess(api().post(BASE + "/" + ApiClient.encode(id) + "/start"), "Start").data();
            if (!printedAsJson(instance)) {
                out().success("Instance " + id + " is " + out().state(text(instance, "state")));
            }
        }
    }

    @Command(name = "stop", description = "Stop a running instance.")
    static class Stop extends BaseCommand {

        @Parameters(paramLabel = "INSTANCE_ID")
        String id;

        @Override
        protected void run() {
            JsonNode instance = expectSuccess(api().post(BASE + "/" + ApiClient.encode(id) + "/stop"), "Stop").data();
            if (!printedAsJson(instance)) {
                out().success("Instance " + id + " is " + out().state(text(instance, "state")));
            }
        }
    }

    @Command(name = "terminate", description = "Terminate an instance permanently.")
    static class Terminate extends BaseCommand {

        @Parameters(paramLabel = "INSTANCE_ID")
        String id;

        @Override
        protected void run() {
            expectSuccess(api().delete(BASE + "/" + ApiClient.encode(id)), "Terminate");
            if (!printedAsJson(Map.of("instanceId", id, "state", "TERMINATED"))) {
                out().success("Instance " + id + " terminated.");
            }
        }
    }

    @Command(name = "exec", description = "Run a command inside a running instance and print its output.")
    static class Exec extends BaseCommand {

        @Parameters(index = "0", paramLabel = "INSTANCE_ID")
        String id;

        @Parameters(index = "1..*", arity = "1..*", paramLabel = "COMMAND", description = "Command and arguments.")
        List<String> commandWords;

        @Option(names = "--timeout", defaultValue = "30", paramLabel = "SECONDS",
                description = "Kill the command after this long (default: ${DEFAULT-VALUE}s).")
        int timeoutSeconds;

        @Override
        protected void run() {
            Map<String, Object> body = Map.of("command", String.join(" ", commandWords), "timeoutSeconds", timeoutSeconds);
            JsonNode result = expectSuccess(api().postJson(BASE + "/" + ApiClient.encode(id) + "/exec", body), "Exec").data();
            if (printedAsJson(result)) {
                return;
            }
            String stdout = result.path("stdout").asText("");
            String stderr = result.path("stderr").asText("");
            if (!stdout.isEmpty()) {
                out().line(stdout.stripTrailing());
            }
            if (!stderr.isEmpty()) {
                out().warning(stderr.stripTrailing());
            }
            int exitCode = result.path("exitCode").asInt();
            if (result.path("timedOut").asBoolean()) {
                throw new CliException("Command timed out after " + timeoutSeconds + "s", 124);
            }
            if (exitCode != 0) {
                throw new CliException("Command exited with code " + exitCode, exitCode);
            }
        }
    }

    private static String uptime(long seconds) {
        if (seconds <= 0) {
            return "-";
        }
        Duration d = Duration.ofSeconds(seconds);
        if (d.toHours() > 0) {
            return d.toHours() + "h " + d.toMinutesPart() + "m";
        }
        return d.toMinutes() > 0 ? d.toMinutes() + "m " + d.toSecondsPart() + "s" : d.toSeconds() + "s";
    }

    static void printInstance(BaseCommand command, JsonNode i) {
        command.out().field("ID", BaseCommand.text(i, "id"));
        command.out().field("Name", BaseCommand.text(i, "name"));
        command.out().field("Type", BaseCommand.text(i, "type"));
        command.out().field("State", command.out().state(BaseCommand.text(i, "state")));
        command.out().field("Private IP", BaseCommand.text(i, "privateIp"));
        command.out().field("Public IP", BaseCommand.text(i, "publicIp"));
        command.out().field("Process ID", BaseCommand.text(i, "pid"));
        command.out().field("Security group", BaseCommand.text(i, "securityGroupName"));
        command.out().field("Launched at", BaseCommand.text(i, "launchedAt"));
    }
}
