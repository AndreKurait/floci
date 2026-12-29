package io.floci.aws.services.batch;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.SchedulingPolicyDetail;
import software.amazon.awssdk.services.batch.model.SchedulingPolicyListingDetail;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class BatchSchedulingPolicyIamIntegrationTest {
    private static final Region REGION = Region.US_WEST_2;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String ALL = IamTestPolicies.allow("\"batch:*\"", "*");

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final BatchClient root = account.client(BatchClient.builder(), REGION);
    /** Exists where a test calls {@link #create}. */
    private final String held = arn("held");
    @TestHTTPResource
    URI endpoint;

    @ParameterizedTest
    @ValueSource(strings = {"CreateSchedulingPolicy", "DescribeSchedulingPolicies", "ListSchedulingPolicies",
            "UpdateSchedulingPolicy", "DeleteSchedulingPolicy", "TagResource", "UntagResource", "ListTagsForResource"})
    void eachActualActionHonorsExplicitDenyWithoutChangingCompleteState(String action) {
        create("held");
        BatchClient caller = client(account.user(IamTestPolicies.both(ALL,
                IamTestPolicies.deny(IamTestPolicies.allow("\"batch:" + action + "\"", "*")))));
        SchedulingPolicyDetail before = detail(root, held);
        assertDenied(() -> invoke(caller, action));
        assertEquals(before, detail(root, held));
        assertEquals(List.of(held), arns());
    }

    @Test
    void taggedCreateNeedsExactMintedArnAndBothActionsWithActualUncachedBodyConditions() {
        String conditions = "{\"StringEquals\":{\"aws:RequestTag/team\":\"blue\"},"
                + "\"ForAllValues:StringEquals\":{\"aws:TagKeys\":[\"team\"]}}";
        String create = IamTestPolicies.on(held,
                IamTestPolicies.allowIf(conditions, "\"batch:CreateSchedulingPolicy\""));
        AccessKey user = account.user(create);
        BatchClient caller = client(user);
        assertDenied(() -> create(caller, "blue"));
        account.setPolicy(user, IamTestPolicies.both(create,
                IamTestPolicies.allow("\"batch:TagResource\"", arn("other"))));
        assertDenied(() -> create(caller, "blue"));
        account.setPolicy(user, IamTestPolicies.both(create, IamTestPolicies.on(held,
                IamTestPolicies.allowIf(conditions, "\"batch:TagResource\""))));
        assertDenied(() -> create(caller, "red"));
        assertEquals(List.of(), arns());
        assertEquals(held, create(caller, "blue"));
        assertEquals(Map.of("team", "blue"), detail(root, held).tags());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void presignedCreateKeepsCallerWithAbsentOrBlankAuthorization(boolean blank) throws Exception {
        String create = IamTestPolicies.allow("\"batch:CreateSchedulingPolicy\"", held);
        AccessKey user = account.user(create);
        byte[] body = "{\"name\":\"held\",\"tags\":{\"team\":\"blue\"}}".getBytes(StandardCharsets.UTF_8);
        URI signed = signer(user).presignedUri("POST", endpoint.resolve("/v1/createschedulingpolicy"), Map.of(), body);
        HttpRequest.Builder request = HttpRequest.newBuilder(signed).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body));
        if (blank) {
            request.header("Authorization", " ");
        }
        assertEquals(403, send(request).statusCode());
        assertEquals(List.of(), arns());
        account.setPolicy(user, IamTestPolicies.both(create, IamTestPolicies.allow("\"batch:TagResource\"", held)));
        HttpResponse<String> allowed = send(request);
        assertEquals(200, allowed.statusCode(), allowed.body());
        assertEquals(held, MAPPER.readTree(allowed.body()).path("arn").asString());
        assertEquals(Map.of("team", "blue"), detail(root, held).tags());
    }

    @ParameterizedTest
    @ValueSource(strings = {"UpdateSchedulingPolicy", "DeleteSchedulingPolicy", "TagResource", "UntagResource",
            "ListTagsForResource"})
    void namedActionsUseFreshStoredTagsAndPreserveFullDeniedSnapshots(String action) {
        create("held");
        BatchClient caller = client(account.user(IamTestPolicies.on(held, IamTestPolicies.allowIf(
                IamTestPolicies.equal("aws:ResourceTag/team", "blue"), "\"batch:" + action + "\""))));
        root.tagResource(request -> request.resourceArn(held).tags(Map.of("team", "red")));
        SchedulingPolicyDetail red = detail(root, held);
        assertDenied(() -> invoke(caller, action));
        assertEquals(red, detail(root, held));
        root.untagResource(request -> request.resourceArn(held).tagKeys("team"));
        SchedulingPolicyDetail absent = detail(root, held);
        assertDenied(() -> invoke(caller, action));
        assertEquals(absent, detail(root, held));
        root.tagResource(request -> request.resourceArn(held).tags(Map.of("team", "blue")));
        invoke(caller, action);
        assertEquals("DeleteSchedulingPolicy".equals(action) ? List.of() : List.of(held), arns());
    }

    @Test
    void actualEncodedTagRouteAuthorizesItsDecodedArnAndMatchedMethodDespiteMisleadingTarget() throws Exception {
        create("held");
        create("other");
        AccessKey user = account.user(IamTestPolicies.allow("\"batch:ListTagsForResource\"", held));
        SchedulingPolicyDetail before = detail(root, held);
        HttpResponse<String> read = tags(user, "GET", held, "",
                Map.of("x-amz-target", "Batch.TagResource", "x-amz-action", "TagResource"));
        assertEquals(200, read.statusCode(), read.body());
        assertEquals("blue", MAPPER.readTree(read.body()).path("tags").path("team").asString());
        assertEquals(403, tags(user, "POST", held, "{\"tags\":{\"team\":\"red\"}}",
                Map.of("x-amz-target", "Batch.ListTagsForResource", "x-amz-action", "ListTagsForResource"))
                .statusCode());
        assertEquals(before, detail(root, held));
        assertEquals(403, tags(user, "GET", arn("other"), "", Map.of()).statusCode());
        account.setPolicy(user, IamTestPolicies.allow("\"batch:TagResource\"", held));
        assertEquals(204, tags(user, "POST", held, "{\"tags\":{\"team\":\"green\"}}", Map.of()).statusCode());
        assertEquals(Map.of("team", "green"), detail(root, held).tags());
    }

    @Test
    void strictRawTagFailuresLeaveCompletePolicy() throws Exception {
        create("held");
        AccessKey user = account.user(ALL);
        SchedulingPolicyDetail before = detail(root, held);
        for (String body : List.of("", "[]", "{\"tags\":{\"x\":1}}", "{\"tags\":{\"x\":null}}",
                "{\"tags\":{\"x\":\"first\",\"x\":\"second\"}}", "{\"tags\":{}} {}", "{\"tags\":{}}")) {
            HttpResponse<String> response = tags(user, "POST", held, body, Map.of());
            assertEquals(400, response.statusCode(), response.body());
            assertEquals(before, detail(root, held));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"permissions boundary", "session policy", "transport"})
    void whatLimitsTheCallersPermissionsRefusesTheUpdateAndKeepsTheFullPolicy(String limit) {
        create("held");
        String describes = IamTestPolicies.allow("\"batch:DescribeSchedulingPolicies\"", "*");
        BatchClient caller = switch (limit) {
            case "permissions boundary" -> {
                AccessKey user = account.user(ALL);
                IamClient iam = account.client(IamClient.builder());
                String boundary = iam.createPolicy(request -> request.policyName("boundary").policyDocument(describes))
                        .policy().arn();
                iam.putUserPermissionsBoundary(request -> request.userName(user.userName())
                        .permissionsBoundary(boundary));
                yield client(user);
            }
            case "session policy" -> {
                String role = account.role(IamTestPolicies.trust(account.id(), "\"sts:AssumeRole\""), ALL).arn();
                Credentials session = account.client(StsClient.builder()).assumeRole(request -> request.roleArn(role)
                        .roleSessionName("batch-session").policy(describes)).credentials();
                yield account.client(BatchClient.builder(), REGION, AwsSessionCredentials.create(
                        session.accessKeyId(), session.secretAccessKey(), session.sessionToken()));
            }
            default -> client(account.user(IamTestPolicies.both(ALL, IamTestPolicies.deny(IamTestPolicies.allowIf(
                    "{\"Bool\":{\"aws:SecureTransport\":\"false\"}}", "\"batch:UpdateSchedulingPolicy\"")))));
        };
        SchedulingPolicyDetail before = detail(root, held);
        assertEquals(before, detail(caller, held));
        assertDenied(() -> invoke(caller, "UpdateSchedulingPolicy"));
        assertEquals(before, detail(root, held));
    }

    private HttpResponse<String> tags(AccessKey user, String method, String arn, String text,
                                      Map<String, String> extra) throws Exception {
        URI uri = endpoint.resolve("/v1/tags/" + URLEncoder.encode(arn, StandardCharsets.UTF_8));
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        HttpRequest.Builder request = HttpRequest.newBuilder(uri).header("Content-Type", "application/json")
                .method(method, HttpRequest.BodyPublishers.ofByteArray(body));
        extra.forEach(request::header);
        signer(user).headersFor(method, uri, extra, body).forEach((key, value) -> {
            if (!key.equalsIgnoreCase("host")) {
                request.header(key, value);
            }
        });
        return send(request);
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    private static AwsRequestSigner signer(AccessKey user) {
        return AwsRequestSigner.signedAs(user.accessKeyId(), user.secretAccessKey(), "batch").inRegion(REGION.id());
    }

    private BatchClient client(AccessKey user) {
        return account.client(BatchClient.builder(), REGION,
                AwsBasicCredentials.create(user.accessKeyId(), user.secretAccessKey()));
    }

    private void create(String name) {
        root.createSchedulingPolicy(request -> request.name(name).tags(Map.of("team", "blue"))
                .fairsharePolicy(policy -> policy.shareDecaySeconds(30).computeReservation(20)));
    }

    private static String create(BatchClient caller, String team) {
        return caller.createSchedulingPolicy(request -> request.name("held").tags(Map.of("team", team))).arn();
    }

    private static SchedulingPolicyDetail detail(BatchClient client, String arn) {
        return client.describeSchedulingPolicies(request -> request.arns(arn)).schedulingPolicies().getFirst();
    }

    /** The account's scheduling policies. */
    private List<String> arns() {
        return root.listSchedulingPolicies(request -> { }).schedulingPolicies().stream()
                .map(SchedulingPolicyListingDetail::arn).toList();
    }

    private void invoke(BatchClient client, String action) {
        switch (action) {
            case "CreateSchedulingPolicy" -> client.createSchedulingPolicy(request -> request.name("candidate"));
            case "DescribeSchedulingPolicies" -> client.describeSchedulingPolicies(request -> request.arns(held));
            case "ListSchedulingPolicies" -> client.listSchedulingPolicies(request -> { });
            case "UpdateSchedulingPolicy" -> client.updateSchedulingPolicy(request -> request.arn(held)
                    .fairsharePolicy(policy -> policy.shareDecaySeconds(90)));
            case "DeleteSchedulingPolicy" -> client.deleteSchedulingPolicy(request -> request.arn(held));
            case "TagResource" -> client.tagResource(request -> request.resourceArn(held)
                    .tags(Map.of("team", "changed")));
            case "UntagResource" -> client.untagResource(request -> request.resourceArn(held).tagKeys("team"));
            case "ListTagsForResource" -> client.listTagsForResource(request -> request.resourceArn(held));
            default -> throw new IllegalArgumentException(action);
        }
    }

    private static void assertDenied(Executable operation) {
        AwsSdkErrors.assertAwsError("AccessDeniedException", 403, operation);
    }

    private String arn(String name) {
        return "arn:aws:batch:us-west-2:" + account.id() + ":scheduling-policy/" + name;
    }
}
