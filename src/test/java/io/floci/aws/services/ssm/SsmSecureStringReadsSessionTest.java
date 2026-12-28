package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.SecretKeyAuthorizer;
import io.floci.aws.services.ssm.SsmSecureStringReads.Stored;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** A SecureString is decrypted for a session IAM resolved as it is for a signer: with the session's policies and the key's. */
class SsmSecureStringReadsSessionTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String KEY = "arn:aws:kms:" + REGION + ":" + ACCOUNT + ":key/1234";
    private static final String PARAMETER_ARN = "arn:aws:ssm:" + REGION + ":" + ACCOUNT + ":parameter/app/password";
    private static final Stored STORED = new Stored(PARAMETER_ARN, KEY, "plaintext", null);

    private final IamEnforcementFilter filter = mock(IamEnforcementFilter.class);
    private final RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
    private final KmsService kms = mock(KmsService.class);
    private final SsmSecureStringReads reads = new SsmSecureStringReads(filter, roleAccess, kms,
            mock(RegionResolver.class), mock(SecretKeyAuthorizer.class));
    private final CallerContext policies = CallerContext.of(List.of("{\"Statement\":[]}"));
    private final CallerArns arns = CallerArns.accountRoot(
            "arn:aws:sts::" + ACCOUNT + ":assumed-role/stack/AWSCloudFormation", ACCOUNT);
    private final Caller.Session session = new Caller.Session(policies, arns);
    private final ObjectNode request = JsonNodeFactory.instance.objectNode().put("WithDecryption", true);

    @BeforeEach
    void setUp() {
        when(filter.enforces()).thenReturn(true);
        request.putArray("Names").add("/app/password");
    }

    @Test
    void theSessionIsCheckedForKmsDecryptOnTheParametersKeyBeforeItsValueIsRead() {
        when(roleAccess.forwardedSessionRefusal(eq(policies), eq(arns), any(Forwarded.class), eq(KEY), eq(ACCOUNT),
                eq(REGION), any(JsonNode.class))).thenReturn(Optional.empty());

        assertEquals("plaintext", reads.plaintext("GetParameters", request, session, STORED, REGION));

        ArgumentCaptor<Forwarded> checked = ArgumentCaptor.forClass(Forwarded.class);
        verify(roleAccess, atLeastOnce()).forwardedSessionRefusal(eq(policies), eq(arns), checked.capture(), eq(KEY),
                eq(ACCOUNT), eq(REGION), any(JsonNode.class));
        assertTrue(checked.getAllValues().stream().anyMatch(use -> "kms:Decrypt".equals(use.action())),
                checked.getAllValues().toString());
    }

    @Test
    void aSessionTheKeyRefusesIsRefusedAsAccessDeniedAndNothingIsDecrypted() {
        when(roleAccess.forwardedSessionRefusal(any(), any(), any(Forwarded.class), any(), any(), any(),
                any(JsonNode.class))).thenReturn(Optional.of("not authorized to perform: kms:Decrypt"));
        Stored encrypted = new Stored(PARAMETER_ARN, KEY, "plaintext", "Y2lwaGVy");

        AwsException refused = assertThrows(AwsException.class,
                () -> reads.plaintext("GetParameters", request, session, encrypted, REGION));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("not authorized to perform: kms:Decrypt", refused.getMessage());
    }

    @Test
    void aReaderNamingNobodyIsRefusedWithEnforcementOn() {
        for (Caller.Session none : new Caller.Session[] {null, new Caller.Session(null, arns),
                new Caller.Session(policies, null)}) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> reads.plaintext("GetParameters", request, none, STORED, REGION));

            assertEquals("AccessDeniedException", refused.getErrorCode());
            assertEquals("The request names no caller.", refused.getMessage());
        }

        verifyNoInteractions(roleAccess);
    }

    @Test
    void withEnforcementOffNothingIsCheckedAndTheValueIsReadAsStored() {
        when(filter.enforces()).thenReturn(false);

        assertEquals("plaintext", reads.plaintext("GetParameters", request, session, STORED, REGION));

        verifyNoInteractions(roleAccess);
    }
}
