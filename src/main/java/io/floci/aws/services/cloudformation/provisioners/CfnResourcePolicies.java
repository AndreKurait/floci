package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreResourcePolicyService;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.cloudwatch.logs.model.ResourcePolicy;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.s3vectors.S3VectorsService;
import io.floci.aws.services.secretsmanager.ResourcePolicyValidator;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

/**
 * The resource policies a stack puts on a secret, a queue, a topic, a stream, a vector bucket, a guardrail, a resource
 * of Bedrock AgentCore or the ECR registry, or in CloudWatch Logs under a name.
 * Such a policy says who may use the resource, so every write first asks whether the stack's service role, or the
 * caller of the operation, may make the same request of the service itself ({@link CfnResourceAccess}), as
 * {@link CfnIam} does for IAM, the writes that undo a failed change among them.
 */
@ApplicationScoped
public class CfnResourcePolicies {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** What Kinesis answers for a stream or consumer without a policy, and Bedrock for a guardrail profile. */
    private static final String NO_POLICY = "{}";

    private final Map<String, Store> stores;

    @Inject
    public CfnResourcePolicies(SecretsManagerService secrets, SqsService queues, SnsService topics,
                               CloudWatchLogsService logs, KinesisService streams, S3VectorsService vectors,
                               EcrService registry, BedrockService guardrails,
                               BedrockAgentCoreResourcePolicyService agentCore, CfnResourceAccess access,
                               ResourcePolicyValidator secretPolicies) {
        this.stores = Map.of(
                ResourcePolicyCfnProvisioner.SECRET, new Secrets(secrets, access, secretPolicies),
                ResourcePolicyCfnProvisioner.QUEUE, new Queues(queues, access),
                ResourcePolicyCfnProvisioner.TOPIC, new Topics(topics, access),
                ResourcePolicyCfnProvisioner.LOGS, new LogsPolicies(logs, access),
                ResourcePolicyCfnProvisioner.STREAM, new Streams(streams, access),
                ResourcePolicyCfnProvisioner.VECTOR_BUCKET, new VectorBuckets(vectors, access),
                ResourcePolicyCfnProvisioner.REGISTRY, new Registry(registry, access),
                ResourcePolicyCfnProvisioner.GUARDRAIL, new Guardrails(guardrails, access),
                ResourcePolicyCfnProvisioner.AGENT_CORE, new AgentCore(agentCore, access));
    }

    Store store(String type) {
        Store store = stores.get(type);
        if (store == null) {
            throw new IllegalStateException("No resource policies are kept for " + type);
        }
        return store;
    }

    /** A policy to put. {@code blockPublic} is a secret's {@code BlockPublicPolicy}, null where it is not given. */
    record Policy(String document, Boolean blockPublic) {
    }

    /** The policies of one type. A {@code target} is the resource with the policy, or the name of one of Logs. */
    interface Store {

        /** The id of the target a template names. */
        default String id(String target, String region) {
            return target;
        }

        /** The policy set on the target, null when it has none. */
        String find(String id, String region);

        void requirePut(String target, Policy policy, String region);

        void put(String id, Policy policy, String region);

        /** Puts the policy of the stack's last stable state, whose form may be from before a check of its service. */
        default void putFormer(String id, Policy policy, String region) {
            put(id, policy, region);
        }

        /** Puts back the policy the target had before a failed update, which its service may no longer take anew. */
        default void restore(String id, Policy policy, String region) {
            put(id, policy, region);
        }

        void delete(String id, String region);
    }

    private record Secrets(SecretsManagerService secrets, CfnResourceAccess access,
                           ResourcePolicyValidator policies) implements Store {

        @Override
        public String id(String target, String region) {
            return secrets.getResourcePolicy(target, region).getArn();
        }

        @Override
        public String find(String id, String region) {
            return secrets.shownResourcePolicy(secrets.getResourcePolicy(id, region));
        }

        @Override
        public void requirePut(String target, Policy policy, String region) {
            ObjectNode body = MAPPER.createObjectNode().put("SecretId", target)
                    .put("ResourcePolicy", policy.document());
            if (policy.blockPublic() != null) {
                body.put("BlockPublicPolicy", policy.blockPublic());
            }
            access.require("secretsmanager:PutResourcePolicy", body, region);
        }

        @Override
        public void put(String id, Policy policy, String region) {
            policies.requirePut(policy.document(), Boolean.TRUE.equals(policy.blockPublic()));
            restore(id, policy, region);
        }

        @Override
        public void restore(String id, Policy policy, String region) {
            secrets.putResourcePolicy(id, policy.document(), region);
        }

        @Override
        public void delete(String id, String region) {
            access.require("secretsmanager:DeleteResourcePolicy", MAPPER.createObjectNode().put("SecretId", id),
                    region);
            secrets.deleteResourcePolicy(id, region);
        }
    }

