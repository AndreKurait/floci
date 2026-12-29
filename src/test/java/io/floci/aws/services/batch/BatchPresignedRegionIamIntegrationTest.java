package io.floci.aws.services.batch;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.batch.BatchClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A presigned request has no {@code Authorization} header. The Region of its credential scope is the one its IAM
 * check names, so it is the one the request acts in: what it makes is there, and not in the default Region.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class BatchPresignedRegionIamIntegrationTest {
    private static final Region SIGNED = Region.US_WEST_2;
    private static final Region DEFAULT = Region.US_EAST_1;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final BatchClient signedRegion = account.client(BatchClient.builder(), SIGNED);
    private final BatchClient defaultRegion = account.client(BatchClient.builder(), DEFAULT);

    @TestHTTPResource
    URI endpoint;

    @ParameterizedTest
    @ValueSource(strings = {"CreateComputeEnvironment", "CreateJobQueue", "CreateSchedulingPolicy",
            "RegisterJobDefinition", "SubmitJob"})
    void aPresignedCreateActsInTheRegionItWasSignedFor(String action) throws Exception {
        String name = "presigned-" + UUID.randomUUID().toString().substring(0, 8);
        String arns = "arn:aws:batch:" + SIGNED.id() + ":" + account.id() + ":";
        AwsRequestSigner user = account.userSigner("batch", allow("\"batch:" + action + "\"", arns + "*"));
        if (action.equals("CreateJobQueue") || action.equals("SubmitJob")) {
            signedRegion.createComputeEnvironment(request -> request.computeEnvironmentName(name).type("UNMANAGED"));
        }
        if (action.equals("SubmitJob")) {
            signedRegion.createJobQueue(request -> request.jobQueueName(name).priority(1)
                    .computeEnvironmentOrder(order -> order.order(1).computeEnvironment(name)));
            signedRegion.registerJobDefinition(request -> request.jobDefinitionName(name)
                    .type("container").containerProperties(container -> container.image("example/job")));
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
        URI signed = user.inRegion(SIGNED.id()).presignedUri("POST",
                endpoint.resolve("/v1/" + action.toLowerCase(Locale.ROOT)), Map.of(), bytes);
        Response response = given().urlEncodingEnabled(false).contentType("application/json").body(bytes).post(signed);
        assertEquals(200, response.statusCode(), response.asString());
        JsonNode made = MAPPER.readTree(response.asString());
        String arn = made.path(switch (action) {
            case "CreateComputeEnvironment" -> "computeEnvironmentArn";
            case "CreateJobQueue" -> "jobQueueArn";
            case "CreateSchedulingPolicy" -> "arn";
            case "RegisterJobDefinition" -> "jobDefinitionArn";
            default -> "jobArn";
        }).asString();
        String job = made.path("jobId").asString();

        assertTrue(arn.startsWith(arns), arn);
        assertTrue(present(signedRegion, action, name, arn, job), "in the Region the request was signed for");
        assertFalse(present(defaultRegion, action, name, arn, job), "in the default Region");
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
}
