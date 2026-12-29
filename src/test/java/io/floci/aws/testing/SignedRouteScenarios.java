package io.floci.aws.testing;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.testing.EnforcementFixtures.SignedSession;
import io.floci.aws.testutil.AwsRequestSigner;
import io.floci.aws.testutil.ExecuteApiRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * What a route of API Gateway with {@code AWS_IAM} asks of whoever signed the request, with real signatures and IAM
 * enforcement on. A subclass makes the API and says how its route is called; the scenarios every kind of API has to
 * pass stand here. A refused request answers 403 and does not reach the backend.
 */
public abstract class SignedRouteScenarios {

    protected static final String OWNER = "000000000000";
    protected static final String NOTHING = "{\"Statement\":[]}";
    protected static final Map<String, String> FORWARDED =
            Map.of("X-Forwarded-For", "192.0.2.1", "X-Forwarded-Proto", "https");

    private static final String POLICY = "invoke";
    private static final String LOOPBACK = "\"127.0.0.0/8\",\"::1/128\"";
    /** True of each of the tests' connections, whatever its forwarded headers say. */
    protected static final String PLAIN_LOOPBACK =
            "\"IpAddress\":{\"aws:SourceIp\":[" + LOOPBACK + "]},\"Bool\":{\"aws:SecureTransport\":\"false\"}";

    @TestHTTPResource("/")
    protected URI endpoint;

    @RegisterExtension
    protected final PartitionCleanup cleanup = new PartitionCleanup();

    /** The role a scenario makes. */
    protected String roleName = "route-role-" + UUID.randomUUID();

    /** What a request answers that may invoke the route. */
    private final int allowed;

    protected SignedRouteScenarios(int allowed) {
        this.allowed = allowed;
    }

    /** An API, the ARN of its route, and how often its backend was called; null where the route has no such backend. */
    public record Route(String apiId, String arn, AtomicInteger hits) {
    }

    /** Calls the route with a request {@code key} signs and {@code headers} beside, and returns the status. */
    protected abstract int status(Route route, SignedSession key, Map<String, String> headers) throws Exception;

    protected void invoke(Route route, SignedSession key, int status) throws Exception {
        assertEquals(status, status(route, key, Map.of()));
    }

    protected static void assertReached(Route route, int count) {
        if (route.hits() != null) {
            assertEquals(count, route.hits().get());
        }
    }

    /** Only a grant for the route's own ARN lets a user in, not one for {@code others}, and a Deny overrides it. */
    protected void grantDecides(Route route, String... others) throws Exception {
        try (SignedIamUsers.User user = user(NOTHING)) {
            invoke(route, key(user), 403);
            for (String other : others) {
                putPolicy(user, allows(other));
                invoke(route, key(user), 403);
            }
            assertReached(route, 0);
            putPolicy(user, allows(route.arn()));
            invoke(route, new SignedSession(user.accessKeyId(), "wrong-secret", null), 403);
            invoke(route, key(user), allowed);
            assertReached(route, 1);
            for (String denial : List.of(denies(route.arn()), allowsAndDenies(route.arn(), null))) {
                putPolicy(user, denial);
                invoke(route, key(user), 403);
            }
            assertReached(route, 1);
        }
    }

    /** A session needs its token, and is refused what its session policy or its role's policy denies. */
    protected void sessionDecides(Route route) throws Exception {
        String role = invokeRole(route, "/service-role/");
        invoke(route, assume(role, denies(route.arn())), 403);
        SignedSession session = assume(role, null);
        for (String token : new String[]{null, "wrong-token"}) {
            invoke(route, new SignedSession(session.accessKeyId(), session.secretAccessKey(), token), 403);
        }
        assertReached(route, 0);
        invoke(route, session, allowed);
        setRolePolicy(roleName, denies(route.arn()));
        invoke(route, session, 403);
        assertReached(route, 1);
    }

    /**
     * A session policy with {@code condition} is evaluated with the role's own policy: it lets the request in as it
     * is, and with {@code failing} in place of {@code matching} it refuses it.
     */
    protected void sessionConditionDecides(Route route, String condition, String matching, String failing)
            throws Exception {
        String role = invokeRole(route, "/service-role/");
        String policy = allowsIf(route.arn(), condition);
        invoke(route, assume(role, policy), allowed);
        invoke(route, assume(role, policy.replace(matching, failing)), 403);
        assertReached(route, 1);
    }

    /** The conditions on the address and the transport look at the connection and not at the forwarded headers. */
    protected void connectionDecides(Route route) throws Exception {
        try (SignedIamUsers.User user = user(allowsIf(route.arn(), PLAIN_LOOPBACK))) {
            assertEquals(allowed, status(route, key(user), FORWARDED));
            putPolicy(user, allowsIf(route.arn(), PLAIN_LOOPBACK.replace(LOOPBACK, "\"192.0.2.0/24\"")));
            assertEquals(403, status(route, key(user), FORWARDED));
            putPolicy(user, allowsAndDenies(route.arn(), PLAIN_LOOPBACK));
            assertEquals(403, status(route, key(user), FORWARDED));
            assertReached(route, 1);
        }
    }

    /** Runs {@code run} of {@code scenario}, which finds its role's name taken, and asserts that the role stays. */
    protected void keepsTheRoleThatIsThere(SignedRouteScenarios scenario, Executable run) throws Exception {
        createRole(roleName, "/", NOTHING, cleanup);
        takeOver(scenario);
        scenario.andCleanUp(() -> assertThrows(AssertionError.class, run));
        iam("GetRole", Map.of("RoleName", roleName));
    }

