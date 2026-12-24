package io.floci.aws.services.emrserverless;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EmrServerlessRequests.tagsPath;
import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.SignedRestRequests.denied;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

/**
 * EMR Serverless requests are checked against the caller's policies through its generated routes, at the model's
 * paths, although its route filter moves them onto an internal prefix: as the action of the operation each route
 * names, on the application its path names ({@code arn:aws:emr-serverless:<region>:<account>:/applications/<id>}). A
 * request sent to the prefix itself is checked as the same route.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class EmrServerlessIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    private final AwsRequestSigner admin = AwsRequestSigner.signedAs("test", "test", "emr-serverless");

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    KmsService kms;

    @Test
    void callerWithoutPermissionsIsRefusedBeforeAnApplicationIsCreated() throws Exception {
        String name = "iam-none-" + UUID.randomUUID().toString().substring(0, 8);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-")) {
            denied(send(user.signer("emr-serverless"), "POST", "/applications", application(name)),
                    "emr-serverless:CreateApplication");
            denied(send(user.signer("emr-serverless"), "GET", "/applications", null),
                    "emr-serverless:ListApplications");
        }
        send(admin, "GET", "/applications", null).then().statusCode(200).body(not(containsString(name)));
    }

    @Test
    void anApplicationScopedAllowReadsThatApplicationAndRefusesAnother() throws Exception {
        String allowed = createApplication();
        String other = createApplication();
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-", "access",
                allow("\"emr-serverless:GetApplication\"", applicationArn(allowed)))) {
            send(user.signer("emr-serverless"), "GET", "/applications/" + allowed, null).then().statusCode(200)
                    .body("application.applicationId", equalTo(allowed));
            denied(send(user.signer("emr-serverless"), "GET", "/applications/" + other, null),
                    "emr-serverless:GetApplication");
            denied(send(user.signer("emr-serverless"), "DELETE", "/applications/" + allowed, null),
                    "emr-serverless:DeleteApplication");
            send(user.signer("emr-serverless"), "GET", "/_emrserverless/applications/" + allowed, null).then()
                    .statusCode(200).body("application.applicationId", equalTo(allowed));
            denied(send(user.signer("emr-serverless"), "GET", "/_emrserverless/applications/" + other, null),
                    "emr-serverless:GetApplication");
        } finally {
            send(admin, "DELETE", "/applications/" + allowed, null).then().statusCode(200);
            send(admin, "DELETE", "/applications/" + other, null).then().statusCode(200);
        }
    }

    /** Tags a create sends are checked as {@code emr-serverless:TagResource} too, as AWS checks them. */
    @Test
    void tagsOnACreateNeedTagResourceToo() throws Exception {
        String name = "iam-tags-" + UUID.randomUUID().toString().substring(0, 8);
        String tagged = application(name).replace("\"type\":\"SPARK\"", "\"type\":\"SPARK\",\"tags\":{\"team\":\"data\"}");
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-", "create", allow(
                "\"emr-serverless:CreateApplication\"", "*"))) {
            denied(send(user.signer("emr-serverless"), "POST", "/applications", tagged), "emr-serverless:TagResource");
        }
        send(admin, "GET", "/applications", null).then().statusCode(200).body(not(containsString(name)));
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-", "create", allow(
                "[\"emr-serverless:CreateApplication\",\"emr-serverless:TagResource\"]", "*"))) {
            String id = send(user.signer("emr-serverless"), "POST", "/applications", tagged).then().statusCode(200)
                    .extract().path("applicationId");
            send(admin, "DELETE", "/applications/" + id, null).then().statusCode(200);
        }
    }

    /** A job run's execution role is checked as {@code iam:PassRole} before the run starts. */
    @Test
    void aJobRunsExecutionRoleNeedsPassRole() throws Exception {
        String application = createApplication();
        String role = "arn:aws:iam::000000000000:role/emrs-job-" + UUID.randomUUID().toString().substring(0, 8);
        String run = "{\"clientToken\":\"" + UUID.randomUUID() + "\",\"executionRoleArn\":\"" + role
                + "\",\"jobDriver\":{\"sparkSubmit\":{\"entryPoint\":\"s3://bucket/job.py\"}}}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-", "run", allow(
                "\"emr-serverless:StartJobRun\"", applicationArn(application)))) {
            denied(send(user.signer("emr-serverless"), "POST", "/applications/" + application + "/jobruns", run),
                    "iam:PassRole");
        } finally {
            send(admin, "DELETE", "/applications/" + application, null).then().statusCode(200);
        }
    }

    /** The configuration naming a key, the application's or the run's own, and each action its user needs. */
    static Stream<Arguments> configurationsNamingAKey() {
        List<String> logs = List.of("kms:GenerateDataKey", "kms:Decrypt");
        String s3 = "\"monitoringConfiguration\":{\"s3MonitoringConfiguration\":"
                + "{\"logUri\":\"s3://logs/\",\"encryptionKeyArn\":\"%s\"}}";
        String disk = "\"diskEncryptionConfiguration\":{\"encryptionKeyArn\":\"%s\","
                + "\"encryptionContext\":{\"team\":\"data\"}}";
        List<String> disks = List.of("kms:DescribeKey", "kms:GenerateDataKey", "kms:Decrypt");
        return Stream.of(Arguments.of("", s3, logs), Arguments.of(s3, "", logs),
                Arguments.of("", "\"monitoringConfiguration\":{\"managedPersistenceMonitoringConfiguration\":"
                        + "{\"encryptionKeyArn\":\"%s\"}}", logs),
                Arguments.of("", "\"monitoringConfiguration\":{\"cloudWatchLoggingConfiguration\":"
                        + "{\"enabled\":true,\"encryptionKeyArn\":\"%s\"}}", logs),
                Arguments.of("", disk, disks), Arguments.of(disk, "", disks));
    }

    /**
     * "If the user who submits the job lacks the KMS key permissions, EMR Serverless rejects the job run submission":
     * one refused leaves the application as it was, without a run and not started.
     */
    @ParameterizedTest
    @MethodSource("configurationsNamingAKey")
    void aJobRunIsSubmittedOnlyByAUserWhoMayUseTheKeyItNames(String ofApplication, String ofRun,
                                                              List<String> actions) throws Exception {
        String key = createKey();
        String application = createApplication(ofApplication.formatted(key));
        String run = jobRun(ofRun.formatted(key));
        String runs = "/applications/" + application + "/jobruns";
        String submit = statement("[\"emr-serverless:StartJobRun\",\"iam:PassRole\"]", "*", "");
        try {
            for (String action : actions) {
                String others = actions.stream().filter(other -> !other.equals(action))
                        .map(other -> "\"" + other + "\"").collect(Collectors.joining(",", "[", "]"));
                try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-", "run",
                        policy(submit, statement(others, key, "")))) {
                    denied(send(user.signer("emr-serverless"), "POST", runs, run), action);
                }
            }
            send(admin, "GET", runs, null).then().statusCode(200).body("jobRuns.size()", equalTo(0));
            send(admin, "GET", "/applications/" + application, null).then().statusCode(200)
                    .body("application.state", equalTo("CREATED"));

            String via = "\"kms:ViaService\":\"emr-serverless.us-east-1.amazonaws.com\"";
            String all = actions.stream().map(each -> "\"" + each + "\"").collect(Collectors.joining(",", "[", "]"));
            try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-", "run",
                    policy(submit, statement(all, key, ",\"Condition\":{\"StringEquals\":{" + via + "}}")))) {
                send(user.signer("emr-serverless"), "POST", runs, run).then().statusCode(200);
            }
        } finally {
            send(admin, "POST", "/applications/" + application + "/stop", "{}").then().statusCode(200);
            send(admin, "DELETE", "/applications/" + application, null).then().statusCode(200);
        }
    }

    /** The key of the workers' disks is asked for with the encryption context the run gives. */
    @Test
    void aDiskKeyLimitedToAnEncryptionContextIsUsedByARunGivingThatOne() throws Exception {
        String key = createKey();
        String application = createApplication();
        String runs = "/applications/" + application + "/jobruns";
        String disk = "\"diskEncryptionConfiguration\":{\"encryptionKeyArn\":\"" + key + "\"%s}";
        String team = ",\"encryptionContext\":{\"team\":\"%s\"}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-", "run", policy(
                statement("[\"emr-serverless:StartJobRun\",\"iam:PassRole\"]", "*", ""),
                statement("\"kms:DescribeKey\"", key, ""),
                statement("[\"kms:GenerateDataKey\",\"kms:Decrypt\"]", key,
                        ",\"Condition\":{\"StringEquals\":{\"kms:EncryptionContext:team\":\"data\"}}")))) {
            for (String other : List.of("", team.formatted("web"))) {
                denied(send(user.signer("emr-serverless"), "POST", runs, jobRun(disk.formatted(other))),
                        "kms:GenerateDataKey");
            }
            send(user.signer("emr-serverless"), "POST", runs, jobRun(disk.formatted(team.formatted("data")))).then()
                    .statusCode(200);
        } finally {
            send(admin, "POST", "/applications/" + application + "/stop", "{}").then().statusCode(200);
            send(admin, "DELETE", "/applications/" + application, null).then().statusCode(200);
        }
    }

    /**
     * An {@code aws:ResourceTag} condition reads the tags EMR Serverless holds on the application a request names, as
     * TagResource leaves them, so an allow on one team's tag lets the caller read that team's application and not
     * another's.
     */
    @Test
    void aResourceTagConditionReadsTheTagsOfTheApplication() throws Exception {
        String tagged = createApplication();
        String other = createApplication();
        send(admin, "POST", tagsPath(applicationArn(tagged)), "{\"tags\":{\"team\":\"data\"}}").then()
                .statusCode(200);
        send(admin, "POST", tagsPath(applicationArn(other)), "{\"tags\":{\"team\":\"web\"}}").then()
                .statusCode(200);
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-", "access",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                        + "\"Action\":\"emr-serverless:GetApplication\",\"Resource\":\"*\","
                        + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"data\"}}}]}")) {
            send(user.signer("emr-serverless"), "GET", "/applications/" + tagged, null).then().statusCode(200);
            denied(send(user.signer("emr-serverless"), "GET", "/applications/" + other, null),
                    "emr-serverless:GetApplication");
        } finally {
            send(admin, "DELETE", "/applications/" + tagged, null).then().statusCode(200);
            send(admin, "DELETE", "/applications/" + other, null).then().statusCode(200);
        }
    }

    /**
     * A GetDashboardForJobRun setting {@code accessSystemProfileLogs} needs emr-serverless:AccessSystemProfileLogs on
     * the job run beside its own action, as the Service Reference lists the action for the operation and botocore names
     * the query's flag after it; one leaving it unset needs only its own. The checks run before the run is looked up,
     * so a caller they allow is told the run does not exist.
     */
    @Test
    void aDashboardWithSystemProfileLogsNeedsAccessSystemProfileLogs() throws Exception {
        String application = createApplication();
        String dashboard = "/applications/" + application + "/jobruns/00missing/dashboard";
        String profile = dashboard + "?accessSystemProfileLogs=true";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "emrs-iam-", "dashboard",
                allow("\"emr-serverless:GetDashboardForJobRun\"", "*"));
             SignedIamUsers.User profiled = SignedIamUsers.createUser(endpoint, "emrs-iam-", "dashboard",
                allow("[\"emr-serverless:GetDashboardForJobRun\",\"emr-serverless:AccessSystemProfileLogs\"]",
                        applicationArn(application) + "/jobruns/*"))) {
            denied(send(user.signer("emr-serverless"), "GET", profile, null),
                    "emr-serverless:AccessSystemProfileLogs");
            send(user.signer("emr-serverless"), "GET", dashboard, null).then().statusCode(404)
                    .body(containsString("ResourceNotFoundException"));
            send(profiled.signer("emr-serverless"), "GET", profile, null).then().statusCode(404)
                    .body(containsString("ResourceNotFoundException"));
        } finally {
            send(admin, "DELETE", "/applications/" + application, null).then().statusCode(200);
        }
    }

    private String createKey() {
        return RequestScopes.callAs(ACCOUNT, REGION, () -> kms.createKey("a job run's", REGION).getArn());
    }

    /** A run whose configuration overrides are {@code overrides}, none where that is empty. */
    private static String jobRun(String overrides) {
        return "{\"clientToken\":\"" + UUID.randomUUID() + "\",\"executionRoleArn\":"
                + "\"arn:aws:iam::000000000000:role/emrs-job\",\"configurationOverrides\":{" + overrides
                + "},\"jobDriver\":{\"sparkSubmit\":{\"entryPoint\":\"s3://bucket/job.py\"}}}";
    }

    private static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private static String statement(String actions, String resource, String condition) {
        return "{\"Effect\":\"Allow\",\"Action\":" + actions + ",\"Resource\":\"" + resource + "\"" + condition + "}";
    }

    private String createApplication() throws Exception {
        return createApplication("");
    }

    /** An application having the members {@code configuration} gives beside those each needs. */
    private String createApplication(String configuration) throws Exception {
        String request = application("iam-" + UUID.randomUUID().toString().substring(0, 8));
        if (!configuration.isEmpty()) {
            request = request.substring(0, request.length() - 1) + "," + configuration + "}";
        }
        return send(admin, "POST", "/applications", request).then().statusCode(200).extract().path("applicationId");
    }

    private static String application(String name) {
        return "{\"name\":\"" + name + "\",\"releaseLabel\":\"emr-6.6.0\",\"type\":\"SPARK\",\"clientToken\":\""
                + UUID.randomUUID() + "\"}";
    }

    private static String applicationArn(String id) {
        return "arn:aws:emr-serverless:us-east-1:000000000000:/applications/" + id;
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body) throws Exception {
        return SignedRestRequests.send(endpoint, signer, method, path, body, "application/json");
    }
}
