package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.StepFunctionsTestClient;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.h2.Driver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.condition;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/**
 * A request on a statement or a session of the Data API is checked with whose it is, as the Redshift management guide
 * restricts it: "To restrict SQL statement information access to an IAM role session with a particular owner, add
 * condition redshift-data:statement-owner-iam-userid: "${aws:userid}"", and for a session
 * redshift-data:session-owner-iam-userid.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RedshiftDataOwnerKeysIntegrationTest {

    private static final String ACCOUNT = "868799000007";
    private static final String CLUSTER = "arn:aws:redshift:us-east-1:" + ACCOUNT + ":cluster:warehouse";
    private static final String STATEMENT_OWNER = "redshift-data:statement-owner-iam-userid";
    private static final String SESSION_OWNER = "redshift-data:session-owner-iam-userid";
    private static final List<String> ON_A_STATEMENT = List.of("redshift-data:CancelStatement",
            "redshift-data:DescribeStatement", "redshift-data:GetStatementResult", "redshift-data:ListStatements");
    private static final List<String> ON_A_SESSION = List.of("redshift-data:BatchExecuteStatement",
            "redshift-data:ExecuteStatement", "redshift-data:ListSessions");
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();

    @TestHTTPResource("/")
    URI endpoint;
    @InjectMock
    RedshiftDataResourceResolver resolver;
    @InjectMock
    RedshiftDataConnectionFactory factory;
    @Inject
    RedshiftDataService service;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** Who signs a request: a user's access key, or a role session's with its token. */
    private record Signer(String accessKeyId, String sessionToken) {
    }

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setup() throws Exception {
        Driver.load();
        String url = "jdbc:h2:mem:" + UUID.randomUUID();
        factory = StubbedMocks.installThrowing(RedshiftDataConnectionFactory.class,
                mock -> when(mock.open(any())).thenAnswer(invocation -> JdbcConnections.open(url)));
        resolver = StubbedMocks.install(RedshiftDataResourceResolver.class, mock ->
                when(mock.resolve(any(), any(), any(), any())).thenReturn(
                        new RedshiftDataResourceResolver.DatabaseTarget(CLUSTER, "localhost", 5439, "dev", "admin",
                                "password")));
    }

    @AfterEach
    void cleanup() {
        service.clear();
    }

    @Test
    void theQueryEditorsPolicyLetsAUserReachItsOwnStatementsAlone() {
        Signer one = queryEditor();
        Signer other = queryEditor();
        String id = run(one, "SELECT 41");

        reaches(one, id);
        data(one, "ListStatements", "{}").statusCode(200).body("Statements.Id", contains(id));
        data(one, "ListStatements", "{\"RoleLevel\":false}").statusCode(200).body("Statements.Id", contains(id));
        refused(other, id);
        // A listing is of the caller's own, so the other user may make it, and sees none of the first one's.
        data(other, "ListStatements", "{}").statusCode(200).body("Statements", empty());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSessionOfARoleReachesWhatItSubmittedItselfAlone(boolean denied) {
        String role = role(denied
                ? statement("Allow", "redshift-data:*", "*") + "," + othersDenied(ON_A_STATEMENT, STATEMENT_OWNER)
                : statement("Allow", "redshift-data:ExecuteStatement", "*") + ","
                        + ownAllowed(ON_A_STATEMENT, STATEMENT_OWNER));
        Signer alice = session(role, "alice");
        Signer bob = session(role, "bob");
        String id = run(alice, "SELECT 41");

        reaches(alice, id);
        refused(bob, id);
        for (Signer signer : List.of(alice, bob)) {
            // A listing of all that the role submitted is no one session's.
            data(signer, "ListStatements", "{}").statusCode(400).body(containsString("AccessDeniedException"));
            data(signer, "ListStatements", "{\"RoleLevel\":true}").statusCode(400)
                    .body(containsString("AccessDeniedException"));
        }
        data(alice, "ListStatements", "{\"RoleLevel\":false}").statusCode(200).body("Statements.Id", contains(id));
        data(bob, "ListStatements", "{\"RoleLevel\":false}").statusCode(200).body("Statements", empty());
    }

    @Test
    void withoutTheConditionTheSessionsOfARoleShareItsStatementsAndNoOtherDoes() {
        String role = role(statement("Allow", "redshift-data:*", "*"));
        Signer alice = session(role, "alice");
        Signer bob = session(role, "bob");
        String id = run(alice, "SELECT 41");

        reaches(alice, id);
        reaches(bob, id);
        data(bob, "ListStatements", "{}").statusCode(200).body("Statements.Id", contains(id));
        data(bob, "ListStatements", "{\"RoleLevel\":false}").statusCode(200).body("Statements", empty());
        Signer auditor = session(role(statement("Allow", "redshift-data:*", "*")), "alice");
        for (String operation : List.of("DescribeStatement", "GetStatementResult", "GetStatementResultV2",
                "CancelStatement")) {
            data(auditor, operation, "{\"Id\":\"" + id + "\"}").statusCode(400)
                    .body(containsString("ResourceNotFoundException"));
        }
        data(auditor, "ListStatements", "{}").statusCode(200).body("Statements", empty());
        // The account's own credentials act on all that the account's callers submitted, by a session of them too.
        reaches(new Signer(ACCOUNT, null), id);
        XmlPath root = EnforcementFixtures.query(endpoint.getPort(), auth(ACCOUNT, "sts"), "GetSessionToken")
                .statusCode(200).extract().xmlPath().setRootPath(
                        "GetSessionTokenResponse.GetSessionTokenResult.Credentials");
        reaches(new Signer(root.getString("AccessKeyId"), root.getString("SessionToken")), id);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aSessionOfTheDatabaseIsUsedByItsOwnerAlone(boolean denied) {
        String role = role(denied
                ? statement("Allow", "redshift-data:*", "*") + "," + othersDenied(ON_A_SESSION, SESSION_OWNER)
                : ownAllowed(ON_A_SESSION, SESSION_OWNER));
        Signer alice = session(role, "alice");
        Signer bob = session(role, "bob");
        String open = data(alice, "ExecuteStatement", target("SELECT 1", ",\"SessionKeepAliveSeconds\":60"))
                .statusCode(200).extract().path("SessionId");
        String named = "\"SessionId\":\"" + open + "\"";

        for (String used : List.of("ExecuteStatement {" + named + ",\"Sql\":\"SELECT 2\",\"WaitTimeSeconds\":30}",
                "BatchExecuteStatement {" + named + ",\"Sqls\":[\"SELECT 3\"],\"WaitTimeSeconds\":30}",
                "ListSessions {" + named + "}")) {
            String operation = used.substring(0, used.indexOf(' '));
            String body = used.substring(used.indexOf(' ') + 1);
            data(alice, operation, body).statusCode(200);
            data(bob, operation, body).statusCode(400).body(containsString("AccessDeniedException"))
                    .body(containsString("redshift-data:" + operation));
        }
        // The account's own credentials have no aws:userid, so a session they opened has no owner to compare.
        String unowned = data(new Signer(ACCOUNT, null), "ExecuteStatement",
                target("SELECT 1", ",\"SessionKeepAliveSeconds\":60")).statusCode(200).extract().path("SessionId");
        data(alice, "ExecuteStatement", "{\"SessionId\":\"" + unowned + "\",\"Sql\":\"SELECT 2\"}").statusCode(400)
                .body(containsString("AccessDeniedException"));
        data(alice, "ListSessions", "{\"RoleLevel\":false}").statusCode(200)
                .body("Sessions.SessionId", contains(open));
        data(bob, "ListSessions", "{\"RoleLevel\":false}").statusCode(200).body("Sessions", empty());
        data(alice, "ListSessions", "{}").statusCode(400).body(containsString("AccessDeniedException"));
        // Whoever opens a session is its owner.
        data(bob, "BatchExecuteStatement", target("SELECT 4", ",\"SessionKeepAliveSeconds\":60")
                .replace("\"Sql\":\"SELECT 4\"", "\"Sqls\":[\"SELECT 4\"]")).statusCode(200);
        data(bob, "ListSessions", "{\"RoleLevel\":false}").statusCode(200).body("Sessions", hasSize(1));
    }

    @Test
    void withoutTheConditionTheSessionsOfARoleShareADatabaseSession() {
        String role = role(statement("Allow", "redshift-data:*", "*"));
        String open = data(session(role, "alice"), "ExecuteStatement", target(
                "CREATE LOCAL TEMPORARY TABLE staging(id integer)", ",\"SessionKeepAliveSeconds\":60"))
                .statusCode(200).extract().path("SessionId");

        Signer bob = session(role, "bob");
        String read = data(bob, "ExecuteStatement", "{\"SessionId\":\"" + open
                + "\",\"Sql\":\"SELECT id FROM staging\",\"WaitTimeSeconds\":30}").statusCode(200)
                .body("SessionId", equalTo(open)).extract().path("Id");
        data(bob, "DescribeStatement", "{\"Id\":\"" + read + "\"}").statusCode(200)
                .body("Status", equalTo("FINISHED")).body("SessionId", equalTo(open));
    }

    @Test
    void aCborRequestIsReadAsAJsonOneIs() throws Exception {
        String role = role(statement("Allow", "redshift-data:ExecuteStatement", "*") + ","
                + ownAllowed(ON_A_STATEMENT, STATEMENT_OWNER));
        Signer alice = session(role, "alice");
        String id = run(alice, "SELECT 41");

        assertEquals(200, cbor(alice, "DescribeStatement", "Id", id).statusCode());
        assertEquals(403, cbor(session(role, "bob"), "DescribeStatement", "Id", id).statusCode());
        assertEquals(200, cbor(alice, "ListStatements", "RoleLevel", false).statusCode());
        assertEquals(403, cbor(alice, "ListStatements", "RoleLevel", true).statusCode());
    }

    @Test
    void aTaskReachesTheStatementsOfItsRoleAlone() throws Exception {
        StepFunctionsTestClient stepFunctions = new StepFunctionsTestClient(endpoint.getPort(), cleanup);
        String role = stepFunctions.role(ACCOUNT, "rsd-owner-", StepFunctionsTestClient.STATES_TRUST,
                policyOf(statement("Allow", "redshift-data:ExecuteStatement", CLUSTER) + ","
                        + statement("Allow", "redshift:GetClusterCredentialsWithIAM", "*") + ","
                        + ownAllowed(ON_A_STATEMENT, STATEMENT_OWNER)));
        String machine = stepFunctions.machineWithDefinition(ACCOUNT, "rsd-owner-", """
                {"StartAt":"Which","States":{
                  "Which":{"Type":"Choice","Choices":[{"Variable":"$.Id","IsPresent":true,"Next":"Read"}],
                    "Default":"Run"},
                  "Run":{"Type":"Task","Resource":"arn:aws:states:::aws-sdk:redshiftdata:executeStatement",
                    "Parameters":{"ClusterIdentifier":"warehouse","Database":"dev","Sql":"SELECT 1",
                      "WaitTimeSeconds":30},"Next":"Read"},
                  "Read":{"Type":"Task","Resource":"arn:aws:states:::aws-sdk:redshiftdata:describeStatement",
                    "Parameters":{"Id.$":"$.Id"},"End":true}}}
                """, role);

        Response own = stepFunctions.terminal(ACCOUNT, stepFunctions.start(ACCOUNT, machine, "{}"), 30);
        assertEquals("SUCCEEDED", own.jsonPath().getString("status"), own.asString());

        String another = run(new Signer(ACCOUNT, null), "SELECT 41");
        Response refused = stepFunctions.terminal(ACCOUNT, stepFunctions.start(ACCOUNT, machine,
                "{\"Id\":\"" + another + "\"}"), 30);
        assertEquals("FAILED", refused.jsonPath().getString("status"), refused.asString());
        assertTrue(refused.asString().contains("not authorized to perform: redshift-data:DescribeStatement"),
                refused.asString());
    }

    /** The statement's description, its rows and a cancel of it, which comes too late, reach it. */
    private static void reaches(Signer signer, String id) {
        String named = "{\"Id\":\"" + id + "\"}";
        data(signer, "DescribeStatement", named).statusCode(200).body("Status", equalTo("FINISHED"));
        data(signer, "GetStatementResult", named).statusCode(200)
                .body("Records[0][0].longValue", equalTo(41));
        // The second form is of a statement run for CSV, which its signer is told as it reaches this one.
        data(signer, "GetStatementResultV2", named).statusCode(400).body(containsString("result format must be CSV"));
        data(signer, "CancelStatement", named).statusCode(400).body(containsString("already in FINISHED state"));
    }

    private static void refused(Signer signer, String id) {
        // AWS authorizes both forms of the result by the first one's action.
        for (String operation : List.of("DescribeStatement", "GetStatementResult", "GetStatementResultV2",
                "CancelStatement")) {
            data(signer, operation, "{\"Id\":\"" + id + "\"}").statusCode(400)
                    .body(containsString("AccessDeniedException"))
                    .body(containsString("redshift-data:" + operation.replace("V2", "")));
        }
    }

    private static String run(Signer signer, String sql) {
        return data(signer, "ExecuteStatement", target(sql, "")).statusCode(200).extract().path("Id");
    }

    private static String target(String sql, String more) {
        return "{\"ClusterIdentifier\":\"warehouse\",\"Database\":\"dev\",\"DbUser\":\"admin\",\"Sql\":\"" + sql
                + "\",\"WaitTimeSeconds\":30" + more + "}";
    }

    private static String ownAllowed(List<String> actions, String ownerKey) {
        return conditional("Allow", actions, condition("StringEquals", ownerKey, "${aws:userid}"));
    }

    private static String othersDenied(List<String> actions, String ownerKey) {
        return conditional("Deny", actions, condition("StringNotEquals", ownerKey, "${aws:userid}"));
    }

    private static String conditional(String effect, List<String> actions, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":[\"" + String.join("\",\"", actions)
                + "\"],\"Resource\":\"*\",\"Condition\":" + condition + "}";
    }

    /** A user with AWS's own policy for the query editor, which lets it act on its own statements alone. */
    private Signer queryEditor() {
        String name = uniqueName("rsd-owner");
        String admin = auth(ACCOUNT, "iam");
        String key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), admin, name).accessKeyId();
        EnforcementFixtures.query(endpoint.getPort(), admin, "AttachUserPolicy", "UserName", name, "PolicyArn",
                "arn:aws:iam::aws:policy/AmazonRedshiftQueryEditor").statusCode(200);
        return new Signer(key, null);
    }

    private String role(String statements) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", uniqueName("rsd-owner"),
                policyOf(statements + "," + statement("Allow", "redshift:GetClusterCredentials*", "*")));
    }

    private Signer session(String role, String name) {
        EnforcementFixtures.SignedSession session = EnforcementFixtures.assumeRoleForSigning(endpoint.getPort(), role,
                name);
        return new Signer(session.accessKeyId(), session.sessionToken());
    }

    private static Response cbor(Signer signer, String operation, String member, Object value) {
        return given().contentType("application/cbor").header("smithy-protocol", "rpc-v2-cbor")
                .header("Authorization", auth(signer.accessKeyId(), "redshift-data"))
                .header("X-Amz-Security-Token", signer.sessionToken())
                .body(CBOR.writeValueAsBytes(Map.of(member, value)))
                .post("/service/RedshiftData/operation/" + operation);
    }

    private static ValidatableResponse data(Signer signer, String operation, String body) {
        return given().contentType("application/x-amz-json-1.1").header("X-Amz-Target", "RedshiftData." + operation)
                .headers(signer.sessionToken() == null ? Map.of()
                        : Map.of("X-Amz-Security-Token", signer.sessionToken()))
                .header("Authorization", auth(signer.accessKeyId(), "redshift-data")).body(body).post("/").then();
    }
}
