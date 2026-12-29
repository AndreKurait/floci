package io.floci.aws.services.opensearch;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.vertx.core.Future;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.SocketAddress;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * With IAM enforcement on, a domain's own host answers the callers its access policy and their own policies let in, as
 * the OpenSearch Service developer guide gives the outcomes under "When policies collide", and refuses the others
 * before its node sees them. The node is a stand-in that repeats the request it got.
 */
// The node listens on an ephemeral port, which it holds while it is dialled.
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class OpenSearchDomainAccessIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111122223333";
    private static final String REGION = "us-east-1";
    private static final String ANONYMOUS_GET = "{\"Message\":\"User: anonymous is not authorized to perform:"
            + " es:ESHttpGet because no resource-based policy allows the es:ESHttpGet action\"}";
    private static final String READS_EVERYTHING = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"es:ESHttpGet","Resource":"*"}]}""";
    private static final String EVERYTHING = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"es:ESHttp*","Resource":"*"}]}""";
    private static final Signer NOBODY = (method, uri, body) -> Map.of();

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    OpenSearchService service;

    private final AtomicReference<String> nodeSaw = new AtomicReference<>();
    private final String name = "access-" + UUID.randomUUID().toString().substring(0, 8);
    private final String arn = "arn:aws:es:" + REGION + ":" + ACCOUNT + ":domain/" + name;
    private HttpServer node;
    private Vertx vertx;
    private HttpClient client;
    private String host;

    /** Gives a request the headers that sign it. */
    private interface Signer {
        Map<String, String> headers(String method, URI uri, byte[] body) throws Exception;
    }

    private record Answered(int status, String body) {
    }

    @BeforeEach
    void setUp() throws Exception {
        node = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        node.createContext("/", exchange -> {
            nodeSaw.set(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            exchange.getRequestBody().readAllBytes();
            exchange.sendResponseHeaders(201, -1);
            exchange.close();
        });
        node.start();
        vertx = Vertx.vertx();
        client = vertx.createHttpClient();
    }

    @AfterEach
    void tearDown() throws Exception {
        node.stop(0);
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void aDomainWithNoAccessPolicyAnswersOnlySignersTheirOwnPoliciesAllow() throws Exception {
        domain(null);
        Signer reader = userAllowed(ACCOUNT, READS_EVERYTHING);

        assertEquals(new Answered(403, ANONYMOUS_GET), send(NOBODY, "GET", "/logs/_search"));
        assertNull(nodeSaw.get());
        assertEquals(201, send(reader, "GET", "/logs/_search?q=a").status());
        assertEquals("GET /logs/_search?q=a", nodeSaw.getAndSet(null));

        Answered write = send(reader, "PUT", "/logs/_doc/1");
        assertEquals(403, write.status());
        assertTrue(write.body().startsWith("{\"Message\":\"User: arn:aws:iam::" + ACCOUNT + ":user/")
                && write.body().endsWith(" is not authorized to perform: es:ESHttpPut because no identity-based policy"
                        + " allows the es:ESHttpPut action\"}"), write.body());
        assertNull(nodeSaw.get());
    }

    @Test
    void anOpenPolicyLetsInWhoeverSignsNothingAndNobodyWhoseSignatureDoesNotHold() throws Exception {
        domain(allow("\"*\"", "es:ESHttp*", "*", ""));

        assertEquals(201, send(NOBODY, "GET", "/").status());
        assertEquals(201, send((method, uri, body) -> Map.of("Authorization", "Basic dTpw"), "GET", "/").status());
        nodeSaw.set(null);
        AwsRequestSigner root = AwsRequestSigner.signedAs("test", "test", "es");
        Map<String, Signer> wrong = Map.of(
                "another secret", (method, uri, body) -> root.withSecret("wrong")
                        .headersFor(method, uri, Map.of(), body),
                "another Region", (method, uri, body) -> root.inRegion("eu-west-1")
                        .headersFor(method, uri, Map.of(), body),
                "another service", (method, uri, body) -> AwsRequestSigner.signedAs("test", "test", "s3")
                        .headersFor(method, uri, Map.of(), body),
                "another path", (method, uri, body) -> root.headersFor(method, uri.resolve("/other"), Map.of(), body),
                "long ago", (method, uri, body) -> root.signedAt(Instant.now().minus(Duration.ofMinutes(20)))
                        .headersFor(method, uri, Map.of(), body),
                "a key that doesn't exist", (method, uri, body) -> AwsRequestSigner.signedAs("AKIANOSUCHKEY0000001",
                        "secret", "es").headersFor(method, uri, Map.of(), body),
                "no signature at all", (method, uri, body) -> Map.of("Authorization", "AWS4-HMAC-SHA256 nonsense"));
        for (Map.Entry<String, Signer> signer : wrong.entrySet()) {
            Answered answered = send(signer.getValue(), "GET", "/");
            assertEquals(403, answered.status(), signer.getKey());
            assertTrue(answered.body().startsWith("{\"Message\":\"The request signature we calculated does not match"),
                    signer.getKey() + ": " + answered.body());
        }
        assertEquals(403, send(NOBODY, "GET", "/?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Signature=0").status());
        assertNull(nodeSaw.get());
    }

    @Test
    void aDenyHoldsHoweverThePathIsWritten() throws Exception {
        String everyone = statement("Allow", "\"*\"", "es:ESHttp*", arn + "/*", "");
        domain(document(everyone, statement("Deny", "\"*\"", "es:*", arn + "/secret*", "")));
        Signer anyone = userAllowed(ACCOUNT, EVERYTHING);

        for (String path : List.of("/secret/_search", "/%73ecret/_search", "/secret", "/secret/", "/secret%2Cb/_doc/1",
                "/secret?pretty")) {
            for (Signer signer : List.of(NOBODY, anyone)) {
                Answered answered = send(signer, "GET", path);
                assertEquals(403, answered.status(), path);
                assertTrue(answered.body().endsWith(
                        " es:ESHttpGet with an explicit deny in a resource-based policy\"}"), answered.body());
            }
        }
        assertNull(nodeSaw.get());
        for (String path : List.of("/", "/open/_search", "/open/_doc/a%2Fb%3A1", "/_cluster/health")) {
            for (Signer signer : List.of(NOBODY, anyone)) {
                assertEquals(201, send(signer, "GET", path).status(), path);
                assertEquals("GET " + path, nodeSaw.getAndSet(null));
            }
        }
    }

    /** The policy decides on the path without empty segments, and the node is asked for that very path. */
    @Test
    void thePolicyAndTheNodeReadOnePath() throws Exception {
        domain(document(statement("Allow", "\"*\"", "es:ESHttp*", arn + "/*", ""),
                "{\"Effect\":\"Deny\",\"Principal\":\"*\",\"Action\":\"es:*\",\"Resource\":[\"" + arn + "/_search\",\""
                        + arn + "/_bulk\",\"" + arn + "/logs/_search\"]}"));
        Signer anyone = userAllowed(ACCOUNT, EVERYTHING);

        for (Signer signer : List.of(NOBODY, anyone)) {
            for (String path : List.of("//_search", "///_search?q=a", "//_bulk", "/logs//_search",
                    "//logs/_search//")) {
                assertEquals(403, send(signer, "GET", path).status(), path);
                assertNull(nodeSaw.get(), path);
            }
            assertEquals(201, send(signer, "GET", "//open//_search/?q=a//b").status());
            assertEquals("GET /open/_search?q=a//b", nodeSaw.getAndSet(null));
            assertEquals(201, send(signer, "GET", "///").status());
            assertEquals("GET /", nodeSaw.getAndSet(null));
        }
    }

    @Test
    void anAllowReachesOnlyThePathsAndMethodsItNames() throws Exception {
        domain(document(statement("Allow", "\"*\"", "es:ESHttpGet", arn + "/open/*", ""),
                statement("Allow", "\"*\"", "es:ESHttpHead", arn + "/", "")));

        assertEquals(201, send(NOBODY, "GET", "/open/_search").status());
        assertEquals(201, send(NOBODY, "HEAD", "/").status());
        nodeSaw.set(null);
        for (String refused : List.of("PUT /open/_doc/1", "POST /open/_search", "DELETE /open/_doc/1",
                "PATCH /open/_doc/1", "HEAD /open/_doc/1", "OPTIONS /open/_search", "GET /", "GET /open",
                "GET /open%2Fx,secret/_search")) {
            String[] request = refused.split(" ");
            assertEquals(403, send(NOBODY, request[0], request[1]).status(), refused);
        }
        for (String noUri : List.of("/open/%zz", "//")) {
            assertEquals(400, send(NOBODY, "GET", noUri).status(), noUri + " is answered before the policy is asked");
        }
        assertNull(nodeSaw.get());
    }

    @Test
    void anAddressAnIpBasedPolicyNamesNeedsNoSignature() throws Exception {
        domain(allow("{\"AWS\":\"*\"}", "es:*", arn + "/*", "\"IpAddress\":{\"aws:SourceIp\":[\"127.0.0.0/8\"]}"));
        assertEquals(201, send(NOBODY, "GET", "/").status());

        setPolicy(allow("{\"AWS\":\"*\"}", "es:*", arn + "/*", "\"IpAddress\":{\"aws:SourceIp\":[\"192.0.2.0/24\"]}"));
        assertEquals(new Answered(403, ANONYMOUS_GET), send(NOBODY, "GET", "/"), "the policy as it is now");
        assertEquals(new Answered(403, ANONYMOUS_GET), send((method, uri, body) ->
                Map.of("X-Forwarded-For", "192.0.2.1"), "GET", "/"), "not what a header says");
    }

    @Test
    void anotherAccountsCallerNeedsBothPolicies() throws Exception {
        domain(null);
        Signer other = userAllowed(OTHER_ACCOUNT, READS_EVERYTHING);
        assertEquals(403, send(other, "GET", "/").status());

        setPolicy(allow("{\"AWS\":\"arn:aws:iam::" + OTHER_ACCOUNT + ":root\"}", "es:ESHttp*", arn + "/*", ""));
        assertEquals(201, send(other, "GET", "/").status());
        assertEquals(403, send(other, "PUT", "/logs").status(), "its own policies allow no write");
    }

    @Test
    void theLocalTestKeyIsTheAccountsRootWhichADenyStillRefuses() throws Exception {
        domain(null);
        Signer root = (method, uri, body) -> AwsRequestSigner.signedAs("test", "test", "es")
                .headersFor(method, uri, Map.of(), body);
        assertEquals(201, send(root, "GET", "/").status());

        setPolicy(document(statement("Deny", "\"*\"", "es:ESHttpGet", arn + "/*", "")));
        assertEquals(403, send(root, "GET", "/").status());
    }

    @Test
    void theDomainsTagsDecideForItsSubresources() throws Exception {
        domain(null);
        Signer tagged = userAllowed(ACCOUNT, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"es:ESHttpGet","Resource":"*",
                  "Condition":{"StringEquals":{"aws:ResourceTag/environment":"production"}}}]}""");
        assertEquals(403, send(tagged, "GET", "/logs/_search").status());

        given().header("Authorization", auth(ACCOUNT, "es")).contentType("application/json")
                .body("{\"ARN\":\"" + arn + "\",\"TagList\":[{\"Key\":\"environment\",\"Value\":\"production\"}]}")
        .when().post("/2021-01-01/tags").then().statusCode(200);
        assertEquals(201, send(tagged, "GET", "/logs/_search").status());
    }

    /** "Accessing the configuration API requires an identity-based policy", and an access policy can't refuse it. */
    @Test
    void theAccessPolicyDecidesNothingForTheConfigurationApi() throws Exception {
        String user = userKey(ACCOUNT, "{\"Version\":\"2012-10-17\",\"Statement\":[]}").accessKeyId();
        domain(allow("\"*\"", "es:*", "*", ""));
        given().header("Authorization", auth(user, "es"))
        .when().get("/2021-01-01/opensearch/domain/" + name).then().statusCode(403);

        setPolicy(document(statement("Deny", "\"*\"", "es:*", "*", "")));
        String reader = userKey(ACCOUNT, """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"es:DescribeDomain","Resource":"*"}]}""").accessKeyId();
        given().header("Authorization", auth(reader, "es"))
        .when().get("/2021-01-01/opensearch/domain/" + name).then().statusCode(200)
                .body("DomainStatus.DomainName", equalTo(name));
    }

    /**
     * IAM User Guide, "AWS JSON policy elements: Principal": AWS keeps a principal's unique ID "when you save the
     * policy", so one made again under the name isn't the one the policy names.
     */
    @Test
    void aUserMadeAgainUnderItsNameIsNotLetInByThePolicyThatNamedTheOneBefore() throws Exception {
        String user = userName();
        Signer before = userNamed(user);
        String id = userId(user);
        String policy = readsAs(user);
        domain(policy);
        assertEquals(201, send(before, "GET", "/").status());
        assertEquals(userArn(user), policyPrincipal());

        EnforcementFixtures.removeUser(baseUri.getPort(), auth(ACCOUNT, "iam"), user);
        Signer again = userNamed(user);

        assertEquals(403, send(again, "GET", "/").status());
        assertEquals(id, policyPrincipal());
        setPolicy(policy);
        assertEquals(201, send(again, "GET", "/").status());
        assertEquals(userArn(user), policyPrincipal());
    }

    @Test
    void aStacksRollbackPutsBackThePolicyThatNamesTheUserOfBefore() throws Exception {
        String user = userName();
        userNamed(user);
        String id = userId(user);
        String authorization = auth(ACCOUNT, "cloudformation");
        CfnRequests.deploy("CreateStack", name, stack(readsAs(user), ""), authorization, "CREATE_COMPLETE");
        cleanup.register(() -> EnforcementFixtures.query(baseUri.getPort(), authorization, "DeleteStack",
                "StackName", name).statusCode(200));
        EnforcementFixtures.removeUser(baseUri.getPort(), auth(ACCOUNT, "iam"), user);
        userNamed(user);

        CfnRequests.deploy("UpdateStack", name, stack(allow("\"*\"", "es:ESHttpHead", arn + "/*", ""), """
                ,"Fails":{"Type":"AWS::SecretsManager::Secret","DependsOn":"Domain","Properties":{
                  "SecretString":"x","GenerateSecretString":{"PasswordLength":8}}}"""), authorization,
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(id, policyPrincipal());
    }

    private String stack(String accessPolicies, String more) {
        return """
                {"Resources":{"Domain":{"Type":"AWS::OpenSearchService::Domain","Properties":{
                  "DomainName":"%s","EngineVersion":"OpenSearch_2.11","AccessPolicies":%s}}%s}}"""
                .formatted(name, accessPolicies, more);
    }

    private String readsAs(String user) {
        return allow("{\"AWS\":\"" + userArn(user) + "\"}", "es:ESHttpGet", arn + "/*", "");
    }

    private static String userName() {
        return "os-access-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private static String userArn(String user) {
        return "arn:aws:iam::" + ACCOUNT + ":user/" + user;
    }

    /** Signs as a new user of that name, whose own policies allow nothing. */
    private Signer userNamed(String user) {
        UserCredentials key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user);
        return (method, uri, body) -> AwsRequestSigner.signedAs(key.accessKeyId(), key.secretAccessKey(), "es")
                .headersFor(method, uri, Map.of(), body);
    }

    private String userId(String user) {
        return EnforcementFixtures.query(baseUri.getPort(), auth(ACCOUNT, "iam"), "GetUser", "UserName", user)
                .statusCode(200).extract().xmlPath().getString("GetUserResponse.GetUserResult.User.UserId");
    }

    /** The principal the domain's policy names, the same in both answers that show the policy. */
    private String policyPrincipal() {
        String path = "/2021-01-01/opensearch/domain/" + name;
        String status = given().header("Authorization", auth(ACCOUNT, "es")).when().get(path)
                .then().statusCode(200).extract().path("DomainStatus.AccessPolicies");
        given().header("Authorization", auth(ACCOUNT, "es")).when().get(path + "/config")
                .then().statusCode(200).body("DomainConfig.AccessPolicies.Options", equalTo(status));
        return JsonPath.from(status).getString("Statement[0].Principal.AWS");
    }

    private void domain(String accessPolicies) {
        String policies = accessPolicies == null ? "" : ",\"AccessPolicies\":" + quoted(accessPolicies);
        host = given().header("Authorization", auth(ACCOUNT, "es")).contentType("application/json")
                .body("{\"DomainName\":\"" + name + "\",\"EngineVersion\":\"OpenSearch_2.11\"" + policies + "}")
        .when().post("/2021-01-01/opensearch/domain")
        .then().statusCode(200).extract().path("DomainStatus.Endpoint");
        cleanup.register(() -> given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "es"))
                .when().delete("/2021-01-01/opensearch/domain/" + name).then().statusCode(200));
        // The simulated domain gets a node.
        service.describeDomain(name, REGION).setEndpoint("http://127.0.0.1:" + node.getAddress().getPort());
    }

    private void setPolicy(String accessPolicies) {
        given().header("Authorization", auth(ACCOUNT, "es")).contentType("application/json")
                .body("{\"AccessPolicies\":" + quoted(accessPolicies) + "}")
        .when().post("/2021-01-01/opensearch/domain/" + name + "/config").then().statusCode(200);
        service.describeDomain(name, REGION).setEndpoint("http://127.0.0.1:" + node.getAddress().getPort());
    }

    private static String quoted(String json) {
        return "\"" + json.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ") + "\"";
    }

    private static String allow(String principal, String action, String resource, String condition) {
        return document(statement("Allow", principal, action, resource, condition));
    }

    private static String document(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private static String statement(String effect, String principal, String action, String resource, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Principal\":" + principal + ",\"Action\":\"" + action
                + "\",\"Resource\":\"" + resource + "\""
                + (condition.isEmpty() ? "" : ",\"Condition\":{" + condition + "}") + "}";
    }

    private Signer userAllowed(String account, String policy) {
        UserCredentials key = userKey(account, policy);
        return (method, uri, body) -> AwsRequestSigner.signedAs(key.accessKeyId(), key.secretAccessKey(), "es")
                .headersFor(method, uri, Map.of(), body);
    }

    private UserCredentials userKey(String account, String policy) {
        String userName = userName();
        String authorization = auth(account, "iam");
        UserCredentials key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), authorization,
                userName);
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), authorization, userName, "only", policy);
        return key;
    }

    private Answered send(Signer signer, String method, String target) throws Exception {
        byte[] body = "PUT".equals(method) || "POST".equals(method) ? "{\"a\":1}".getBytes(StandardCharsets.UTF_8)
                : new byte[0];
        RequestOptions options = new RequestOptions().setMethod(HttpMethod.valueOf(method))
                .setServer(SocketAddress.inetSocketAddress(baseUri.getPort(), "127.0.0.1")).setHost(host).setPort(80)
                .setURI(target);
        if (signer != NOBODY) {
            signer.headers(method, URI.create("http://" + host + target), body).forEach(options::putHeader);
        }
        return client.request(options).compose(request -> {
            Future<Answered> answered = request.response().compose(response -> response.body()
                    .map(answer -> new Answered(response.statusCode(), answer.toString())));
            return request.end(Buffer.buffer(body)).compose(sent -> answered);
        }).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }
}
