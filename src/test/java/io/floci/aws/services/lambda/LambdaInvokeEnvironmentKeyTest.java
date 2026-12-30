package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.lambda.LambdaService.InvokeTarget;
import io.floci.aws.services.lambda.model.InvocationType;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.ResponseStreamListener;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Lambda gets the variables of a function with a customer managed key through a grant, not from the invoker: an
 * invocation that waits for the result is refused with the 502 error {@code Invoke} documents when the key cannot be
 * used, and one that does not wait (a DryRun, an Event) is not.
 */
class LambdaInvokeEnvironmentKeyTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String NAME = "keyed";
    private static final String ARN = "arn:aws:lambda:" + REGION + ":" + ACCOUNT + ":function:" + NAME;
    private static final byte[] PAYLOAD = "{}".getBytes();

    private LambdaExecutorService executor;
    private LambdaEnvironmentKeyAuthorizer environmentKeys;
    private LambdaService service;

    @BeforeEach
    void setUp() {
        AccountAwareStorageBackend<LambdaFunction> backend = new AccountAwareStorageBackend<>(
                new InMemoryStorage<>(), null, ACCOUNT);
        LambdaFunctionStore store = new LambdaFunctionStore(backend);
        LambdaFunction function = new LambdaFunction();
        function.setAccountId(ACCOUNT);
        function.setFunctionName(NAME);
        function.setFunctionArn(ARN);
        function.setVersion("$LATEST");
        function.setKmsKeyArn("arn:aws:kms:" + REGION + ":" + ACCOUNT + ":key/1234abcd-12ab-34cd-56ef-1234567890ab");
        backend.putForAccount(ACCOUNT, "lambda::" + REGION + "::" + NAME + "::$LATEST", function);

        executor = mock(LambdaExecutorService.class, invocation ->
                invocation.getMethod().getReturnType() == InvokeResult.class ? new InvokeResult()
                        : Mockito.RETURNS_DEFAULTS.answer(invocation));
        environmentKeys = mock(LambdaEnvironmentKeyAuthorizer.class);
        when(environmentKeys.invocationRefusal(any())).thenReturn(Optional.of(
                new AwsException("KMSDisabledException", "disabled", 502)));
        service = new LambdaService(store, executor, new LambdaConcurrencyLimiter(), new WarmPool(),
                new CodeStore(Path.of("target/test-data/lambda-code")), new ZipExtractor(), null,
                new RegionResolver(REGION, ACCOUNT), null, null, new LambdaTargetResolver(store, null), null, null,
                null, null, null, null, null, null, null, null, JacksonConfig.jsonMapper(), null, null, null, null,
                environmentKeys, null, null, null, null, null);
    }

    @Test
    void anInvokeThatWaitsForTheResultIsRefusedAndRunsNothing() {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.invoke(REGION, NAME, null, PAYLOAD, InvocationType.RequestResponse));

        assertEquals("KMSDisabledException", refused.getErrorCode());
        assertEquals(502, refused.getHttpStatus());
        verifyNoInteractions(executor);
    }

    @Test
    void aStreamingInvokeIsRefusedAndRunsNothing() {
        InvokeTarget target = service.resolveInvokeTarget(REGION, NAME, null);

        AwsException refused = assertThrows(AwsException.class, () -> service.invokeStreaming(target, REGION, PAYLOAD,
                null, null, false, mock(ResponseStreamListener.class), null));

        assertEquals("KMSDisabledException", refused.getErrorCode());
        verifyNoInteractions(executor);
    }

    @Test
    void anInvokeByArnThatWaitsForTheResultIsRefusedAndRunsNothing() {
        AwsException refused = assertThrows(AwsException.class,
                () -> service.invokeArn(ARN, PAYLOAD, InvocationType.RequestResponse));

        assertEquals("KMSDisabledException", refused.getErrorCode());
        verifyNoInteractions(executor);
    }

    @Test
    void aDryRunAndAnEventAreNotRefusedAsNothingIsDecryptedBeforeTheyAnswer() {
        service.invoke(REGION, NAME, null, PAYLOAD, InvocationType.DryRun);
        service.invoke(REGION, NAME, null, PAYLOAD, InvocationType.Event);
        service.invokeArn(ARN, PAYLOAD, InvocationType.Event);

        verify(environmentKeys, never()).invocationRefusal(any());
        assertFalse(Mockito.mockingDetails(executor).getInvocations().isEmpty());
    }

    @Test
    void aFunctionLambdaCanDecryptTheVariablesOfRuns() {
        when(environmentKeys.invocationRefusal(any())).thenReturn(Optional.empty());

        InvokeResult result = service.invoke(REGION, NAME, null, PAYLOAD, InvocationType.RequestResponse);

        assertEquals("$LATEST", result.getExecutedVersion());
        assertFalse(Mockito.mockingDetails(executor).getInvocations().isEmpty());
    }
}
