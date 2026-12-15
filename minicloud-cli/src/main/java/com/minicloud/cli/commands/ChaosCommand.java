package com.minicloud.cli.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.cli.http.ApiClient;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.util.ArrayList;
import java.util.List;

@Command(name = "chaos", description = "Break things on purpose and watch MiniCloud heal itself.",
        subcommands = {ChaosCommand.TerminateRandom.class})
public class ChaosCommand {

    @Command(name = "terminate-random", description = {
            "Terminate one random running instance, then report whether",
            "the auto-scaling group noticed and launched a replacement."})
    static class TerminateRandom extends BaseCommand {

        @Option(names = "--asg", paramLabel = "NAME", description = "Only pick instances whose name contains this group name.")
        String autoScalingGroup;

        @Option(names = "--group", paramLabel = "NAME", description = "Same filter, by plain group name, when no --asg is given.")
        String groupName;

        @Override
        protected void run() {
            List<String> query = new ArrayList<>();
            if (autoScalingGroup != null) {
                query.add("autoScalingGroupId=" + ApiClient.encode(autoScalingGroup));
            }
            if (groupName != null) {
                query.add("groupName=" + ApiClient.encode(groupName));
            }
            String path = "/api/v1/chaos/terminate-random-instance" + (query.isEmpty() ? "" : "?" + String.join("&", query));
            JsonNode result = expectSuccess(api().post(path), "Chaos experiment").data();
            if (printedAsJson(result)) {
                return;
            }
            JsonNode victim = result.path("terminatedInstance");
            out().heading("Chaos experiment " + out().state(text(result, "status")));
            out().field("Terminated", text(victim, "name") + " (" + text(victim, "id") + ")");
            out().field("Previous state", out().state(text(victim, "previousState")));
            out().field("Group", text(result, "autoScalingGroupId"));
            out().field("Deficit detected", result.path("deficitDetected").asBoolean() ? "yes" : "no");
            out().field("Replacement", text(result, "replacementInstanceId"));
            out().field("Replacement state", out().state(text(result, "replacementState")));
        }
    }
}
