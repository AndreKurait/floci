package io.floci.aws.services.msk;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The permission Amazon MSK reads a cluster's SCRAM secrets with. No role of the customer's is involved: the MSK
 * developer guide has it that "When you associate a secret with a cluster, Amazon MSK attaches a resource policy to
 * the secret that allows your cluster to access and read the secret values", and that changing that policy "can
 * prevent your cluster from accessing your secret". So with IAM enforcement on, the secret's resource policy decides
 * every read, the ones that follow a rotation included. With it off, nothing is attached or checked.
 */
@ApplicationScoped
public class ScramSecretAccess {

    private static final String SERVICE = "kafka";
    private static final String GET_SECRET_VALUE = "secretsmanager:GetSecretValue";
    private static final String STATEMENT_ID = "AWSKafkaResourcePolicy";

    private final EmulatorConfig config;
    private final ServiceCallAuthorizer authorizer;
    private final SecretsManagerService secretsManager;
    private final ObjectMapper mapper;

    @Inject
    public ScramSecretAccess(EmulatorConfig config, ServiceCallAuthorizer authorizer,
                             SecretsManagerService secretsManager, ObjectMapper mapper) {
        this.config = config;
        this.authorizer = authorizer;
        this.secretsManager = secretsManager;
        this.mapper = mapper;
    }

    boolean enforced() {
        return config.services().iam().enforcementEnabled();
    }

    /**
     * Adds to the secret's resource policy the statement MSK reads it by, beside the customer's own, unless MSK may
     * read it already or the policy has a statement of that name, which stays as the customer left it.
     */
    void attachPolicy(String clusterArn, String secretArn) {
        if (mayRead(clusterArn, secretArn)) {
            return;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(secretArn);
        RequestScopes.callAsService(arn.accountId(), arn.region(), () -> secretsManager.updateResourcePolicy(secretArn,
                policy -> withReadStatement(policy, secretArn), arn.region()));
    }

    /**
     * Refuses a read of the secret its resource policy does not allow MSK for the cluster.
     *
     * @throws AwsException {@code InvalidSecretArn}, which a request reports for the one secret
     */
    void requireReadable(String clusterArn, String secretArn) {
        if (!mayRead(clusterArn, secretArn)) {
            throw new AwsException("InvalidSecretArn", "Amazon MSK wasn't able to access the provided secret.", 400);
        }
    }

    private boolean mayRead(String clusterArn, String secretArn) {
        return authorizer.authorize(SERVICE, GET_SECRET_VALUE, secretArn, clusterArn,
                AwsArnUtils.parse(clusterArn).accountId()) == Decision.ALLOW;
    }

    private String withReadStatement(String policy, String secretArn) {
        ObjectNode document = mapper.createObjectNode().put("Version", "2012-10-17");
        if (policy != null && !policy.isBlank()) {
            try {
                if (!(mapper.readTree(policy) instanceof ObjectNode existing)) {
                    return policy;
                }
                document = existing;
            } catch (JacksonException e) {
                // Allows nothing and cannot be added to, so the read that follows is refused.
                return policy;
            }
        }
        ArrayNode statements = mapper.createArrayNode();
        JsonNode existing = document.path("Statement");
        if (existing.isObject()) {
            statements.add(existing);
        } else {
            existing.forEach(statements::add);
        }
        for (JsonNode statement : statements) {
            if (STATEMENT_ID.equals(JsonNodes.asText(statement.path("Sid")))) {
                return policy;
            }
        }
        ObjectNode read = statements.addObject().put("Sid", STATEMENT_ID).put("Effect", "Allow");
        read.putObject("Principal").put("Service", ServicePrincipals.of(SERVICE));
        read.put("Action", GET_SECRET_VALUE).put("Resource", secretArn);
        document.set("Statement", statements);
        return document.toString();
    }
}
