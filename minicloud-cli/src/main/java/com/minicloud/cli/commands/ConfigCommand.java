package com.minicloud.cli.commands;

import com.minicloud.cli.config.CliConfig;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.util.LinkedHashMap;
import java.util.Map;

@Command(name = "config", description = "View and change CLI settings.",
        subcommands = {ConfigCommand.SetEndpoint.class, ConfigCommand.View.class, ConfigCommand.ClearToken.class})
public class ConfigCommand {

    @Command(name = "set-endpoint", description = "Point the CLI at a MiniCloud server.")
    static class SetEndpoint extends BaseCommand {

        @Parameters(paramLabel = "URL", description = "API base URL, e.g. http://localhost:8080")
        String endpoint;

        @Option(names = {"-t", "--token"}, description = "Also store this bearer token.")
        String token;

        @Override
        protected void run() {
            if (!endpoint.startsWith("http://") && !endpoint.startsWith("https://")) {
                throw new com.minicloud.cli.CliException("Endpoint must start with http:// or https://");
            }
            CliConfig updated = configStore().loadStored().withEndpoint(endpoint);
            if (token != null) {
                updated = updated.withToken(token);
            }
            configStore().save(updated);
            if (!printedAsJson(masked(updated))) {
                out().success("Endpoint set to " + updated.endpoint());
            }
        }
    }

    @Command(name = "view", description = "Show the settings this CLI will use.")
    static class View extends BaseCommand {

        @Override
        protected void run() {
            CliConfig config = configStore().effective();
            if (printedAsJson(masked(config))) {
                return;
            }
            out().heading("MiniCloud CLI configuration");
            out().field("Endpoint", config.endpoint());
            out().field("User", config.username() != null ? config.username() : "(not logged in)");
            out().field("Account", config.accountId());
            out().field("Token", config.isAuthenticated() ? "stored (hidden)" : "(none)");
            out().field("Config file", configStore().file());
        }
    }

    @Command(name = "clear-token", description = "Forget the stored login.")
    static class ClearToken extends BaseCommand {

        @Override
        protected void run() {
            CliConfig cleared = configStore().save(configStore().loadStored().withoutCredentials());
            if (!printedAsJson(masked(cleared))) {
                out().success("Stored credentials cleared.");
            }
        }
    }

    /** Never print the token itself, not even with --json. */
    static Map<String, Object> masked(CliConfig config) {
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("endpoint", config.endpoint());
        view.put("username", config.username());
        view.put("accountId", config.accountId());
        view.put("authenticated", config.isAuthenticated());
        return view;
    }
}
