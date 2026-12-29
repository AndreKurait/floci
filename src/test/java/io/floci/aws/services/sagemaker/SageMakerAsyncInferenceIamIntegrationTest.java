package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sagemaker.SageMakerAsyncInference.Request;
import io.floci.aws.services.sagemaker.SageMakerKeyAccess.KeyUse;
import io.floci.aws.services.sagemaker.model.SageMakerEntities.EndpointResource;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.FakeSageMakerContainer;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

/**
 * Under IAM enforcement an asynchronous inference reads its input, writes its output and failure and tells both topics
 * as the execution role of the endpoint's model, also once the request that queued it has ended.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SageMakerAsyncInferenceIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final long WAIT = 20_000;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @InjectMock
    SageMakerEndpointManager endpointManager;

    @InjectSpy
    SnsService sns;

    @Inject
    SageMakerService service;

    @Inject
    SageMakerAsyncInference inference;

    @Inject
    IamService iam;

    @Inject
    S3Service s3;

    private final String name = "async-iam-" + System.nanoTime();
    private final String roleArn = "arn:aws:iam::" + ACCOUNT + ":role/" + name;
    private final String input = "arn:aws:s3:::" + name + "/in/*";
    private final String output = "arn:aws:s3:::" + name + "/out/*";
    private final String failures = "arn:aws:s3:::" + name + "/errors/*";
    private String success;
    private String error;
    private FakeSageMakerContainer container;

    @BeforeEach
    void setUp() throws IOException {
        container = FakeSageMakerContainer.start();
        container.responseType("text/csv");
        container.respond("0.7");
        s3.createBucket(name, REGION);
        s3.putObject(name, "in/row.csv", "1,2".getBytes(StandardCharsets.UTF_8), "text/csv", Map.of());
        success = sns.createTopic(name + "-done", Map.of(), Map.of(), REGION).getTopicArn();
        error = sns.createTopic(name + "-failed", Map.of(), Map.of(), REGION).getTopicArn();
        iam.createRole(name, "/", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                 "Principal":{"Service":"sagemaker.amazonaws.com"}}]}""", null, 0, null);
        service.createModel(MAPPER.readTree("""
                {"ModelName": "%s", "PrimaryContainer": {"Image": "model"}, "ExecutionRoleArn": "%s"}"""
                .formatted(name, roleArn)), REGION);
        service.createEndpointConfig(MAPPER.readTree("""
                {"EndpointConfigName": "%1$s", "ProductionVariants": [{"VariantName": "v", "ModelName": "%1$s"}],
                 "AsyncInferenceConfig": {
                   "OutputConfig": {"S3OutputPath": "s3://%1$s/out", "S3FailurePath": "s3://%1$s/errors",
                     "NotificationConfig": {"SuccessTopic": "%2$s", "ErrorTopic": "%3$s"}},
                   "ClientConfig": {"MaxConcurrentInvocationsPerInstance": 1}}}
                """.formatted(name, success, error)), REGION);
        service.createEndpoint(MAPPER.readTree("""
                {"EndpointName": "%1$s", "EndpointConfigName": "%1$s"}""".formatted(name)), REGION, KeyUse.UNASKED);
        EndpointResource run = service.endpoint(REGION, name).orElseThrow();
        EndpointResource served = container.endpoint(name);
        run.endpointStatus = served.endpointStatus;
        run.invokeHost = served.invokeHost;
        run.invokePort = served.invokePort;
        run.hostedRoleArn = roleArn;
        service.finalizeEndpointStart(run);
    }

    @AfterEach
    void cleanUp() {
        service.deleteEndpoint(MAPPER.createObjectNode().put("EndpointName", name), REGION);
        service.deleteEndpointConfig(MAPPER.createObjectNode().put("EndpointConfigName", name), REGION);
        service.deleteModel(MAPPER.createObjectNode().put("ModelName", name), REGION);
        iam.listRolePolicies(name).forEach(policy -> iam.deleteRolePolicy(name, policy));
        iam.deleteRole(name);
        container.close();
    }

    @Test
    void aRoleAllowedAllOfItReadsTheInputStoresTheOutputAndTellsTheTopic() {
        allow("s3:GetObject", input);
        allow("s3:PutObject", output);
        allow("sns:Publish", success);

        invoke("done", "in/row.csv");

        assertEquals("Completed", notified(success).path("invocationStatus").stringValue());
        assertEquals("0.7", stored("out/done.out"));
        assertEquals(List.of("1,2"), container.requests());
    }

    @Test
    void aRoleThatMayNotReadTheInputFailsTheInference() {
        allow("s3:PutObject", output);
        allow("s3:PutObject", failures);
        allow("sns:Publish", error);

        invoke("unread", "in/row.csv");

        String reason = notified(error).path("failureReason").stringValue();
        assertTrue(reason.startsWith("Could not download s3://" + name + "/in/row.csv: "), reason);
        assertTrue(reason.contains("s3:GetObject"), reason);
        assertEquals(reason, stored("errors/unread-error.out"));
        assertEquals(List.of(), container.requests());
        assertNotStored("out/unread.out");
    }

    @Test
    void aRoleThatMayNotWriteTheOutputFailsTheInference() {
        allow("s3:GetObject", input);
        allow("s3:PutObject", failures);
        allow("sns:Publish", error);

        invoke("unwritten", "in/row.csv");

        String reason = notified(error).path("failureReason").stringValue();
        assertTrue(reason.startsWith("Could not upload the response to s3://" + name + "/out/unwritten.out: "), reason);
        assertTrue(reason.contains("s3:PutObject"), reason);
        assertEquals(reason, stored("errors/unwritten-error.out"));
        assertNotStored("out/unwritten.out");
    }

    /** The error topic is told of a failure the role may not store. */
    @Test
    void aFailureIsStoredOnlyWhereTheRoleMayWrite() {
        allow("s3:PutObject", output);
        allow("sns:Publish", error);

        invoke("lost", "in/row.csv");

        assertEquals("Failed", notified(error).path("invocationStatus").stringValue());
        assertNotStored("errors/lost-error.out");
    }

    /** One inference runs at a time, so the outcomes of the first two are decided before the third is stored. */
    @Test
    void aRoleThatMayNotPublishTellsNeitherTopic() {
        allow("s3:GetObject", input);
        allow("s3:PutObject", output);
        allow("s3:PutObject", failures);

        inference.sendTestNotifications(REGION, name);
        invoke("done", "in/row.csv");
        invoke("gone", "in/none.csv");
        invoke("last", "in/row.csv");

        assertEquals("0.7", stored("out/last.out"));
        assertEquals("0.7", stored("out/done.out"));
        stored("errors/gone-error.out");
        verify(sns, never()).publish(any(), any(), any(), any(), any());
    }

    @Test
    void aStartingEndpointTestsTheTopicsAsTheRoleOnlyWhileItTrustsSageMaker() {
        allow("sns:Publish", success);
        String trust = iam.getRole(name).getAssumeRolePolicyDocument();
        iam.updateAssumeRolePolicy(name, trust.replace("sagemaker.", "lambda."));
        inference.sendTestNotifications(REGION, name);
        verify(sns, never()).publish(any(), any(), any(), any(), any());

        iam.updateAssumeRolePolicy(name, trust);
        inference.sendTestNotifications(REGION, name);

        assertEquals("TestNotification", notified(success).path("eventName").stringValue());
        verify(sns, never()).publish(eq(error), any(), any(), any(), any());
    }

    private void invoke(String id, String key) {
        inference.invoke(ACCOUNT, REGION, name, new Request("text/csv", null, null, id, "s3://" + name + "/" + key,
                null, null, Duration.ofMinutes(5), Duration.ofMinutes(1), null));
    }

    private JsonNode notified(String topic) {
        ArgumentCaptor<String> message = ArgumentCaptor.forClass(String.class);
        verify(sns, timeout(WAIT)).publish(eq(topic), any(), message.capture(), any(), eq(REGION));
        return MAPPER.readTree(message.getValue());
    }

    private String stored(String key) {
        Awaitility.await().atMost(Duration.ofMillis(WAIT)).ignoreException(AwsException.class)
                .until(() -> s3.headObject(name, key) != null);
        return new String(s3.getObject(name, key).getData(), StandardCharsets.UTF_8);
    }

    private void assertNotStored(String key) {
        assertThrows(AwsException.class, () -> s3.headObject(name, key));
    }

    /** Adds a permission to those the role has. */
    private void allow(String action, String resource) {
        iam.putRolePolicy(name, "p" + iam.listRolePolicies(name).size(), """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"%s"}]}"""
                .formatted(action, resource));
    }
}
