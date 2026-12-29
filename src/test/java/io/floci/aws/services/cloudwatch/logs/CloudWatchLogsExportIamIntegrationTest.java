package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.core.interceptor.Context;
import software.amazon.awssdk.core.interceptor.ExecutionAttributes;
import software.amazon.awssdk.core.interceptor.ExecutionInterceptor;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.CloudWatchLogsException;
import software.amazon.awssdk.services.cloudwatchlogs.model.CreateExportTaskRequest;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.io.IOException;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.services.cloudwatch.logs.LogExportFixture.policy;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudWatchLogsExportIamIntegrationTest {

    @RegisterExtension
    final LogExportFixture exports = new LogExportFixture();
    private final IamClient iam = exports.account.client(IamClient.builder());
    private final long eventTime = System.currentTimeMillis();
    private AccessKey key;
    private CloudWatchLogsClient caller;

    /** A caller that may export the group and write the archive, until a case says otherwise. */
    @BeforeEach
    void anEventAndACaller() {
        exports.putEvents("stream", LogExportFixture.event(eventTime, "exported event"));
        key = exports.account.user(policy(List.of(exportAllow(exports.groupArn), writeAllow())));
        caller = AwsTestClients.create(CloudWatchLogsClient.builder(), key.accessKeyId(), key.secretAccessKey(),
                Region.US_EAST_1);
    }

    @AfterEach
    void closeTheCaller() {
        caller.close();
    }

    @Test
    void additionalCallerWriteRetainsTheActualHttpTransportConditions() throws IOException {
        AtomicReference<URI> transmitted = new AtomicReference<>();
        ExecutionInterceptor recorder = new ExecutionInterceptor() {
            @Override
            public void beforeTransmission(Context.BeforeTransmission context, ExecutionAttributes attributes) {
                transmitted.set(context.httpRequest().getUri());
            }
        };
        try (CloudWatchLogsClient recorded = AwsTestClients.create(CloudWatchLogsClient.builder()
                .overrideConfiguration(config -> config.addExecutionInterceptor(recorder)),
                key.accessKeyId(), key.secretAccessKey(), Region.US_EAST_1)) {
            permit(exportAllow(exports.groupArn), writeAllow(Map.of("Bool", Map.of("aws:SecureTransport", "true"))));
            assertDenied(recorded);
            assertEquals("http", transmitted.get().getScheme());
            permit(exportAllow(exports.groupArn), writeAllow(Map.of("Bool", Map.of("aws:SecureTransport", "false"))));
            assertExports(recorded);
            assertEquals("http", transmitted.get().getScheme());
        }
    }

    @Test
    void callerOnlyPutObjectAndCallerConditionsStaySeparateFromServiceAclAndSourceFacts() throws IOException {
        permit(exportAllow(exports.groupArn), writeAllow(Map.of("Bool", Map.of("aws:PrincipalIsAWSService", "false"),
                "Null", Map.of("aws:SourceArn", "true", "aws:SourceAccount", "true",
                        "aws:PrincipalServiceName", "true", "s3:x-amz-acl", "true"))));
        assertExports(caller);
    }

    @Test
    void serviceReadHasNoWriteAclConditionAndServiceWriteCarriesItsRequiredAcl() throws IOException {
        exports.setBucketPolicy(exports.serviceStatements(Map.of("Null", Map.of("s3:x-amz-acl", "true"))));
        assertExports(caller);
    }

    @Test
    void missingCallerWritePermissionDeniesBeforeTaskPublicationThenExplicitAllowWorks() throws IOException {
        permit(exportAllow(exports.groupArn));
        assertDenied(caller);
        permit(exportAllow(exports.groupArn), writeAllow());
        assertExports(caller);
    }

    @Test
    void exactSourceArnAndLiveSourceTagsControlAdmission() throws IOException {
        permit(exportAllow(exports.groupArn + "-other"), writeAllow());
        assertDenied(caller);
        permit(exportAllow(exports.groupArn, Map.of("StringEquals", Map.of("aws:ResourceTag/team", "blue"))),
                writeAllow());
        exports.logs.tagLogGroup(request -> request.logGroupName(LogExportFixture.GROUP).tags(Map.of("team", "red")));
        assertDenied(caller);
        permit(exportAllow(exports.groupArn, Map.of("StringEquals", Map.of("aws:ResourceTag/team", "red"))),
                writeAllow());
        assertExports(caller);
    }

    @Test
    void suffixedSourceArnStillHonorsAnExplicitBareArnDeny() throws IOException {
        permit(exportAllow(exports.groupArn + ":*"), writeAllow(),
                Map.of("Effect", "Deny", "Action", "logs:CreateExportTask", "Resource", exports.groupArn));
        assertDenied(caller);
        permit(exportAllow(exports.groupArn + ":*"), writeAllow());
        assertExports(caller);
    }

    @Test
    void liveBucketCallerDenyIsEvaluatedAlongsideTheIndependentServiceAllow() throws IOException {
        List<Object> withDeny = new ArrayList<>(exports.serviceStatements(Map.of()));
        withDeny.add(Map.of("Effect", "Deny", "Action", "s3:PutObject", "Resource", exports.bucketArn + "/*",
                "Principal", Map.of("AWS", "arn:aws:iam::" + exports.account.id() + ":user/" + key.userName())));
        exports.setBucketPolicy(withDeny);
        assertDenied(caller);
        exports.setBucketPolicy(exports.serviceStatements(Map.of()));
        assertExports(caller);
    }

    @Test
    void permissionsBoundaryAlsoCapsTheAdditionalCallerWrite() throws IOException {
        String boundary = iam.createPolicy(request -> request.policyName("boundary")
                .policyDocument(policy(List.of(exportAllow(exports.groupArn))))).policy().arn();
        iam.putUserPermissionsBoundary(request -> request.userName(key.userName()).permissionsBoundary(boundary));
        assertDenied(caller);
        iam.deleteUserPermissionsBoundary(request -> request.userName(key.userName()));
        assertExports(caller);
    }

    @Test
    void nativeStsSessionPolicyAlsoCapsTheAdditionalCallerWrite() throws IOException {
        String role = iam.createRole(request -> request.roleName("exporter").assumeRolePolicyDocument(policy(List.of(
                Map.of("Effect", "Allow", "Action", "sts:AssumeRole",
                        "Principal", Map.of("AWS", "arn:aws:iam::" + exports.account.id() + ":root")))))).role().arn();
        iam.putRolePolicy(request -> request.roleName("exporter").policyName("export")
                .policyDocument(policy(List.of(exportAllow(exports.groupArn), writeAllow()))));
        try (CloudWatchLogsClient limited = session(role, exportAllow(exports.groupArn));
             CloudWatchLogsClient allowed = session(role, exportAllow(exports.groupArn), writeAllow())) {
            assertDenied(limited);
            assertExports(allowed);
        }
    }

    /** A client of a session of {@code role} whose session policy has {@code statements}. */
    private CloudWatchLogsClient session(String role, Object... statements) {
        Credentials session = exports.account.client(StsClient.builder()).assumeRole(request -> request.roleArn(role)
                .roleSessionName("exporter").policy(policy(List.of(statements)))).credentials();
        return AwsTestClients.create(CloudWatchLogsClient.builder(), AwsSessionCredentials.create(
                session.accessKeyId(), session.secretAccessKey(), session.sessionToken()), Region.US_EAST_1,
                URI.create("http://localhost:" + RestAssured.port));
    }

    private void permit(Object... statements) {
        iam.putUserPolicy(request -> request.userName(key.userName()).policyName("test")
                .policyDocument(policy(List.of(statements))));
    }

    private static Map<String, Object> exportAllow(String arn) {
        return Map.of("Effect", "Allow", "Action", "logs:CreateExportTask", "Resource", arn);
    }

    private static Map<String, Object> exportAllow(String arn, Map<String, ?> condition) {
        return Map.of("Effect", "Allow", "Action", "logs:CreateExportTask", "Resource", arn, "Condition", condition);
    }

    private Map<String, Object> writeAllow() {
        return Map.of("Effect", "Allow", "Action", "s3:PutObject", "Resource", exports.bucketArn + "/prefix/*");
    }

    private Map<String, Object> writeAllow(Map<String, ?> condition) {
        return Map.of("Effect", "Allow", "Action", "s3:PutObject", "Resource", exports.bucketArn + "/prefix/*",
                "Condition", condition);
    }

    private CreateExportTaskRequest request() {
        return CreateExportTaskRequest.builder().logGroupName(LogExportFixture.GROUP).destination(exports.bucket)
                .destinationPrefix("prefix").from(0L).to(eventTime + 1000).build();
    }

    private void assertDenied(CloudWatchLogsClient client) {
        CloudWatchLogsException denied = assertThrows(CloudWatchLogsException.class,
                () -> client.createExportTask(request()));
        assertTrue(denied.awsErrorDetails().errorCode().contains("AccessDenied"), denied::toString);
        assertEquals(List.of(), exports.logs.describeExportTasks().exportTasks());
        assertEquals(List.of(), exports.objects());
    }

    private void assertExports(CloudWatchLogsClient client) throws IOException {
        String id = client.createExportTask(request()).taskId();
        exports.awaitCompleted(id);
        List<String> lines = exports.exportedLines("prefix/" + id + "/");
        assertEquals(1, lines.size());
        assertTrue(lines.getFirst().endsWith(" exported event"), lines::toString);
    }
}
