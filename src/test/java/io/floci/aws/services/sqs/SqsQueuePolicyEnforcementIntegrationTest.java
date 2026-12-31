package io.floci.aws.services.sqs;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.Session;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.SqsTestQueue;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import software.amazon.awssdk.services.sqs.model.SqsException;

import java.net.URI;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SqsQueuePolicyEnforcementIntegrationTest {
    private static final String OWNER = "000000000451";
    private static final String OTHER = "000000000452";
    private static final String REGION = "us-east-1";
    private static final String SEND = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sqs:SendMessage","Resource":"*"}]}
            """;
    private static final String READ_ONLY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sqs:GetQueueUrl","Resource":"*"}]}
            """;

    @TestHTTPResource
    URI baseUri;

    @Inject
    SqsService sqsService;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void queueUrlLookupRequiresTheOwnersArnAndHonorsExplicitDeny() {
        SqsTestQueue queue = queue();
        queue.addPermission("url-scoped", OTHER, "GetQueueUrl");
        String ownerOnly = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Action":"sqs:GetQueueUrl","Resource":"%s"}]}
                """.formatted(queue.arn());
        ownerRequest(user(OTHER, ownerOnly), queue).statusCode(200).body(containsString(queue.url()));
        String callerOnly = ownerOnly.replace(OWNER, OTHER);
        ownerRequest(user(OTHER, callerOnly), queue).statusCode(403);
        String denied = """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Action":"sqs:GetQueueUrl","Resource":"*"},
                 {"Effect":"Deny","Action":"sqs:GetQueueUrl","Resource":"%s"}]}
                """.formatted(queue.arn());
        ownerRequest(user(OTHER, denied), queue).statusCode(403);
    }

    @Test
    void anEmptyOwnerUsesTheCallersQueueAndStillEnforcesItsPolicy() {
        SqsTestQueue queue = queue();
        String scoped = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Action":"sqs:GetQueueUrl","Resource":"%s"}]}
                """.formatted(queue.arn());
        String allowed = user(OWNER, scoped);
        String denied = user(OWNER, scoped.replace("\"Allow\"", "\"Deny\""));
        ownerRequest(allowed, queue, "").statusCode(200).body(containsString(queue.url()));
        jsonOwnerRequest(allowed, queueName(queue), "").statusCode(200).body("QueueUrl", is(queue.url()));
        ownerRequest(denied, queue, "").statusCode(403);
        jsonOwnerRequest(denied, queueName(queue), "").statusCode(403)
                .header("Content-Length", notNullValue())
                .header("x-amzn-query-error", "AccessDenied;Sender")
                .body("__type", is("com.amazon.coral.service#AccessDeniedException"))
                .body("Message", containsString("is not authorized to perform: sqs:"))
                .body("message", nullValue());
    }

    @Test
    void aMalformedOwnerNeverFallsBackToAnExistingCallersQueue() {
        SqsTestQueue queue = queue();
        String allowed = user(OWNER, READ_ONLY);
        ownerRequest(allowed, queue, "not-an-account").statusCode(400)
                .body(containsString("AWS.SimpleQueueService.NonExistentQueue"));
        jsonOwnerRequest(allowed, queueName(queue), "not-an-account").statusCode(400)
                .body("__type", is("com.amazonaws.sqs#QueueDoesNotExist"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aQueueNameCannotRedirectTheAuthorizedOwner(boolean json) {
        SqsTestQueue queue = queue();
        queue.setPolicy("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":"*",
                 "Action":"sqs:GetQueueUrl","Resource":"*"}]}
                """);
        String denied = """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Action":"sqs:GetQueueUrl","Resource":"*"},
                 {"Effect":"Deny","Action":"sqs:GetQueueUrl","Resource":"%s"}]}
                """.formatted(queue.arn());
        String caller = user(OTHER, READ_ONLY);
        String name = OWNER + "/" + queueName(queue);
        if (json) {
            jsonOwnerRequest(caller, name, OTHER).statusCode(400)
                    .body("__type", is("com.amazonaws.sqs#QueueDoesNotExist"));
        } else {
            given().port(baseUri.getPort()).header("Authorization", auth(caller, "sqs"))
                    .contentType("application/x-www-form-urlencoded")
                    .formParam("Action", "GetQueueUrl").formParam("Version", "2012-11-05")
                    .formParam("QueueName", name).formParam("QueueOwnerAWSAccountId", OTHER)
                    .post("/").then().statusCode(400)
                    .body(containsString("AWS.SimpleQueueService.NonExistentQueue"));
        }
        ownerRequest(user(OTHER, READ_ONLY), queue).statusCode(200).body(containsString(queue.url()));
        ownerRequest(user(OTHER, denied), queue).statusCode(403);
    }

    @Test
    void aStructuredOwnerDoesNotMeanTheCallersAccount() {
        SqsTestQueue queue = queue();
        String caller = user(OWNER, READ_ONLY);
        for (Object owner : List.of(Map.of(), List.of(), true, 451)) {
            jsonOwnerRequest(caller, queueName(queue), owner).statusCode(400)
                    .body("__type", is("com.amazon.coral.service#SerializationException"));
        }
        jsonOwnerRequest(caller, queueName(queue), 451).statusCode(400)
                .header("x-amzn-query-error", "MalformedInput;Sender")
                .body("Message", is("NUMBER_VALUE cannot be converted to String"));
        jsonOwnerRequest(caller, queueName(queue), Map.of()).statusCode(400)
                .body("Message", is("Start of structure or map found where not expected"));
        jsonOwnerRequest(caller, queueName(queue), "").statusCode(200).body("QueueUrl", is(queue.url()));
        jsonOwnerRequest(caller, queueName(queue), null).statusCode(200).body("QueueUrl", is(queue.url()));
    }

    @Test
    void aNonStringQueueNameUsesTheSameDeserializerAsTheOwner() {
        SqsTestQueue queue = queue();
        String caller = user(OWNER, READ_ONLY);
        for (Object name : List.of(Map.of(), List.of(), true, 451)) {
            jsonOwnerRequest(caller, name, OWNER).statusCode(400)
                    .body("__type", is("com.amazon.coral.service#SerializationException"));
        }
        jsonOwnerRequest(caller, 451, OWNER).statusCode(400)
                .body("Message", is("NUMBER_VALUE cannot be converted to String"));
        jsonOwnerRequest(caller, Map.of(), OWNER).statusCode(400)
                .body("Message", is("Start of structure or map found where not expected"));
        jsonOwnerRequest(caller, queueName(queue), OWNER).statusCode(200).body("QueueUrl", is(queue.url()));
    }

    @Test
    void anotherAccountNeedsTheQueueToGrantIt() {
        SqsTestQueue queue = queue();
        String accessKey = user(OTHER, SEND);

        send(accessKey, queue).statusCode(403);

        queue.addPermission("from-other", OTHER, "SendMessage");
        send(accessKey, queue).statusCode(200);
        assertEquals("hello", queue.receive().getFirst().getBody());
    }

    /** SQS dead-letters a message without asking the target queue's policy, so that must not reach another account. */
    @Test
    void aRedrivePolicySendsNothingToAnotherAccountsQueue() {
        SqsTestQueue queue = queue();
        SqsTestQueue source = SqsTestQueue.create(sqsService, OTHER, REGION, "sqs-redrive-");
        cleanup.register(source::delete);
        String redrivePolicy = "{\"deadLetterTargetArn\":\"" + queue.arn() + "\",\"maxReceiveCount\":\"1\"}";
        try (SqsClient client = AwsTestClients.create(SqsClient.builder(), OTHER, Region.of(REGION), baseUri)) {
            AwsSdkErrors.assertAwsError("InvalidParameterValue", 400, () -> client.setQueueAttributes(
                    request -> request.queueUrl(source.url()).attributes(
                            Map.of(QueueAttributeName.REDRIVE_POLICY, redrivePolicy))));
            // A queue may have such a policy from before it was refused.
            RequestScopes.runAs(OTHER, () -> sqsService.setFormerQueueAttributes(source.url(),
                    Map.of("RedrivePolicy", redrivePolicy), REGION));
            client.sendMessage(request -> request.queueUrl(source.url()).messageBody("unasked"));
            for (int receive = 1; receive <= 2; receive++) {
                client.receiveMessage(request -> request.queueUrl(source.url()).visibilityTimeout(0));
            }
        }

        assertEquals(List.of(), queue.receive());
        assertEquals("unasked", source.receive().getFirst().getBody());
    }

    @Test
    void anotherAccountGetsTheQueueUrlByOwnerOnlyWhenTheQueueGrantsIt() {
        // A producer in another account finds a queue it may send to by name and owner (QueueOwnerAWSAccountId),
        // as an SDK client resolving a cross-account queue does.
        SqsTestQueue queue = queue();
        String name = "sqs-owner-" + UUID.randomUUID();
        String authorization = auth(OTHER, REGION, "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), authorization, name, "p", READ_ONLY);

        ownerRequest(credentials.accessKeyId(), queue).statusCode(403);

        queue.addPermission("url-from-other", OTHER, "GetQueueUrl");
        ownerRequest(credentials.accessKeyId(), queue).statusCode(200).body(containsString(queue.url()));
        try (SqsClient client = SqsClient.builder().endpointOverride(baseUri).region(Region.of(REGION))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(credentials.accessKeyId(), credentials.secretAccessKey())))
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(10)))
                .build()) {
            assertEquals(queue.url(), client.getQueueUrl(request -> request.queueName(queueName(queue))
                    .queueOwnerAWSAccountId(OWNER)).queueUrl());
        }
        // The grant names GetQueueUrl only.
        send(credentials.accessKeyId(), queue).statusCode(403);
    }

    @Test
    void aQueueGrantDoesNotReplaceTheOtherAccountsOwnPolicy() {
        SqsTestQueue queue = queue();
        queue.addPermission("from-other", OTHER, "SendMessage");

        send(user(OTHER, READ_ONLY), queue).statusCode(403);
    }

    @Test
    void aQueuePolicyAloneAllowsAUserOfItsOwnAccount() {
        SqsTestQueue queue = queue();
        String name = "sqs-policy-" + UUID.randomUUID();
        String accessKey = user(OWNER, name, READ_ONLY);

        send(accessKey, queue).statusCode(403);

        queue.setPolicy(policy("Allow", "arn:aws:iam::" + OWNER + ":user/" + name, queue.arn()));
        send(accessKey, queue).statusCode(200);
    }

    /**
     * AWS's evaluation suite records it for SQS: the policy shows a deleted role by its unique ID, and a role made
     * again under the same name isn't granted what the policy granted the one before.
     */
    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:iam::%s:role/%s", "arn:aws:sts::%s:assumed-role/%s/sx"})
    void aRoleMadeAgainUnderItsNameIsNotGrantedWhatThePolicyGrantedTheOneBefore(String principalForm) {
        SqsTestQueue queue = queue();
        String name = EnforcementFixtures.uniqueName("sqs-again-");
        String principal = principalForm.formatted(OWNER, name);
        String session = principal.endsWith("/sx") ? ":sx" : "";
        Session before = roleSession(name);
        String id = roleId(name);
        String policy = policy("Allow", principal, queue.arn());
        queue.setPolicy(policy);
        send(before, queue).statusCode(200);
        assertEquals(policy, shownPolicy(queue));

        EnforcementFixtures.removeRole(baseUri.getPort(), auth(OWNER, "iam"), name);
        assertEquals(id + session, principalOf(shownPolicy(queue)));
        Session again = roleSession(name);

        send(again, queue).statusCode(403);
        assertEquals(id + session, principalOf(shownPolicy(queue)));
        queue.setPolicy(policy);
        send(again, queue).statusCode(200);
    }

    @Test
    void aUserMadeAgainUnderItsNameIsNotGrantedWhatThePolicyGrantedTheOneBefore() {
        SqsTestQueue queue = queue();
        String name = EnforcementFixtures.uniqueName("sqs-again-");
        String before = user(OWNER, name, READ_ONLY);
        queue.setPolicy(policy("Allow", "arn:aws:iam::" + OWNER + ":user/" + name, queue.arn()));
        send(before, queue).statusCode(200);

        EnforcementFixtures.removeUser(baseUri.getPort(), auth(OWNER, "iam"), name);
        String again = user(OWNER, name, READ_ONLY);

        send(again, queue).statusCode(403);
        assertTrue(principalOf(shownPolicy(queue)).startsWith("AIDA"), shownPolicy(queue));
    }

    @Test
    void aQueuePolicyDenyRefusesAUserAllowedTheAction() {
        SqsTestQueue queue = queue();
        String name = "sqs-policy-" + UUID.randomUUID();
        String accessKey = user(OWNER, name, SEND);

        send(accessKey, queue).statusCode(200);

        queue.setPolicy(policy("Deny", "arn:aws:iam::" + OWNER + ":user/" + name, queue.arn()));
        send(accessKey, queue).statusCode(403);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GetQueueUrl", "CreateQueue"})
    void queryNameOperationsHonorScopedAllows(String operation) {
        SqsTestQueue allowed = queue();
        SqsTestQueue denied = queue();
        String accessKey = user(OWNER, identityPolicy("Allow", operation, allowed.arn()));

        nameRequest(accessKey, operation, allowed, denied.url()).statusCode(200);
        nameRequest(accessKey, operation, denied, allowed.url()).statusCode(403);
    }

    @ParameterizedTest
    @ValueSource(strings = {"GetQueueUrl", "CreateQueue"})
    void queryNameOperationsHonorScopedDenies(String operation) {
        SqsTestQueue allowed = queue();
        SqsTestQueue denied = queue();
        String policy = """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Action":"sqs:%s","Resource":"*"},
                 {"Effect":"Deny","Action":"sqs:%s","Resource":"%s"}]}
                """.formatted(operation, operation, denied.arn());
        String accessKey = user(OWNER, policy);

        nameRequest(accessKey, operation, allowed, denied.url()).statusCode(200);
        nameRequest(accessKey, operation, denied, allowed.url()).statusCode(403);
    }

    @Test
    void legacyQueryGetQueueUrlHonorsTheNamedQueuePolicy() {
        SqsTestQueue allowed = queue();
        SqsTestQueue denied = queue();
        String accessKey = user(OWNER, identityPolicy("Allow", "GetQueueUrl", allowed.arn()));
        for (SqsTestQueue queue : new SqsTestQueue[]{allowed, denied}) {
            given().port(baseUri.getPort()).header("Authorization", auth(accessKey, "sqs"))
                    .queryParam("Action", "GetQueueUrl").queryParam("Version", "2012-11-05")
                    .queryParam("QueueName", queueName(queue))
                    .get("/").then().statusCode(queue == allowed ? 200 : 403);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1"})
    void sdkJsonNameOperationsHonorScopedAllowsAndDenies(String region) {
        SqsTestQueue allowed = queue(region);
        SqsTestQueue denied = queue(region);
        String name = "sqs-name-sdk-" + UUID.randomUUID();
        String authorization = auth(OWNER, region, "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), authorization, name);
        String policy = """
                {"Version":"2012-10-17","Statement":[
                 {"Effect":"Allow","Action":["sqs:GetQueueUrl","sqs:CreateQueue"],"Resource":"%s"}]}
                """.formatted(allowed.arn());
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), authorization, name, "p", policy);
        try (SqsClient client = SqsClient.builder().endpointOverride(baseUri).region(Region.of(region))
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(credentials.accessKeyId(), credentials.secretAccessKey())))
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .overrideConfiguration(config -> config.apiCallTimeout(Duration.ofSeconds(10)))
                .build()) {
            assertEquals(allowed.url(), client.getQueueUrl(request -> request.queueName(queueName(allowed))).queueUrl());
            assertEquals(allowed.url(), client.createQueue(request -> request.queueName(queueName(allowed))).queueUrl());
            assertDenied(assertThrows(SqsException.class, () ->
                    client.getQueueUrl(request -> request.queueName(queueName(denied)))));
            assertDenied(assertThrows(SqsException.class, () ->
                    client.createQueue(request -> request.queueName(queueName(denied)))));

            EnforcementFixtures.putUserPolicy(baseUri.getPort(), authorization, name, "p", """
                    {"Version":"2012-10-17","Statement":[
                     {"Effect":"Allow","Action":"sqs:*","Resource":"*"},
                     {"Effect":"Deny","Action":["sqs:GetQueueUrl","sqs:CreateQueue"],"Resource":"%s"}]}
                    """.formatted(denied.arn()));
            assertEquals(allowed.url(), client.getQueueUrl(request -> request.queueName(queueName(allowed))).queueUrl());
            assertDenied(assertThrows(SqsException.class, () ->
                    client.getQueueUrl(request -> request.queueName(queueName(denied)))));
            assertDenied(assertThrows(SqsException.class, () ->
                    client.createQueue(request -> request.queueName(queueName(denied)))));
        }
    }

    private static void assertDenied(SqsException error) {
        assertEquals(403, error.statusCode());
        // The SDK takes the Query code of the x-amzn-query-error header, as with AWS.
        assertEquals("AccessDenied", error.awsErrorDetails().errorCode());
    }

    private static String identityPolicy(String effect, String operation, String arn) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"%s","Action":"sqs:%s","Resource":"%s"}]}
                """.formatted(effect, operation, arn);
    }

    private static String queueName(SqsTestQueue queue) {
        return queue.url().substring(queue.url().lastIndexOf('/') + 1);
    }

    private ValidatableResponse nameRequest(String accessKey, String operation, SqsTestQueue queue, String decoyUrl) {
        return given().port(baseUri.getPort()).header("Authorization", auth(accessKey, "sqs"))
                .contentType("application/x-www-form-urlencoded")
                .queryParam("QueueName", "url-query-decoy")
                .formParam("Action", operation).formParam("Version", "2012-11-05")
                .formParam("QueueName", queueName(queue)).formParam("QueueUrl", decoyUrl)
                .post("/").then();
    }

    private ValidatableResponse ownerRequest(String accessKey, SqsTestQueue queue) {
        return ownerRequest(accessKey, queue, OWNER);
    }

    private ValidatableResponse ownerRequest(String accessKey, SqsTestQueue queue, String owner) {
        return given().port(baseUri.getPort()).header("Authorization", auth(accessKey, "sqs"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "GetQueueUrl").formParam("Version", "2012-11-05")
                .formParam("QueueName", queueName(queue)).formParam("QueueOwnerAWSAccountId", owner)
                .post("/").then();
    }

    private ValidatableResponse jsonOwnerRequest(String accessKey, Object name, Object owner) {
        Map<String, Object> request = new HashMap<>();
        request.put("QueueName", name);
        request.put("QueueOwnerAWSAccountId", owner);
        return given().port(baseUri.getPort()).header("Authorization", auth(accessKey, "sqs"))
                .header("X-Amz-Target", "AmazonSQS.GetQueueUrl").contentType("application/x-amz-json-1.0")
                .body(request)
                .post("/").then();
    }

    private static String policy(String effect, String principal, String queueArn) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"%s","Principal":{"AWS":"%s"},
                 "Action":"sqs:SendMessage","Resource":"%s"}]}
                """.formatted(effect, principal, queueArn);
    }

    private SqsTestQueue queue() {
        return queue(REGION);
    }

    private SqsTestQueue queue(String region) {
        SqsTestQueue queue = SqsTestQueue.create(sqsService, OWNER, region, "sqs-policy-");
        cleanup.register(queue::delete);
        return queue;
    }

    private String user(String account, String policy) {
        return user(account, "sqs-policy-" + UUID.randomUUID(), policy);
    }

    private String user(String account, String name, String policy) {
        String authorization = auth(account, "iam");
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), authorization, name);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), authorization, name, "p", policy);
        return credentials.accessKeyId();
    }

    /** A session named {@code sx} of a new role {@code name}, whose own policy doesn't allow a send. */
    private Session roleSession(String name) {
        String roleArn = EnforcementFixtures.createRole(cleanup, baseUri.getPort(), OWNER, "/", name, READ_ONLY);
        return EnforcementFixtures.assumeRole(baseUri.getPort(), OWNER, roleArn);
    }

    private String roleId(String name) {
        return EnforcementFixtures.query(baseUri.getPort(), auth(OWNER, "iam"), "GetRole", "RoleName", name)
                .statusCode(200).extract().xmlPath().getString("GetRoleResponse.GetRoleResult.Role.RoleId");
    }

    private String shownPolicy(SqsTestQueue queue) {
        return RequestScopes.callAs(OWNER, () -> sqsService
                .getQueueAttributes(queue.url(), List.of("Policy"), REGION).get("Policy"));
    }

    private static String principalOf(String policy) {
        return JsonPath.from(policy).getString("Statement[0].Principal.AWS");
    }

    private ValidatableResponse send(String accessKey, SqsTestQueue queue) {
        return send(given(), accessKey, queue);
    }

    private ValidatableResponse send(Session session, SqsTestQueue queue) {
        return send(given().header("X-Amz-Security-Token", session.sessionToken()), session.accessKeyId(), queue);
    }

    private ValidatableResponse send(RequestSpecification request, String accessKey, SqsTestQueue queue) {
        return request.port(baseUri.getPort()).header("Authorization", auth(accessKey, "sqs"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SendMessage").formParam("Version", "2012-11-05")
                .formParam("QueueUrl", queue.url()).formParam("MessageBody", "hello")
                .post("/").then();
    }
}
