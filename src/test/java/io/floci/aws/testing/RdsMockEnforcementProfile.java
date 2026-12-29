package io.floci.aws.testing;

import io.quarkus.test.junit.QuarkusTestProfile;

import java.util.HashMap;
import java.util.Map;

/**
 * IAM and SCP enforcement with the RDS container layer mocked, for the CloudFormation classes that check what a stack
 * role or a StackSet execution role may read when a resource names an {@code ssm-secure} dynamic reference: the one
 * place CloudFormation accepts one is the master password of an RDS DB instance or cluster, and no database container
 * starts under {@code floci.services.rds.mock=true}. {@code CloudFormationReadEnforcementIntegrationTest} relies on
 * both settings, and so do {@code CloudFormationRequestChoiceIamIntegrationTest} and
 * {@code CloudFormationRollbackRequestsIamIntegrationTest}, whose stacks change databases. DocumentDB and Neptune start
 * none either, as pulling an image can take longer than a test waits for its stack. Load balancers forward here
 * ({@code floci.services.elbv2.mock=false}), which {@code ElbV2LambdaTargetPermissionIntegrationTest} relies on.
 * Quarkus builds the application once per distinct profile class, so a class that needs only one of these belongs
 * under {@link IamEnforcementProfile} or
 * {@link RdsMockProfile}.
 */
public class RdsMockEnforcementProfile implements QuarkusTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        Map<String, String> overrides = new HashMap<>(IamEnforcementProfile.enforcementOverrides());
        overrides.put("floci.services.rds.mock", "true");
        overrides.put("floci.services.docdb.mock", "true");
        overrides.put("floci.services.neptune.mock", "true");
        overrides.put("floci.services.elbv2.mock", "false");
        return overrides;
    }
}
