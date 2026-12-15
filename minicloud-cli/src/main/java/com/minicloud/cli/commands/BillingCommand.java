package com.minicloud.cli.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.cli.http.ApiClient;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

@Command(name = "billing", description = "See what your resources cost and where to save.",
        subcommands = {BillingCommand.Summary.class, BillingCommand.Estimate.class, BillingCommand.Recommendations.class})
public class BillingCommand {

    private static final String BASE = "/api/v1/billing";

    @Command(name = "summary", description = "Month-to-date cost, broken down by service.")
    static class Summary extends BaseCommand {

        @Option(names = "--records", description = "List every usage record as well.")
        boolean showRecords;

        @Override
        protected void run() {
            JsonNode summary = expectSuccess(api().get(BASE + "/summary"), "Reading the billing summary").data();
            if (printedAsJson(summary)) {
                return;
            }
            String currency = summary.path("currency").asText("USD");
            JsonNode records = summary.path("usageRecords");

            Map<String, BigDecimal> byService = new TreeMap<>();
            for (JsonNode r : records) {
                byService.merge(r.path("service").asText("OTHER"), r.path("totalCost").decimalValue(), BigDecimal::add);
            }

            out().field("Month to date", money(summary.path("monthToDateEstimate").decimalValue(), currency));
            out().field("Usage records", records.size());
            if (!byService.isEmpty()) {
                List<List<String>> rows = new ArrayList<>();
                byService.forEach((service, cost) -> rows.add(List.of(service, money(cost, currency))));
                out().line("");
                out().table("By service", List.of("SERVICE", "COST"), rows);
            }
            if (showRecords && !records.isEmpty()) {
                List<List<String>> rows = new ArrayList<>();
                for (JsonNode r : records) {
                    rows.add(List.of(text(r, "service"), text(r, "resourceName"), text(r, "usageQuantity") + " " + text(r, "unitType"),
                            money(r.path("totalCost").decimalValue(), currency), text(r, "startTime")));
                }
                out().line("");
                out().table("Usage records", List.of("SERVICE", "RESOURCE", "USAGE", "COST", "FROM"), rows);
            }
        }
    }

    @Command(name = "estimate", description = "Price a resource before you create it.")
    static class Estimate extends BaseCommand {

        @Option(names = {"-r", "--resource-type"}, defaultValue = "EC2", description = "EC2, RDS or S3 (default: ${DEFAULT-VALUE}).")
        String resourceType;

        @Option(names = {"-t", "--instance-type"}, description = "Instance type for EC2, e.g. T2_MICRO.")
        String instanceType;

        @Override
        protected void run() {
            String path = BASE + "/estimate?resourceType=" + ApiClient.encode(resourceType)
                    + (instanceType != null ? "&instanceType=" + ApiClient.encode(instanceType) : "");
            JsonNode estimate = expectSuccess(api().get(path), "Estimating cost").data();
            if (printedAsJson(estimate)) {
                return;
            }
            String currency = estimate.path("currency").asText("USD");
            out().heading(text(estimate, "resourceType") + " " + text(estimate, "instanceType"));
            out().field("Per minute", money(estimate.path("perMinute").decimalValue(), currency));
            out().field("Per hour", money(estimate.path("perHour").decimalValue(), currency));
            out().field("Per day", money(estimate.path("perDay").decimalValue(), currency));
            out().field("Per 30-day month", money(estimate.path("perMonth").decimalValue(), currency));
        }
    }

    @Command(name = "recommendations", aliases = "rightsizing",
            description = "Instances that are mostly idle, and the cheaper type each could use.")
    static class Recommendations extends BaseCommand {

        @Override
        protected void run() {
            JsonNode report = expectSuccess(api().get(BASE + "/recommendations"), "Reading recommendations").data();
            if (printedAsJson(report)) {
                return;
            }
            JsonNode recommendations = report.path("recommendations");
            if (recommendations.isEmpty()) {
                out().line("No recommendations: no running instance is under-used right now.");
                return;
            }
            List<List<String>> rows = new ArrayList<>();
            for (JsonNode r : recommendations) {
                rows.add(List.of(text(r, "instanceName"), text(r, "currentInstanceType") + " -> " + text(r, "recommendedInstanceType"),
                        String.format("%.1f%%", r.path("averageCpuUtilization").asDouble()),
                        money(r.path("estimatedMonthlySavings").decimalValue(), "USD"), text(r, "reason")));
            }
            out().table("Rightsizing", List.of("INSTANCE", "CHANGE", "AVG CPU", "SAVES / MONTH", "WHY"), rows);
            out().line("");
            out().field("Total savings / month", money(report.path("totalEstimatedMonthlySavings").decimalValue(), "USD"));
        }
    }

    static String money(BigDecimal amount, String currency) {
        BigDecimal value = amount == null ? BigDecimal.ZERO : amount;
        int scale = value.abs().compareTo(BigDecimal.ONE) < 0 && value.signum() != 0 ? 4 : 2;
        return value.setScale(scale, RoundingMode.HALF_UP).toPlainString() + " " + currency;
    }
}
