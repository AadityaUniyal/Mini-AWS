package com.minicloud.cli.output;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import picocli.CommandLine;
import picocli.CommandLine.Help.Ansi;

import java.io.PrintWriter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Everything the CLI prints goes through here: plain lines, aligned tables, pretty JSON
 * and coloured status words. Colours come from picocli's ANSI support, which switches
 * itself off when output is not a terminal (pipes, files, tests).
 */
public class Printer {

    private static final int MAX_CELL_WIDTH = 60;
    private static final Set<String> GOOD = Set.of("RUNNING", "COMPLETED", "SUCCESS", "ACTIVE", "ENABLED", "AVAILABLE", "OK", "UP");
    private static final Set<String> BAD = Set.of("TERMINATED", "FAILED", "ERROR", "DISABLED", "TIMEOUT", "CANCELLED", "ALARM", "DOWN");
    private static final Set<String> PENDING = Set.of("PENDING", "STARTING", "STOPPED", "STOPPING", "RUNNING_TASK", "CREATING");

    private final PrintWriter out;
    private final PrintWriter err;
    private final Ansi ansi;
    private final ObjectMapper mapper = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    public Printer(CommandLine commandLine) {
        this(commandLine.getOut(), commandLine.getErr(), commandLine.getColorScheme().ansi());
    }

    public Printer(PrintWriter out, PrintWriter err, Ansi ansi) {
        this.out = out;
        this.err = err;
        this.ansi = ansi;
    }

    public void line(String text) {
        out.println(text);
        out.flush();
    }

    public void field(String label, Object value) {
        line(String.format("  %-22s %s", label + ":", value == null ? "-" : value));
    }

    public void heading(String text) {
        line(style("bold", text));
    }

    public void success(String text) {
        line(style("bold,green", "OK") + "  " + text);
    }

    /** A side note on stderr, so it never mixes with output that may be piped. */
    public void note(String text) {
        err.println(style("faint", text));
        err.flush();
    }

    public void warning(String text) {
        err.println(style("bold,yellow", "WARN") + " " + text);
        err.flush();
    }

    public void error(String text) {
        err.println(style("bold,red", "ERROR") + " " + text);
        err.flush();
    }

    public void json(Object value) {
        try {
            line(mapper.writeValueAsString(value));
        } catch (JsonProcessingException e) {
            line(String.valueOf(value));
        }
    }

    /** Colours a lifecycle state: green for healthy, red for failed, yellow for in-between. */
    public String state(String value) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        String upper = value.toUpperCase(Locale.ROOT);
        if (GOOD.contains(upper)) {
            return style("bold,green", upper);
        }
        if (BAD.contains(upper)) {
            return style("bold,red", upper);
        }
        if (PENDING.contains(upper)) {
            return style("bold,yellow", upper);
        }
        return style("cyan", upper);
    }

    public String style(String styles, String text) {
        // Escape picocli markup characters in the text itself.
        String safe = text.replace("@|", "@ |").replace("|@", "| @");
        return ansi.string("@|" + styles + " " + safe + "|@");
    }

    /** Prints an aligned table. Widths ignore ANSI colour codes so coloured cells line up. */
    public void table(String title, List<String> headers, List<List<String>> rows) {
        if (title != null) {
            heading(title);
        }
        int[] widths = new int[headers.size()];
        for (int i = 0; i < headers.size(); i++) {
            widths[i] = headers.get(i).length();
        }
        List<List<String>> cells = new ArrayList<>();
        for (List<String> row : rows) {
            List<String> clipped = new ArrayList<>();
            for (int i = 0; i < headers.size(); i++) {
                String cell = i < row.size() && row.get(i) != null ? row.get(i) : "-";
                cell = clip(cell);
                clipped.add(cell);
                widths[i] = Math.max(widths[i], visibleLength(cell));
            }
            cells.add(clipped);
        }
        line(formatRow(headers.stream().map(h -> style("bold", h)).toList(), widths));
        StringBuilder rule = new StringBuilder();
        for (int width : widths) {
            rule.append("-".repeat(width)).append("  ");
        }
        line(rule.toString().stripTrailing());
        for (List<String> row : cells) {
            line(formatRow(row, widths));
        }
    }

    private static String formatRow(List<String> row, int[] widths) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < row.size(); i++) {
            String cell = row.get(i);
            sb.append(cell).append(" ".repeat(Math.max(0, widths[i] - visibleLength(cell)))).append("  ");
        }
        return sb.toString().stripTrailing();
    }

    private static String clip(String cell) {
        String singleLine = cell.replace('\n', ' ').replace('\r', ' ');
        if (visibleLength(singleLine) <= MAX_CELL_WIDTH || singleLine.contains("\u001B[")) {
            return singleLine;
        }
        return singleLine.substring(0, MAX_CELL_WIDTH - 3) + "...";
    }

    static int visibleLength(String text) {
        return text.replaceAll("\u001B\\[[;\\d]*m", "").length();
    }
}
