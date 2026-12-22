package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.TapeHttpClient;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sfn.SfnClient;
import software.amazon.awssdk.services.sfn.model.CreateStateMachineResponse;
import software.amazon.awssdk.services.sfn.model.DescribeStateMachineForExecutionResponse;
import software.amazon.awssdk.services.sfn.model.SfnException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * One signed Step Functions client and the state machine it owns, recording every exchange on a
 * {@link TapeHttpClient} so a test can read the raw JSON the SDK model discards. Closing it deletes each
 * reserved machine and confirms its absence, saves the tape with every observation, and fails when the
 * cleanup did.
 */
final class StepFunctionsExecutionCloud implements AutoCloseable {
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** The HTTP status of one observed request and, when it failed, its error code. */
    record Outcome(int status, String error) {
    }

    final String account;
    final String region;
    final String label;
    final String name;
    final String machineArn;
    final String role;
    final Set<String> reservedMachines = new LinkedHashSet<>();
    final List<String> startedExecutions = new ArrayList<>();
    final Map<String, Outcome> observations = new LinkedHashMap<>();
    final TapeHttpClient transport = new TapeHttpClient();
    final SfnClient sfn;
    private final String definition;
    private final String tapeDirectory;
    JsonNode createRaw;

    /**
     * A client for {@code account} in {@code region} of {@code partition}, owning one state machine named
     * {@code namePrefix} plus a random suffix and defined by {@code definition}, whose tape is saved under
     * {@code target/<tapeDirectory>} as {@code <name>-<label>.json}.
     */
    StepFunctionsExecutionCloud(URI endpoint, String account, String region, String partition, String label,
                                String namePrefix, String definition, String tapeDirectory) {
        this.account = account;
        this.region = region;
        this.label = label;
        this.name = namePrefix + UUID.randomUUID();
        this.definition = definition;
        this.tapeDirectory = tapeDirectory;
        machineArn = "arn:" + partition + ":states:" + region + ":" + account + ":stateMachine:" + name;
        role = "arn:" + partition + ":iam::" + account + ":role/execution";
        sfn = SfnClient.builder().endpointOverride(endpoint).region(Region.of(region))
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(account, "test")))
                .httpClient(transport).overrideConfiguration(config -> config
                        .apiCallTimeout(Duration.ofSeconds(15)).apiCallAttemptTimeout(Duration.ofSeconds(10)))
                .build();
    }

    CreateStateMachineResponse create() throws IOException {
        reservedMachines.add(machineArn);
        CreateStateMachineResponse created = sfn.createStateMachine(request -> request
                .name(name).definition(definition).roleArn(role));
        createRaw = raw();
        assertEquals(machineArn, created.stateMachineArn());
        return created;
    }

    String start(String machine) {
        String execution = sfn.startExecution(request -> request.stateMachineArn(machine)
                .name(UUID.randomUUID().toString()).input("{}")).executionArn();
        startedExecutions.add(execution);
        return execution;
    }

    DescribeStateMachineForExecutionResponse describe(String execution) {
        return sfn.describeStateMachineForExecution(request -> request.executionArn(execution));
    }

    JsonNode raw() throws IOException {
        return MAPPER.readTree(transport.calls().getLast().responseBody());
    }

    void completed(String execution) {
        await().atMost(Duration.ofSeconds(10)).pollInterval(Duration.ofMillis(50)).untilAsserted(() ->
                assertEquals("SUCCEEDED", sfn.describeExecution(request -> request.executionArn(execution))
                        .statusAsString()));
    }

    Outcome observe(String key, Supplier<?> request) {
        Outcome outcome;
        try {
            request.get();
            outcome = new Outcome(transport.calls().getLast().status(), "");
        } catch (SfnException failure) {
            outcome = new Outcome(failure.statusCode(), failure.awsErrorDetails().errorCode());
        }
        observations.put(key, outcome);
        return outcome;
    }

    void deleteAndConfirm(String machine) {
        sfn.deleteStateMachine(request -> request.stateMachineArn(machine));
        Outcome absent = observe("machine-absence-" + observations.size(), () ->
                sfn.describeStateMachine(request -> request.stateMachineArn(machine)));
        assertEquals(new Outcome(400, "StateMachineDoesNotExist"), absent);
    }

    @Override
    public void close() throws Exception {
        Throwable cleanupFailure = null;
        try {
            for (String machine : reservedMachines) {
                try {
                    deleteAndConfirm(machine);
                } catch (Throwable failure) {
                    if (cleanupFailure == null) {
                        cleanupFailure = failure;
                    } else {
                        cleanupFailure.addSuppressed(failure);
                    }
                }
            }
        } finally {
            try {
                Path directory = Path.of("target", tapeDirectory);
                Files.createDirectories(directory);
                Map<String, Object> tape = new LinkedHashMap<>();
                tape.put("account", account);
                tape.put("region", region);
                tape.put("label", label);
                tape.put("reservedMachines", reservedMachines);
                tape.put("startedExecutions", startedExecutions);
                tape.put("observations", observations);
                tape.put("calls", transport.calls());
                tape.put("cleanupFailure", cleanupFailure == null ? null : cleanupFailure.toString());
                MAPPER.writerWithDefaultPrettyPrinter().writeValue(directory.resolve(name + "-" + label + ".json")
                        .toFile(), tape);
            } finally {
                sfn.close();
                transport.close();
            }
        }
        if (cleanupFailure != null) {
            throw new AssertionError("Owned state-machine cleanup failed", cleanupFailure);
        }
    }
}
