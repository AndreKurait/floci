package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.InstanceIdentitySignature;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RegisteredInstanceIdentityTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "eu-west-1";
    private static final String INSTANCE = "i-0123456789abcdef0";

    private final InstanceIdentitySignature signatures = new InstanceIdentitySignature();
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final Instance instance = new Instance();
    private RegisteredInstanceIdentity identity;

    @BeforeEach
    void instance() {
        RegionResolver regions = mock(RegionResolver.class);
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        instance.setInstanceId(INSTANCE);
        instance.setState(InstanceState.running());
        when(ec2.findInstanceForAccount(ACCOUNT, REGION, INSTANCE)).thenReturn(Optional.of(instance));
        identity = new RegisteredInstanceIdentity(signatures, ec2, regions);
    }

    @Test
    void aSignedDocumentOfTheCallersInstanceIsAccepted() {
        String document = document(ACCOUNT, REGION, INSTANCE);

        assertDoesNotThrow(() -> identity.check(document, signatures.of(document), REGION));
    }

    @Test
    void aCallThatSendsNeitherNamesNoInstance() {
        assertDoesNotThrow(() -> identity.check(null, null, REGION));
        assertDoesNotThrow(() -> identity.check("", "", REGION));
    }

    @Test
    void aDocumentWithoutItsSignatureIsRefused() {
        String document = document(ACCOUNT, REGION, INSTANCE);
        String other = document(ACCOUNT, REGION, "i-0fedcba9876543210");

        assertRefused("InvalidParameterException", document, null);
        assertRefused("InvalidParameterException", document, " ");
        assertRefused("InvalidParameterException", document, "c2lnbmF0dXJl");
        assertRefused("InvalidParameterException", document, signatures.of(other));
        assertRefused("InvalidParameterException", document, new InstanceIdentitySignature().of(document));
        assertRefused("InvalidParameterException", null, signatures.of(document));
        assertRefused("InvalidParameterException", "not json", null);
    }

    @ParameterizedTest
    @CsvSource({"444455556666, eu-west-1, i-0123456789abcdef0", "111122223333, us-east-1, i-0123456789abcdef0",
            "111122223333, eu-west-1, i-0fedcba9876543210"})
    void aSignedDocumentOfNoInstanceTheCallerHasThereIsRefused(String account, String region, String id) {
        when(ec2.findInstanceForAccount("444455556666", REGION, INSTANCE)).thenReturn(Optional.of(instance));
        when(ec2.findInstanceForAccount(ACCOUNT, "us-east-1", INSTANCE)).thenReturn(Optional.of(instance));
        String document = document(account, region, id);

        assertRefused("ClientException", document, signatures.of(document));
    }

    @ParameterizedTest
    @ValueSource(strings = {"shutting-down", "terminated"})
    void theDocumentOfAnInstanceThatIsGoneIsRefused(String state) {
        instance.setState(new InstanceState(48, state));
        String document = document(ACCOUNT, REGION, INSTANCE);

        assertRefused("ClientException", document, signatures.of(document));
    }

    @Test
    void aHandlerWithoutTheMetadataServicesKeyAcceptsNoDocument() {
        String document = document(ACCOUNT, REGION, INSTANCE);
        RegisteredInstanceIdentity none = RegisteredInstanceIdentity.acceptingNone();

        assertThrows(AwsException.class, () -> none.check(document, signatures.of(document), REGION));
        assertDoesNotThrow(() -> none.check(null, null, REGION));
    }

    private void assertRefused(String code, String document, String signature) {
        AwsException refusal = assertThrows(AwsException.class, () -> identity.check(document, signature, REGION));
        assertEquals(code, refusal.getErrorCode());
        assertEquals(400, refusal.getHttpStatus());
    }

    private static String document(String account, String region, String id) {
        return "{\"accountId\":\"%s\",\"region\":\"%s\",\"instanceId\":\"%s\"}".formatted(account, region, id);
    }
}
