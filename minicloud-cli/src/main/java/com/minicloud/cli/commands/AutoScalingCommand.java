package com.minicloud.cli.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.cli.http.ApiClient;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@Command(name = "autoscaling", aliases = "asg", description = "Groups of instances kept at a desired size and replaced when they fail.",
        subcommands = {AutoScalingCommand.ListGroups.class, AutoScalingCommand.Create.class, AutoScalingCommand.Describe.class,
                AutoScalingCommand.SetCapacity.class, AutoScalingCommand.Activities.class, AutoScalingCommand.Delete.class})
public class AutoScalingCommand {

    private static final String BASE = "/api/v1/autoscaling/groups";

    @Command(name = "list", description = "List your Auto Scaling groups.")
    static class ListGroups extends BaseCommand {

        @Override
        protected void run() {
            JsonNode groups = expectSuccess(api().get(BASE), "Listing groups").data();
            if (printedAsJson(groups)) {
                return;
            }
            if (groups.isEmpty()) {
                out().line("No Auto Scaling groups. Create one with: minicloud asg create web --min 2 --max 4");
                return;
            }
            List<List<String>> rows = new ArrayList<>();
            for (JsonNode g : groups) {
                rows.add(List.of(text(g, "name"), text(g, "instanceType"), text(g, "minSize"), text(g, "desiredCapacity"),
                        text(g, "maxSize"), text(g, "runningCount")));
            }
            out().table("Auto Scaling groups", List.of("NAME", "TYPE", "MIN", "DESIRED", "MAX", "RUNNING"), rows);
        }
    }

    @Command(name = "create", description = "Create a group; its instances are launched right away.")
    static class Create extends BaseCommand {

        @Parameters(paramLabel = "NAME")
        String name;

        @Option(names = "--min", defaultValue = "1", description = "Minimum size (default: ${DEFAULT-VALUE}).")
        int min;

        @Option(names = "--max", defaultValue = "3", description = "Maximum size (default: ${DEFAULT-VALUE}).")
        int max;

        @Option(names = "--desired", description = "Desired capacity (default: the minimum).")
        Integer desired;

        @Option(names = {"-t", "--type"}, defaultValue = "T2_MICRO", description = "Instance type (default: ${DEFAULT-VALUE}).")
        String type;

        @Option(names = {"-c", "--command"}, description = "Workload each instance runs.")
        String command;

        @Option(names = "--scale-up-cpu", paramLabel = "PERCENT", description = "Add an instance when average CPU is above this.")
        Double scaleUpCpu;

        @Option(names = "--scale-down-cpu", paramLabel = "PERCENT", description = "Remove one when average CPU stays below this.")
        Double scaleDownCpu;

        @Override
        protected void run() {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("name", name);
            body.put("instanceType", type);
            body.put("minSize", min);
            body.put("maxSize", max);
            body.put("desiredCapacity", desired != null ? desired : min);
            if (command != null) body.put("command", command);
            if (scaleUpCpu != null) body.put("scaleUpCpu", scaleUpCpu);
            if (scaleDownCpu != null) body.put("scaleDownCpu", scaleDownCpu);
            JsonNode group = expectSuccess(api().postJson(BASE, body), "Create group").data();
            if (!printedAsJson(group)) {
                printGroup(this, group);
            }
        }
    }

    @Command(name = "describe", description = "Show a group and its instances.")
    static class Describe extends BaseCommand {

        @Parameters(paramLabel = "NAME")
        String name;

        @Override
        protected void run() {
            JsonNode group = expectSuccess(api().get(BASE + "/" + ApiClient.encode(name)), "Describe group").data();
            if (!printedAsJson(group)) {
                printGroup(this, group);
            }
        }
    }

    @Command(name = "set-capacity", description = "Change min, max or desired; instances are launched or terminated to match.")
    static class SetCapacity extends BaseCommand {

        @Parameters(paramLabel = "NAME")
        String name;

        @Option(names = "--min")
        Integer min;

        @Option(names = "--max")
        Integer max;

        @Option(names = "--desired")
        Integer desired;

        @Override
        protected void run() {
            Map<String, Object> body = new LinkedHashMap<>();
            if (min != null) body.put("minSize", min);
            if (max != null) body.put("maxSize", max);
            if (desired != null) body.put("desiredCapacity", desired);
            JsonNode group = expectSuccess(api().putJson(BASE + "/" + ApiClient.encode(name) + "/capacity", body), "Set capacity").data();
            if (!printedAsJson(group)) {
                printGroup(this, group);
            }
        }
    }

    @Command(name = "activities", description = "What the group did recently: launches, replacements, scaling.")
    static class Activities extends BaseCommand {

        @Parameters(paramLabel = "NAME")
        String name;

        @Override
        protected void run() {
            JsonNode items = expectSuccess(api().get(BASE + "/" + ApiClient.encode(name) + "/activities"), "Activities").data();
            if (printedAsJson(items)) {
                return;
            }
            List<List<String>> rows = new ArrayList<>();
            for (JsonNode a : items) {
                rows.add(List.of(text(a, "timestamp"), text(a, "action"), text(a, "instanceId"), text(a, "reason")));
            }
            out().table("Activities of " + name, List.of("TIME", "ACTION", "INSTANCE", "REASON"), rows);
        }
    }

    @Command(name = "delete", description = "Terminate the group's instances and delete the group.")
    static class Delete extends BaseCommand {

        @Parameters(paramLabel = "NAME")
        String name;

        @Override
        protected void run() {
            expectSuccess(api().delete(BASE + "/" + ApiClient.encode(name)), "Delete group");
            out().line("Deleted Auto Scaling group " + name + " and terminated its instances.");
        }
    }

    private static void printGroup(BaseCommand cmd, JsonNode group) {
        cmd.out().heading("Auto Scaling group " + BaseCommand.text(group, "name"));
        cmd.out().field("Size", "min " + BaseCommand.text(group, "minSize") + ", desired " + BaseCommand.text(group, "desiredCapacity")
                + ", max " + BaseCommand.text(group, "maxSize"));
        List<List<String>> rows = new ArrayList<>();
        for (JsonNode i : group.path("instances")) {
            rows.add(List.of(BaseCommand.text(i, "id"), BaseCommand.text(i, "name"), cmd.out().state(BaseCommand.text(i, "state")), BaseCommand.text(i, "cpuUsage")));
        }
        cmd.out().table("Instances", List.of("ID", "NAME", "STATE", "CPU %"), rows);
    }
}
