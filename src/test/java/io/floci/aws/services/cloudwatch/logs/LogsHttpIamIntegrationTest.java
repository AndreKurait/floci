package io.floci.aws.services.cloudwatch.logs;

import com.google.rpc.Status;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.OutputLogEvent;
import software.amazon.awssdk.services.kms.KmsClient;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The HTTP ingestion endpoints of CloudWatch Logs under enforcement. A request is authorized as
 * {@code logs:PutLogEvents} on the log stream it names, wherever it names it. An API key, a service-specific credential
 * for {@code logs.amazonaws.com}, acts as its IAM user, who needs {@code logs:CallWithBearerToken} besides, and only on
 * a log group that takes bearer tokens. A credential that is missing or not good answers 401.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class LogsHttpIamIntegrationTest {

    private static final String JSON = "application/json";
    private static final String OTLP = "/v1/logs";
    private static final String STREAMS = "arn:aws:logs:us-east-1:000000000000:log-group:";
    private static final String USE_KEYS = statement("Allow", "logs:CallWithBearerToken", "*");
    private static final String CREDENTIAL = "CreateServiceSpecificCredentialResponse"
            + ".CreateServiceSpecificCredentialResult.ServiceSpecificCredential.";

    @TestHTTPResource("/")
    URI endpoint;

    private CloudWatchLogsClient logs;
    private String group;

    @BeforeEach
    void createLogStreams() {
        logs = AwsTestClients.create(CloudWatchLogsClient.builder(), "test", Region.US_EAST_1, endpoint);
        group = "/http-iam/" + UUID.randomUUID();
        createGroup(logs, group);
    }

    @AfterEach
    void deleteLogGroups() {
        logs.describeLogGroups(request -> request.logGroupNamePrefix(group)).logGroups()
                .forEach(each -> logs.deleteLogGroup(request -> request.logGroupName(each.logGroupName())));
        logs.close();
    }

    @ParameterizedTest
    @ValueSource(strings = {"/services/collector/event", "/ingest/bulk", "/ingest/json", OTLP})
    void aSignedRequestNeedsPutLogEventsOnTheLogStreamItsHeadersName(String path) throws Exception {
        try (SignedIamUsers.User user = user(putEvents("one"))) {
            signed(user, path, headers(group, "one")).then().statusCode(200);
            signed(user, path, headers(group, "two")).then().statusCode(403)
                    .body("message", containsString("not authorized to perform: logs:PutLogEvents on resource: "
                            + STREAMS + group + ":log-stream:two"));
            assertEquals(1, stored("one"));
            assertEquals(0, stored("two"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/services/collector/event", "/ingest/bulk", "/ingest/json"})
    void aSignedRequestNeedsPutLogEventsOnTheLogStreamItsQueryNames(String path) throws Exception {
        String query = "?logGroup=" + group.replace("/", "%2F") + "&logStream=";
        try (SignedIamUsers.User user = user(putEvents("one"))) {
            signed(user, path + query + "one", Map.of()).then().statusCode(200);
            signed(user, path + query + "two", Map.of()).then().statusCode(403)
                    .body("message", containsString(STREAMS + group + ":log-stream:two"));
            // Whichever of two names is allowed, a request that gives both stores nothing.
            for (String[] names : List.of(new String[] {"one", "two"}, new String[] {"two", "one"})) {
                assertEquals(false, signed(user, path + query + names[0],
                        Map.of("x-aws-log-stream", names[1])).statusCode() == 200);
                assertEquals(false, signed(user, path + query + names[0] + "&logStream=" + names[1],
                        Map.of()).statusCode() == 200);
            }
            assertEquals(1, stored("one"));
            assertEquals(0, stored("two"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"/services/collector/event", "/ingest/bulk", "/ingest/json", OTLP})
    void anApiKeyActsAsItsUserOnALogGroupThatTakesBearerTokens(String path) throws Exception {
        try (SignedIamUsers.User user = user(putEvents("one"), USE_KEYS);
             Key key = key(user, "logs.amazonaws.com")) {
            bearer(key.secret(), path, group, "one").then().statusCode(403)
                    .body("message", containsString("Bearer token authentication is not enabled"));
            takeBearerTokens(logs, group);

            bearer(key.secret(), path, group, "one").then().statusCode(200);
            bearer(key.secret(), path, group, "two").then().statusCode(403)
                    .body("message", containsString("logs:PutLogEvents"));
            assertEquals(1, stored("one"));
            assertEquals(0, stored("two"));
        }
    }

    @Test
    void anApiKeyNeedsTheActionControllingTheUseOfKeys() throws Exception {
        takeBearerTokens(logs, group);
        for (String[] statements : List.of(new String[] {putEvents("one")}, new String[] {putEvents("one"), USE_KEYS,
                statement("Deny", "logs:CallWithBearerToken", "*")})) {
            try (SignedIamUsers.User user = user(statements); Key key = key(user, "logs.amazonaws.com")) {
                bearer(key.secret(), "/ingest/json", group, "one")
                        .then().statusCode(403).body("message", containsString("logs:CallWithBearerToken"));
                // The user's own signature needs none of it.
                signed(user, "/ingest/json", headers(group, "one")).then().statusCode(200);
            }
        }
        assertEquals(2, stored("one"));
    }

    @Test
    void aKeyThatIsInactiveOrOfAnotherServiceIsRefused() throws Exception {
        takeBearerTokens(logs, group);
        try (SignedIamUsers.User user = user(putEvents("one"), USE_KEYS);
             Key key = key(user, "logs.amazonaws.com");
             Key bedrock = key(user, "bedrock.amazonaws.com")) {
            for (String refused : List.of(bedrock.secret(), key.credentialId(), "ACWLnone")) {
                bearer(refused, "/ingest/json", group, "one").then().statusCode(401);
            }
            SignedIamUsers.iam(endpoint, "UpdateServiceSpecificCredential", Map.of("UserName", user.name(),
                    "ServiceSpecificCredentialId", key.credentialId(), "Status", "Inactive")).then().statusCode(200);
            bearer(key.secret(), "/ingest/json", group, "one").then().statusCode(401)
                    .body("__type", equalTo("UnrecognizedClientException"));
            // A key opens the ingestion endpoints alone.
            given().header("Authorization", "Bearer " + key.secret()).contentType("application/x-amz-json-1.1")
                    .header("X-Amz-Target", "Logs_20140328.DescribeLogGroups")
                    .body("{}".getBytes(StandardCharsets.UTF_8))
                    .post(endpoint).then().statusCode(400).body("__type", equalTo("IncompleteSignatureException"));
        }
        assertEquals(0, stored("one"));
    }

    /** What a caller may do with another service opens nothing here, whichever service the request is signed for. */
    @ParameterizedTest
    @ValueSource(strings = {"s3", "monitoring", "execute-api", "xray"})
    void aRequestSignedForAnotherServiceStoresNothing(String service) throws Exception {
        try (SignedIamUsers.User user = user(statement("Allow", "s3:*", "*"), statement("Allow", "cloudwatch:*", "*"),
                statement("Allow", "execute-api:*", "*"), statement("Allow", "xray:*", "*"), USE_KEYS)) {
            for (String path : List.of("/services/collector/event", "/ingest/bulk", "/ingest/json", OTLP,
                    "/ingest/json?uploads", "/ingest/json?uploadId=1")) {
                Response refused = SignedRestRequests.send(endpoint, user.signer(service), "POST", path,
                        new String(body(path), StandardCharsets.UTF_8), JSON, headers(group, "one"));
                assertTrue(refused.statusCode() >= 400, path + " answers " + refused.statusCode());
            }
        }
        assertEquals(0, stored("one"));
    }

    @Test
    void aRequestWithoutAGoodCredentialAnswers401() throws Exception {
        takeBearerTokens(logs, group);
        for (String path : List.of("/services/collector/event", "/ingest/bulk", "/ingest/json", OTLP)) {
            named(given(), group, "one").contentType(JSON).body(body(path)).post(endpoint.resolve(path))
                    .then().statusCode(401);
        }
        AwsRequestSigner forged = AwsRequestSigner.signedAs("test", "not-the-secret", "logs");
        SignedRestRequests.send(endpoint, forged, "POST", "/ingest/json", "{}", JSON, headers(group, "one"))
                .then().statusCode(401);
        SignedRestRequests.send(endpoint, forged, "POST", OTLP, "{}", JSON, headers(group, "one"))
                .then().statusCode(401).body("code", equalTo(16));
        byte[] refused = named(given(), group, "one").contentType("application/x-protobuf").body(new byte[0])
                .post(endpoint.resolve(OTLP)).then().statusCode(401).contentType("application/x-protobuf")
                .extract().asByteArray();
        assertEquals(16, Status.parseFrom(refused).getCode());
        assertEquals(0, stored("one"));
    }

    @Test
    void anApiKeyIsServedInTheRegionItsEndpointNames() throws Exception {
        try (CloudWatchLogsClient ireland = AwsTestClients.create(CloudWatchLogsClient.builder(), "test",
                Region.EU_WEST_1, endpoint);
             SignedIamUsers.User user = user(statement("Allow", "logs:PutLogEvents",
                     STREAMS.replace("us-east-1", "eu-west-1") + group + ":*"), USE_KEYS);
             Key key = key(user, "logs.amazonaws.com")) {
            createGroup(ireland, group);
            takeBearerTokens(ireland, group);
            takeBearerTokens(logs, group);

            named(given(), group, "one").header("Host", "logs.eu-west-1.amazonaws.com").contentType(JSON)
                    .header("Authorization", "Bearer " + key.secret()).body(body("/ingest/json"))
                    .post(endpoint.resolve("/ingest/json")).then().statusCode(200);
            bearer(key.secret(), "/ingest/json", group, "one").then().statusCode(403);

            assertEquals(1, events(ireland, "one").size());
            assertEquals(0, stored("one"));
            ireland.deleteLogGroup(request -> request.logGroupName(group));
        }
    }

    /** The key of an encrypted log group is used as the caller, whether it signs or sends an API key. */
    @Test
    void anEncryptedLogGroupNeedsItsKeyForTheCaller() throws Exception {
        String encrypted = group + "-encrypted";
        String keyArn;
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "test", Region.US_EAST_1, endpoint)) {
            keyArn = kms.createKey(request -> request.policy(KEY_POLICY)).keyMetadata().arn();
        }
        logs.createLogGroup(request -> request.logGroupName(encrypted).kmsKeyId(keyArn));
        logs.createLogStream(request -> request.logGroupName(encrypted).logStreamName("one"));
        takeBearerTokens(logs, encrypted);
        String put = statement("Allow", "logs:PutLogEvents", STREAMS + encrypted + ":*");

        try (SignedIamUsers.User user = user(put, USE_KEYS); Key key = key(user, "logs.amazonaws.com")) {
            signed(user, "/ingest/json", headers(encrypted, "one")).then().statusCode(403)
                    .body("message", containsString("kms:"));
            bearer(key.secret(), "/ingest/json", encrypted, "one").then().statusCode(403)
                    .body("message", containsString("kms:"));
        }
        try (SignedIamUsers.User user = user(put, USE_KEYS, statement("Allow", "kms:GenerateDataKey", keyArn));
             Key key = key(user, "logs.amazonaws.com")) {
            signed(user, "/ingest/json", headers(encrypted, "one")).then().statusCode(200);
            bearer(key.secret(), "/ingest/json", encrypted, "one").then().statusCode(200);
        }
        assertEquals(2, logs.getLogEvents(request -> request.logGroupName(encrypted).logStreamName("one")
                .startFromHead(true)).events().size());
    }

    /** What the CloudWatch Logs guide's key policy allows the account and CloudWatch Logs. */
    private static final String KEY_POLICY = policy(
            "{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::000000000000:root\"},\"Action\":\"kms:*\","
                    + "\"Resource\":\"*\"}",
            "{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"logs.us-east-1.amazonaws.com\"},"
                    + "\"Action\":[\"kms:Encrypt\",\"kms:Decrypt\",\"kms:ReEncrypt*\",\"kms:GenerateDataKey*\","
                    + "\"kms:Describe*\"],\"Resource\":\"*\"}");

    private static void createGroup(CloudWatchLogsClient client, String name) {
        client.createLogGroup(request -> request.logGroupName(name));
        client.createLogStream(request -> request.logGroupName(name).logStreamName("one"));
        client.createLogStream(request -> request.logGroupName(name).logStreamName("two"));
    }

    private static void takeBearerTokens(CloudWatchLogsClient client, String name) {
        client.putBearerTokenAuthentication(request -> request.logGroupIdentifier(name)
                .bearerTokenAuthenticationEnabled(true));
    }

    private String putEvents(String stream) {
        return statement("Allow", "logs:PutLogEvents", STREAMS + group + ":log-stream:" + stream);
    }

    private SignedIamUsers.User user(String... statements) throws Exception {
        return SignedIamUsers.createUser(endpoint, "logs-http-", "p", policy(statements));
    }

    private static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    /** An API key of {@code user}, which has to go before its user. */
    private record Key(SignedIamUsers.User user, String credentialId, String secret) implements AutoCloseable {

        @Override
        public void close() throws Exception {
            SignedIamUsers.iam(user.endpoint(), "DeleteServiceSpecificCredential", Map.of("UserName", user.name(),
                    "ServiceSpecificCredentialId", credentialId)).then().statusCode(200);
        }
    }

    private Key key(SignedIamUsers.User user, String service) throws Exception {
        XmlPath created = SignedIamUsers.iam(endpoint, "CreateServiceSpecificCredential",
                Map.of("UserName", user.name(), "ServiceName", service)).then().statusCode(200).extract().xmlPath();
        return new Key(user, created.getString(CREDENTIAL + "ServiceSpecificCredentialId"),
                created.getString(CREDENTIAL + "ServiceCredentialSecret"));
    }

    private Response signed(SignedIamUsers.User user, String path, Map<String, String> headers) throws Exception {
        return SignedRestRequests.send(endpoint, user.signer("logs"), "POST", path,
                new String(body(path), StandardCharsets.UTF_8), JSON, headers);
    }

    private Response bearer(String token, String path, String logGroup, String stream) {
        return named(given().header("Authorization", "Bearer " + token), logGroup, stream).contentType(JSON)
                .body(body(path)).post(endpoint.resolve(path));
    }

    private static RequestSpecification named(RequestSpecification request, String logGroup, String stream) {
        return request.headers(headers(logGroup, stream));
    }

    private static Map<String, String> headers(String logGroup, String stream) {
        return Map.of("x-aws-log-group", logGroup, "x-aws-log-stream", stream);
    }

    /** One event in the format of {@code path}. */
    private static byte[] body(String path) {
        String body = path.equals(OTLP) ? "{\"resourceLogs\":[{\"scopeLogs\":[{\"logRecords\":[{\"severityText\":"
                + "\"INFO\"}]}]}]}" : "{\"event\":\"a\"}";
        return body.getBytes(StandardCharsets.UTF_8);
    }

    private int stored(String stream) {
        return events(logs, stream).size();
    }

    private List<OutputLogEvent> events(CloudWatchLogsClient client, String stream) {
        return client.getLogEvents(request -> request.logGroupName(group).logStreamName(stream).startFromHead(true))
                .events();
    }
}
