package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.List;

/**
 * Refuses to connect a function to a VPC when, with IAM enforcement on, its execution role may not make the network
 * interfaces Lambda connects it with. Lambda makes them with the role's permissions
 * (https://docs.aws.amazon.com/lambda/latest/dg/configuration-vpc.html, "Required IAM permissions"), and AWS's
 * evaluation suite records what CreateFunction and UpdateFunctionConfiguration answer without them
 * (https://github.com/aws/aws-emulator-evaluation-suite, "permissions to call CreateNetworkInterface on EC2"). The
 * role is asked then alone: a function that is connected runs whatever its role may do later, as that page says.
 */
@ApplicationScoped
public class FunctionNetworkAccess {

    private static final String CREATE_INTERFACE = "ec2:CreateNetworkInterface";

    private final RoleResourceAccessAuthorizer roleAccess;

    @Inject
    public FunctionNetworkAccess(RoleResourceAccessAuthorizer roleAccess) {
        this.roleAccess = roleAccess;
    }

    /**
     * Refuses with {@code InvalidParameterValueException} when {@code roleArn} may not make an interface of the
     * security groups {@code groupIds} in each of {@code subnetIds}, for the function {@code functionArn} names.
     */
    void requireConnectable(String roleArn, String functionArn, List<String> subnetIds, List<String> groupIds) {
        AwsArnUtils.Arn function = AwsArnUtils.parse(functionArn);
        for (String subnetId : subnetIds) {
            MultivaluedMap<String, String> made = new MultivaluedHashMap<>();
            made.putSingle("SubnetId", subnetId);
            for (int i = 0; i < groupIds.size(); i++) {
                made.putSingle("SecurityGroupId." + (i + 1), groupIds.get(i));
            }
            if (RequestScopes.callAsService(function.accountId(), function.region(), () -> roleAccess.requestRefusal(
                    roleArn, CREATE_INTERFACE, SentRequest.form(made), function.partition(), function.region(),
                    function.accountId())).isPresent()) {
                throw new AwsException("InvalidParameterValueException", "The provided execution role does not have"
                        + " permissions to call CreateNetworkInterface on EC2", 400);
            }
        }
    }
}
