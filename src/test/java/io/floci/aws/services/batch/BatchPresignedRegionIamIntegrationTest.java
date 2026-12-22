package io.floci.aws.services.batch;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.batch.model.BatchJobDefinition;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.core.retry.RetryPolicy;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.BatchException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A presigned request has no {@code Authorization} header. The Region of its credential scope is the one its IAM
 * check names, so it is the one the request acts in: what it makes is there, and not in the default Region.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class BatchPresignedRegionIamIntegrationTest {
    private static final String ACCOUNT = "000000000000";
    private static final Region SIGNED = Region.US_WEST_2;
    private static final Region DEFAULT = Region.US_EAST_1;
    private static final String SIGNED_REGION_ARNS = "arn:aws:batch:" + SIGNED.id() + ":" + ACCOUNT + ":";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    @Inject
    StorageFactory storage;

    @ParameterizedTest
    @ValueSource(strings = {"CreateComputeEnvironment", "CreateJobQueue", "CreateSchedulingPolicy",
            "RegisterJobDefinition", "SubmitJob"})
    void aPresignedCreateActsInTheRegionItWasSignedFor(String action) throws Exception {
        String name = "presigned-" + UUID.randomUUID().toString().substring(0, 8);
        String policy = MAPPER.writeValueAsString(Map.of("Version", "2012-10-17", "Statement", List.of(
                Map.of("Effect", "Allow", "Action", "batch:" + action, "Resource", SIGNED_REGION_ARNS + "*"))));
        try (BatchClient signedRegion = client(SIGNED);
             BatchClient defaultRegion = client(DEFAULT);
             SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "batch-presigned-", "access", policy);
             HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()) {
            cleanup.register(() -> removeEnvironment(name));
            cleanup.register(() -> removeQueue(name));
            if (action.equals("CreateJobQueue") || action.equals("SubmitJob")) {
                signedRegion.createComputeEnvironment(request -> request.computeEnvironmentName(name)
                        .type("UNMANAGED"));
            }
            if (action.equals("SubmitJob")) {
                signedRegion.createJobQueue(request -> request.jobQueueName(name).priority(1)
                        .computeEnvironmentOrder(order -> order.order(1).computeEnvironment(name)));
                String definition = signedRegion.registerJobDefinition(request -> request.jobDefinitionName(name)
                        .type("container").containerProperties(container -> container.image("example/job")))
                        .jobDefinitionArn();
                cleanup.register(() -> removeDefinition(definition));
            }
            Map<String, Object> body = switch (action) {
                case "CreateComputeEnvironment" -> Map.of("computeEnvironmentName", name, "type", "UNMANAGED");
                case "CreateJobQueue" -> Map.of("jobQueueName", name, "priority", 1, "computeEnvironmentOrder",
                        List.of(Map.of("order", 1, "computeEnvironment", name)));
                case "CreateSchedulingPolicy" -> Map.of("name", name);
                case "RegisterJobDefinition" -> Map.of("jobDefinitionName", name, "type", "container",
                        "containerProperties", Map.of("image", "example/job"));
                case "SubmitJob" -> Map.of("jobName", name, "jobQueue", name, "jobDefinition", name);
                default -> throw new IllegalArgumentException(action);
            };
            byte[] bytes = MAPPER.writeValueAsBytes(body);
            URI signed = user.signer("batch").inRegion(SIGNED.id()).presignedUri("POST",
                    endpoint.resolve("/v1/" + action.toLowerCase(Locale.ROOT)), Map.of(), bytes);
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(signed).timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build(), HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            JsonNode made = MAPPER.readTree(response.body());
            String arn = made.path(switch (action) {
                case "CreateComputeEnvironment" -> "computeEnvironmentArn";
                case "CreateJobQueue" -> "jobQueueArn";
                case "CreateSchedulingPolicy" -> "arn";
                case "RegisterJobDefinition" -> "jobDefinitionArn";
                default -> "jobArn";
            }).asString();
            String job = made.path("jobId").asString();
            if (action.equals("CreateSchedulingPolicy")) {
                cleanup.register(() -> removePolicy(arn));
            } else if (action.equals("RegisterJobDefinition")) {
                cleanup.register(() -> removeDefinition(arn));
            } else if (action.equals("SubmitJob")) {
                cleanup.register(() -> storage.create("batch", "batch-jobs.json",
                        new TypeReference<Map<String, BatchJob>>() {}).deleteForAccount(ACCOUNT, job));
            }

            assertTrue(arn.startsWith(SIGNED_REGION_ARNS), arn);
            assertTrue(present(signedRegion, action, name, arn, job), "in the Region the request was signed for");
            assertFalse(present(defaultRegion, action, name, arn, job), "in the default Region");
        }
    }

    private static boolean present(BatchClient client, String action, String name, String arn, String job) {
        return switch (action) {
            case "CreateComputeEnvironment" -> !client.describeComputeEnvironments(request ->
                    request.computeEnvironments(name)).computeEnvironments().isEmpty();
            case "CreateJobQueue" -> !client.describeJobQueues(request ->
                    request.jobQueues(name)).jobQueues().isEmpty();
            case "CreateSchedulingPolicy" -> !client.describeSchedulingPolicies(request ->
                    request.arns(arn)).schedulingPolicies().isEmpty();
            case "RegisterJobDefinition" -> !client.describeJobDefinitions(request ->
                    request.jobDefinitionName(name)).jobDefinitions().isEmpty();
            case "SubmitJob" -> !client.describeJobs(request -> request.jobs(job)).jobs().isEmpty();
            default -> throw new IllegalArgumentException(action);
        };
    }

    private void removeEnvironment(String name) {
        for (Region region : List.of(SIGNED, DEFAULT)) {
            try (BatchClient owner = client(region)) {
                owner.updateComputeEnvironment(request -> request.computeEnvironment(name).state("DISABLED"));
                owner.deleteComputeEnvironment(request -> request.computeEnvironment(name));
            } catch (BatchException expected) {
                // The environment is in one of the two Regions at most, and in neither when the case made none.
            }
        }
    }

    private void removeQueue(String name) {
        for (Region region : List.of(SIGNED, DEFAULT)) {
            try (BatchClient owner = client(region)) {
                owner.updateJobQueue(request -> request.jobQueue(name).state("DISABLED"));
                owner.deleteJobQueue(request -> request.jobQueue(name));
            } catch (BatchException expected) {
                // The queue is in one of the two Regions at most, and in neither when the case made none.
            }
        }
    }

    private void removePolicy(String arn) {
        for (Region region : List.of(SIGNED, DEFAULT)) {
            try (BatchClient owner = client(region)) {
                owner.deleteSchedulingPolicy(request -> request.arn(arn));
            } catch (BatchException expected) {
                // The policy is in one of the two Regions only.
            }
        }
    }

    private void removeDefinition(String arn) {
        storage.create("batch", "batch-job-definitions.json", new TypeReference<Map<String, BatchJobDefinition>>() {})
                .deleteForAccount(ACCOUNT, arn);
    }

    private BatchClient client(Region region) {
        return BatchClient.builder().endpointOverride(endpoint).region(region)
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test")))
                .httpClientBuilder(UrlConnectionHttpClient.builder()
                        .connectionTimeout(Duration.ofSeconds(2)).socketTimeout(Duration.ofSeconds(5)))
                .overrideConfiguration(value -> value.retryPolicy(RetryPolicy.none())
                        .apiCallTimeout(Duration.ofSeconds(10))).build();
    }
}
