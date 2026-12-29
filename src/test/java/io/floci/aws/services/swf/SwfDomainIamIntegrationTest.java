package io.floci.aws.services.swf;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.swf.SwfClient;
import software.amazon.awssdk.services.swf.model.Decision;
import software.amazon.awssdk.services.swf.model.HistoryEvent;
import software.amazon.awssdk.services.swf.model.SwfException;

import java.net.URI;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SwfDomainIamIntegrationTest {

    @TestHTTPResource
    URI endpoint;

    @Test
    void aDomainGrantLetsASignedClientStartAndSignalOnlyInThatDomain() throws Exception {
        String domain = "scoped-" + UUID.randomUUID();
        try (SwfClient admin = client("test", "test")) {
            register(admin, domain);
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "swf-domain-", "workflow",
                    policy("Allow", domainArn(domain)));
                 SwfClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
                String run = actor.startWorkflowExecution(request -> request.domain(domain).workflowId("orders")
                        .workflowType(type -> type.name("orders").version("1"))).runId();
                assertFalse(run.isBlank());
                try {
                    actor.signalWorkflowExecution(request -> request.domain(domain).workflowId("orders")
                            .runId(run).signalName("ready"));
                    assertTrue(admin.getWorkflowExecutionHistory(request -> request.domain(domain)
                                    .execution(execution -> execution.workflowId("orders").runId(run)))
                            .events().stream().anyMatch(event -> "WorkflowExecutionSignaled".equals(event.eventTypeAsString())));
                    SwfException denied = assertThrows(SwfException.class, () ->
                            actor.startWorkflowExecution(request -> request.domain(domain + "-other").workflowId("orders")
                                    .workflowType(type -> type.name("orders").version("1"))));
                    assertTrue(denied.getMessage().contains("not authorized"));
                    assertThrows(SwfException.class, () -> actor.listDomains(request -> request.registrationStatus("REGISTERED")));
                } finally {
                    admin.terminateWorkflowExecution(request -> request.domain(domain).workflowId("orders").runId(run));
                }
            } finally {
                admin.deprecateDomain(request -> request.name(domain));
            }
        }
    }

    @Test
    void aDomainDenyOverridesAWildcardGrantBeforeTheWorkflowStarts() throws Exception {
        String domain = "denied-" + UUID.randomUUID();
        try (SwfClient admin = client("test", "test")) {
            register(admin, domain);
            String policy = """
                    {"Version":"2012-10-17","Statement":[
                      {"Effect":"Allow","Action":"swf:*","Resource":"*"},
                      {"Effect":"Deny","Action":"swf:*","Resource":"%s"}]}""".formatted(domainArn(domain));
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "swf-denied-", "workflow", policy);
                 SwfClient actor = client(user.accessKeyId(), user.secretAccessKey())) {
                SwfException denied = assertThrows(SwfException.class, () ->
                        actor.startWorkflowExecution(request -> request.domain(domain).workflowId("must-not-start")
                                .workflowType(type -> type.name("orders").version("1"))));
                assertTrue(denied.getMessage().contains("not authorized"));
                assertEquals(0, admin.countOpenWorkflowExecutions(request -> request.domain(domain)
                        .startTimeFilter(filter -> filter.oldestDate(Instant.EPOCH))).count());
            } finally {
                admin.deprecateDomain(request -> request.name(domain));
            }
        }
    }

    @Test
    void aTaskIsAnsweredOnlyWithAGrantOnTheDomainItIsIn() throws Exception {
        String domain = "tasks-" + UUID.randomUUID();
        try (SwfClient admin = client("test", "test")) {
            register(admin, domain);
            admin.registerActivityType(request -> request.domain(domain).name("charge").version("1")
                    .defaultTaskList(list -> list.name("charge")).defaultTaskHeartbeatTimeout("NONE")
                    .defaultTaskScheduleToStartTimeout("NONE").defaultTaskStartToCloseTimeout("NONE")
                    .defaultTaskScheduleToCloseTimeout("NONE"));
            String run = admin.startWorkflowExecution(request -> request.domain(domain).workflowId("orders")
                    .workflowType(type -> type.name("orders").version("1"))).runId();
            try (SignedIamUsers.User worker = SignedIamUsers.createUser(endpoint, "swf-worker-", "workflow",
                         policy("Allow", domainArn(domain)));
                 SignedIamUsers.User other = SignedIamUsers.createUser(endpoint, "swf-other-", "workflow",
                         policy("Allow", domainArn(domain + "-other")));
                 SwfClient own = client(worker.accessKeyId(), worker.secretAccessKey());
                 SwfClient elsewhere = client(other.accessKeyId(), other.secretAccessKey())) {
                String decision = own.pollForDecisionTask(request -> request.domain(domain)
                        .taskList(list -> list.name("orders"))).taskToken();
                Decision charge = Decision.builder().decisionType("ScheduleActivityTask")
                        .scheduleActivityTaskDecisionAttributes(task -> task.activityId("charge-1")
                                .activityType(type -> type.name("charge").version("1"))).build();
                assertNotAuthorized(domain, () -> elsewhere.respondDecisionTaskCompleted(request ->
                        request.taskToken(decision).decisions(charge)));
                own.respondDecisionTaskCompleted(request -> request.taskToken(decision).decisions(charge));

                String activity = own.pollForActivityTask(request -> request.domain(domain)
                        .taskList(list -> list.name("charge"))).taskToken();
                assertNotAuthorized(domain, () -> elsewhere.recordActivityTaskHeartbeat(request ->
                        request.taskToken(activity)));
                assertNotAuthorized(domain, () -> elsewhere.respondActivityTaskCompleted(request ->
                        request.taskToken(activity)));
                assertFalse(own.recordActivityTaskHeartbeat(request -> request.taskToken(activity)).cancelRequested());
                own.respondActivityTaskCompleted(request -> request.taskToken(activity).result("done"));
            } finally {
                admin.terminateWorkflowExecution(request -> request.domain(domain).workflowId("orders").runId(run));
                admin.deprecateDomain(request -> request.name(domain));
            }
        }
    }

    /** "Your policy can express permissions for the members of this API in the same way as the regular API." */
    @Test
    void aDecisionIsCheckedAsAnActionOfItsOwn() throws Exception {
        try (SwfClient admin = client("test", "test"); Domain domain = new Domain(admin)) {
            Decision timer = Decision.builder().decisionType("StartTimer").startTimerDecisionAttributes(started ->
                    started.timerId("t").startToFireTimeout("60")).build();
            Decision marker = Decision.builder().decisionType("RecordMarker")
                    .recordMarkerDecisionAttributes(recorded -> recorded.markerName("m")).build();
            Decision complete = Decision.builder().decisionType("CompleteWorkflowExecution").build();

            assertEquals(List.of("StartTimerFailed refused", "MarkerRecorded",
                            "CompleteWorkflowExecutionFailed refused", "DecisionTaskScheduled"),
                    domain.answered(allow("swf:RecordMarker", domain.arn(), "{}"), timer, marker, complete));
            assertEquals(List.of("StartTimerFailed refused", "DecisionTaskScheduled"),
                    domain.answered(allow("swf:StartTimer", domain.arn() + "-other", "{}"), timer));
            String allButTimers = allow("swf:*", "*", "{}") + ", " + statement("Deny", "swf:StartTimer",
                    domain.arn(), "{}");
            assertEquals(List.of("StartTimerFailed refused", "MarkerRecorded", "CompleteWorkflowExecutionFailed",
                    "DecisionTaskScheduled"), domain.answered(allButTimers, timer, marker, complete));
            assertEquals(List.of("MarkerRecorded", "WorkflowExecutionCompleted"),
                    domain.answered(allButTimers, marker, complete));
        }
    }

    /** "The aws:SourceIP, aws:UserAgent, and aws:SecureTransport keys are not available for the pseudo API." */
    @Test
    void aDecisionIsCheckedWithoutTheKeysOfItsConnection() throws Exception {
        try (SwfClient admin = client("test", "test"); Domain domain = new Domain(admin)) {
            Decision marker = Decision.builder().decisionType("RecordMarker")
                    .recordMarkerDecisionAttributes(recorded -> recorded.markerName("m")).build();
            for (String condition : List.of("{\"Bool\": {\"aws:SecureTransport\": \"false\"}}",
                    "{\"IpAddress\": {\"aws:SourceIp\": \"0.0.0.0/0\"}}",
                    "{\"StringLike\": {\"aws:UserAgent\": \"*\"}}")) {
                assertEquals(List.of("RecordMarkerFailed refused", "DecisionTaskScheduled"),
                        domain.answered(allow("swf:RecordMarker", "*", condition), marker), condition);
            }
        }
    }

    @Test
    void aDecisionIsConstrainedByItsParameters() throws Exception {
        try (SwfClient admin = client("test", "test"); Domain domain = new Domain(admin)) {
            for (String activity : List.of("charge", "refund")) {
                admin.registerActivityType(request -> request.domain(domain.name()).name(activity).version("1")
                        .defaultTaskList(list -> list.name("own")).defaultTaskHeartbeatTimeout("NONE")
                        .defaultTaskScheduleToStartTimeout("NONE").defaultTaskStartToCloseTimeout("NONE")
                        .defaultTaskScheduleToCloseTimeout("NONE"));
            }
            String scheduler = allow("swf:ScheduleActivityTask", domain.arn(), """
                    {"StringEquals": {"swf:activityType.name": "charge"},
                     "StringEqualsIfExists": {"swf:taskList.name": "own"}}""");
            assertEquals(List.of("ActivityTaskScheduled", "ActivityTaskScheduled", "ScheduleActivityTaskFailed refused",
                            "ScheduleActivityTaskFailed refused", "DecisionTaskScheduled"),
                    domain.answered(scheduler, schedule("a", "charge", null), schedule("b", "charge", "own"),
                            schedule("c", "charge", "other"), schedule("d", "refund", null)));

            String starter = allow("swf:StartChildWorkflowExecution", domain.arn(), """
                    {"StringEquals": {"swf:workflowType.name": "orders", "swf:workflowType.version": "1",
                                      "swf:tagList.member.0": "some_ok_tag"},
                     "Null": {"swf:tagList.member.1": "true"}}""");
            assertEquals(List.of("StartChildWorkflowExecutionInitiated", "ChildWorkflowExecutionStarted",
                            "StartChildWorkflowExecutionFailed refused", "StartChildWorkflowExecutionFailed refused",
                            "DecisionTaskScheduled"),
                    domain.answered(starter, child("some_ok_tag"), child("any"), child("some_ok_tag", "any")));
            SwfException sixTags = assertThrows(SwfException.class, () ->
                    domain.answered(starter, child("some_ok_tag", "b", "c", "d", "e", "f")));
            assertTrue(sixTags.getMessage().contains("less than or equal to 5"), sixTags.getMessage());

            for (String key : List.of("swf:workflowType.version", "swf:workflowTypeVersion")) {
                String renewer = allow("swf:ContinueAsNewWorkflowExecution", domain.arn(),
                        "{\"StringEqualsIfExists\": {\"" + key + "\": \"1\"}}");
                assertEquals(List.of("ContinueAsNewWorkflowExecutionFailed refused", "DecisionTaskScheduled"),
                        domain.answered(renewer, renew("2")), key);
                assertEquals(List.of("WorkflowExecutionContinuedAsNew"), domain.answered(renewer, renew("1")), key);
            }
        }
    }

    private static Decision schedule(String id, String activity, String taskList) {
        return Decision.builder().decisionType("ScheduleActivityTask").scheduleActivityTaskDecisionAttributes(task -> {
            task.activityId(id).activityType(type -> type.name(activity).version("1"));
            if (taskList != null) {
                task.taskList(list -> list.name(taskList));
            }
        }).build();
    }

    private static Decision child(String... tags) {
        return Decision.builder().decisionType("StartChildWorkflowExecution")
                .startChildWorkflowExecutionDecisionAttributes(child -> child.workflowId("child-" + UUID.randomUUID())
                        .workflowType(type -> type.name("orders").version("1")).tagList(tags)
                        .taskList(list -> list.name("children"))).build();
    }

    private static Decision renew(String version) {
        return Decision.builder().decisionType("ContinueAsNewWorkflowExecution")
                .continueAsNewWorkflowExecutionDecisionAttributes(next -> next.workflowTypeVersion(version)).build();
    }

    /** A new domain with a workflow type, retired when closed. */
    private final class Domain implements AutoCloseable {

        private final SwfClient admin;
        private final String name = "decisions-" + UUID.randomUUID();

        private Domain(SwfClient admin) {
            this.admin = admin;
            register(admin, name);
        }

        private String name() {
            return name;
        }

        private String arn() {
            return domainArn(name);
        }

        /**
         * The events that follow when a decider with {@code statements}, beside a grant to answer, answers the task of
         * a new execution with {@code decisions}: each by its type, and whether the policies refused the decision.
         */
        private List<String> answered(String statements, Decision... decisions) throws Exception {
            String workflow = "w-" + UUID.randomUUID();
            String run = admin.startWorkflowExecution(request -> request.domain(name).workflowId(workflow)
                    .workflowType(type -> type.name("orders").version("1"))).runId();
            String policy = """
                    {"Version":"2012-10-17","Statement":[%s, %s]}""".formatted(
                    allow("swf:RespondDecisionTaskCompleted", arn(), "{}"), statements);
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "swf-decider-", "workflow", policy);
                 SwfClient decider = client(user.accessKeyId(), user.secretAccessKey())) {
                String task = admin.pollForDecisionTask(request -> request.domain(name)
                        .taskList(list -> list.name("orders"))).taskToken();
                decider.respondDecisionTaskCompleted(request -> request.taskToken(task).decisions(decisions));
                List<HistoryEvent> events = admin.getWorkflowExecutionHistory(request -> request.domain(name)
                        .execution(execution -> execution.workflowId(workflow).runId(run))).events();
                return events.stream().skip(4).map(event -> event.eventTypeAsString()
                        + (event.toString().contains("OPERATION_NOT_PERMITTED") ? " refused" : "")).toList();
            } finally {
                admin.listOpenWorkflowExecutions(request -> request.domain(name)
                                .startTimeFilter(filter -> filter.oldestDate(Instant.EPOCH))).executionInfos()
                        .forEach(open -> admin.terminateWorkflowExecution(request -> request.domain(name)
                                .workflowId(open.execution().workflowId()).runId(open.execution().runId())
                                .childPolicy("ABANDON")));
            }
        }

        @Override
        public void close() {
            admin.deprecateDomain(request -> request.name(name));
        }
    }

    private static String allow(String action, String resource, String condition) {
        return statement("Allow", action, resource, condition);
    }

    private static String statement(String effect, String action, String resource, String condition) {
        return """
                {"Effect":"%s","Action":"%s","Resource":"%s","Condition":%s}""".formatted(effect, action, resource,
                condition);
    }

    private static void assertNotAuthorized(String domain, Executable call) {
        SwfException refused = assertThrows(SwfException.class, call);
        assertTrue(refused.getMessage().contains("on resource: " + domainArn(domain)), refused.getMessage());
    }

    private SwfClient client(String accessKey, String secret) {
        return SwfClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(accessKey, secret)))
                .build();
    }

    private static void register(SwfClient admin, String domain) {
        admin.registerDomain(request -> request.name(domain).workflowExecutionRetentionPeriodInDays("1"));
        admin.registerWorkflowType(request -> request.domain(domain).name("orders").version("1")
                .defaultTaskList(list -> list.name("orders")).defaultTaskStartToCloseTimeout("30")
                .defaultExecutionStartToCloseTimeout("300").defaultChildPolicy("TERMINATE"));
    }

    private static String domainArn(String domain) {
        return "arn:aws:swf:us-east-1:000000000000:/domain/" + domain;
    }

    private static String policy(String effect, String resource) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"%s","Action":"swf:*","Resource":"%s"}]}""".formatted(effect, resource);
    }
}
