package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.services.eventbridge.EventBridgeInvoker;
import io.floci.aws.services.eventbridge.model.RedshiftDataParameters;
import io.floci.aws.services.pipes.PipesTargetInvoker;
import io.floci.aws.services.pipes.model.DesiredState;
import io.floci.aws.services.pipes.model.Pipe;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessRuntime;
import io.floci.aws.services.scheduler.ScheduleInvoker;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.scheduler.model.Target;
import io.floci.aws.testing.AwsTestClients;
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
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.h2.Driver;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.redshiftserverless.RedshiftServerlessClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.Mockito.when;

/**
 * A Data API request that names no secret signs in with temporary credentials, which are its caller's to get: "When
 * connecting to a cluster as an IAM identity, specify the cluster identifier and the database name. [...] Also,
 * permission to call the {@code redshift:GetClusterCredentialsWithIAM} operation is required"
 * (<a href="https://docs.aws.amazon.com/redshift-data/latest/APIReference/API_ExecuteStatement.html">ExecuteStatement</a>).
 * Direct requests, Step Functions tasks and the targets of EventBridge, Pipes and Scheduler are checked alike. No
 * cluster runs here, so a caller allowed to sign in to one is answered that there is none.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class RedshiftDataCredentialsIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String REDSHIFT = "arn:aws:redshift:" + REGION + ":" + ACCOUNT + ":";
    private static final String DATA_API = statement("Allow", "redshift-data:*", "*");
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole","Principal":{"Service":
              ["states.amazonaws.com","events.amazonaws.com","pipes.amazonaws.com","scheduler.amazonaws.com"]}}]}""";

    /** A way to connect without a secret, what it needs and on what. */
    private enum Way {
        CLUSTER_AS_IDENTITY("redshift:GetClusterCredentialsWithIAM", List.of("dbname:%s/analytics")),
        CLUSTER_AS_USER("redshift:GetClusterCredentials", List.of("dbname:%s/analytics", "dbuser:%s/report")),
        WORKGROUP("redshift-serverless:GetCredentials", List.of());

        private final String action;
        private final List<String> resources;

        Way(String action, List<String> resources) {
            this.action = action;
            this.resources = resources;
        }
    }

    @TestHTTPResource("/")
    URI endpoint;

    @InjectMock
    RedshiftServerlessRuntime runtime;

    @InjectMock
    RedshiftDataConnectionFactory factory;

    @Inject
    RedshiftDataService service;

    @Inject
    EventBridgeInvoker rules;

    @Inject
    PipesTargetInvoker pipes;

    @Inject
    ScheduleInvoker schedules;

    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String name;
    private String workgroup;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() throws Exception {
        Driver.load();
        String url = "jdbc:h2:mem:" + UUID.randomUUID();
        factory = StubbedMocks.installThrowing(RedshiftDataConnectionFactory.class,
                mock -> when(mock.open(any())).thenAnswer(invocation -> JdbcConnections.open(url)));
        runtime = StubbedMocks.install(RedshiftServerlessRuntime.class,
                mock -> when(mock.start(any(String.class), any(String.class), any(String.class), any(String.class),
                        any(String.class), any(String.class), any(Endpoint.class), anyBoolean(), any(), any()))
                        .thenReturn(new RedshiftServerlessRuntime.Backend("127.0.0.1", 55432)));
        RedshiftServerlessClient redshift = AwsTestClients.create(RedshiftServerlessClient.builder(), "test",
                Region.US_EAST_1, endpoint);
        cleanup.register(redshift::close);
        cleanup.register(service::clear);
        name = "data-cred-" + UUID.randomUUID().toString().substring(0, 8);
        redshift.createNamespace(r -> r.namespaceName(name).adminUsername("warehouse_admin")
                .adminUserPassword("AdminPassword123").dbName("analytics"));
        cleanup.register(() -> redshift.deleteNamespace(r -> r.namespaceName(name)));
        workgroup = redshift.createWorkgroup(r -> r.workgroupName(name).namespaceName(name)).workgroup().workgroupArn();
        cleanup.register(() -> redshift.deleteWorkgroup(r -> r.workgroupName(name)));
    }

    /** Every operation AWS's reference gives the permission for. */
    @ParameterizedTest
    @EnumSource(Way.class)
    void aSignerNeedsTheCredentialsItConnectsWith(Way way) throws IOException {
        List<String> operations;
        try (InputStream vendored = getClass().getResourceAsStream("/aws/redshift-data-credentials.json")) {
            operations = mapper.readTree(vendored).path("operations").valueStream().map(JsonNode::asString).toList();
        }
        assertEquals(6, operations.size());
        String without = user(DATA_API);
        String elsewhere = user(DATA_API + "," + statement("Allow", way.action, resources(way).getFirst() + "-elsewhere"));
        String denied = user(DATA_API + "," + statement("Allow", way.action, "*") + ","
                + statement("Deny", way.action, resources(way).getLast()));
        String allowed = user(DATA_API + "," + allow(way));
        for (String operation : operations) {
            for (String refused : List.of(without, elsewhere, denied)) {
                send(refused, operation, way).statusCode(400).body("__type", containsString("AccessDeniedException"))
                        .body("Message", containsString("is not authorized to perform: " + way.action));
            }
            if (way == Way.WORKGROUP) {
                // What H2 answers the catalog queries is not the point: the caller reached the database.
                assertReached(send(allowed, operation, way).extract().response().asString());
            } else {
                send(allowed, operation, way).statusCode(400).body("__type", containsString("ValidationException"))
                        .body("Message", containsString("Cluster " + name + " was not found"));
            }
        }
    }

    /** As the managed policy AmazonRedshiftDataFullAccess allows the credentials of tagged workgroups alone. */
    @Test
    void theWorkgroupsTagsDecideItsCredentials() {
        String tagged = user(DATA_API + """
                ,{"Effect":"Allow","Action":"redshift-serverless:GetCredentials","Resource":"*",
                  "Condition":{"StringLike":{"aws:ResourceTag/RedshiftDataFullAccess":"*"}}}""");
        send(tagged, "ExecuteStatement", Way.WORKGROUP).statusCode(400)
                .body("__type", containsString("AccessDeniedException"));

        try (RedshiftServerlessClient redshift = AwsTestClients.create(RedshiftServerlessClient.builder(), "test",
                Region.US_EAST_1, endpoint)) {
            redshift.tagResource(r -> r.resourceArn(workgroup).tags(t -> t.key("RedshiftDataFullAccess").value("yes")));
        }
        send(tagged, "ExecuteStatement", Way.WORKGROUP).statusCode(200);
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void aTasksRoleNeedsTheCredentialsItConnectsWith(Way way) throws Exception {
        StepFunctionsTestClient sfn = new StepFunctionsTestClient(endpoint.getPort(), cleanup);
        Map<String, Object> task = Map.of("Type", "Task",
                "Resource", "arn:aws:states:::aws-sdk:redshiftdata:executeStatement",
                "Parameters", mapper.convertValue(request("ExecuteStatement", way), Map.class), "End", true);

        Response refused = run(sfn, task, role(DATA_API));
        assertEquals("RedshiftData.RedshiftDataException", refused.jsonPath().getString("error"), refused.asString());
        assertTrue(refused.jsonPath().getString("cause").contains(way.action), refused.asString());

        Response allowed = run(sfn, task, role(DATA_API + "," + allow(way)));
        if (way == Way.WORKGROUP) {
            assertEquals("SUCCEEDED", allowed.jsonPath().getString("status"), allowed.asString());
        } else {
            assertEquals("RedshiftData.ValidationException", allowed.jsonPath().getString("error"), allowed.asString());
        }
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void aRulesTargetsRoleNeedsTheCredentialsItConnectsWith(Way way) {
        assertNeedsCredentials(way, role -> {
            RedshiftDataParameters parameters = new RedshiftDataParameters();
            parameters.setDatabase("analytics");
            parameters.setDbUser(way == Way.CLUSTER_AS_USER ? "report" : null);
            parameters.setSql("SELECT 1");
            io.floci.aws.services.eventbridge.model.Target target = new io.floci.aws.services.eventbridge.model.Target();
            target.setId("redshift");
            target.setArn(connectsTo(way));
            target.setRoleArn(role);
            target.setRedshiftDataParameters(parameters);
            rules.invokeTarget(target, "{\"id\":\"event-1\"}", REGION);
        });
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void aPipesRoleNeedsTheCredentialsItConnectsWith(Way way) {
        assertNeedsCredentials(way, role -> {
            Pipe pipe = new Pipe();
            pipe.setName(name);
            pipe.setArn("arn:aws:pipes:" + REGION + ":" + ACCOUNT + ":pipe/" + name);
            pipe.setAccountId(ACCOUNT);
            pipe.setSource("arn:aws:sqs:" + REGION + ":" + ACCOUNT + ":source");
            pipe.setTarget(connectsTo(way));
            pipe.setRoleArn(role);
            pipe.setDesiredState(DesiredState.RUNNING);
            ObjectNode parameters = mapper.createObjectNode().put("Database", "analytics");
            if (way == Way.CLUSTER_AS_USER) {
                parameters.put("DbUser", "report");
            }
            parameters.putArray("Sqls").add("SELECT 1");
            pipe.setTargetParameters(mapper.createObjectNode().set("RedshiftDataParameters", parameters));
            pipes.invoke(pipe, "{\"messageId\":\"m1\"}", REGION);
        });
    }

    @ParameterizedTest
    @EnumSource(Way.class)
    void aSchedulesRoleNeedsTheCredentialsItConnectsWith(Way way) {
        assertNeedsCredentials(way, role -> {
            Target target = new Target();
            target.setArn("arn:aws:scheduler:::aws-sdk:redshiftdata:batchExecuteStatement");
            target.setRoleArn(role);
            target.setInput(request("BatchExecuteStatement", way).toString());
            Schedule schedule = new Schedule();
            schedule.setName(name);
            schedule.setGroupName("default");
            schedule.setAccountId(ACCOUNT);
            schedule.setArn("arn:aws:scheduler:" + REGION + ":" + ACCOUNT + ":schedule/default/" + name);
            schedule.setTarget(target);
            schedules.invoke(schedule, Instant.parse("2026-04-21T09:17:54Z"));
        });
    }

    private interface Delivery {
        void as(String role);
    }

    /** A role allowed the Data API alone is refused the credentials, and one allowed them gets past the check. */
    private void assertNeedsCredentials(Way way, Delivery delivery) {
        String without = role(DATA_API);
        AwsException refused = assertThrows(AwsException.class, () -> delivery.as(without));
        assertEquals("AccessDeniedException", refused.getErrorCode(), refused.getMessage());
        assertTrue(refused.getMessage().contains(way.action), refused.getMessage());

        String allowed = role(DATA_API + "," + allow(way));
        Executable delivered = () -> delivery.as(allowed);
        if (way == Way.WORKGROUP) {
            assertDoesNotThrow(delivered);
        } else {
            AwsException missing = assertThrows(AwsException.class, delivered);
            assertTrue(missing.getMessage().contains("Cluster " + name + " was not found"), missing.getMessage());
        }
    }

    private static void assertReached(String answer) {
        assertTrue(!answer.contains("AccessDenied") && !answer.contains("not authorized"), answer);
    }

    private Response run(StepFunctionsTestClient sfn, Map<String, Object> task, String role) throws Exception {
        return sfn.terminal(ACCOUNT, sfn.start(ACCOUNT, sfn.machine(ACCOUNT, "data-cred-", task, role), "{}"), 10);
    }

    private String connectsTo(Way way) {
        return way == Way.WORKGROUP ? workgroup : REDSHIFT + "cluster:" + name;
    }

    private List<String> resources(Way way) {
        return way == Way.WORKGROUP ? List.of(workgroup)
                : way.resources.stream().map(resource -> REDSHIFT + resource.formatted(name)).toList();
    }

    private String allow(Way way) {
        return String.join(",", resources(way).stream().map(on -> statement("Allow", way.action, on)).toList());
    }

    private ObjectNode request(String operation, Way way) {
        ObjectNode request = mapper.createObjectNode().put("Database", "analytics")
                .put(way == Way.WORKGROUP ? "WorkgroupName" : "ClusterIdentifier", name);
        if (way == Way.CLUSTER_AS_USER) {
            request.put("DbUser", "report");
        }
        switch (operation) {
            case "ExecuteStatement" -> request.put("Sql", "SELECT 1");
            case "BatchExecuteStatement" -> request.putArray("Sqls").add("SELECT 1");
            case "DescribeTable" -> request.put("Table", "orders").put("Schema", "public");
            default -> { }
        }
        return request;
    }

    private ValidatableResponse send(String accessKeyId, String operation, Way way) {
        return given().header("Authorization", auth(accessKeyId, "redshift-data"))
                .header("X-Amz-Target", "RedshiftData." + operation).contentType("application/x-amz-json-1.1")
                .body(request(operation, way).toString()).post("/").then();
    }

    private String user(String statements) {
        String user = "data-cred-" + UUID.randomUUID();
        String authorization = auth(ACCOUNT, "iam");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), authorization, user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), authorization, user, "p", policyOf(statements));
        return accessKeyId;
    }

    private String role(String statements) {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", "data-cred-"
                + UUID.randomUUID(), TRUST, policyOf(statements));
    }
}
