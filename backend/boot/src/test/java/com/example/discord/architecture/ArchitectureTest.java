package com.example.discord.architecture;

import static org.assertj.core.api.Assertions.assertThat;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

@AnalyzeClasses(packages = "com.example.discord", importOptions = ImportOption.DoNotIncludeTests.class)
class ArchitectureTest {
    private static final Pattern MANUAL_TRANSACTION_CALL =
        Pattern.compile("\\.\\s*(?:setAutoCommit|commit|rollback)\\s*\\(");

    // Remove or reduce entries as adapters move to Spring-managed transactions.
    private static final Map<String, Long> LEGACY_TRANSACTION_CALLS = Map.ofEntries(
        Map.entry("boot/src/main/java/com/example/discord/auth/JdbcAuthStore.java", 8L),
        Map.entry("boot/src/main/java/com/example/discord/event/JdbcServerEventService.java", 9L),
        Map.entry("boot/src/main/java/com/example/discord/gateway/JdbcGatewayEventLog.java", 6L),
        Map.entry("boot/src/main/java/com/example/discord/gateway/JdbcGatewaySessionCursorStore.java", 4L),
        Map.entry("boot/src/main/java/com/example/discord/guild/JdbcGuildStore.java", 3L),
        Map.entry("boot/src/main/java/com/example/discord/invite/JdbcInviteService.java", 10L),
        Map.entry("boot/src/main/java/com/example/discord/message/JdbcMessageStore.java", 16L),
        Map.entry("boot/src/main/java/com/example/discord/moderation/JdbcModerationService.java", 3L),
        Map.entry("boot/src/main/java/com/example/discord/notification/JdbcNotificationInboxService.java", 3L),
        Map.entry("boot/src/main/java/com/example/discord/presence/JdbcChannelReadService.java", 3L),
        Map.entry("boot/src/main/java/com/example/discord/social/JdbcDirectMessageService.java", 6L),
        Map.entry("boot/src/main/java/com/example/discord/thread/JdbcThreadService.java", 3L),
        Map.entry("services/identity/src/main/java/com/example/discord/identityservice/JdbcTotpStore.java", 3L)
    );

    @ArchTest
    static final ArchRule domainModulesDoNotDependOnBoot =
        noClasses().that().resideInAnyPackage(
                "..channel..",
                "..gateway..",
                "..guild..",
                "..identity..",
                "..invite..",
                "..message..",
                "..permission..",
                "..user.."
            )
            .should().dependOnClassesThat().resideInAPackage("..boot..");

    @Test
    void backendModulesDoNotImportBootAdapters() throws Exception {
        Path modulesRoot = Path.of("..", "modules").normalize();
        List<String> forbiddenImports;
        try (var files = Files.walk(modulesRoot)) {
            forbiddenImports = files
                .filter(path -> path.toString().endsWith(".java"))
                .flatMap(path -> readLines(path).stream()
                    .filter(line -> line.startsWith("import "))
                    .filter(line -> line.contains("Controller")
                        || line.contains("Configuration")
                        || line.contains("Advice"))
                    .map(line -> path + ": " + line))
                .toList();
        }

        assertThat(forbiddenImports).isEmpty();
    }

    @Test
    void backendModulesDoNotImportSpringOrJakartaFrameworks() throws Exception {
        Path modulesRoot = Path.of("..", "modules").normalize();
        List<String> forbiddenImports;
        try (var files = Files.walk(modulesRoot)) {
            forbiddenImports = files
                .filter(path -> path.toString().endsWith(".java"))
                .flatMap(path -> readLines(path).stream()
                    .filter(line -> line.startsWith("import "))
                    .filter(line -> line.contains("org.springframework.")
                        || line.contains("jakarta."))
                    .map(line -> path + ": " + line))
                .toList();
        }

        assertThat(forbiddenImports).isEmpty();
    }

    @Test
    void manualJdbcTransactionCallsDoNotGrowBeyondTheLegacyBaseline() throws Exception {
        Path backendRoot = Path.of("..");
        Map<String, Long> actual = new TreeMap<>();
        for (String runtime : List.of("boot", "services")) {
            try (var files = Files.walk(backendRoot.resolve(runtime))) {
                for (Path path : files.filter(p -> p.toString().endsWith(".java")).toList()) {
                    String source = backendRoot.relativize(path).toString().replace('\\', '/');
                    if (source.contains("/src/main/java/")) {
                        long calls = MANUAL_TRANSACTION_CALL.matcher(Files.readString(path)).results().count();
                        if (calls > 0) {
                            actual.put(source, calls);
                        }
                    }
                }
            }
        }

        assertThat(actual)
            .as("Use Spring transactions for new writes and shrink the allowlist after each conversion")
            .containsExactlyInAnyOrderEntriesOf(LEGACY_TRANSACTION_CALLS);
    }

    private static List<String> readLines(Path path) {
        try {
            return Files.readAllLines(path);
        } catch (Exception exception) {
            throw new IllegalStateException("failed to read " + path, exception);
        }
    }
}