    private record Queues(SqsService queues, CfnResourceAccess access) implements Store {

        @Override
        public String find(String id, String region) {
            String policy = queues.getQueueAttributes(id, List.of("Policy"), region).get("Policy");
            return policy == null || policy.isBlank() ? null : policy;
        }

        @Override
        public void requirePut(String target, Policy policy, String region) {
            requireSet(target, policy.document(), region);
        }

        @Override
        public void put(String id, Policy policy, String region) {
            queues.setQueueAttributes(id, Map.of("Policy", policy.document()), region);
        }

        @Override
        public void putFormer(String id, Policy policy, String region) {
            queues.setFormerQueueAttributes(id, Map.of("Policy", policy.document()), region);
        }

        @Override
        public void restore(String id, Policy policy, String region) {
            queues.restoreQueueAttributes(id, Map.of("Policy", policy.document()), region);
        }

        /** SQS has no request of its own for this: an empty policy takes the queue's off. */
        @Override
        public void delete(String id, String region) {
            requireSet(id, "", region);
            queues.setQueueAttributes(id, Map.of("Policy", ""), region);
        }

        private void requireSet(String queue, String document, String region) {
            ObjectNode body = MAPPER.createObjectNode().put("QueueUrl", queue);
            body.putObject("Attributes").put("Policy", document);
            access.require("sqs:SetQueueAttributes", body, region);
        }
    }

    private record Topics(SnsService topics, CfnResourceAccess access) implements Store {

        @Override
        public String find(String id, String region) {
            return topics.customTopicPolicy(id, region).orElse(null);
        }

        @Override
        public void requirePut(String target, Policy policy, String region) {
            requireSet(target, policy.document(), region);
        }

        @Override
        public void put(String id, Policy policy, String region) {
            topics.setTopicAttributes(id, "Policy", policy.document(), region);
        }

        /** A topic always has a policy, so it gets back the one of a new topic. */
        @Override
        public void delete(String id, String region) {
            requireSet(id, "", region);
            topics.setTopicAttributes(id, "Policy", "", region);
        }

        private void requireSet(String topic, String document, String region) {
            access.require("sns:SetTopicAttributes", MAPPER.createObjectNode().put("TopicArn", topic)
                    .put("AttributeName", "Policy").put("AttributeValue", document), region);
        }
    }

    private record LogsPolicies(CloudWatchLogsService logs, CfnResourceAccess access) implements Store {

        @Override
        public String find(String id, String region) {
            return logs.describeResourcePolicies(region).stream()
                    .filter(policy -> id.equals(policy.getPolicyName()))
                    .map(ResourcePolicy::getPolicyDocument).findFirst().orElse(null);
        }

        @Override
        public void requirePut(String target, Policy policy, String region) {
            access.require("logs:PutResourcePolicy", MAPPER.createObjectNode().put("policyName", target)
                    .put("policyDocument", policy.document()), region);
        }

        @Override
        public void put(String id, Policy policy, String region) {
            logs.putResourcePolicy(id, policy.document(), region);
        }

        @Override
        public void delete(String id, String region) {
            access.require("logs:DeleteResourcePolicy", MAPPER.createObjectNode().put("policyName", id), region);
            logs.deleteResourcePolicy(id, region);
        }
    }

    private record Streams(KinesisService streams, CfnResourceAccess access) implements Store {

        @Override
        public String find(String id, String region) {
            String policy = AwsArnUtils.isArn(id) ? streams.getResourcePolicy(id, region) : NO_POLICY;
            return NO_POLICY.equals(policy) ? null : policy;
        }

        @Override
        public void requirePut(String target, Policy policy, String region) {
            access.require("kinesis:PutResourcePolicy", MAPPER.createObjectNode().put("ResourceARN", target)
                    .put("Policy", policy.document()), region);
        }

