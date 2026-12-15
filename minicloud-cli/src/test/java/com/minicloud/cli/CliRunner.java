package com.minicloud.cli;

import com.minicloud.cli.config.ConfigStore;
import picocli.CommandLine;
import picocli.CommandLine.Help.Ansi;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Path;
import java.util.Map;

/** Runs the CLI in-process with its own config directory and captured output. */
public final class CliRunner {

    public record Result(int exitCode, String out, String err) {
        @Override
        public String toString() {
            return "exit=" + exitCode + "\n--- out ---\n" + out + "--- err ---\n" + err;
        }
    }

    private final ConfigStore store;

    public CliRunner(Path configDirectory) {
        this.store = new ConfigStore(configDirectory, Map.of());
    }

    public ConfigStore store() {
        return store;
    }

    public Result run(String... args) {
        StringWriter out = new StringWriter();
        StringWriter err = new StringWriter();
        CommandLine commandLine = MiniCloudCli.commandLine(store);
        commandLine.setColorScheme(CommandLine.Help.defaultColorScheme(Ansi.OFF));
        commandLine.setOut(new PrintWriter(out, true));
        commandLine.setErr(new PrintWriter(err, true));
        int exitCode = commandLine.execute(args);
        return new Result(exitCode, out.toString(), err.toString());
    }
}
