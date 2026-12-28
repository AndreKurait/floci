package io.floci.aws.services.codedeploy;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What IAM asks CodeDeploy of the resources a request names: the deployment group a deployment is in, the tags of an
 * application or a deployment group, and the deployment configuration of a deployment group. Their ARNs hold only names,
 * which the request gives.
 */
@ApplicationScoped
public class CodeDeployStoredResourceArns implements StoredResourceArns {

    private static final String DEPLOYMENT_CONFIG = "deploymentConfigName";

    private final CodeDeployService codeDeploy;

    @Inject
    public CodeDeployStoredResourceArns(CodeDeployService codeDeploy) {
        this.codeDeploy = codeDeploy;
    }

    @Override
    public String namespace() {
        return "codedeploy";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    @Override
    public List<String> through(String member, String value, String region) {
        return "deploymentId".equals(member) || "deploymentIds[]".equals(member)
                ? codeDeploy.findDeploymentGroupArn(region, value).stream().toList() : List.of();
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return codeDeploy.storedTags(arn);
    }

    /** The name of the deployment configuration of the deployment group whose ARN is {@code arn}. */
    @Override
    public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
        List<String> configs = members.contains(DEPLOYMENT_CONFIG) ? codeDeploy.deploymentConfigsOf(arn) : List.of();
        return configs.isEmpty() ? Map.of() : Map.of(DEPLOYMENT_CONFIG, configs);
    }
}
