package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.configservice.AwsConfigService;
import io.floci.aws.services.configservice.model.ConfigRule;
import io.floci.aws.services.dynamodb.DynamoDbFacade;
import io.floci.aws.services.dynamodb.backend.DynamoDbOperations.Scope;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.aws.services.eventbridge.EventBridgeService;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Queue;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What tells the entity a stack resource names from one made later under the same name, for a delete that is retried
 * after it failed.
 *
 * <p>A resource whose delete failed stays in the stack, and what the stack holds of it is a name. Somebody can remove
 * the entity and make another under that name before the stack retries, on a later update or a later
 * {@code DeleteStack}, and the retry would remove what the stack never made. So a failed delete keeps, with the
 * resource, what the service gave the entity: an id or a creation time, which a later entity under the same name does
 * not share. A retry reads it again. An entity that is not the one kept stays as it is, reported
 * {@code DELETE_SKIPPED} with the reason. The same holds for an entity a replacement left behind, which the resource
 * owes a delete ({@link ReplacementCleanup}).
 *
 * <p>Every reader is here, one per type whose physical id is only a name and that holds data, and for the rules whose
 * name an update may take back. A type with no reader keeps nothing and is deleted on a retry as before, and so is a
 * resource whose delete failed before this was kept: with nothing to compare, the retry goes ahead.
 */
@ApplicationScoped
public class CfnEntityIdentities {

    /** What a resource whose delete failed keeps of the entity it failed on. */
    public static final String IDENTITY_ATTR = "__FlociDeleteIdentity";
    /** The physical id {@link #IDENTITY_ATTR} was read for: it tells nothing of an entity under another one. */
    public static final String IDENTITY_OF_ATTR = "__FlociDeleteIdentityOf";

    private static final Logger LOG = Logger.getLogger(CfnEntityIdentities.class);
    private static final String DELETE_FAILED = "DELETE_FAILED";

    /** Reads what tells the entity a physical id names, or empty when no entity holds the id. */
    @FunctionalInterface
    private interface Reader {
        Optional<String> read(String physicalId, String region, String accountId);
    }

    private final Map<String, Reader> readers;

    @Inject
    public CfnEntityIdentities(S3Service s3, SqsService sqs, SnsService sns, DynamoDbFacade dynamoDb,
                               CloudWatchLogsService logs, KinesisService kinesis, CfnIam iam,
                               AwsConfigService config, EventBridgeService eventBridge) {
        Reader table = (name, region, account) -> table(dynamoDb, name, region, account);
        this.readers = Map.ofEntries(
                Map.entry("AWS::S3::Bucket", (name, region, account) -> bucket(s3, name)),
                Map.entry("AWS::SQS::Queue", (url, region, account) -> queue(sqs, url, region)),
                Map.entry("AWS::SNS::Topic", (arn, region, account) -> topic(sns, arn, region, account)),
                Map.entry("AWS::DynamoDB::Table", table),
                Map.entry("AWS::DynamoDB::GlobalTable", table),
                Map.entry("AWS::Logs::LogGroup", (name, region, account) -> logGroup(logs, name, region)),
                Map.entry("AWS::Kinesis::Stream", (name, region, account) -> stream(kinesis, name, region, account)),
                Map.entry("AWS::IAM::Role", (name, region, account) -> role(iam, name)),
                Map.entry("AWS::IAM::ManagedPolicy", (arn, region, account) -> policy(iam, arn)),
                Map.entry("AWS::Config::ConfigRule", (name, region, account) -> configRule(config, name, region)),
                Map.entry("AWS::Events::Rule", (id, region, account) -> eventRule(eventBridge, id, region)));
    }

    private CfnEntityIdentities() {
        this.readers = Map.of();
    }

    /** No reader: nothing is kept, and a retried delete always goes ahead. */
    public static CfnEntityIdentities none() {
        return new CfnEntityIdentities();
    }

    /**
     * Keeps what tells the entity of a resource whose delete just failed from one made later under the same name.
     * Nothing is kept when the type cannot tell, the entity is gone or it cannot be read, and what an earlier failure
     * kept for the same physical id stays: it names the entity the stack made.
     */
    public void record(StackResource resource, String region, String accountId) {
        String physicalId = resource.getPhysicalId();
        Map<String, String> attributes = resource.getAttributes();
        if (physicalId == null || physicalId.equals(attributes.get(IDENTITY_OF_ATTR))) {
            return;
        }
        attributes.remove(IDENTITY_ATTR);
        attributes.remove(IDENTITY_OF_ATTR);
        of(resource.getResourceType(), physicalId, region, accountId).ifPresent(identity -> {
            attributes.put(IDENTITY_ATTR, identity);
            attributes.put(IDENTITY_OF_ATTR, physicalId);
        });
    }

    /**
     * What tells the entity of a physical id from one made later under it, or empty when the type cannot tell, no
     * entity has the id or it cannot be read.
     */
    Optional<String> of(String resourceType, String physicalId, String region, String accountId) {
        try {
            return read(resourceType, physicalId, region, accountId);
        } catch (RuntimeException e) {
            LOG.debugv(e, "Could not read the identity of {0} ({1})", resourceType, physicalId);
            return Optional.empty();
        }
    }

    /**
     * Why a delete retried after it failed leaves the entity alone, or empty when it goes ahead: the resource kept what
     * identified the entity it failed on, for the physical id it has now, and the entity under the name now is another
     * one, made since, which the stack never created.
     *
     * @throws IllegalStateException when the entity cannot be read to tell. The retry fails then, and the resource stays
     *         {@code DELETE_FAILED} for the next one, as deleting would remove what may be another entity
     */
    public Optional<String> replacedSince(StackResource resource, String region, String accountId) {
        Map<String, String> attributes = resource.getAttributes();
        String kept = attributes.get(IDENTITY_ATTR);
        String physicalId = resource.getPhysicalId();
        if (kept == null || physicalId == null || !DELETE_FAILED.equals(resource.getStatus())
                || !physicalId.equals(attributes.get(IDENTITY_OF_ATTR))) {
            return Optional.empty();
        }
        return replacedSince(kept, resource.getResourceType(), physicalId, region, accountId);
    }

