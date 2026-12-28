package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.CheckDecision;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A session IAM resolved reads a secret as secretsmanager:GetSecretValue on its ARN by the session's own policies. */
class SecretKeyAuthorizerSessionTest {

    private static final String ACCOUNT = "123456789012";
    private static final String REGION = "us-east-1";
    private static final String SECRET_ARN = "arn:aws:secretsmanager:" + REGION + ":" + ACCOUNT + ":secret:db-AbCdEf";

    private final SecretsManagerService service = mock(SecretsManagerService.class);
    private final IamEnforcementFilter filter = mock(IamEnforcementFilter.class);
    private final RoleResourceAccessAuthorizer roleAccess = mock(RoleResourceAccessAuthorizer.class);
    private final RegionResolver regions = mock(RegionResolver.class);
    private final SecretKeyAuthorizer authorizer = new SecretKeyAuthorizer(new ForwardedRequestAuthorizer(filter,
            roleAccess, mock(ServiceCallAuthorizer.class), mock(IamConditionContextResolver.class),
            mock(ResourceArnBuilder.class)), service, filter, regions);
    private final CallerContext policies = CallerContext.of(List.of("{\"Statement\":[]}"));
    private final CallerArns arns = CallerArns.accountRoot(
            "arn:aws:sts::" + ACCOUNT + ":assumed-role/stack/AWSCloudFormation", ACCOUNT);
    private final Caller.Session session = new Caller.Session(policies, arns);

    @BeforeEach
    void setUp() {
        when(filter.enforces()).thenReturn(true);
        when(regions.partitionForRegion(REGION)).thenReturn("aws");
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        Secret secret = new Secret();
        secret.setArn(SECRET_ARN);
        when(service.describeSecret("db", REGION)).thenReturn(secret);
        when(roleAccess.requestRefusalAs(eq("secretsmanager:GetSecretValue"), any(SentRequest.class), eq("aws"),
                eq(REGION), eq(ACCOUNT), any(CheckDecision.class), any())).thenAnswer(invocation -> invocation
                        .<CheckDecision>getArgument(5)
                        .refusal(new RequestChecks.Check("secretsmanager:GetSecretValue", SECRET_ARN, Map.of()),
                                Map.of()));
    }

    @Test
    void aSessionTheSecretsPolicyAllowsReadsTheSecret() {
        SecretVersion version = new SecretVersion();
        when(roleAccess.sessionRefusal(eq(policies), eq(arns), eq("secretsmanager:GetSecretValue"), eq(SECRET_ARN),
                eq(REGION), any(), any())).thenReturn(Optional.empty());
        when(service.getSecretValue(eq(SECRET_ARN), isNull(), isNull(), eq(REGION), any(SecretKeyAccess.class)))
                .thenReturn(version);

        assertSame(version, authorizer.getSecretValue(session, "db", null, null, REGION));
    }

    @Test
    void aSessionTheSecretRefusesIsRefusedAndTheSecretIsNeverRead() {
        when(roleAccess.sessionRefusal(eq(policies), eq(arns), eq("secretsmanager:GetSecretValue"), eq(SECRET_ARN),
                eq(REGION), any(), any())).thenReturn(Optional.of("not authorized to perform: GetSecretValue"));

        AwsException refused = assertThrows(AwsException.class,
                () -> authorizer.getSecretValue(session, "db", null, null, REGION));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("not authorized to perform: GetSecretValue", refused.getMessage());
        verify(service, never()).getSecretValue(any(), any(), any(), any(), any(SecretKeyAccess.class));
    }
}
