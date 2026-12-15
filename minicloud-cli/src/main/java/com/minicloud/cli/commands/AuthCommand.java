package com.minicloud.cli.commands;

import com.fasterxml.jackson.databind.JsonNode;
import com.minicloud.cli.CliException;
import com.minicloud.cli.config.CliConfig;
import com.minicloud.cli.http.ApiResponse;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;

import java.io.Console;
import java.util.LinkedHashMap;
import java.util.Map;

@Command(name = "auth", description = "Log in, register and check who you are.",
        subcommands = {AuthCommand.Login.class, AuthCommand.Register.class, AuthCommand.WhoAmI.class, AuthCommand.Logout.class})
public class AuthCommand {

    @Command(name = "login", description = "Log in and store the session token.")
    static class Login extends BaseCommand {

        @Option(names = {"-u", "--username"}, required = true, description = "MiniCloud username.")
        String username;

        @Option(names = {"-p", "--password"}, arity = "0..1", interactive = true,
                description = "Password. Leave the value out to be prompted without echo.")
        char[] password;

        @Override
        protected void run() {
            char[] secret = password != null && password.length > 0 ? password : promptPassword();
            ApiResponse response = api().postJson("/api/v1/auth/login",
                    Map.of("username", username, "password", new String(secret)));
            java.util.Arrays.fill(secret, '\0');
            expectSuccess(response, "Login");

            JsonNode data = response.data();
            String token = data.path("token").asText(null);
            if (token == null || token.isBlank()) {
                throw new CliException("Login succeeded but the server sent no token.");
            }
            String accountId = data.path("accountId").asText(null);
            CliConfig saved = configStore().save(configStore().loadStored().withLogin(token, username, accountId));

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("username", username);
            result.put("accountId", accountId);
            result.put("role", data.path("role").asText(null));
            result.put("endpoint", saved.endpoint());
            if (!printedAsJson(result)) {
                out().success("Logged in as " + username + " (account " + accountId + ") on " + saved.endpoint());
            }
        }
    }

    @Command(name = "register", description = "Create a new root account.")
    static class Register extends BaseCommand {

        @Option(names = {"-u", "--username"}, required = true, description = "New username.")
        String username;

        @Option(names = {"-e", "--email"}, required = true, description = "Email address.")
        String email;

        @Option(names = {"-p", "--password"}, arity = "0..1", interactive = true,
                description = "Password. Leave the value out to be prompted without echo.")
        char[] password;

        @Option(names = "--account-name", description = "Optional display name for the account.")
        String accountName;

        @Override
        protected void run() {
            char[] secret = password != null && password.length > 0 ? password : promptPassword();
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("username", username);
            body.put("email", email);
            body.put("password", new String(secret));
            if (accountName != null) {
                body.put("accountName", accountName);
            }
            java.util.Arrays.fill(secret, '\0');
            JsonNode data = expectSuccess(api().postJson("/api/v1/auth/register", body), "Registration").data();
            if (!printedAsJson(data)) {
                out().success("Registered " + username + " with account " + text(data, "accountId")
                        + ". Log in with: minicloud auth login -u " + username);
            }
        }
    }

    @Command(name = "whoami", description = "Show the logged-in user according to the server.")
    static class WhoAmI extends BaseCommand {

        @Override
        protected void run() {
            if (!configStore().effective().isAuthenticated()) {
                throw new CliException("Not logged in. Run: minicloud auth login -u <username>");
            }
            JsonNode me = expectSuccess(api().get("/api/v1/iam/me"), "Identity lookup").data();
            if (printedAsJson(me)) {
                return;
            }
            out().heading("Current identity");
            out().field("Username", text(me, "username"));
            out().field("Account", text(me, "accountId"));
            out().field("Role", text(me, "role"));
            out().field("User ID", text(me, "id"));
            out().field("Endpoint", api().endpoint());
        }
    }

    @Command(name = "logout", description = "Forget the stored session token.")
    static class Logout extends BaseCommand {

        @Override
        protected void run() {
            configStore().save(configStore().loadStored().withoutCredentials());
            if (!printedAsJson(Map.of("loggedOut", true))) {
                out().success("Logged out.");
            }
        }
    }

    private static char[] promptPassword() {
        Console console = System.console();
        if (console == null) {
            throw new CliException("No terminal to prompt for a password; pass it with --password <value>.");
        }
        char[] entered = console.readPassword("Password: ");
        if (entered == null || entered.length == 0) {
            throw new CliException("Password is required.");
        }
        return entered;
    }
}
