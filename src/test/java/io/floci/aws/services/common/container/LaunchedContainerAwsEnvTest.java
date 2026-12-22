package io.floci.aws.services.common.container;

import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.iam.model.SessionCreds;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Unit tests for {@link LaunchedContainerAwsEnv#sdkBaselineEnv}: the AWS SDK baseline
 * (region, credentials and the Floci endpoint) injected into every container Floci launches.
 * The Floci endpoint is stubbed via {@link ContainerReachableEndpoint} so the test does not
 * depend on host networking.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LaunchedContainerAwsEnvTest {

    private LaunchedContainerAwsEnv awsEnvWithEndpoint(String baseUrl) {
        ContainerReachableEndpoint endpoint = mock(ContainerReachableEndpoint.class);
        when(endpoint.baseUrl()).thenReturn(baseUrl);
        return new LaunchedContainerAwsEnv(endpoint);
    }

    @Test
    void injectsRegionEndpointAndPlaceholderCredentialsWhenNoConfigDir() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithEndpoint("http://localhost:4566");

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty());

        assertTrue(env.contains("AWS_DEFAULT_REGION=us-east-1"));
        assertTrue(env.contains("AWS_REGION=us-east-1"));

        // Floci endpoint the SDK should target, reachable from inside the container.
        assertTrue(env.contains("FLOCI_HOSTNAME=localhost"));
        assertTrue(env.contains("FLOCI_ENDPOINT=http://localhost:4566"));
        assertTrue(env.contains("AWS_ENDPOINT_URL=http://localhost:4566"));

        // Placeholder credentials: the host env var when set, otherwise "test".
        String expectedAk = System.getenv("AWS_ACCESS_KEY_ID") != null ? System.getenv("AWS_ACCESS_KEY_ID") : "test";
        String expectedSk = System.getenv("AWS_SECRET_ACCESS_KEY") != null ? System.getenv("AWS_SECRET_ACCESS_KEY") : "test";
        String expectedSt = System.getenv("AWS_SESSION_TOKEN") != null ? System.getenv("AWS_SESSION_TOKEN") : "test";
        assertTrue(env.contains("AWS_ACCESS_KEY_ID=" + expectedAk));
        assertTrue(env.contains("AWS_SECRET_ACCESS_KEY=" + expectedSk));
        assertTrue(env.contains("AWS_SESSION_TOKEN=" + expectedSt));

        // No mounted-config file paths when credentials are injected directly.
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SHARED_CREDENTIALS_FILE=")));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_CONFIG_FILE=")));
    }

    @Test
    void pointsSdkAtMountedConfigDirAndSkipsPlaceholderCredentials() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithEndpoint("http://localhost:4566");

        List<String> env = awsEnv.sdkBaselineEnv("eu-west-1", Optional.of("/opt/aws-config"));

        assertTrue(env.contains("AWS_DEFAULT_REGION=eu-west-1"));
        assertTrue(env.contains("AWS_REGION=eu-west-1"));

        // A mounted ~/.aws directory: point the SDK at explicit file paths, discover credentials there.
        assertTrue(env.contains("AWS_SHARED_CREDENTIALS_FILE=/opt/aws-config/credentials"));
        assertTrue(env.contains("AWS_CONFIG_FILE=/opt/aws-config/config"));

        // Credentials must not be injected when the SDK discovers them from the mounted directory.
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_ACCESS_KEY_ID=")));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SESSION_TOKEN=")));

        assertTrue(env.contains("AWS_ENDPOINT_URL=http://localhost:4566"));
    }

    @Test
    void injectsWorkloadSessionCredentialsInsteadOfFallbackCredentials() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithEndpoint("http://localhost:4566");
        SessionCreds credentials = new SessionCreds("ASIAEXECUTIONROLE", "role-secret", "role-token");

        List<String> env = awsEnv.sdkBaselineEnv(
                "us-east-1", Optional.empty(), Optional.of(credentials));

        assertTrue(env.contains("AWS_ACCESS_KEY_ID=ASIAEXECUTIONROLE"));
        assertTrue(env.contains("AWS_SECRET_ACCESS_KEY=role-secret"));
        assertTrue(env.contains("AWS_SESSION_TOKEN=role-token"));
        assertEquals(1, env.stream().filter(e -> e.startsWith("AWS_ACCESS_KEY_ID=")).count());
        assertEquals(1, env.stream().filter(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")).count());
        assertEquals(1, env.stream().filter(e -> e.startsWith("AWS_SESSION_TOKEN=")).count());
    }

    @Test
    void mountedConfigTakesPrecedenceOverWorkloadSessionCredentials() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithEndpoint("http://localhost:4566");
        SessionCreds credentials = new SessionCreds("ASIAEXECUTIONROLE", "role-secret", "role-token");

        List<String> env = awsEnv.sdkBaselineEnv(
                "us-east-1", Optional.of("/opt/aws-config"), Optional.of(credentials));

        assertTrue(env.contains("AWS_SHARED_CREDENTIALS_FILE=/opt/aws-config/credentials"));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_ACCESS_KEY_ID=")));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SECRET_ACCESS_KEY=")));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SESSION_TOKEN=")));
    }

    @Test
    void blankConfigDirFallsBackToPlaceholderCredentials() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithEndpoint("http://localhost:4566");

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.of("   "));

        // A blank directory is treated as "not mounted": inject placeholder credentials instead.
        assertTrue(env.stream().anyMatch(e -> e.startsWith("AWS_ACCESS_KEY_ID=")));
        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_SHARED_CREDENTIALS_FILE=")));
    }

    @Test
    void derivesFlociHostnameFromEndpointHost() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithEndpoint("https://host.docker.internal:4566");

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty());

        assertEquals(1, env.stream().filter(e -> e.equals("FLOCI_HOSTNAME=host.docker.internal")).count());
        assertTrue(env.contains("AWS_ENDPOINT_URL=https://host.docker.internal:4566"));
    }

    // --- ownerAccountId: a launched Lambda container that never assumes an execution role must
    // resolve, on Floci's own side, to the function's real owning account rather than the literal
    // "test" placeholder — otherwise AccountResolver falls back to the emulator's default
    // (management) account and account-partitioned reads and writes collide or miss whenever the
    // resource actually lives in a different account's partition.

    @Test
    void ownerAccountIdWinsOverFlocisOwnAmbientAccessKeyId() {
        // The regression case. Floci itself is very often started with AWS_ACCESS_KEY_ID set —
        // the floci-lza image sets it unconditionally — and the server process's credentials say
        // nothing about which account launched this container. Every other test here leaves the
        // host env unset, so none of them would fail if this precedence were inverted.
        LaunchedContainerAwsEnv awsEnv = awsEnvWithHostEnv("http://localhost:4566",
                Map.of("AWS_ACCESS_KEY_ID", "test", "AWS_SECRET_ACCESS_KEY", "test"));

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), Optional.empty(), "041922743467");

        assertTrue(env.contains("AWS_ACCESS_KEY_ID=041922743467"));
    }

    @Test
    void ownerAccountIdForcesTestSecretEvenWithNonTestAmbientSecret() {
        // The numeric owner-account access key is only ever validated by Floci's S3/RDS/
        // ElastiCache SigV4 checks when paired with the literal "test" secret (see
        // LaunchedContainerAwsEnv's class javadoc and the matching validators). If Floci itself
        // was started with a real, non-test AWS_SECRET_ACCESS_KEY (an exported key pair,
        // aws-vault, a CI runner), that ambient secret must never be paired with the numeric
        // owner-account key — the SDK would sign with a pair nothing can verify.
        LaunchedContainerAwsEnv awsEnv = awsEnvWithHostEnv("http://localhost:4566",
                Map.of("AWS_ACCESS_KEY_ID", "test", "AWS_SECRET_ACCESS_KEY", "AKIAREALAMBIENTSECRET",
                        "AWS_SESSION_TOKEN", "real-ambient-session-token"));

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), Optional.empty(), "041922743467");

        assertTrue(env.contains("AWS_ACCESS_KEY_ID=041922743467"));
        assertTrue(env.contains("AWS_SECRET_ACCESS_KEY=test"));
        assertTrue(env.contains("AWS_SESSION_TOKEN=test"));
    }

    @Test
    void injectsOwnerAccountIdAsAccessKeyWhenHostEnvNotSet() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithHostEnv("http://localhost:4566", Map.of());

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), Optional.empty(), "041922743467");

        assertTrue(env.contains("AWS_ACCESS_KEY_ID=041922743467"));
    }

    @Test
    void fallsBackToHostEnvWhenOwnerAccountIdIsNotTwelveDigits() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithHostEnv("http://localhost:4566",
                Map.of("AWS_ACCESS_KEY_ID", "AKIAHOSTKEY"));

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), Optional.empty(), "not-an-account-id");

        assertTrue(env.contains("AWS_ACCESS_KEY_ID=AKIAHOSTKEY"));
    }

    @Test
    void nullOwnerAccountIdFallsBackToPlaceholder() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithHostEnv("http://localhost:4566", Map.of());

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), Optional.empty(), null);

        assertTrue(env.contains("AWS_ACCESS_KEY_ID=test"));
    }

    @Test
    void executionRoleCredentialsStillBeatOwnerAccountId() {
        // A function that does assume a role has real credentials for it; the owning-account
        // placeholder is only for the fall-through case.
        LaunchedContainerAwsEnv awsEnv = awsEnvWithHostEnv("http://localhost:4566", Map.of());
        SessionCreds credentials = new SessionCreds("ASIAEXECUTIONROLE", "role-secret", "role-token");

        List<String> env = awsEnv.sdkBaselineEnv(
                "us-east-1", Optional.empty(), Optional.of(credentials), "041922743467");

        assertTrue(env.contains("AWS_ACCESS_KEY_ID=ASIAEXECUTIONROLE"));
    }

    @Test
    void mountedConfigDirIgnoresOwnerAccountId() {
        LaunchedContainerAwsEnv awsEnv = awsEnvWithHostEnv("http://localhost:4566", Map.of());

        List<String> env = awsEnv.sdkBaselineEnv(
                "us-east-1", Optional.of("/opt/aws-config"), Optional.empty(), "041922743467");

        assertTrue(env.stream().noneMatch(e -> e.startsWith("AWS_ACCESS_KEY_ID=")));
    }

    @Test
    void underIamEnforcementAWorkloadWithNoCredentialsOfItsOwnGetsNone() {
        LaunchedContainerAwsEnv awsEnv = awsEnv("http://localhost:4566",
                Map.of("AWS_ACCESS_KEY_ID", "AKIAFLOCISOWN", "AWS_SECRET_ACCESS_KEY", "own-secret"), true);

        List<String> withOwner = awsEnv.sdkBaselineEnv(
                "us-east-1", Optional.empty(), Optional.empty(), "041922743467");
        List<String> withoutOwner = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty());

        assertEquals(List.of("AWS_DEFAULT_REGION=us-east-1", "AWS_REGION=us-east-1", "FLOCI_HOSTNAME=localhost",
                "FLOCI_ENDPOINT=http://localhost:4566", "AWS_ENDPOINT_URL=http://localhost:4566"), withOwner);
        assertEquals(withOwner, withoutOwner);
    }

    @Test
    void underIamEnforcementARoleSessionAndAMountedConfigAreKept() {
        LaunchedContainerAwsEnv awsEnv = awsEnv("http://localhost:4566", Map.of(), true);
        SessionCreds credentials = new SessionCreds("ASIAEXECUTIONROLE", "role-secret", "role-token");

        List<String> session = awsEnv.sdkBaselineEnv(
                "us-east-1", Optional.empty(), Optional.of(credentials), "041922743467");
        List<String> mounted = awsEnv.sdkBaselineEnv(
                "us-east-1", Optional.of("/opt/aws-config"), Optional.empty(), "041922743467");

        assertTrue(session.containsAll(List.of("AWS_ACCESS_KEY_ID=ASIAEXECUTIONROLE",
                "AWS_SECRET_ACCESS_KEY=role-secret", "AWS_SESSION_TOKEN=role-token")), session.toString());
        assertTrue(mounted.containsAll(List.of("AWS_SHARED_CREDENTIALS_FILE=/opt/aws-config/credentials",
                "AWS_CONFIG_FILE=/opt/aws-config/config")), mounted.toString());
    }

    @Test
    void withIamEnforcementOffTheFallbackIsUnchanged() {
        LaunchedContainerAwsEnv awsEnv = awsEnv("http://localhost:4566", Map.of(), false);

        List<String> env = awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), Optional.empty(), "041922743467");

        assertEquals(List.of("AWS_DEFAULT_REGION=us-east-1", "AWS_REGION=us-east-1",
                "AWS_ACCESS_KEY_ID=041922743467", "AWS_SECRET_ACCESS_KEY=test", "AWS_SESSION_TOKEN=test",
                "FLOCI_HOSTNAME=localhost", "FLOCI_ENDPOINT=http://localhost:4566",
                "AWS_ENDPOINT_URL=http://localhost:4566"), env);
    }

    @Test
    void thePlaceholderKeysALauncherWritesAreNoneUnderIamEnforcement() {
        assertEquals(List.of(), LaunchedContainerAwsEnv.placeholderCredentials(true, "test"));
        assertEquals(List.of("AWS_ACCESS_KEY_ID=test", "AWS_SECRET_ACCESS_KEY=test", "AWS_SESSION_TOKEN=token"),
                LaunchedContainerAwsEnv.placeholderCredentials(false, "token"));
    }

    @Test
    void theWarningForAWorkloadLeftWithoutCredentialsNamesTheLauncherAndNoKey() {
        LaunchedContainerAwsEnv awsEnv = awsEnv("http://localhost:4566",
                Map.of("AWS_ACCESS_KEY_ID", "AKIAFLOCISOWNKEY", "AWS_SECRET_ACCESS_KEY", "flocis-own-secret",
                        "AWS_SESSION_TOKEN", "flocis-own-token"), true);
        List<String> logged = new CopyOnWriteArrayList<>();
        Logger logger = Logger.getLogger(LaunchedContainerAwsEnv.class.getName());
        Level level = logger.getLevel();
        Handler capture = new Handler() {
            @Override
            public void publish(LogRecord record) {
                logged.add(record.getLevel() + " " + record.getMessage() + " "
                        + Arrays.toString(record.getParameters()));
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        capture.setLevel(Level.ALL);
        logger.setLevel(Level.ALL);
        logger.addHandler(capture);
        try {
            awsEnv.sdkBaselineEnv("us-east-1", Optional.empty(), Optional.empty(), "041922743467");
            awsEnv.sdkBaselineEnv("us-east-1", Optional.empty());
            LaunchedContainerAwsEnv.warnRoleNotVended(true, "MWAA", "environment env-1",
                    "arn:aws:iam::041922743467:role/mwaa-execution");
        } finally {
            logger.removeHandler(capture);
            logger.setLevel(level);
        }

        assertTrue(logged.stream().anyMatch(line -> line.contains(LaunchedContainerAwsEnvTest.class.getSimpleName())),
                logged.toString());
        assertTrue(logged.stream().anyMatch(line -> line.contains("mwaa-execution")), logged.toString());
        for (String secret : List.of("AKIAFLOCISOWNKEY", "flocis-own-secret", "flocis-own-token", "AWS_ACCESS_KEY_ID",
                "AWS_SECRET_ACCESS_KEY", "AWS_SESSION_TOKEN", "=test")) {
            assertTrue(logged.stream().noneMatch(line -> line.contains(secret)), secret + " in " + logged);
        }
    }

    @Test
    void anyOneOfFlocisOwnKeysOrAMountedConfigIsForwardedHostCredentials() {
        for (String key : List.of("AWS_ACCESS_KEY_ID", "AWS_SECRET_ACCESS_KEY", "AWS_SESSION_TOKEN")) {
            LaunchedContainerAwsEnv awsEnv = awsEnv("http://localhost:4566", Map.of(key, "host-value"), false);

            assertTrue(awsEnv.forwardsHostCredentials(Optional.empty(), Optional.empty(), null), key);
            assertTrue(awsEnv.forwardsHostCredentials(Optional.empty(), Optional.empty(), "not-an-account-id"), key);
        }
        LaunchedContainerAwsEnv withoutHostKeys = awsEnv("http://localhost:4566", Map.of(), true);
        assertTrue(withoutHostKeys.forwardsHostCredentials(Optional.of("/opt/aws-config"),
                Optional.of(new SessionCreds("ASIAEXECUTIONROLE", "role-secret", "role-token")), "041922743467"));
    }

    @Test
    void aSessionAnOwningAccountOrIamEnforcementForwardsNoneOfFlocisOwnKeys() {
        Map<String, String> host = Map.of("AWS_ACCESS_KEY_ID", "AKIAHOSTKEY", "AWS_SECRET_ACCESS_KEY", "host-secret",
                "AWS_SESSION_TOKEN", "host-token");
        LaunchedContainerAwsEnv awsEnv = awsEnv("http://localhost:4566", host, false);

        assertFalse(awsEnv.forwardsHostCredentials(Optional.empty(),
                Optional.of(new SessionCreds("ASIAEXECUTIONROLE", "role-secret", "role-token")), null));
        assertFalse(awsEnv.forwardsHostCredentials(Optional.empty(), Optional.empty(), "041922743467"));
        assertFalse(awsEnv.forwardsHostCredentials(Optional.of(" "), Optional.empty(), "041922743467"));
        assertFalse(awsEnv("http://localhost:4566", host, true)
                .forwardsHostCredentials(Optional.empty(), Optional.empty(), null));
        assertFalse(awsEnv("http://localhost:4566", Map.of(), false)
                .forwardsHostCredentials(Optional.empty(), Optional.empty(), null));
    }

    @Test
    void whetherHostCredentialsAreForwardedIsWhatTheBaselineHoldsInEveryCase() {
        Map<String, String> host = Map.of("AWS_ACCESS_KEY_ID", "AKIAHOSTKEY", "AWS_SECRET_ACCESS_KEY", "host-secret",
                "AWS_SESSION_TOKEN", "host-token");
        for (int bits = 0; bits < 32; bits++) {
            Optional<String> mount = (bits & 1) != 0 ? Optional.of("/opt/aws-config") : Optional.empty();
            Optional<SessionCreds> session = (bits & 2) != 0
                    ? Optional.of(new SessionCreds("ASIAEXECUTIONROLE", "role-secret", "role-token")) : Optional.empty();
            String owner = (bits & 4) != 0 ? "041922743467" : null;
            LaunchedContainerAwsEnv awsEnv = awsEnv("http://localhost:4566", (bits & 8) != 0 ? host : Map.of(),
                    (bits & 16) != 0);

            List<String> env = awsEnv.sdkBaselineEnv("us-east-1", mount, "http://localhost:4566", session, owner);

            boolean holdsHostCredentials = env.contains("AWS_CONFIG_FILE=/opt/aws-config/config")
                    || host.entrySet().stream().anyMatch(e -> env.contains(e.getKey() + "=" + e.getValue()));
            assertEquals(holdsHostCredentials, awsEnv.forwardsHostCredentials(mount, session, owner),
                    "case " + bits + ": " + env);
        }
    }

    private LaunchedContainerAwsEnv awsEnv(String baseUrl, Map<String, String> hostEnv, boolean iamEnforced) {
        ContainerReachableEndpoint endpoint = mock(ContainerReachableEndpoint.class);
        when(endpoint.baseUrl()).thenReturn(baseUrl);
        return new LaunchedContainerAwsEnv(endpoint, hostEnv::get, () -> iamEnforced);
    }

    private LaunchedContainerAwsEnv awsEnvWithHostEnv(String baseUrl, Map<String, String> hostEnv) {
        ContainerReachableEndpoint endpoint = mock(ContainerReachableEndpoint.class);
        when(endpoint.baseUrl()).thenReturn(baseUrl);
        return new LaunchedContainerAwsEnv(endpoint, hostEnv::get);
    }
}