    /** Runs {@code run} of {@code scenario} and asserts that the role it made is gone with it. */
    protected void removesItsOwnRole(SignedRouteScenarios scenario, Executable run) throws Exception {
        takeOver(scenario);
        scenario.andCleanUp(run);
        SignedIamUsers.iam(endpoint, "GetRole", Map.of("RoleName", roleName)).then().statusCode(404);
    }

    private void takeOver(SignedRouteScenarios scenario) {
        scenario.endpoint = endpoint;
        scenario.roleName = roleName;
    }

    private void andCleanUp(Executable run) {
        try {
            assertDoesNotThrow(run);
        } finally {
            cleanup.afterEach(mock(ExtensionContext.class));
        }
    }

    protected SignedIamUsers.User user(String policy) throws Exception {
        return SignedIamUsers.createUser(endpoint, "route-", POLICY, policy);
    }

    protected static SignedSession key(SignedIamUsers.User user) {
        return new SignedSession(user.accessKeyId(), user.secretAccessKey(), null);
    }

    protected void putPolicy(SignedIamUsers.User user, String policy) throws Exception {
        iam("PutUserPolicy", Map.of("UserName", user.name(), "PolicyName", POLICY, "PolicyDocument", policy));
    }

    /** Creates {@link #roleName}, which its own account may assume and which may invoke the route. */
    protected String invokeRole(Route route, String path) throws Exception {
        String role = createRole(roleName, path, EnforcementFixtures.trustPolicy(
                "{\"AWS\":\"arn:aws:iam::" + OWNER + ":root\"}"), cleanup);
        putRolePolicy(roleName, allows(route.arn()), cleanup);
        return role;
    }

    protected String createRole(String name, String path, String trust, PartitionCleanup owned) throws Exception {
        iam("CreateRole", Map.of("RoleName", name, "Path", path, "AssumeRolePolicyDocument", trust));
        owned.register(() -> assertDoesNotThrow(() -> iam("DeleteRole", Map.of("RoleName", name))));
        return "arn:aws:iam::" + OWNER + ":role" + path + name;
    }

    protected void putRolePolicy(String name, String policy, PartitionCleanup owned) throws Exception {
        setRolePolicy(name, policy);
        owned.register(() -> assertDoesNotThrow(() -> iam("DeleteRolePolicy",
                Map.of("RoleName", name, "PolicyName", POLICY))));
    }

    private void setRolePolicy(String name, String policy) throws Exception {
        iam("PutRolePolicy", Map.of("RoleName", name, "PolicyName", POLICY, "PolicyDocument", policy));
    }

    protected void iam(String action, Map<String, String> parameters) throws Exception {
        SignedIamUsers.iam(endpoint, action, parameters).then().statusCode(200);
    }

    protected SignedSession assume(String role, String policy) throws Exception {
        Map<String, String> parameters = new HashMap<>(Map.of("RoleArn", role, "RoleSessionName", "route-session"));
        if (policy != null) {
            parameters.put("Policy", policy);
        }
        XmlPath credentials = SignedRestRequests.query(endpoint, AwsRequestSigner.signedAs("test", "test", "sts"),
                "AssumeRole", "2011-06-15", parameters).then().statusCode(200).extract().xmlPath();
        String prefix = "AssumeRoleResponse.AssumeRoleResult.Credentials.";
        return new SignedSession(credentials.getString(prefix + "AccessKeyId"),
                credentials.getString(prefix + "SecretAccessKey"), credentials.getString(prefix + "SessionToken"));
    }

    /** Starts a backend that answers 200 and counts in {@code hits}, and returns its URL. */
    protected String backend(AtomicInteger hits) throws IOException {
        HttpServer backend = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        cleanup.register(() -> backend.stop(0));
        backend.createContext("/", exchange -> {
            hits.incrementAndGet();
            byte[] response = "ok".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, response.length);
            try (exchange) {
                exchange.getResponseBody().write(response);
            }
        });
        backend.start();
        return "http://127.0.0.1:" + backend.getAddress().getPort();
    }

    /** Sends a GET for {@code path} that {@code key} signs and returns its status. */
    protected int get(String path, SignedSession key, Map<String, String> headers) throws Exception {
        RequestSpecification request = given().headers(signedHeaders(path, Map.of(), key)).headers(headers);
        return request.get(path).statusCode();
    }

    protected Map<String, String> signedHeaders(String path, Map<String, String> query, SignedSession key)
            throws Exception {
        Map<String, String> headers = new HashMap<>(ExecuteApiRequestSigner.signedHeaders("GET", path, query,
                endpoint.getHost() + ":" + endpoint.getPort(), new byte[0], key.accessKeyId(), key.secretAccessKey(),
                "us-east-1", Instant.now()));
        if (key.sessionToken() != null) {
            headers.put("X-Amz-Security-Token", key.sessionToken());
        }
        return headers;
    }

    protected static String allows(String arn) {
        return EnforcementFixtures.policyOf(statement("Allow", arn, null));
    }

    protected static String allowsIf(String arn, String condition) {
        return EnforcementFixtures.policyOf(statement("Allow", arn, condition));
    }

    protected static String denies(String arn) {
        return EnforcementFixtures.policyOf(statement("Deny", arn, null));
    }

    /** A policy that allows the route and denies it, where {@code condition} is not null only if it is met. */
    protected static String allowsAndDenies(String arn, String condition) {
        return EnforcementFixtures.policyOf(statement("Allow", arn, null) + "," + statement("Deny", arn, condition));
    }

    private static String statement(String effect, String arn, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"execute-api:Invoke\",\"Resource\":\"" + arn + "\""
                + (condition == null ? "" : ",\"Condition\":{" + condition + "}") + "}";
    }
}
