package io.floci.aws.services.glue;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;

import java.util.Optional;

/** The {@code Role} of a job or a crawler, which Glue takes as an ARN or as a role's name, with or without its path. */
final class GlueRoles {

    private GlueRoles() {
    }

    /**
     * The ARN of the role {@code name} names in {@code accountId}, that of the stored role when there is one, whose
     * path a bare name leaves out.
     */
    static String arnOfName(IamService iamService, String partition, String accountId, String name) {
        int slash = name.lastIndexOf('/');
        String expectedArn = AwsArnUtils.Arn.global(partition, "iam", accountId, IamResourceType.ROLE.prefix() + name)
                .toString();
        if (iamService != null) {
            Optional<IamRole> found = iamService.findRole(accountId, name.substring(slash + 1));
            if (slash >= 0) {
                found = found.filter(role -> IamService.roleArnMatches(expectedArn, role));
            }
            if (found.isPresent()) {
                return found.get().getArn();
            }
        }
        return expectedArn;
    }
}
