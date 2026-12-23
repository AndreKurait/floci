package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.secretsmanager.SecretKeyAuthorizer;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import io.floci.aws.services.ssm.SessionParameterReader;
import io.floci.aws.services.ssm.SessionParameterReader.ParameterValue;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * What a stack names is read as the stack's execution role, or as the caller of the operation, and as nobody where
 * neither is known; with IAM enforcement off it is read as stored.
 */
class CfnReadAccessTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "eu-west-1";

    private final GetStackOutputRoleAuthorizer roleAuthorizer = mock(GetStackOutputRoleAuthorizer.class);
    private final SecretsManagerService secrets = mock(SecretsManagerService.class);
    private final SecretKeyAuthorizer secretKeys = mock(SecretKeyAuthorizer.class);
    private final SessionParameterReader parameters = mock(SessionParameterReader.class);
    private final IamEnforcementFilter filter = mock(IamEnforcementFilter.class);
    private final RegionResolver regions = mock(RegionResolver.class);
    private final CfnReadAccess reads = new CfnReadAccess(roleAuthorizer, secrets, secretKeys, parameters, filter,
            regions);
    private final Caller.Session session = new Caller.Session(CallerContext.of(List.of("{\"Statement\":[]}")),
            CallerArns.accountRoot("arn:aws:sts::" + ACCOUNT + ":assumed-role/stack/AWSCloudFormation", ACCOUNT));

    @BeforeEach
    void setUp() {
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        when(regions.partitionForRegion(REGION)).thenReturn("aws");
        when(roleAuthorizer.reader(ACCOUNT, "aws")).thenReturn(Optional.of(session));
    }

    private static SecretVersion secret(String value) {
        SecretVersion version = new SecretVersion();
        version.setSecretString(value);
        return version;
    }

    @Test
    void withEnforcementOffASecretIsReadAsStoredAndNobodyIsLookedUp() {
        when(filter.enforces()).thenReturn(false);
        when(secrets.getSecretValue("db", "v1", "AWSCURRENT", REGION)).thenReturn(secret("hunter2"));

        assertEquals("hunter2", reads.secretString("db", "v1", "AWSCURRENT", REGION));

        verifyNoInteractions(secretKeys, roleAuthorizer);
    }

    @Test
    void withEnforcementOnASecretIsReadAsTheStacksSession() {
        when(filter.enforces()).thenReturn(true);
        when(secretKeys.getSecretValue(session, "db", null, null, REGION)).thenReturn(secret("hunter2"));

        assertEquals("hunter2", reads.secretString("db", null, null, REGION));

        verifyNoInteractions(secrets);
    }

    @Test
    void aSecretIsRefusedWhereNoCallerIsKnownAndNeverReadAsRoot() {
        when(filter.enforces()).thenReturn(true);
        when(roleAuthorizer.reader(ACCOUNT, "aws")).thenReturn(Optional.empty());

        AwsException refused = assertThrows(AwsException.class, () -> reads.secretString("db", null, null, REGION));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals("The request names no caller.", refused.getMessage());
        verifyNoInteractions(secrets, secretKeys);
    }

    @Test
    void aSecretIsRefusedForASessionWithNoPolicies() {
        when(filter.enforces()).thenReturn(true);
        when(roleAuthorizer.reader(ACCOUNT, "aws")).thenReturn(Optional.of(new Caller.Session(null, session.session())));

        assertThrows(AwsException.class, () -> reads.secretString("db", null, null, REGION));

        verifyNoInteractions(secrets, secretKeys);
    }

    @Test
    void whatTheCallersChecksRefuseIsNotAnswered() {
        when(filter.enforces()).thenReturn(true);
        when(secretKeys.getSecretValue(any(Caller.class), anyString(), isNull(), isNull(), anyString()))
                .thenThrow(new AwsException("AccessDeniedException", "kms:Decrypt refused", 400));

        AwsException refused = assertThrows(AwsException.class, () -> reads.secretString("db", null, null, REGION));

        assertEquals("kms:Decrypt refused", refused.getMessage());
    }

    @Test
    void aParameterIsReadAsTheSessionWithEnforcementOn() {
        when(filter.enforces()).thenReturn(true);
        ParameterValue value = new ParameterValue("String", "v");
        when(parameters.read(session, "/p", false, REGION)).thenReturn(value);
        when(parameters.readVersion(session, "/p", 3, true, REGION)).thenReturn(value);

        assertEquals(value, reads.parameter("/p", false, REGION));
        assertEquals(value, reads.parameterVersion("/p", 3, REGION));
    }

    @Test
    void aParameterIsPassedNoReaderWithEnforcementOffAndNobodyIsLookedUp() {
        when(filter.enforces()).thenReturn(false);
        ParameterValue value = new ParameterValue("String", "v");
        when(parameters.read(isNull(), anyString(), anyBoolean(), anyString()))
                .thenReturn(value);

        assertEquals(value, reads.parameter("/p", true, REGION));

        verifyNoInteractions(roleAuthorizer);
    }

    @Test
    void aParameterIsPassedNoReaderWhereNoCallerIsKnownSoItIsRefused() {
        when(filter.enforces()).thenReturn(true);
        when(roleAuthorizer.reader(ACCOUNT, "aws")).thenReturn(Optional.empty());
        when(parameters.read(isNull(), anyString(), anyBoolean(), anyString()))
                .thenThrow(new AwsException("AccessDeniedException", "The request names no caller.", 400));

        assertThrows(AwsException.class, () -> reads.parameter("/p", true, REGION));

        verify(parameters).read(null, "/p", true, REGION);
    }
}
