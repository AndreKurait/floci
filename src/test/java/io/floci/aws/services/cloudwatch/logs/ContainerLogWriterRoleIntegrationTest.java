package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerLogSink.Writer;
import io.floci.aws.core.common.docker.ContainerLogStreamer;
import io.floci.aws.services.cloudwatch.logs.model.LogEvent;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.lambda.launcher.LambdaExecutionRoleCredentials;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Under IAM enforcement a workload's output reaches CloudWatch Logs as its role, or as its own session of the role:
 * what that may not create is not created, and a line it may not write is left out.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ContainerLogWriterRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String PRINCIPAL = "lambda.amazonaws.com";
    private static final String STREAM = "2026/12/24/[$LATEST]one";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
            "Action":"sts:AssumeRole"}]}""";

    @Inject
    ContainerLogStreamer streamer;

    @Inject
    CloudWatchLogsService logs;

    @Inject
    IamService iam;

    @Inject
    LambdaExecutionRoleCredentials credentials;

    private String role;
    private String group;
    private String function;

    @BeforeEach
    void createRole() {
        role = EnforcementFixtures.uniqueName("log-writer");
        group = "/aws/lambda/" + role;
        function = "arn:aws:lambda:us-east-1:000000000000:function:" + role;
        iam.createRole(role, "/", TRUST.formatted(PRINCIPAL), null, 3600, null);
    }

    @AfterEach
    void cleanUp() {
        iam.deleteRolePolicy(role, "Logs");
        iam.deleteRole(role);
        if (logs.logGroupExists(group, REGION)) {
            logs.deleteLogGroup(group, REGION);
        }
    }

    @Test
    void aLineIsWrittenOnlyWhileTheRoleMayWriteIt() {
        allow("logs:CreateLogGroup", "logs:CreateLogStream");
        ContainerLogStreamer writer = streamer.writingAs(writer(PRINCIPAL));
        writer.ensureLogGroupAndStreamForAccount(ACCOUNT, group, STREAM, REGION);
        writer.streamToCloudWatchLogsForAccount(ACCOUNT, group, STREAM, REGION, "before");
        assertEquals(List.of(), messages());

        allow("logs:PutLogEvents");
        writer.streamToCloudWatchLogsForAccount(ACCOUNT, group, STREAM, REGION, "after");
        assertEquals(List.of("after"), messages());
    }

    @Test
    void aGroupIsCreatedOnlyByARoleThatMayCreateIt() {
        allow("logs:CreateLogStream", "logs:PutLogEvents");
        ContainerLogStreamer writer = streamer.writingAs(writer(PRINCIPAL));
        writer.ensureLogGroupAndStreamForAccount(ACCOUNT, group, STREAM, REGION);
        assertFalse(logs.logGroupExists(group, REGION));

        logs.createLogGroup(group, null, null, REGION);
        writer.ensureLogGroupAndStreamForAccount(ACCOUNT, group, STREAM, REGION);
        writer.streamToCloudWatchLogsForAccount(ACCOUNT, group, STREAM, REGION, "line");
        assertEquals(List.of("line"), messages());
    }

    @Test
    void aStreamIsCreatedOnlyByARoleThatMayCreateIt() {
        allow("logs:CreateLogGroup", "logs:PutLogEvents");
        ContainerLogStreamer writer = streamer.writingAs(writer(PRINCIPAL));
        writer.ensureLogGroupAndStreamForAccount(ACCOUNT, group, STREAM, REGION);
        assertTrue(logs.logGroupExists(group, REGION));
        assertEquals(List.of(), logs.describeLogStreams(group, null, REGION));
    }

    /** A function's environment that starts while its stack still makes the log group, or gives the role its policy. */
    @Test
    void aStreamIsOpenedByTheFirstLineThatFindsItsGroupAndItsRight() {
        allow("logs:PutLogEvents");
        ContainerLogStreamer writer = streamer.writingAs(writer(PRINCIPAL));
        writer.ensureLogGroupAndStreamForAccount(ACCOUNT, group, STREAM, REGION);
        writer.streamToCloudWatchLogsForAccount(ACCOUNT, group, STREAM, REGION, "no group");
        assertFalse(logs.logGroupExists(group, REGION));

        logs.createLogGroup(group, null, null, REGION);
        writer.streamToCloudWatchLogsForAccount(ACCOUNT, group, STREAM, REGION, "no right");
        assertEquals(List.of(), logs.describeLogStreams(group, null, REGION));

        allow("logs:CreateLogStream", "logs:PutLogEvents");
        writer.streamToCloudWatchLogsForAccount(ACCOUNT, group, STREAM, REGION, "first");
        writer.streamToCloudWatchLogsForAccount(ACCOUNT, group, STREAM, REGION, "second");
        assertEquals(List.of("first", "second"), messages());
    }

    @Test
    void aStreamThatWasOpenedAndIsDeletedStaysDeleted() {
        allow("logs:CreateLogGroup", "logs:CreateLogStream", "logs:PutLogEvents");
        ContainerLogStreamer writer = streamer.writingAs(writer(PRINCIPAL));
        writer.ensureLogGroupAndStreamForAccount(ACCOUNT, group, STREAM, REGION);
        logs.deleteLogStream(group, STREAM, REGION);

        writer.streamToCloudWatchLogsForAccount(ACCOUNT, group, STREAM, REGION, "late");
        assertEquals(List.of(), logs.describeLogStreams(group, null, REGION));
    }

    /** As CloudWatch Logs needs of whoever writes to a stream another has created. */
    @Test
    void aRoleThatMayOnlyWriteWritesToTheStreamItFinds() {
        allow("logs:PutLogEvents");
        streamer.ensureLogGroupAndStreamForAccount(ACCOUNT, group, STREAM, REGION);
        ContainerLogStreamer writer = streamer.writingAs(writer(PRINCIPAL));
        assertDoesNotThrow(() -> writer.openLogStreamForAccount(ACCOUNT, group, STREAM, REGION));
        assertThrows(AwsException.class,
                () -> writer.openLogStreamForAccount(ACCOUNT, group, STREAM + "-other", REGION));

        writer.streamToCloudWatchLogsForAccount(ACCOUNT, group, STREAM, REGION, "line");
        assertEquals(List.of("line"), messages());
    }

    @Test
    void aRoleItsServiceCannotAssumeWritesNothing() {
        allow("logs:*");
        ContainerLogStreamer writer = streamer.writingAs(writer("ecs-tasks.amazonaws.com"));
        writer.ensureLogGroupAndStreamForAccount(ACCOUNT, group, STREAM, REGION);
        assertFalse(logs.logGroupExists(group, REGION));
    }

    @Test
    void aSessionWritesWhatItsRoleAndItsSessionPolicyAllow() {
        allow("logs:CreateLogGroup", "logs:CreateLogStream", "logs:PutLogEvents");
        String session = session(null);
        ContainerLogStreamer writer = streamer.writingAsSession(ACCOUNT, session);
        writer.ensureLogGroupAndStreamForAccount(ACCOUNT, group, STREAM, REGION);
        writer.streamToCloudWatchLogsForAccount(ACCOUNT, group, STREAM, REGION, "role");
        assertEquals(List.of("role"), messages());

        String scoped = session(policy("logs:CreateLogStream"));
        streamer.writingAsSession(ACCOUNT, scoped)
                .streamToCloudWatchLogsForAccount(ACCOUNT, group, STREAM, REGION, "scoped");
        assertEquals(List.of("role"), messages());

        credentials.unregister(ACCOUNT, session);
        writer.streamToCloudWatchLogsForAccount(ACCOUNT, group, STREAM, REGION, "ended");
        streamer.writingAsSession(ACCOUNT, null)
                .streamToCloudWatchLogsForAccount(ACCOUNT, group, STREAM, REGION, "none");
        assertEquals(List.of("role"), messages());
        credentials.unregister(ACCOUNT, scoped);
    }

    /** The logs a service of Floci writes on its own account have no role to ask. */
    @Test
    void aServicesOwnLogNeedsNoRole() {
        allow("s3:GetObject");
        streamer.ensureLogGroupAndStreamForAccount(ACCOUNT, group, STREAM, REGION);
        streamer.streamToCloudWatchLogsForAccount(ACCOUNT, group, STREAM, REGION, "line");
        assertEquals(List.of("line"), messages());
    }

    private Writer writer(String principal) {
        return new Writer(ACCOUNT, roleArn(), principal, function);
    }

    private String roleArn() {
        return "arn:aws:iam::" + ACCOUNT + ":role/" + role;
    }

    /** The access key of a session of the role, as a workload of the role's gets one. */
    private String session(String sessionPolicy) {
        return credentials.forRole(roleArn(), ACCOUNT, "run", sessionPolicy, List.of()).orElseThrow().accessKeyId();
    }

    private void allow(String... actions) {
        iam.putRolePolicy(role, "Logs", policy(actions));
    }

    private static String policy(String... actions) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":["%s"],"Resource":"*"}]}"""
                .formatted(String.join("\",\"", actions));
    }

    private List<String> messages() {
        return logs.getLogEvents(group, STREAM, null, null, 100, true, null, REGION).events().stream()
                .map(LogEvent::getMessage).toList();
    }
}
