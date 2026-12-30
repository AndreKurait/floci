package io.floci.aws.services.common.container;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Keeps the credentials Floci writes into a container it launches in one place, {@link LaunchedContainerAwsEnv}, so
 * its rule holds for every launcher: with IAM enforcement on, a workload that brings no credentials of its own and no
 * role session gets none. A source outside it that writes an {@code AWS_ACCESS_KEY_ID}, {@code AWS_SECRET_ACCESS_KEY}
 * or {@code AWS_SESSION_TOKEN} environment entry, as a {@code NAME=value} string, a map entry or the container
 * builder's two-argument {@code withEnv(name, value)}, or hands a launcher the {@code test} keys as a session, fails
 * here unless it is listed below with its reason.
 */
class LaunchedCredentialsInventoryTest {

    private static final Path MAIN = Path.of("src/main/java");
    private static final Pattern WRITES_CREDENTIALS = Pattern.compile(
            "\"AWS_(ACCESS_KEY_ID|SECRET_ACCESS_KEY|SESSION_TOKEN)="
                    + "|\\.(put|withEnv)\\(\"AWS_(ACCESS_KEY_ID|SECRET_ACCESS_KEY|SESSION_TOKEN)\""
                    + "|new SessionCreds\\(\"test\"");
    private static final Map<String, String> ALLOWED = Map.of(
            "io/floci/aws/services/common/container/LaunchedContainerAwsEnv.java",
            "the rule's home: role sessions, and the placeholder keys only with IAM enforcement off",
            "io/floci/aws/services/amplify/RoleCredentials.java",
            "takes the placeholder keys out where the endpoint hands the role's session, and has the rule's home write it",
            "io/floci/aws/services/ecs/container/ContainerCredentialsEndpoint.java",
            "writes a role session it vended, never placeholder keys",
            "io/floci/aws/services/floci/ui/FlociUiManager.java",
            "Floci's own operator UI, which acts as the operator by design");

    @Test
    void onlyTheListedSourcesWriteCredentialsIntoALaunchedContainer() throws IOException {
        List<String> found = new ArrayList<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).sorted().toList()) {
                String relative = MAIN.relativize(file).toString().replace('\\', '/');
                if (ALLOWED.containsKey(relative)) {
                    continue;
                }
                Matcher matcher = WRITES_CREDENTIALS.matcher(Files.readString(file, StandardCharsets.UTF_8));
                if (matcher.find()) {
                    found.add(relative + ": " + matcher.group());
                }
            }
        }

        assertEquals(List.of(), found, "write launched-container credentials through LaunchedContainerAwsEnv");
    }

    @Test
    void everyListedSourceStillWritesCredentials() throws IOException {
        List<String> stale = new ArrayList<>();
        for (String relative : ALLOWED.keySet()) {
            Path file = MAIN.resolve(relative);
            if (!Files.exists(file) || !WRITES_CREDENTIALS.matcher(Files.readString(file, StandardCharsets.UTF_8))
                    .find()) {
                stale.add(relative);
            }
        }

        assertEquals(List.of(), stale, "drop an entry that no longer writes credentials");
    }

    @Test
    void theInventoryRecognisesEveryFormOfWritingAKey() {
        List<String> missed = Stream.of(
                        "env.add(\"AWS_ACCESS_KEY_ID=test\");",
                        "env.put(\"AWS_SECRET_ACCESS_KEY\", secret);",
                        "builder.withEnv(\"AWS_SESSION_TOKEN\", token);",
                        "launcher.run(new SessionCreds(\"test\", \"test\", \"test\"));")
                .filter(source -> !WRITES_CREDENTIALS.matcher(source).find())
                .toList();

        assertEquals(List.of(), missed, "the pattern must match each way a key can be written");
    }
}
