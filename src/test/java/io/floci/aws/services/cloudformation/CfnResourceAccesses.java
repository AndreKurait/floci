package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.provisioners.CfnIam;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;

import static org.mockito.Mockito.mock;

/** {@link CfnResourceAccess} for tests that build a provisioner by hand, with IAM enforcement off. */
public final class CfnResourceAccesses {

    private CfnResourceAccesses() {
    }

    /** Checks nothing, as the emulator does with enforcement off. */
    public static CfnResourceAccess unchecked() {
        return new CfnResourceAccess(mock(IamEnforcementFilter.class), mock(GetStackOutputRoleAuthorizer.class),
                mock(RoleResourceAccessAuthorizer.class), mock(RegionResolver.class));
    }

    /** {@code iam} as the provisioners use it, with nothing checked. */
    public static CfnIam uncheckedIam(IamService iam) {
        return new CfnIam(iam, unchecked());
    }
}