    /**
     * Why a delete leaves the entity of a physical id alone, or empty when it goes ahead: it is not the one that
     * {@link #of} gave {@code kept} for.
     *
     * @throws IllegalStateException when the entity cannot be read to tell
     */
    Optional<String> replacedSince(String kept, String resourceType, String physicalId, String region,
                                   String accountId) {
        String subject = resourceType + " " + physicalId;
        try {
            return read(resourceType, physicalId, region, accountId).filter(live -> !live.equals(kept))
                    .map(live -> subject + " is no longer the one this stack created, so it is left in place");
        } catch (RuntimeException e) {
            LOG.debugv(e, "Could not read the identity of {0} to retry its delete", subject);
            // No cause: a not-found inside it would read as an entity that is already gone.
            throw new IllegalStateException(subject + " could not be read to tell whether it is the one this stack"
                    + " created, so it is not deleted: " + e.getMessage());
        }
    }

    private Optional<String> read(String resourceType, String physicalId, String region, String accountId) {
        Reader reader = readers.get(resourceType);
        return reader == null ? Optional.empty() : reader.read(physicalId, region, accountId);
    }

    /** The creation date of the bucket under the name. */
    private static Optional<String> bucket(S3Service s3, String name) {
        return s3.listBuckets().stream()
                .filter(bucket -> bucket.getName().equals(name))
                .findFirst()
                .map(Bucket::getCreationDate)
                .map(Object::toString);
    }

    /** The creation time of the queue the URL names. */
    private static Optional<String> queue(SqsService sqs, String queueUrl, String region) {
        String queueName = queueUrl.substring(queueUrl.lastIndexOf('/') + 1);
        String account = SqsService.queueAccount(queueUrl);
        return sqs.listQueues(queueName, region).stream()
                .filter(queue -> queueName.equals(queue.getQueueName())
                        && (account == null || account.equals(queue.getAccountId())))
                .findFirst()
                .map(Queue::getCreatedTimestamp)
                .map(Object::toString);
    }

    /** The creation time of the topic the ARN names. */
    private static Optional<String> topic(SnsService sns, String topicArn, String region, String accountId) {
        SnsService.DriftTopic topic = sns.readTopicForDrift(topicArn, region, accountId);
        return topic.absent() ? Optional.empty() : Optional.of(topic.createdAt().toString());
    }

    /** The creation time of the table under the name. */
    private static Optional<String> table(DynamoDbFacade dynamoDb, String name, String region, String accountId) {
        try {
            return Optional.ofNullable(dynamoDb.tables().describeTable(new Scope(accountId, region), name))
                    .map(TableDefinition::getCreationDateTime)
                    .map(Object::toString);
        } catch (AwsException e) {
            return absent(e, "ResourceNotFoundException");
        }
    }

    /** The creation time of the group under the name. */
    private static Optional<String> logGroup(CloudWatchLogsService logs, String name, String region) {
        return logs.describeLogGroups(name, region).stream()
                .filter(group -> name.equals(group.getLogGroupName()))
                .findFirst()
                .filter(group -> group.getCreatedTime() != 0)
                .map(group -> String.valueOf(group.getCreatedTime()));
    }

    /** The creation time of the stream under the name. */
    private static Optional<String> stream(KinesisService kinesis, String name, String region, String accountId) {
        try {
            return Optional.ofNullable(kinesis.describeStreamForAccount(accountId, name, region)
                            .getStreamCreationTimestamp())
                    .map(Object::toString);
        } catch (AwsException e) {
            return absent(e, "ResourceNotFoundException");
        }
    }

    /** The id IAM gave the role, read through {@link CfnIam} as every other use of IAM here is. */
    private static Optional<String> role(CfnIam iam, String roleName) {
        try {
            return Optional.ofNullable(iam.getRole(roleName).getRoleId());
        } catch (AwsException e) {
            return absent(e, "NoSuchEntity");
        }
    }

    /** The id IAM gave the policy. */
    private static Optional<String> policy(CfnIam iam, String policyArn) {
        try {
            return Optional.ofNullable(iam.getPolicy(policyArn).getPolicyId());
        } catch (AwsException e) {
            return absent(e, "NoSuchEntity");
        }
    }

    /** The id AWS Config gave the rule. */
    private static Optional<String> configRule(AwsConfigService config, String ruleName, String region) {
        try {
            return config.describeConfigRules(region, List.of(ruleName)).stream().findFirst()
                    .map(ConfigRule::configRuleId);
        } catch (AwsException e) {
            return absent(e, "NoSuchConfigRuleException");
        }
    }

    /** The creation time of the rule, on the event bus its physical id carries. */
    private static Optional<String> eventRule(EventBridgeService eventBridge, String physicalId, String region) {
        try {
            return Optional.ofNullable(eventBridge.describeRule(EventsCfnProvisioner.ruleNameOf(physicalId),
                            EventsCfnProvisioner.busNameOf(physicalId), region).getCreatedAt())
                    .map(Object::toString);
        } catch (AwsException e) {
            return absent(e, "ResourceNotFoundException");
        }
    }

    /** No entity holds the name when the service says so with {@code notFoundCode}; any other refusal is passed on. */
    private static Optional<String> absent(AwsException failure, String notFoundCode) {
        if (!notFoundCode.equals(failure.getErrorCode())) {
            throw failure;
        }
        return Optional.empty();
    }
}