        @Override
        public void put(String id, Policy policy, String region) {
            streams.putResourcePolicy(id, policy.document(), region);
        }

        @Override
        public void delete(String id, String region) {
            access.require("kinesis:DeleteResourcePolicy", MAPPER.createObjectNode().put("ResourceARN", id), region);
            streams.deleteResourcePolicy(id, region);
        }
    }

    private record VectorBuckets(S3VectorsService vectors, CfnResourceAccess access) implements Store {

        @Override
        public String id(String target, String region) {
            return AwsArnUtils.isArn(target) ? target : vectors.getVectorBucket(target, region).getVectorBucketArn();
        }

        @Override
        public String find(String id, String region) {
            return vectors.policyOf(
                    vectors.getVectorBucket(vectors.bucketTarget(null, id, region).bucketName(), region));
        }

        @Override
        public void requirePut(String target, Policy policy, String region) {
            access.require("s3vectors:PutVectorBucketPolicy", MAPPER.createObjectNode()
                    .put(AwsArnUtils.isArn(target) ? "vectorBucketArn" : "vectorBucketName", target)
                    .put("policy", policy.document()), region);
        }

        @Override
        public void put(String id, Policy policy, String region) {
            vectors.putVectorBucketPolicy(null, id, policy.document(), region);
        }

        @Override
        public void delete(String id, String region) {
            access.require("s3vectors:DeleteVectorBucketPolicy",
                    MAPPER.createObjectNode().put("vectorBucketArn", id), region);
            vectors.deleteVectorBucketPolicy(null, id, region);
        }
    }

    /** The one policy of the account's registry in the Region, whose id is the account's. */
    private record Registry(EcrService registry, CfnResourceAccess access) implements Store {

        @Override
        public String find(String id, String region) {
            return registry.storedRegistryPolicy(id, region).orElse(null);
        }

        @Override
        public void requirePut(String target, Policy policy, String region) {
            access.require("ecr:PutRegistryPolicy", MAPPER.createObjectNode().put("policyText", policy.document()),
                    region);
        }

        @Override
        public void put(String id, Policy policy, String region) {
            registry.putRegistryPolicy(policy.document(), region);
        }

        @Override
        public void restore(String id, Policy policy, String region) {
            registry.restoreRegistryPolicy(policy.document(), region);
        }

        @Override
        public void delete(String id, String region) {
            access.require("ecr:DeleteRegistryPolicy", MAPPER.createObjectNode(), region);
            registry.deleteRegistryPolicy(region);
        }
    }

    private record Guardrails(BedrockService guardrails, CfnResourceAccess access) implements Store {

        @Override
        public String find(String id, String region) {
            String policy = guardrails.getResourcePolicy(id, region);
            return NO_POLICY.equals(policy) ? null : policy;
        }

        @Override
        public void requirePut(String target, Policy policy, String region) {
            access.require("bedrock:PutResourcePolicy", MAPPER.createObjectNode().put("resourceArn", target)
                    .put("resourcePolicy", policy.document()), region);
        }

        @Override
        public void put(String id, Policy policy, String region) {
            guardrails.putResourcePolicy(id, policy.document(), region);
        }

        @Override
        public void delete(String id, String region) {
            access.require("bedrock:DeleteResourcePolicy", MAPPER.createObjectNode().put("resourceArn", id), region);
            guardrails.deleteResourcePolicy(id, region);
        }
    }

    private record AgentCore(BedrockAgentCoreResourcePolicyService policies, CfnResourceAccess access)
            implements Store {

        @Override
        public String find(String id, String region) {
            try {
                return policies.get(id);
            } catch (AwsException e) {
                if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                    return null;
                }
                throw e;
            }
        }

        @Override
        public void requirePut(String target, Policy policy, String region) {
            access.require("bedrock-agentcore:PutResourcePolicy", MAPPER.createObjectNode().put("resourceArn", target)
                    .put("policy", policy.document()), region);
        }

        @Override
        public void put(String id, Policy policy, String region) {
            policies.put(id, policy.document());
        }

        @Override
        public void delete(String id, String region) {
            access.require("bedrock-agentcore:DeleteResourcePolicy",
                    MAPPER.createObjectNode().put("resourceArn", id), region);
            policies.delete(id);
        }
    }
}
