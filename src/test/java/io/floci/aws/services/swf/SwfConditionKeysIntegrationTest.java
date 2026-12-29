package io.floci.aws.services.swf;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.condition;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasSize;

/**
 * The parameters of a request the Amazon SWF developer guide's API summary says a condition can constrain: the guide's
 * own examples, and each kind of request.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SwfConditionKeysIntegrationTest {

    private static final String ACCOUNT = "868799000003";
    private static final String TASK_LIST = "swf:taskList.name";
    private static final String ORDERS = "\"workflowType\": {\"name\": \"orders\", \"version\": \"1\"}";

    @TestHTTPResource
    URI baseUri;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String domain;

    @BeforeEach
    void aDomainWithAWorkflowType() {
        domain = domain();
        type(root(), "orders", "1").statusCode(200);
    }

    @Test
    void aPollerReachesItsOwnTaskListAlone() {
        String poller = caller(allow("swf:*", condition("StringEquals", TASK_LIST, "own")));

        for (String action : new String[] {"PollForDecisionTask", "PollForActivityTask", "CountPendingDecisionTasks",
                "CountPendingActivityTasks"}) {
            assertRefused(swf(poller, action, "\"taskList\": {\"name\": \"other\"}"), action);
        }
        swf(poller, "CountPendingActivityTasks", "\"taskList\": {\"name\": \"own\"}").statusCode(200);
        swf(root(), "StartWorkflowExecution", ORDERS + ", \"workflowId\": \"a\", \"taskList\": {\"name\": \"own\"}")
                .statusCode(200);
        swf(poller, "PollForDecisionTask", "\"taskList\": {\"name\": \"own\"}").statusCode(200)
                .body(containsString("\"workflowId\":\"a\""));
    }

    @Test
    void aTasksNextPageIsReadOnlyWithTheDomainAndTaskListItWasPolledWith() {
        String other = domain;
        swf(root(), "StartWorkflowExecution", ORDERS + ", \"workflowId\": \"a\", \"taskList\": {\"name\": \"other\"}")
                .statusCode(200);
        String page = swf(root(), "PollForDecisionTask", "\"taskList\": {\"name\": \"other\"}, \"maximumPageSize\": 1")
                .statusCode(200).extract().path("nextPageToken");
        String next = "\"maximumPageSize\": 1, \"nextPageToken\": \"" + page + "\", ";
        String poller = caller(allow("swf:PollForDecisionTask", condition("StringEquals", TASK_LIST, "own")));

        swf(poller, "PollForDecisionTask", next + "\"taskList\": {\"name\": \"own\"}").statusCode(400)
                .body(containsString("Invalid token"));
        domain = domain();
        swf(root(), "PollForDecisionTask", next + "\"taskList\": {\"name\": \"other\"}").statusCode(400)
                .body(containsString("Invalid token"));
        domain = other;
        swf(root(), "PollForDecisionTask", next + "\"taskList\": {\"name\": \"other\"}").statusCode(200)
                .body("events", hasSize(1));
    }

    @Test
    void onlyTheWorkflowTypeAndTheTagsAllowedAreStarted() {
        type(root(), "orders", "2").statusCode(200);
        // The guide's examples: "An actor with the previous constraints can run only version2 of workflow1", and a
        // policy that "ensures that only some_ok_tag or another_ok_tag are allowed".
        String starter = caller(allow("swf:StartWorkflowExecution", """
                {"StringEquals": {"swf:workflowType.name": "orders", "swf:workflowType.version": "1"},
                 "StringEqualsIfExists": {"swf:tagList.member.0": ["some_ok_tag", "another_ok_tag"],
                                          "swf:taskList.name": "own"},
                 "Null": {"swf:tagList.member.1": "true"}}"""));

        start(starter, "a", ORDERS).statusCode(200);
        start(starter, "b", ORDERS + ", \"tagList\": [\"another_ok_tag\"], \"taskList\": {\"name\": \"own\"}")
                .statusCode(200);
        for (String refused : new String[] {ORDERS.replace("\"1\"", "\"2\""),
                ORDERS + ", \"tagList\": [\"any\"]", ORDERS + ", \"tagList\": [\"some_ok_tag\", \"any\"]",
                ORDERS + ", \"taskList\": {\"name\": \"other\"}"}) {
            assertRefused(start(starter, "c", refused), "StartWorkflowExecution");
        }
        start(starter, "c", ORDERS + ", \"tagList\": [\"some_ok_tag\", null, \"any\"]").statusCode(400)
                .body(containsString("tagList.2.member"));
        start(starter, "c", ORDERS + ", \"tagList\": [\"some_ok_tag\", [], \"any\"]").statusCode(400)
                .body(containsString("tagList.2.member"));
    }

    @Test
    void eachOfTheFiveTagsHasAKeyOfItsOwn() {
        String starter = caller(statement("Allow", "*", "*"),
                deny("swf:StartWorkflowExecution", condition("StringEquals", "swf:tagList.member.4", "secret")));

        start(starter, "a", ORDERS + ", \"tagList\": [\"secret\", \"b\", \"c\", \"d\", \"e\"]").statusCode(200);
        assertRefused(start(starter, "b", ORDERS + ", \"tagList\": [\"a\", \"b\", \"c\", \"d\", \"secret\"]"),
                "StartWorkflowExecution");
        start(starter, "b", ORDERS + ", \"tagList\": [\"a\", \"b\", \"c\", \"d\", \"e\", \"secret\"]").statusCode(400)
                .body(containsString("less than or equal to 5"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"ListOpenWorkflowExecutions", "CountOpenWorkflowExecutions", "ListClosedWorkflowExecutions",
            "CountClosedWorkflowExecutions"})
    void executionsAreReadOnlyThroughTheFilterAllowed(String action) {
        String since = "\"startTimeFilter\": {\"oldestDate\": 0}";
        String byType = caller(allow("swf:*", """
                {"StringEquals": {"swf:typeFilter.name": "orders", "swf:typeFilter.version": "1"}}"""));
        String byVersion = caller(allow("swf:*", condition("StringEquals", "swf:typeFilter.version", "1")));
        String byTag = caller(allow("swf:*", condition("StringEquals", "swf:tagFilter.tag", "public")));

        assertRefused(swf(byType, action, since), action);
        assertRefused(swf(byType, action, since + ", \"typeFilter\": {\"name\": \"orders\"}"), action);
        swf(byType, action, since + ", \"typeFilter\": {\"name\": \"orders\", \"version\": \"1\"}").statusCode(200);
        assertRefused(swf(byTag, action, since + ", \"tagFilter\": {\"tag\": \"secret\"}"), action);
        swf(byTag, action, since + ", \"tagFilter\": {\"tag\": \"public\"}").statusCode(200);
        swf(byVersion, action, since + ", \"typeFilter\": {\"version\": \"1\"}").statusCode(400)
                .body(containsString("typeFilter.name"));
    }

    @Test
    void typesAreRegisteredAndRetiredByNameVersionAndTaskList() {
        String owner = caller(allow("swf:RegisterWorkflowType", """
                {"StringLike": {"swf:name": "team-*", "swf:version": "1*"},
                 "StringEqualsIfExists": {"swf:defaultTaskList.name": "orders"}}"""),
                allow("swf:*WorkflowType", condition("StringLike", "swf:workflowType.name", "team-*")),
                allow("swf:*ActivityType", condition("StringEquals", "swf:activityType.version", "1")));

        type(owner, "team-a", "1.0").statusCode(200);
        assertRefused(type(owner, "billing", "1.0"), "RegisterWorkflowType");
        assertRefused(type(owner, "team-a", "2.0"), "RegisterWorkflowType");
        assertRefused(swf(owner, "RegisterWorkflowType",
                "\"name\": \"team-b\", \"version\": \"1\", \"defaultTaskList\": {\"name\": \"other\"}"),
                "RegisterWorkflowType");

        String mine = "\"workflowType\": {\"name\": \"team-a\", \"version\": \"1.0\"}";
        for (String action : new String[] {"DescribeWorkflowType", "DeprecateWorkflowType", "UndeprecateWorkflowType",
                "DeprecateWorkflowType", "DeleteWorkflowType"}) {
            assertRefused(swf(owner, action, ORDERS), action);
            swf(owner, action, mine).statusCode(200);
        }
        swf(root(), "RegisterActivityType", "\"name\": \"charge\", \"version\": \"1\"").statusCode(200);
        String charge = "\"activityType\": {\"name\": \"charge\", \"version\": \"%s\"}";
        assertRefused(swf(owner, "DescribeActivityType", charge.formatted("2")), "DescribeActivityType");
        swf(owner, "DescribeActivityType", charge.formatted("1")).statusCode(200);
    }

    private String domain() {
        String name = EnforcementFixtures.uniqueName("swf-keys-");
        call(root(), "RegisterDomain", """
                {"name": "%s", "workflowExecutionRetentionPeriodInDays": "1"}""".formatted(name)).statusCode(200);
        cleanup.register(() -> call(root(), "DeprecateDomain", "{\"name\": \"" + name + "\"}"));
        return name;
    }

    private ValidatableResponse type(String caller, String name, String version) {
        return swf(caller, "RegisterWorkflowType", """
                "name": "%s", "version": "%s", "defaultTaskList": {"name": "orders"},
                "defaultTaskStartToCloseTimeout": "30", "defaultExecutionStartToCloseTimeout": "300",
                "defaultChildPolicy": "TERMINATE\"""".formatted(name, version));
    }

    private ValidatableResponse start(String caller, String workflow, String members) {
        return swf(caller, "StartWorkflowExecution", "\"workflowId\": \"" + workflow + "\", " + members);
    }

    /** A request on the domain with these members. */
    private ValidatableResponse swf(String caller, String action, String members) {
        return call(caller, action, "{\"domain\": \"" + domain + "\", " + members + "}");
    }

    private ValidatableResponse call(String caller, String action, String body) {
        return given().port(baseUri.getPort()).header("Authorization", caller)
                .header("X-Amz-Target", "SimpleWorkflowService." + action)
                .contentType("application/x-amz-json-1.0").body(body).post("/").then();
    }

    private String caller(String... statements) {
        String name = EnforcementFixtures.uniqueName("swf-keys-");
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), name, "inline",
                policyOf(String.join(",", statements)));
        return auth(key, "swf");
    }

    private static String allow(String action, String condition) {
        return on("Allow", action, condition);
    }

    private static String deny(String action, String condition) {
        return on("Deny", action, condition);
    }

    private static String on(String effect, String action, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":"
                + condition + "}";
    }

    private static String root() {
        return auth(ACCOUNT, "swf");
    }

    private static void assertRefused(ValidatableResponse response, String action) {
        response.statusCode(400).body(containsString("is not authorized to perform: swf:" + action));
    }
}
