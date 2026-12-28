package io.floci.aws.services.efs;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * Supplies the policy of an EFS file system to IAM policy evaluation, owned by the account its ARN names: for the
 * clients that mount it ({@link EfsClientAccess}) and for the calls of the EFS API on it, which it decides too, as "The
 * lockout safety check determines whether the policy in the request will lock out, or prevent, the IAM principal that is
 * making the request from making future PutFileSystemPolicy requests on this file system."
 *
 * <p>A file system without one has the default policy, which speaks of clients only.
 *
 * @see <a href="https://docs.aws.amazon.com/efs/latest/ug/iam-access-control-nfs-efs.html">AWS's page</a>
 */
@ApplicationScoped
public class EfsResourcePolicyProvider implements ResourcePolicyProvider {

    /**
     * "The default EFS file system policy does not use IAM to authenticate, and grants full access to any anonymous
     * client that can connect to the file system using a mount target", and none "to clients that connect through EFS
     * Endpoints from outside a VPC".
     */
    private static final String DEFAULT_POLICY = """
            {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": "*",
              "Action": ["elasticfilesystem:ClientMount", "elasticfilesystem:ClientWrite",
                         "elasticfilesystem:ClientRootAccess"],
              "Condition": {"Bool": {"elasticfilesystem:AccessedViaMountTarget": "true"}}}]}
            """;
    private static final Set<String> CLIENT_ACTIONS = Set.of(EfsClientAccess.MOUNT, EfsClientAccess.WRITE,
            EfsClientAccess.ROOT_ACCESS);

    private final EfsService efs;
    private final ObjectMapper objectMapper;

    @Inject
    public EfsResourcePolicyProvider(EfsService efs, ObjectMapper objectMapper) {
        this.efs = efs;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return getResourcePolicies(credentialScope, null, resourceArn);
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String action, String resourceArn) {
        Optional<AwsArnUtils.Arn> fileSystem = ResourcePolicyProvider.regionalArn(resourceArn, "elasticfilesystem")
                .filter(arn -> arn.resource().startsWith(EfsResourceType.FILE_SYSTEM.prefix()));
        if (fileSystem.isEmpty()) {
            return List.of();
        }
        String document = efs.storedFileSystemPolicy(fileSystem.get())
                .orElse(action != null && CLIENT_ACTIONS.contains(action) ? DEFAULT_POLICY : null);
        return ResourcePolicyProvider.attached(objectMapper, resourceArn, document);
    }
}
