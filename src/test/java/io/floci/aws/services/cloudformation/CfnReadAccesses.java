package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.secretsmanager.SecretKeyAuthorizer;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SessionParameterReader;
import io.floci.aws.services.ssm.SsmSecureStringReads;
import io.floci.aws.services.ssm.SsmService;

import static org.mockito.Mockito.mock;

/** {@link CfnReadAccess} for tests that read through the services they hand it, with IAM enforcement off. */
public final class CfnReadAccesses {

    private CfnReadAccesses() {
    }

    /** Reads {@code secrets} and {@code ssm} as stored, checking nothing, as the emulator does with enforcement off. */
    public static CfnReadAccess unchecked(SecretsManagerService secrets, SsmService ssm) {
        IamEnforcementFilter enforcementOff = mock(IamEnforcementFilter.class);
        RegionResolver regions = mock(RegionResolver.class);
        SessionParameterReader parameters = new SessionParameterReader(ssm, mock(SsmSecureStringReads.class),
                mock(SecretKeyAuthorizer.class), mock(RoleResourceAccessAuthorizer.class), enforcementOff, regions);
        return new CfnReadAccess(mock(GetStackOutputRoleAuthorizer.class), secrets, mock(SecretKeyAuthorizer.class),
                parameters, enforcementOff, regions);
    }
}
