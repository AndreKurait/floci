package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.ServiceInvokedFunctions;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.time.Duration;
import java.util.UUID;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * Under IAM enforcement a secret is rotated only by a function whose own policy lets Secrets Manager invoke it for the
 * secret. The rotations here have no caller, as those of the background sweep, so nothing else is asked.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SecretRotationPermissionIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String SECRETS_MANAGER = "secretsmanager.amazonaws.com";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @InjectSpy
    LambdaService lambda;

    @Inject
    SecretsManagerService service;

    private int port;
    private String functionArn;
    private String secretArn;

    @BeforeEach
    void createTheFunctionAndTheSecret() {
        port = RestAssured.port;
        functionArn = ServiceInvokedFunctions.create(cleanup, port, "rotation-permission");
        doReturn(new InvokeResult(200, null, new byte[0], null, "request")).when(lambda)
                .invoke(anyString(), eq(functionArn), any(byte[].class), eq(InvocationType.RequestResponse));
        secretArn = service.createSecret("rotation-permission-" + UUID.randomUUID(), "v1", null, null, null, null,
                REGION).getArn();
        cleanup.register(() -> service.deleteSecret(secretArn, null, true, REGION));
    }

    @Test
    void aFunctionRotatesASecretOnlyWhileItsPolicyLetsSecretsManagerForIt() {
        assertRefused();

        ServiceInvokedFunctions.allow(port, functionArn, SECRETS_MANAGER, secretArn + "-other");
        assertRefused();
        ServiceInvokedFunctions.revoke(port, functionArn);

        ServiceInvokedFunctions.allow(port, functionArn, "apigateway.amazonaws.com", secretArn);
        assertRefused();
        ServiceInvokedFunctions.revoke(port, functionArn);
        verify(lambda, never()).invoke(anyString(), eq(functionArn), any(byte[].class), any(InvocationType.class));

        ServiceInvokedFunctions.allow(port, functionArn, SECRETS_MANAGER, secretArn);
        rotate();
        await().atMost(Duration.ofSeconds(10)).untilAsserted(() -> assertNotNull(secret().getLastRotatedDate()));
        verify(lambda, times(4)).invoke(anyString(), eq(functionArn), any(byte[].class), any(InvocationType.class));
    }

    @Test
    void aPermissionTakenAwayDuringARotationEndsIt() {
        ServiceInvokedFunctions.allow(port, functionArn, SECRETS_MANAGER, secretArn);
        doAnswer(firstStep -> {
            ServiceInvokedFunctions.revoke(port, functionArn);
            return new InvokeResult(200, null, new byte[0], null, "request");
        }).when(lambda).invoke(anyString(), eq(functionArn), any(byte[].class), eq(InvocationType.RequestResponse));

        rotate();

        verify(lambda, after(1000).times(1)).invoke(anyString(), eq(functionArn), any(byte[].class),
                any(InvocationType.class));
        assertNull(secret().getLastRotatedDate());
    }

    private void assertRefused() {
        AwsException refusal = assertThrows(AwsException.class, this::rotate);
        assertEquals("AccessDeniedException", refusal.getErrorCode());
        assertEquals(400, refusal.getHttpStatus());
        assertFalse(secret().isRotationEnabled());
        assertNull(secret().getRotationLambdaArn());
    }

    private void rotate() {
        service.rotateSecret(secretArn, UUID.randomUUID().toString(), functionArn, null, true, REGION);
    }

    private Secret secret() {
        return service.describeSecret(secretArn, REGION);
    }
}
