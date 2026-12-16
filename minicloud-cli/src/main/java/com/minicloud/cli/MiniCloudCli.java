package com.minicloud.cli;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.minicloud.cli.commands.AuthCommand;
import com.minicloud.cli.commands.BenchCommand;
import com.minicloud.cli.commands.BillingCommand;
import com.minicloud.cli.commands.AutoScalingCommand;
import com.minicloud.cli.commands.ChaosCommand;
import com.minicloud.cli.commands.ConfigCommand;
import com.minicloud.cli.commands.Ec2Command;
import com.minicloud.cli.commands.LambdaCommand;
import com.minicloud.cli.commands.S3Command;
import com.minicloud.cli.commands.WatchCommand;
import com.minicloud.cli.config.CliConfig;
import com.minicloud.cli.config.ConfigStore;
import com.minicloud.cli.http.ApiClient;
import com.minicloud.cli.output.Printer;
import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.HelpCommand;
import picocli.CommandLine.IVersionProvider;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Spec;

import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Properties;

/**
 * Entry point of the {@code minicloud} command-line client.
 *
 * <pre>
 *   java -jar minicloud-cli/target/minicloud.jar auth login -u admin
 *   java -jar minicloud-cli/target/minicloud.jar ec2 launch --name web-1
 * </pre>
 */
@Command(
        name = "minicloud",
        mixinStandardHelpOptions = true,
        versionProvider = MiniCloudCli.Version.class,
        description = "Command-line client for MiniCloud, the self-hosted AWS-style cloud platform.",
        footer = {"", "Settings are stored in ~/.minicloud/config.json. MINICLOUD_ENDPOINT and MINICLOUD_TOKEN override them."},
        subcommands = {
                ConfigCommand.class,
                AuthCommand.class,
                Ec2Command.class,
                S3Command.class,
                LambdaCommand.class,
                BillingCommand.class,
                AutoScalingCommand.class,
                ChaosCommand.class,
                WatchCommand.class,
                BenchCommand.class,
                HelpCommand.class
        })
public class MiniCloudCli implements Runnable {

    @Spec
    private CommandSpec spec;

    @Option(names = "--endpoint", paramLabel = "URL",
            description = "Use this API base URL for one command (default: the configured endpoint).")
    private String endpointOverride;

    private final ConfigStore configStore;
    private final HttpClient httpClient;
    private final ObjectMapper mapper = new ObjectMapper();

    public MiniCloudCli(ConfigStore configStore) {
        this.configStore = configStore;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
    }

    public static void main(String[] args) {
        System.exit(commandLine(ConfigStore.inUserHome()).execute(args));
    }

    /** Builds the configured picocli command line; tests use this with a temporary store. */
    public static CommandLine commandLine(ConfigStore store) {
        CommandLine commandLine = new CommandLine(new MiniCloudCli(store));
        commandLine.setCaseInsensitiveEnumValuesAllowed(true);
        commandLine.setExecutionExceptionHandler((exception, cmd, parseResult) -> {
            Printer printer = new Printer(cmd);
            if (exception instanceof CliException cliException) {
                printer.error(cliException.getMessage());
                return cliException.exitCode();
            }
            printer.error("Unexpected error: " + exception);
            return 2;
        });
        return commandLine;
    }

    @Override
    public void run() {
        spec.commandLine().usage(spec.commandLine().getOut());
    }

    public ConfigStore configStore() {
        return configStore;
    }

    public ObjectMapper mapper() {
        return mapper;
    }

    /** A client for the effective endpoint and token of this run. */
    public ApiClient apiClient() {
        CliConfig config = configStore.effective();
        String endpoint = endpointOverride != null ? new CliConfig(endpointOverride, null, null, null).endpoint() : config.endpoint();
        return new ApiClient(httpClient, mapper, endpoint, config.token());
    }

    public HttpClient httpClient() {
        return httpClient;
    }

    /** Reads the version Maven writes into minicloud-cli.properties at build time. */
    static class Version implements IVersionProvider {
        @Override
        public String[] getVersion() throws IOException {
            Properties properties = new Properties();
            try (InputStream in = MiniCloudCli.class.getResourceAsStream("/minicloud-cli.properties")) {
                if (in != null) {
                    properties.load(in);
                }
            }
            return new String[]{"MiniCloud CLI " + properties.getProperty("version", "dev"),
                    "Java " + System.getProperty("java.version")};
        }
    }
}
