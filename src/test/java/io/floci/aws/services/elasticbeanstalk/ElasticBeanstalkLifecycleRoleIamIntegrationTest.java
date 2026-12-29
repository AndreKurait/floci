package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * With IAM enforcement on: who may give an application's lifecycle settings a role, and what is deleted as it, who may
 * create a version from a source and delete it, and who may give an environment an operations role.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ElasticBeanstalkLifecycleRoleIamIntegrationTest {

    private static final String BEANSTALK = "elasticbeanstalk.amazonaws.com";
    private static final String SERVICE_ROLE = "ResourceLifecycleConfig.ServiceRole";
    private static final String COUNT_RULE = "ResourceLifecycleConfig.VersionLifecycleConfig.MaxCountRule.";
    private static final String ANYTHING = statement("Allow", "*", "*");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = TestAccounts.randomId();

    @Test
    void theServiceRoleNeedsPassRole() {
        String role = "arn:aws:iam::" + account + ":role/lifecycle";
        String user = uniqueName("eb-");
        String caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user)
                .accessKeyId();

        allow(user, statement("Allow", "elasticbeanstalk:*", "*"));
        assertRoleRefused(create(caller, "refused", SERVICE_ROLE, role), role);
        create(caller, "shop").statusCode(200);
        assertRoleRefused(update(caller, SERVICE_ROLE, role), role);

        allow(user, statement("Allow", "elasticbeanstalk:*", "*") + "," + passRole(role, "ec2.amazonaws.com"));
        assertRoleRefused(create(caller, "refused", SERVICE_ROLE, role), role);
        assertRoleRefused(update(caller, SERVICE_ROLE, role), role);

        allow(user, statement("Allow", "elasticbeanstalk:*", "*") + "," + passRole(role, BEANSTALK));
        create(caller, "passed", SERVICE_ROLE, role).statusCode(200);
        update(caller, SERVICE_ROLE, role).statusCode(200);

        // Rules for the role that the application has pass none.
        allow(user, statement("Allow", "elasticbeanstalk:*", "*"));
        update(caller, COUNT_RULE + "Enabled", "true", COUNT_RULE + "MaxCount", "1").statusCode(200);
    }

    @Test
    void theOperationsRoleNeedsPassRole() {
        String role = "arn:aws:iam::" + account + ":role/operations";
        String user = uniqueName("eb-");
        String caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user)
                .accessKeyId();
        create(account, "shop").statusCode(200);

        allow(user, statement("Allow", "elasticbeanstalk:*", "*"));
        environment(caller, "plain").statusCode(200);
        assertOperationsRoleRefused(caller, role);

        allow(user, statement("Allow", "elasticbeanstalk:*", "*") + "," + passRole(role, "ec2.amazonaws.com"));
        assertOperationsRoleRefused(caller, role);
        assertEquals(List.of("plain"), environments("EnvironmentName"));
        assertEquals("", operationsRole("plain"));

        allow(user, statement("Allow", "elasticbeanstalk:*", "*") + "," + passRole(role, BEANSTALK));
        environment(caller, "passed", "OperationsRole", role).statusCode(200);
        associate(caller, role).statusCode(200);
        assertEquals(role, operationsRole("passed"));
        assertEquals(role, operationsRole("plain"));

        // Taking the role off passes none.
        allow(user, statement("Allow", "elasticbeanstalk:*", "*"));
        beanstalk(caller, "DisassociateEnvironmentOperationsRole", "EnvironmentName", "plain").statusCode(200);
        assertEquals("", operationsRole("plain"));
    }

    @Test
    void aRoleThatElasticBeanstalkMayAssumeDeletesTheVersionAndItsSource() {
        assertDeletes(serviceTrust(BEANSTALK), ANYTHING, List.of("v2", "v3"), 404);
    }

    @Test
    void theExternalIdOfTheDefaultServiceRoleIsSent() {
        assertDeletes(externalIdTrust("elasticbeanstalk"), ANYTHING, List.of("v2", "v3"), 404);
        assertDeletes(externalIdTrust("another"), ANYTHING, List.of("v1", "v2", "v3"), 200);
    }

    @Test
    void aRoleThatTrustsAnotherServiceDeletesNothing() {
        assertDeletes(serviceTrust("ec2.amazonaws.com"), ANYTHING, List.of("v1", "v2", "v3"), 200);
    }

    @Test
    void aRoleThatMayNotDeleteTheVersionKeepsIt() {
        assertDeletes(serviceTrust(BEANSTALK), ANYTHING + ","
                + statement("Deny", "elasticbeanstalk:DeleteApplicationVersion", "*"), List.of("v1", "v2", "v3"), 200);
    }

    @Test
    void aRoleThatMayNotDeleteTheSourceKeepsIt() {
        assertDeletes(serviceTrust(BEANSTALK), ANYTHING + "," + statement("Deny", "s3:DeleteObject", "*"),
                List.of("v2", "v3"), 200);
    }

    @Test
    void aCallerWhoDeletesAVersionWithItsSourceNeedsTheRightToTheSource() {
        String user = uniqueName("eb-");
        String caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user)
                .accessKeyId();
        String bucket = uniqueName("sources-");
        EnforcementFixtures.createBucket(cleanup, RestAssured.port, auth(account, "s3"), bucket);
        create(account, "shop").statusCode(200);
        String versions = statement("Allow", "elasticbeanstalk:*", "*");
        String read = statement("Allow", "s3:GetObject", "arn:aws:s3:::" + bucket + "/v1.zip");
        String delete = statement("Allow", "s3:DeleteObject", "arn:aws:s3:::" + bucket + "/v1.zip");

        allow(user, versions);
        assertSourceStays(caller, bucket, "s3:GetObject");
        allow(user, versions + "," + delete);
        assertSourceStays(caller, bucket, "s3:GetObject");
        allow(user, versions + "," + read);
        assertSourceStays(caller, bucket, "s3:DeleteObject");
        allow(user, versions + "," + read + "," + when(delete, "Bool", "aws:ViaAWSService", "false"));
        assertSourceStays(caller, bucket, "s3:DeleteObject");

        allow(user, versions + "," + read + "," + when(delete, "ForAnyValue:StringEquals", "aws:CalledVia", BEANSTALK));
        deleteWithSource(caller, bucket).statusCode(200);
        source("HEAD", bucket).statusCode(404);
    }

    @Test
    void aCallerWhoCreatesAVersionNeedsToReadItsSource() {
        String user = uniqueName("eb-");
        String caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user)
                .accessKeyId();
        String bucket = uniqueName("sources-");
        EnforcementFixtures.createBucket(cleanup, RestAssured.port, auth(account, "s3"), bucket);
        source("PUT", bucket).statusCode(200);
        create(account, "shop").statusCode(200);
        String versions = statement("Allow", "elasticbeanstalk:*", "*");
        String object = "arn:aws:s3:::" + bucket + "/v1.zip";
        String read = statement("Allow", "s3:GetObject", object);

        allow(user, versions);
        assertSourceRefused(caller, bucket, "v1.zip");
        // A version without a source reads none.
        beanstalk(caller, "CreateApplicationVersion", "ApplicationName", "shop", "VersionLabel", "plain")
                .statusCode(200);
        allow(user, versions + "," + when(read, "Bool", "aws:ViaAWSService", "false"));
        assertSourceRefused(caller, bucket, "v1.zip");

        allow(user, versions + "," + when(read, "ForAnyValue:StringEquals", "aws:CalledVia", BEANSTALK));
        assertSourceRefused(caller, bucket, "absent.zip");
        createFrom(caller, "shop", "allowed", bucket, "v1.zip").statusCode(200);

        // The bucket's policy decides beside the caller's own, for the account's root too.
        bucketPolicy(bucket, """
                {"Effect": "Deny", "Principal": "*", "Action": "s3:GetObject", "Resource": "%s"}""".formatted(object));
        assertSourceRefused(caller, bucket, "v1.zip");
        assertSourceRefused(account, bucket, "v1.zip");
        given().header("Authorization", auth(account, "s3")).queryParam("policy", "").delete("/" + bucket)
                .then().statusCode(204);
        createFrom(caller, "shop", "again", bucket, "v1.zip").statusCode(200);
        assertEquals(List.of("again", "allowed", "plain"), labels("shop").stream().sorted().toList());
    }

    private void bucketPolicy(String bucket, String statement) {
        given().header("Authorization", auth(account, "s3")).queryParam("policy", "").body(policyOf(statement))
                .put("/" + bucket).then().statusCode(200);
    }

    /** Neither a version is made, nor the application the request would create with it. */
    private void assertSourceRefused(String caller, String bucket, String key) {
        String message = "Unable to download from S3 location (Bucket: " + bucket + "  Key: " + key
                + "). Reason: Forbidden: S3Bucket=" + bucket + ", S3Key=" + key;
        createFrom(caller, "shop", "refused", bucket, key).statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("InvalidParameterCombination"))
                .body("ErrorResponse.Error.Message", equalTo(message));
        assertFalse(labels("shop").contains("refused"));

        createFrom(caller, "unmade", "refused", bucket, key, "AutoCreateApplication", "true").statusCode(400)
                .body(containsString(message));
        assertEquals(List.of(), beanstalk(account, "DescribeApplications", "ApplicationNames.member.1", "unmade")
                .statusCode(200).extract().xmlPath()
                .getList("**.findAll { it.name() == 'ApplicationName' }", String.class));
    }

    private static ValidatableResponse createFrom(String caller, String application, String label, String bucket,
                                                  String key, String... settings) {
        return beanstalk(caller, "CreateApplicationVersion", with("ApplicationName", application,
                with("VersionLabel", label, with("SourceBundle.S3Bucket", bucket,
                        with("SourceBundle.S3Key", key, settings)))));
    }

    private List<String> labels(String application) {
        return beanstalk(account, "DescribeApplicationVersions", "ApplicationName", application)
                .statusCode(200).extract().xmlPath()
                .getList("**.findAll { it.name() == 'VersionLabel' }", String.class);
    }

    /** The version is deleted, and its source is not: what {@code action} is needed for is refused. */
    private void assertSourceStays(String caller, String bucket, String action) {
        deleteWithSource(caller, bucket).statusCode(400)
                .body(containsString("SourceBundleDeletionFailure"))
                .body(containsString("Application version deleted but unable to delete S3 source bundle: "))
                .body(containsString("not authorized to perform: " + action + " on resource: "));
        assertEquals(List.of(), labels("shop"));
        source("HEAD", bucket).statusCode(200);
    }

    private ValidatableResponse deleteWithSource(String caller, String bucket) {
        source("PUT", bucket).statusCode(200);
        beanstalk(account, "CreateApplicationVersion", "ApplicationName", "shop", "VersionLabel", "v1",
                "SourceBundle.S3Bucket", bucket, "SourceBundle.S3Key", "v1.zip").statusCode(200);
        return beanstalk(caller, "DeleteApplicationVersion", "ApplicationName", "shop", "VersionLabel", "v1",
                "DeleteSourceBundle", "true");
    }

    private ValidatableResponse source(String method, String bucket) {
        return given().header("Authorization", auth(account, "s3")).request(method, "/" + bucket + "/v1.zip").then();
    }

    private static String when(String statement, String operator, String key, String value) {
        return statement.substring(0, statement.lastIndexOf('}')) + ", \"Condition\": {\"" + operator + "\": {\""
                + key + "\": \"" + value + "\"}}}";
    }

    /** Which versions are left, and how the first one's source answers, when a role keeps one old version of three. */
    private void assertDeletes(String trust, String permissions, List<String> kept, int firstSource) {
        String role = EnforcementFixtures.createRole(cleanup, RestAssured.port, account, "/", uniqueName("eb-"), trust,
                policyOf(permissions));
        String application = uniqueName("app-");
        String bucket = uniqueName("sources-");
        EnforcementFixtures.createBucket(cleanup, RestAssured.port, auth(account, "s3"), bucket);
        create(account, application, SERVICE_ROLE, role, COUNT_RULE + "Enabled", "true", COUNT_RULE + "MaxCount", "1",
                COUNT_RULE + "DeleteSourceFromS3", "true").statusCode(200);
        for (String label : List.of("v1", "v2", "v3")) {
            given().header("Authorization", auth(account, "s3")).body(label)
                    .put("/" + bucket + "/" + label + ".zip").then().statusCode(200);
            beanstalk(account, "CreateApplicationVersion", "ApplicationName", application, "VersionLabel", label,
                    "SourceBundle.S3Bucket", bucket, "SourceBundle.S3Key", label + ".zip").statusCode(200);
        }
        assertEquals(kept, labels(application));
        given().header("Authorization", auth(account, "s3")).head("/" + bucket + "/v1.zip")
                .then().statusCode(firstSource);
        given().header("Authorization", auth(account, "s3")).head("/" + bucket + "/v2.zip").then().statusCode(200);
    }

    private ValidatableResponse create(String caller, String application, String... settings) {
        ValidatableResponse created = beanstalk(caller, "CreateApplication", with("ApplicationName", application,
                settings));
        if (created.extract().statusCode() == 200) {
            cleanup.register(() -> beanstalk(account, "DeleteApplication", "ApplicationName", application)
                    .statusCode(200));
        }
        return created;
    }

    private void assertOperationsRoleRefused(String caller, String role) {
        assertRoleRefused(environment(caller, "refused", "OperationsRole", role), role);
        assertRoleRefused(associate(caller, role), role);
    }

    private ValidatableResponse environment(String caller, String name, String... settings) {
        ValidatableResponse created = beanstalk(caller, "CreateEnvironment", with("EnvironmentName", name,
                with("ApplicationName", "shop", settings)));
        if (created.extract().statusCode() == 200) {
            cleanup.register(() -> beanstalk(account, "TerminateEnvironment", "EnvironmentName", name)
                    .statusCode(200));
        }
        return created;
    }

    private static ValidatableResponse associate(String caller, String role) {
        return beanstalk(caller, "AssociateEnvironmentOperationsRole", "EnvironmentName", "plain",
                "OperationsRole", role);
    }

    /** What each environment of the account, or the one named, gives as {@code element}. */
    private List<String> environments(String element, String... names) {
        return beanstalk(account, "DescribeEnvironments", names).statusCode(200).extract().xmlPath()
                .getList("**.findAll { it.name() == '" + element + "' }", String.class);
    }

    private String operationsRole(String environment) {
        return String.join(",", environments("OperationsRole", "EnvironmentNames.member.1", environment));
    }

    private static ValidatableResponse update(String caller, String... settings) {
        return beanstalk(caller, "UpdateApplicationResourceLifecycle", with("ApplicationName", "shop", settings));
    }

    private static String[] with(String name, String value, String... others) {
        String[] all = new String[others.length + 2];
        all[0] = name;
        all[1] = value;
        System.arraycopy(others, 0, all, 2, others.length);
        return all;
    }

    private static ValidatableResponse beanstalk(String caller, String action, String... params) {
        return EnforcementFixtures.query(RestAssured.port, auth(caller, "elasticbeanstalk"), action, params);
    }

    private static void assertRoleRefused(ValidatableResponse response, String role) {
        response.statusCode(403).body(containsString("not authorized to perform: iam:PassRole on resource: " + role));
    }

    private void allow(String user, String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "p", policyOf(statements));
    }

    private static String passRole(String role, String service) {
        return """
                {"Effect": "Allow", "Action": "iam:PassRole", "Resource": "%s",
                 "Condition": {"StringEquals": {"iam:PassedToService": "%s"}}}""".formatted(role, service);
    }

    private static String externalIdTrust(String externalId) {
        return policyOf("""
                {"Effect": "Allow", "Principal": {"Service": "%s"}, "Action": "sts:AssumeRole",
                 "Condition": {"StringEquals": {"sts:ExternalId": "%s"}}}""".formatted(BEANSTALK, externalId));
    }
}
