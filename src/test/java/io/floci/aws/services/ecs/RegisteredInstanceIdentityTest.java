package io.floci.aws.services.ecs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.InstanceIdentitySignature;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ecs.model.Attribute;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.InstanceProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class RegisteredInstanceIdentityTest {

    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "eu-west-1";
    private static final String INSTANCE = "i-0123456789abcdef0";

    private final InstanceIdentitySignature signatures = new InstanceIdentitySignature();
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final IamService iam = mock(IamService.class);
    private final Instance instance = new Instance();
    private RegisteredInstanceIdentity identity;

    @BeforeEach
    void instance() {
        RegionResolver regions = mock(RegionResolver.class);
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        instance.setInstanceId(INSTANCE);
        instance.setState(InstanceState.running());
        when(ec2.findInstanceForAccount(ACCOUNT, REGION, INSTANCE)).thenReturn(Optional.of(instance));
        identity = new RegisteredInstanceIdentity(signatures, ec2, iam, regions);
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

        for (String signature : Arrays.asList(null, " ", "c2lnbmF0dXJl", signatures.of(other),
                new InstanceIdentitySignature().of(document))) {
            assertInvalid("The identity document and identity document signature were not valid.", document, signature);
        }
        assertInvalid("The identity document and identity document signature were not valid.", null,
                signatures.of(document));
    }

    /** The answers AWS's evaluation suite records for the first text and for the empty document. */
    @ParameterizedTest
    @CsvSource({"not-a-valid-instance-identity-document, 'An identity document was provided, but not valid.'",
            "[], 'An identity document was provided, but not valid.'",
            "{}, accountId cannot be blank."})
    void aTextThatIsNoDocumentIsRefusedAsAwsRefusesIt(String document, String message) {
        assertInvalid(message, document, "not-a-valid-signature");
        assertInvalid(message, document, null);
        assertInvalid(message, document, signatures.of(document));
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

    @ParameterizedTest
    @CsvSource({"arn:aws:iam::111122223333:instance-profile/app/host, true",
            "arn:aws:iam::111122223333:instance-profile/host, false",
            "arn:aws:iam::444455556666:instance-profile/app/host, false",
            "arn:aws:iam::111122223333:instance-profile/app/later, false", ", false"})
    void aProfileHasToBeOneIamHolds(String value, boolean held) {
        InstanceProfile profile = new InstanceProfile();
        profile.setArn("arn:aws:iam::111122223333:instance-profile/app/host");
        when(iam.findInstanceProfile(anyString(), anyString())).thenReturn(Optional.empty());
        when(iam.findInstanceProfile(ACCOUNT, "host")).thenReturn(Optional.of(profile));
        List<Attribute> attributes = List.of(new Attribute("rack", "r1", null, null),
                new Attribute(EcsService.IAM_INSTANCE_PROFILE_ATTRIBUTE, value, null, null));

        if (held) {
            assertDoesNotThrow(() -> identity.checkProfile(attributes));
        } else {
            assertEquals("InvalidParameterException",
                    assertThrows(AwsException.class, () -> identity.checkProfile(attributes)).getErrorCode());
        }
        assertThrows(AwsException.class, () -> RegisteredInstanceIdentity.acceptingNone().checkProfile(attributes));
    }

    private void assertInvalid(String message, String document, String signature) {
        assertEquals(message, assertRefused("InvalidParameterException", document, signature).getMessage());
    }

    private AwsException assertRefused(String code, String document, String signature) {
        AwsException refusal = assertThrows(AwsException.class, () -> identity.check(document, signature, REGION));
        assertEquals(code, refusal.getErrorCode());
        assertEquals(400, refusal.getHttpStatus());
        return refusal;
    }

    private static String document(String account, String region, String id) {
        return "{\"accountId\":\"%s\",\"region\":\"%s\",\"instanceId\":\"%s\"}".formatted(account, region, id);
    }
}
