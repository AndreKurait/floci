package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnRequestRefusedException;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Rollback bookkeeping shared by every {@link CfnResourceProvisioner} and read by
 * {@code CloudFormationService}. It lives here so the ownership marker and the cleanup logging
 * stay single-sourced across the per-service provisioners.
 */
public final class CfnRollback {

    private static final Logger LOG = Logger.getLogger(CfnRollback.class);
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /**
     * Marks a resource whose backing entity this stack created. {@code CloudFormationService} reads
     * it to decide whether a CREATE_FAILED resource still has to be deleted during stack rollback.
     */
    public static final String ROLLBACK_OWNED_ATTR = "__FlociRollbackOwned";

    /** Marks a new resource that failed and is deleted already, so that the rollback only reports it. */
    public static final String ROLLBACK_DELETED_ATTR = "__FlociRollbackDeleted";

    /**
     * Marks a resource whose prior physical entity is still intact after a failed update, so the
     * rollback must not try to restore it. Set by a provisioner that creates the replacement before
     * deleting the original; read by {@code CloudFormationService} when deciding what a rollback
     * owes. Lives here so every provisioner in this package can set it.
     */
    public static final String UPDATE_ROLLBACK_RESTORED_ATTR = "__FlociUpdateRollbackRestored";

    /** The value of the marker above where no provisioner says so, but none keeps anything to restore from either. */
    public static final String RESTORED_AS_FAR_AS_KNOWN = "unknown";

    /** Its value where the update wrote nothing of the resource, which may owe the undo of an earlier one as before. */
    public static final String WROTE_NOTHING = "wroteNothing";

    /** Why the rollback of an update that wrote nothing could not undo an earlier one, until the stack has said so. */
    public static final String EARLIER_UNDO_FAILURE_ATTR = "__FlociEarlierUndoFailure";

    /**
     * Carries the reason a provisioner's own restoration attempt did not complete after a failed
     * update, so the rollback walker of {@code CloudFormationService} reports UPDATE_ROLLBACK_FAILED
     * with that reason instead of claiming the prior entity is live. Lives here for the same reason
     * as the marker above.
     */
    public static final String UPDATE_ROLLBACK_FAILURE_ATTR = "__FlociUpdateRollbackFailure";

    /** The namespace, credentials, secret and attributes overwritten by a Serverless namespace update. */
    public static final String REDSHIFT_SERVERLESS_NAMESPACE_UPDATE_SNAPSHOT_ATTR =
            "__FlociRedshiftServerlessNamespaceUpdateSnapshot";

    /**
     * Holds the configuration a pipe carried before the update in flight mutated it, so a failed
     * stack update can put it back. Written by {@code PipesCfnProvisioner} before its first
     * mutating call and spent by its {@code rollbackUpdate}. Lives here beside the other rollback
     * markers rather than on the provisioner, so the marker names stay in one place.
     */
    public static final String PIPE_UPDATE_SNAPSHOT_ATTR = "__FlociPipeUpdateSnapshot";

    /**
     * Holds the subnets a kept ELBv2 load balancer had before the update in flight moved it,
     * comma-joined, so a failed stack update can move it back. Written by
     * {@code ElbV2CfnProvisioner} after its SetSubnets and spent by its {@code rollbackUpdate},
     * retained across a failed move back.
     */
    public static final String LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR = "__FlociLoadBalancerSubnetsUpdateSnapshot";
    /**
     * The addresses that {@code SubnetMappings} had given those subnets, as such mappings, kept and spent with them. A
     * load balancer without any has no such record.
     */
    public static final String LOAD_BALANCER_ADDRESSES_UPDATE_SNAPSHOT_ATTR =
            "__FlociLoadBalancerAddressesUpdateSnapshot";
    /** The IP address type it had before that update, kept and spent in the same way. */
    public static final String LOAD_BALANCER_IP_ADDRESS_TYPE_UPDATE_SNAPSHOT_ATTR =
            "__FlociLoadBalancerIpAddressTypeUpdateSnapshot";
    /** The security groups it had before that update, kept and spent in the same way. */
    public static final String LOAD_BALANCER_SECURITY_GROUPS_UPDATE_SNAPSHOT_ATTR =
            "__FlociLoadBalancerSecurityGroupsUpdateSnapshot";
    public static final String LOAD_BALANCER_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR = "__FlociLoadBalancerAttributesUpdateSnapshot";
    public static final String LOAD_BALANCER_SOURCE_NAT_UPDATE_SNAPSHOT_ATTR = "__FlociLoadBalancerSourceNatUpdateSnapshot";
    public static final String LOAD_BALANCER_SETTINGS_UPDATE_SNAPSHOT_ATTR =
            "__FlociLoadBalancerSettingsUpdateSnapshot";
    public static final String TARGET_GROUP_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR = "__FlociTargetGroupAttributesUpdateSnapshot";
    public static final String TARGET_GROUP_CONTROL_PORT_UPDATE_SNAPSHOT_ATTR = "__FlociTargetGroupControlPortUpdateSnapshot";
    public static final String LISTENER_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR = "__FlociListenerAttributesUpdateSnapshot";
    public static final String LISTENER_SETTINGS_UPDATE_SNAPSHOT_ATTR = "__FlociListenerSettingsUpdateSnapshot";

    /**
     * Holds what an update that kept an ELBv2 target group changed in its registrations: the targets
     * it registered that were not registered before, and the registrations it deregistered or
     * registered over, so a failed stack update can put them back. Written by
     * {@code ElbV2CfnProvisioner} between its RegisterTargets and DeregisterTargets and spent by the
     * undo of a failed provision or by its {@code rollbackUpdate}, retained across a failed put back.
     */
    public static final String TARGET_GROUP_TARGETS_UPDATE_SNAPSHOT_ATTR = "__FlociTargetGroupTargetsUpdateSnapshot";

    /**
     * Holds what an update that kept an ELBv2 listener certificate resource changed on its listener:
     * the certificates it added that the listener's list did not hold, the ones it removed, and the
     * certificates the resource declared before, so a failed stack update can put them back. Written
     * by {@code ElbV2CfnProvisioner} between its AddListenerCertificates and RemoveListenerCertificates
     * and spent by the undo of a failed provision or by its {@code rollbackUpdate}, retained across a
     * failed put back.
     */
    public static final String LISTENER_CERTIFICATES_UPDATE_SNAPSHOT_ATTR =
            "__FlociListenerCertificatesUpdateSnapshot";

    /**
     * The ARNs of the inline subscriptions a displaced SNS topic carried, kept while a replacing update
     * is in flight so a failed stack update can put them back. Written and spent by
     * {@code SnsCfnProvisioner}; the revert skips {@code __Floci} keys, so the key stays on the
     * resource until the update settles.
     */
    public static final String SNS_PRIOR_INLINE_SUBSCRIPTIONS_ATTR = "__FlociSnsPriorInlineSubscriptions";

    /**
     * What an in-place update of an SNS topic changed: the topic ARN and region, the
     * attributes it wrote with their prior values (null when absent) and the ARNs of the inline
     * subscriptions it created, so a failed stack update can put the topic back. Written and spent
     * by {@code SnsCfnProvisioner}.
     */
    public static final String SNS_ADOPTED_TOPIC_UPDATE_SNAPSHOT_ATTR = "__FlociSnsAdoptedTopicUpdateSnapshot";

    /**
     * Holds the policy each topic carried and the topic list a topic policy had before an in-place
     * update changed them, so a failed stack update can restore them. Written by
     * {@code SnsCfnProvisioner} before its first write and spent by its {@code rollbackUpdate}.
     */
    public static final String SNS_TOPIC_POLICY_UPDATE_SNAPSHOT_ATTR = "__FlociSnsTopicPolicyUpdateSnapshot";

    /**
     * Holds the physical id a Lambda permission had before an update and the statement the update took
     * off its function, so a failed stack update can put it back. Written by
     * {@code LambdaAddressingCfnProvisioner} once the statement is off and spent by its
     * {@code rollbackUpdate}.
     */
    public static final String LAMBDA_PERMISSION_UPDATE_SNAPSHOT_ATTR = "__FlociLambdaPermissionUpdateSnapshot";

    /**
     * Holds the inline policy each role, user and group had before and after an {@code AWS::IAM::Policy}
     * update wrote or removed it, and the physical id and targets the resource had, so a failed stack update
     * can put them back. Written by {@code IamPolicyCfnProvisioner} once its writes are done, or when its own
     * undo did not complete, and spent by its {@code rollbackUpdate}.
     */
    public static final String IAM_POLICY_UPDATE_SNAPSHOT_ATTR = "__FlociIamPolicyUpdateSnapshot";

    /**
     * Holds what an {@code AWS::IAM::User} had before an in-place update, what the update wrote, and the
     * attributes the resource carried. Written by {@code IamUserCfnProvisioner} once its writes are done, or
     * when its own undo did not complete (then {@code mergeFailedUpdateResourceTracking} carries it), and
     * spent by its {@code rollbackUpdate}. A password the update replaced or deleted is not kept in it.
     */
    public static final String IAM_USER_UPDATE_SNAPSHOT_ATTR = "__FlociIamUserUpdateSnapshot";

    /**
     * Holds the settings and targets an EventBridge rule carried before the update in flight, with the
     * rule name, bus and region needed to address them again, so a failed stack update can put them
     * back. Written by {@code EventsCfnProvisioner} before its first target call and spent by its
     * {@code rollbackUpdate}. The rule name alone does not address a target: a rule on a
     * custom bus is keyed by that bus, and the rollback hook is handed the stack resource alone.
     */
    public static final String RULE_TARGETS_SNAPSHOT_ATTR = "__FlociRuleTargetsSnapshot";

    /**
     * Holds the configuration a Batch entity carried before the in-place update in flight changed
     * it, in the request shape its update call takes, so a failed stack update can put it back.
     * Written by {@code BatchCfnProvisioner} before its update call and spent by its
     * {@code rollbackUpdate}. Carries the resource type because one provisioner serves three, and
     * the rollback hook is handed the stack resource alone: a compute environment is restored
     * through UpdateComputeEnvironment and a job queue through UpdateJobQueue, and a job
     * definition instead names the revision the failed update registered so it can be
     * deregistered.
     */
    public static final String BATCH_UPDATE_SNAPSHOT_ATTR = "__FlociBatchUpdateSnapshot";

    /**
     * Holds the settings an event invoke configuration carried before an in-place update changed
     * them, in the request shape a put takes, so a failed stack update can put them back. Written
     * by {@code LambdaEventInvokeConfigCfnProvisioner} before its update call and spent by its
     * {@code rollbackUpdate}.
     */
    public static final String EVENT_INVOKE_CONFIG_SNAPSHOT_ATTR = "__FlociEventInvokeConfigSnapshot";

    /** The code signing config an in-place update changed, as stored, so a failed stack update can put it back. */
    public static final String CODE_SIGNING_CONFIG_UPDATE_SNAPSHOT_ATTR = "__FlociCodeSigningConfigUpdateSnapshot";

    /** The prior WAFv2 logging configuration for an in-place update that may need rollback. */
    public static final String WAF_LOGGING_UPDATE_SNAPSHOT_ATTR = "__FlociWafLoggingUpdateSnapshot";

    /** Marks an absent WAFv2 logging configuration that an in-place update recreated. */
    public static final String WAF_LOGGING_UPDATE_ABSENT_ATTR = "__FlociWafLoggingUpdateAbsent";

    /**
     * Holds what a custom resource had before an update sent its handler an {@code Update}: the
     * physical id, the old and the attempted properties, the region and the {@code Data} attributes,
     * so a failed stack update can send the handler the old properties back, whether the handler
     * applied the update or failed it. Written by {@code CustomResourceCfnProvisioner} before the
     * invoke and spent by its {@code rollbackUpdate}.
     */
    public static final String CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR = "__FlociCustomResourceUpdateSnapshot";

    /**
     * Holds the body and tags a dashboard carried before an in-place update changed them, or the
     * fact that it did not exist, so a failed stack update can put it back. Written by
     * {@code CloudWatchDashboardCfnProvisioner} before its first mutating call and spent by its
     * {@code rollbackUpdate}.
     */
    public static final String DASHBOARD_UPDATE_SNAPSHOT_ATTR = "__FlociDashboardUpdateSnapshot";

    /**
     * The OTel enrichment filters an in-place update replaced, or the fact that it wrote none, so a failed stack
     * update can put them back. Written and spent by {@code CloudWatchOTelEnrichmentCfnProvisioner}.
     */
    public static final String OTEL_ENRICHMENT_UPDATE_SNAPSHOT_ATTR = "__FlociOTelEnrichmentUpdateSnapshot";

    /**
     * The configuration an in-place update replaced the selections of, so a failed stack update can put them back; an
     * update that wrote nothing keeps none. Written and spent by
     * {@code CloudWatchResourceMetricsConfigurationCfnProvisioner}.
     */
    public static final String RESOURCE_METRICS_CONFIGURATION_UPDATE_SNAPSHOT_ATTR =
            "__FlociResourceMetricsConfigurationUpdateSnapshot";

    /**
     * The default resource policy an in-place update replaced, or the fact that the bus had none, so a failed stack
     * update can put it back; an update that wrote nothing keeps none. Written and spent by
     * {@code EventsV2ResourcePolicyCfnProvisioner}.
     */
    public static final String EVENTS_V2_RESOURCE_POLICY_UPDATE_SNAPSHOT_ATTR =
            "__FlociEventsV2ResourcePolicyUpdateSnapshot";

    /**
     * The tags an EKS cluster carried before an in-place update changed them, so a failed stack
     * update can put them back. Written and spent by {@code EksCfnProvisioner}.
     */
    public static final String EKS_CLUSTER_UPDATE_SNAPSHOT_ATTR = "__FlociEksClusterUpdateSnapshot";

    /**
     * The tags an EKS nodegroup carried before an in-place update changed them, so a failed stack
     * update can put them back. Written and spent by {@code EksCfnProvisioner}.
     */
    public static final String EKS_NODEGROUP_UPDATE_SNAPSHOT_ATTR = "__FlociEksNodegroupUpdateSnapshot";

    /**
     * The description, key policy, enabled state, rotation and tags a KMS key carried before an
     * in-place update changed them, so a failed stack update can put them back. Written and spent
     * by {@code KmsCfnProvisioner}.
     */
    public static final String KMS_KEY_UPDATE_SNAPSHOT_ATTR = "__FlociKmsKeyUpdateSnapshot";

    /**
     * The key a KMS alias pointed at before an update repointed it, or the alias an update created under a
     * new name, so a failed stack update can put the name back on its key. Written and spent by
     * {@code KmsCfnProvisioner}.
     */
    public static final String KMS_ALIAS_UPDATE_SNAPSHOT_ATTR = "__FlociKmsAliasUpdateSnapshot";

    /**
     * The name, type, URI, identity source, cache TTL and Cognito pools an API Gateway authorizer
     * carried before an in-place update changed them, or the authorizer an update created because the
     * prior was gone, so a failed stack update can put them back or delete the created one. Written
     * and spent by {@code ApiGatewayRestApiCfnProvisioner}.
     */
    public static final String APIGW_AUTHORIZER_UPDATE_SNAPSHOT_ATTR = "__FlociApiGatewayAuthorizerUpdateSnapshot";

    /** The complete API Gateway method before an in-place CloudFormation update rewrites it. */
    public static final String APIGW_METHOD_UPDATE_SNAPSHOT_ATTR = "__FlociApiGatewayMethodUpdateSnapshot";

    /**
     * The deployment id and description an API Gateway stage carried before an in-place update, the
     * stage an update created because the prior was gone, or the old API of a stage a RestApiId change
     * moved, so a failed stack update can undo each. Written and spent by
     * {@code ApiGatewayRestApiCfnProvisioner}.
     */
    public static final String APIGW_STAGE_UPDATE_SNAPSHOT_ATTR = "__FlociApiGatewayStageUpdateSnapshot";

    /**
     * The description and schema an API Gateway model carried, or the two validation flags a request
     * validator carried, before an in-place update, so a failed stack update can put them back.
     * Written and spent by {@code ApiGatewayRestApiCfnProvisioner}.
     */
    public static final String APIGW_MODEL_UPDATE_SNAPSHOT_ATTR = "__FlociApiGatewayModelUpdateSnapshot";

    public static final String APIGW_VALIDATOR_UPDATE_SNAPSHOT_ATTR = "__FlociApiGatewayValidatorUpdateSnapshot";

    /**
     * The Amplify app, branch, domain or webhook as it was stored before an in-place update, so a failed stack update
     * can put it back. Written and spent by {@code AmplifyCfnProvisioner}.
     */
    public static final String AMPLIFY_UPDATE_SNAPSHOT_ATTR = "__FlociAmplifyUpdateSnapshot";

    /**
     * The Amplify UI Builder component, form or theme as it was stored before an in-place update, so a failed stack
     * update can put it back. Written and spent by {@code AmplifyUiBuilderCfnProvisioner}.
     */
    public static final String AMPLIFY_UI_BUILDER_UPDATE_SNAPSHOT_ATTR = "__FlociAmplifyUiBuilderUpdateSnapshot";

    /**
     * The Amplify Gen 3 app, environment or domain as it was stored before an in-place update, so a failed stack update
     * can put it back. Written and spent by {@code AmplifyGen3CfnProvisioner},
     * {@code AmplifyGen3DomainCfnProvisioner} and {@code AmplifyGen3ConnectCfnProvisioner}.
     */
    public static final String AMPLIFY_GEN3_UPDATE_SNAPSHOT_ATTR = "__FlociAmplifyGen3UpdateSnapshot";

    public static final String STACK_SET_UPDATE_SNAPSHOT_ATTR = "__FlociStackSetUpdateSnapshot";

    /**
     * Holds the configuration and tags a Route 53 health check carried before an in-place update
     * changed them, so a failed stack update can put them back. Written by
     * {@code Route53CfnProvisioner} before its update call and spent by its {@code rollbackUpdate}.
     */
    public static final String HEALTH_CHECK_UPDATE_SNAPSHOT_ATTR = "__FlociRoute53HealthCheckUpdateSnapshot";
    /**
     * The record a record set update displaced and the record it wrote, for that update's rollback. The
     * commit's cleanup walk reaches every resource, and the record set drops it there.
     */
    public static final String ROUTE53_RECORD_UPDATE_SNAPSHOT_ATTR = "__FlociRoute53RecordUpdate";
    public static final String S3_BUCKET_UPDATE_SNAPSHOT_ATTR = "__FlociS3BucketUpdateSnapshot";

    /**
     * The tags, image tag mutability, scan-on-push setting, lifecycle policy and repository policy an
     * ECR repository carried before an in-place update changed them, so a failed stack update can put
     * them back. Written and spent by {@code EcrCfnProvisioner}.
     */
    public static final String ECR_REPOSITORY_UPDATE_SNAPSHOT_ATTR = "__FlociEcrRepositoryUpdateSnapshot";

    /**
     * The tags, access policy and notification target a backup vault carried before an in-place update changed
     * them, so a failed stack update can put them back. A vault lock is not in it: a compliance lock cannot be
     * undone. Written and spent by {@code BackupVaultCfnProvisioner}.
     */
    public static final String BACKUP_VAULT_UPDATE_SNAPSHOT_ATTR = "__FlociBackupVaultUpdateSnapshot";

    /**
     * The resource policy a log group held before an in-place update wrote or dropped the one its template
     * declares, so a failed stack update can put it back. Written and spent by {@code LogsCfnProvisioner}.
     */
    public static final String LOG_GROUP_UPDATE_SNAPSHOT_ATTR = "__FlociLogGroupUpdateSnapshot";

    /**
     * The scanning or replication configuration an ECR registry had before an in-place update, so a
     * failed stack update can put it back. Written and spent by {@code EcrRegistryCfnProvisioner}.
     */
    public static final String ECR_REGISTRY_UPDATE_SNAPSHOT_ATTR = "__FlociEcrRegistryUpdateSnapshot";

    /**
     * An ECR repository's {@code EmptyOnDelete}, kept for the stack delete, which no longer has the
     * template's properties. It describes the live repository, so a revert puts the prior value back.
     */
    public static final String ECR_EMPTY_ON_DELETE_ATTR = "__FlociEcrEmptyOnDelete";

    /**
     * Holds the description, event pattern and retention an EventBridge archive carried before an
     * in-place update changed them, so a failed stack update can put them back. Written by
     * {@code EventsArchiveCfnProvisioner} before its update call and spent by its
     * {@code rollbackUpdate}.
     */
    public static final String ARCHIVE_UPDATE_SNAPSHOT_ATTR = "__FlociArchiveUpdateSnapshot";

    /**
     * The physical id and the {@code Id} and {@code Data} attributes a wait condition or its handle had before an
     * update gave it new ones, so a failed stack update can put them back. Written and spent by
     * {@code WaitConditionCfnProvisioner}.
     */
    public static final String WAIT_CONDITION_UPDATE_SNAPSHOT_ATTR = "__FlociWaitConditionUpdateSnapshot";

    /**
     * Holds the connection, endpoint, method, description and rate limit an EventBridge API
     * destination carried before an in-place update changed them, so a failed stack update can put
     * them back. Written by {@code EventsCfnProvisioner} before its update call and spent by its
     * {@code rollbackUpdate}.
     */
    public static final String API_DESTINATION_UPDATE_SNAPSHOT_ATTR = "__FlociApiDestinationUpdateSnapshot";

    /**
     * Holds the tags an EventBridge event bus carried, for the keys an in-place update manages,
     * and the managed tag keys it was tracking, so a failed stack update can put them back. Written
     * by {@code EventsCfnProvisioner} before its tag calls and spent by its {@code rollbackUpdate}.
     */
    public static final String EVENT_BUS_UPDATE_SNAPSHOT_ATTR = "__FlociEventBusUpdateSnapshot";

    /**
     * Holds the description, authorization type, auth and connectivity parameters, KMS key,
     * authorization state and timestamps an EventBridge connection carried before an in-place
     * update changed them, so a failed stack update can put them back. The auth parameters hold the
     * connection's credentials, as the connection itself does. Written by
     * {@code EventsCfnProvisioner} before its update call and spent by its {@code rollbackUpdate}.
     */
    public static final String CONNECTION_UPDATE_SNAPSHOT_ATTR = "__FlociConnectionUpdateSnapshot";

    /**
     * Holds the name, description and endpoint configuration a REST API had before an in-place
     * update patched them, so a failed stack update can put them back, and a {@code body} flag set
     * once the update's OpenAPI document was applied, which the snapshot cannot undo. Written by
     * {@code ApiGatewayRestApiCfnProvisioner} before its update call and spent by its
     * {@code rollbackUpdate}; when its own undo did not complete, the provisioner carries it onto
     * the restored resource through {@code mergeFailedUpdateResourceTracking}.
     */
    public static final String REST_API_UPDATE_SNAPSHOT_ATTR = "__FlociRestApiUpdateSnapshot";
    /** The field of a snapshot that {@link #noteTagsAlone} gives it. */
    private static final String TAGS_ALONE = "tagsAlone";

    /**
     * Holds the tags a web function or the mutable configuration a web function endpoint carried
     * before the in-place update in flight changed it, so a failed stack update can put it back.
     * Written by {@code LambdaWebCfnProvisioner} before its update call and spent by its
     * {@code rollbackUpdate}.
     */
    public static final String LAMBDA_WEB_UPDATE_SNAPSHOT_ATTR = "__FlociLambdaWebUpdateSnapshot";

    /**
     * Holds the resource-based policy document a Lambda function, version, or alias carried
     * before an update wrote over it, in place or as a replacement's new target, so a failed stack
     * update can put it back. Written by
     * {@code LambdaResourcePolicyCfnProvisioner} before its update call and spent by its
     * {@code rollbackUpdate}.
     */
    public static final String LAMBDA_RESOURCE_POLICY_UPDATE_SNAPSHOT_ATTR =
            "__FlociLambdaResourcePolicyUpdateSnapshot";

    /**
     * What a create overwrote on an entity that existed before the stack took it over, so deleting
     * the resource as the rollback of that create can put it back instead of removing it.
     * {@link #commitCreate} drops it when the stack create or update, or the Cloud Control create,
     * that created the resource commits, so a later delete deletes. Written by
     * {@code LambdaResourcePolicyCfnProvisioner}.
     */
    public static final String CREATE_UNDO_SNAPSHOT_ATTR = "__FlociCreateUndoSnapshot";

    /**
     * Holds what an update that kept an IAM managed policy changed on it: the document of the
     * default version it replaced, the principals it attached and detached with their IDs, and the
     * targets the stack recorded before, so a failed stack update can put them back. Written by
     * {@code IamManagedPolicyCfnProvisioner} once its update is applied and spent by its
     * {@code rollbackUpdate}, retained across a failed put back.
     */
    public static final String MANAGED_POLICY_UPDATE_SNAPSHOT_ATTR = "__FlociManagedPolicyUpdateSnapshot";

    /** On a {@code DELETE_FAILED} resource that a failed update added: only its delete is left to do. */
    public static final String UNDELETED_CREATE_ATTR = "__FlociUndeletedCreate";

    /**
     * What the bucket of a bucket policy had when the stack was last stable. A failed update that is left as it is
     * keeps it, for RollbackStack ({@link S3CfnProvisioner}).
     */
    static final String STABLE_BUCKET_POLICY_ATTR = "__FlociStableBucketPolicy";

    /** The same for each queue, topic or principal of a policy with several targets ({@link CfnStablePolicies}). */
    static final String STABLE_POLICIES_ATTR = "__FlociStablePolicies";

    /**
     * Drops {@link #CREATE_UNDO_SNAPSHOT_ATTR} once the create it undoes is committed: a stack
     * create or update that completed, or a Cloud Control create that succeeded. A delete after
     * that is a delete, not the rollback of the create. Answers whether there was one to drop.
     */
    public static boolean commitCreate(StackResource resource) {
        return resource != null && resource.getAttributes() != null
                && resource.getAttributes().remove(CREATE_UNDO_SNAPSHOT_ATTR) != null;
    }

    /**
     * Drops what the resource kept of the last stable state once the stack is stable again. Answers whether there was
     * anything.
     */
    public static boolean forgetStableState(StackResource resource) {
        return resource != null && resource.getAttributes() != null && resource.getAttributes().keySet()
                .removeAll(Set.of(STABLE_BUCKET_POLICY_ATTR, STABLE_POLICIES_ATTR));
    }

    static boolean keepsStableState(StackResource resource) {
        return resource.getAttributes().containsKey(STABLE_BUCKET_POLICY_ATTR)
                || resource.getAttributes().containsKey(STABLE_POLICIES_ATTR);
    }

    /**
     * Holds what an update did to an EC2 flow log, so a failed stack update can undo it: the tag
     * keys it touched on the reused log with the values they had, or the log it created because
     * the stack's own was gone. Written by {@code Ec2FlowLogCfnProvisioner} before its tag write or
     * right after that creation, and spent by its {@code rollbackUpdate}.
     */
    public static final String FLOW_LOG_UPDATE_SNAPSHOT_ATTR = "__FlociEc2FlowLogUpdateSnapshot";

    /**
     * Holds what an update did to an EC2 network ACL, so a failed stack update can undo it: the tag
     * keys it touched on the reused ACL with the values they had, or the ACL it created because the
     * stack's own was gone. Written by {@code Ec2NetworkAclCfnProvisioner} before its tag write or
     * right after that creation, and spent by its {@code rollbackUpdate}.
     */
    public static final String NETWORK_ACL_UPDATE_SNAPSHOT_ATTR = "__FlociEc2NetworkAclUpdateSnapshot";

    /**
     * Holds the network ACL a subnet was on before an update moved it onto another, and the association
     * the stack named, so a failed stack update can put the subnet back. Written by
     * {@code Ec2NetworkAclCfnProvisioner} right after it moves the subnet, and spent by its
     * {@code rollbackUpdate}.
     */
    public static final String NETWORK_ACL_ASSOCIATION_UPDATE_SNAPSHOT_ATTR =
            "__FlociEc2NetworkAclAssociationUpdateSnapshot";

    /**
     * Holds the function ARN, status, caching flag, token settings and tags an IoT authorizer
     * carried before an in-place update changed them, so a failed stack update can put them back.
     * Written by {@code IotAuthorizerCfnProvisioner} before its update call and spent by its
     * {@code rollbackUpdate}.
     */
    public static final String AUTHORIZER_UPDATE_SNAPSHOT_ATTR = "__FlociAuthorizerUpdateSnapshot";

    /**
     * Holds the customer id, description, enabled flag and tags an API key carried before an
     * in-place update changed them, or the key an update created because the one the stack held
     * was gone, so a failed stack update can put the key back or delete the created one. Written
     * by {@code ApiGatewayApiKeyCfnProvisioner} before its first in-place mutating call or right
     * after that creation, and spent by its {@code rollbackUpdate}.
     */
    public static final String API_KEY_UPDATE_SNAPSHOT_ATTR = "__FlociApiKeyUpdateSnapshot";

    /**
     * Holds the name, description, stages with their method throttles, throttle, quota and tags a
     * usage plan carried before an in-place update changed them, or the plan an update created because
     * the one the stack held was gone, so a failed stack update can put the plan back or delete the
     * created one. Written by {@code ApiGatewayUsagePlanCfnProvisioner} before its first in-place
     * mutating call or right after that creation, and spent by its {@code rollbackUpdate}.
     */
    public static final String USAGE_PLAN_UPDATE_SNAPSHOT_ATTR = "__FlociUsagePlanUpdateSnapshot";

    /**
     * Holds the role, object prefixes, tagging action and tags a GuardDuty Malware Protection plan
     * carried before an in-place update changed them, or the plan an update created because the one
     * the stack held was gone, so a failed stack update can put the plan back or delete the created
     * one. Written by {@code GuardDutyMalwareProtectionPlanCfnProvisioner} before its first mutating
     * call or right after that creation, and spent by its {@code rollbackUpdate}.
     */
    public static final String GUARDDUTY_PLAN_UPDATE_SNAPSHOT_ATTR = "__FlociGuardDutyPlanUpdateSnapshot";

    /**
     * Holds what an AppConfig application, environment, configuration profile or deployment
     * strategy carried before an in-place update changed it, with the IDs that address it, so a
     * failed stack update can put it back. Written by {@code AppConfigCfnProvisioner} before its
     * update call and spent by its {@code rollbackUpdate}; when its own undo did not complete, the
     * provisioner carries it onto the restored resource through
     * {@code mergeFailedUpdateResourceTracking}.
     */
    public static final String APPCONFIG_UPDATE_SNAPSHOT_ATTR = "__FlociAppConfigUpdateSnapshot";

    /**
     * Holds what an Organizations account, unit or policy was before an in-place update changed it (the
     * parent, the name or the settings and targets, and the tags), so a failed stack update can put it back. Written by
     * {@code OrganizationsCfnProvisioner} before its first mutating call and spent by its
     * {@code rollbackUpdate}; when its own undo did not complete, the provisioner carries it onto the
     * restored resource through {@code mergeFailedUpdateResourceTracking}.
     */
    public static final String ORGANIZATIONS_ACCOUNT_UPDATE_SNAPSHOT_ATTR = "__FlociOrganizationsAccountUpdateSnapshot";

    /**
     * Holds what a Verified Permissions policy store, policy template or static policy was before an
     * in-place update changed it: the store's validation mode, description, deletion protection,
     * schema and the tags the stack owns, a template's or policy's statement, description and name. A
     * later resource failing the update puts it back through {@code rollbackUpdate}, and the
     * provisioner carries it onto the restored resource through
     * {@code mergeFailedUpdateResourceTracking}.
     */
    public static final String VERIFIED_PERMISSIONS_UPDATE_SNAPSHOT_ATTR = "__FlociVerifiedPermissionsUpdateSnapshot";

    /**
     * Holds the members an AppSync GraphQL API, data source, function, resolver or API key carried
     * before an in-place update changed or cleared them, in the request shape its update call takes,
     * with the identifiers that address it, so a failed stack update can put them back. Written by
     * {@code AppSyncCfnProvisioner} before its update call and spent by its {@code rollbackUpdate};
     * when its own undo did not complete, the provisioner carries it onto the restored resource
     * through {@code mergeFailedUpdateResourceTracking}.
     */
    public static final String APPSYNC_UPDATE_SNAPSHOT_ATTR = "__FlociAppSyncUpdateSnapshot";

    /**
     * Holds the name and tags an API Gateway V2 VPC link carried before an in-place update changed
     * them, so a failed stack update can put them back. Written by {@code ApiGatewayV2CfnProvisioner}
     * before its update call and spent by its {@code rollbackUpdate}.
     */
    public static final String VPC_LINK_UPDATE_SNAPSHOT_ATTR = "__FlociVpcLinkUpdateSnapshot";

    /** The API Gateway V2 authorizer settings, including its optional role, before an in-place update. */
    public static final String API_GATEWAY_V2_AUTHORIZER_UPDATE_SNAPSHOT_ATTR = "__FlociApiGatewayV2AuthorizerUpdate";

    /**
     * The API Gateway V2 API as it was before an in-place update: its settings, what quick create made for it, and,
     * once the update replaced them, the routes, integrations and authorizers of its {@code Body}.
     */
    public static final String API_GATEWAY_V2_API_UPDATE_SNAPSHOT_ATTR = "__FlociApiGatewayV2ApiUpdate";

    /** The API Gateway V2 route as it was before an in-place update. */
    public static final String API_GATEWAY_V2_ROUTE_UPDATE_SNAPSHOT_ATTR = "__FlociApiGatewayV2RouteUpdate";

    /**
     * The API Gateway V2 deployment as it was before an in-place update, and the deployment that the stage it was
     * associated with had until then.
     */
    public static final String API_GATEWAY_V2_DEPLOYMENT_UPDATE_SNAPSHOT_ATTR = "__FlociApiGatewayV2DeploymentUpdate";

    /** The API Gateway V2 stage, its tags included, as it was before an in-place update. */
    public static final String API_GATEWAY_V2_STAGE_UPDATE_SNAPSHOT_ATTR = "__FlociApiGatewayV2StageUpdate";

    /** The API Gateway V2 integration as it was before an in-place update. */
    public static final String API_GATEWAY_V2_INTEGRATION_UPDATE_SNAPSHOT_ATTR =
            "__FlociApiGatewayV2IntegrationUpdate";

    /**
     * Holds the certificate, security policy, endpoint type and tags an API Gateway v2 custom domain
     * carried before an in-place update changed them, so a failed stack update can put them back.
     * Written by {@code ApiGatewayV2DomainCfnProvisioner} before its first mutating call and spent
     * by its {@code rollbackUpdate}.
     */
    public static final String API_GATEWAY_V2_DOMAIN_UPDATE_SNAPSHOT_ATTR = "__FlociApiGatewayV2DomainUpdateSnapshot";

    /**
     * Holds the key, API and stage an API Gateway v2 API mapping carried before an in-place update
     * changed them, with the domain that addresses it, so a failed stack update can put them back.
     * Written by {@code ApiGatewayV2DomainCfnProvisioner} before its update call and spent by its
     * {@code rollbackUpdate}.
     */
    public static final String API_MAPPING_UPDATE_SNAPSHOT_ATTR = "__FlociApiMappingUpdateSnapshot";

    /**
     * Holds the complete prior metric filter, identity, name mode and per-address mutation outcomes
     * and ownership states.
     * Written before either an in-place put or a delete-then-create replacement; retained across
     * failed restoration attempts and spent only after rollback or commit succeeds.
     */
    public static final String METRIC_FILTER_UPDATE_SNAPSHOT_ATTR = "__FlociMetricFilterUpdateSnapshot";

    /** Prior authority tags and owner-scoped address, retained until rollback or stack commit succeeds. */
    public static final String ACM_PCA_TAGS_SNAPSHOT_ATTR = "__FlociAcmPcaTagsSnapshot";

    /**
     * Holds the pipe a rename displaced: the name it still lives under, the region that addresses
     * it, how many times deleting it has been attempted, and when the replacement was created.
     * Written by {@code PipesCfnProvisioner} when it creates the replacement, and spent by whichever
     * end the update reaches: {@code completeUpdate} deletes the displaced pipe once the update has
     * committed, and {@code rollbackUpdate} points the resource back at it and deletes the
     * replacement when the update fails instead.
     */
    public static final String PIPE_RENAME_CLEANUP_ATTR = "__FlociPipeRenameCleanup";

    /**
     * Holds the entity a replacing update displaced, for provisioners whose replacement needs no
     * rollback snapshot: the prior physical id, its resource type and region, and how many times
     * deleting it has been attempted. Written by {@link ReplacementCleanup#record} when a
     * provision leaves the resource with a new physical id, and spent by {@code completeUpdate}
     * once the update has committed.
     */
    public static final String REPLACEMENT_CLEANUP_ATTR = "__FlociReplacementCleanup";

    /**
     * Prefixes attributes that name, by physical id, a resource this one uses where none of its
     * public attributes does, such as a NAT gateway's subnet and Elastic IP, or the resources a
     * custom resource's or nested stack's definition named. {@code CloudFormationService} reads the
     * attribute values of a resource the template no longer names to delete it before what it uses;
     * these keep {@code Fn::GetAtt} to what AWS resolves, and count even for a custom resource or
     * nested stack, whose other attributes are outputs.
     */
    public static final String USES_ATTR_PREFIX = "__FlociUses";

    /**
     * Holds the settings a DynamoDB table or global table carried before an in-place update
     * changed them, including its replica regions for a global table, with the account and region
     * that address it, so a failed stack update can put them back. Written by
     * {@code DynamoDbCfnProvisioner} before its first mutating call and spent by its
     * {@code rollbackUpdate}.
     */
    public static final String DYNAMODB_TABLE_UPDATE_SNAPSHOT_ATTR = "__FlociDynamoDbTableUpdateSnapshot";

    /**
     * Holds the attributes and tags a queue carried before an in-place update changed them,
     * so a failed stack update can restore them.
     */
    public static final String SQS_UPDATE_SNAPSHOT_ATTR = "__FlociSqsUpdateSnapshot";

    /** Prior CodeDeploy configuration and tags, retained until an in-place update commits or restores. */
    public static final String CODEDEPLOY_UPDATE_SNAPSHOT_ATTR = "__FlociCodeDeployUpdateSnapshot";

    /** Application identities for live and displaced CodeDeploy group names awaiting cleanup. */
    public static final String CODEDEPLOY_GROUP_APPLICATIONS_ATTR = "__FlociCodeDeployGroupApplications";

    /**
     * Holds the policy each queue carried and the queue list a queue policy had before an in-place
     * update changed them, so a failed stack update can restore them.
     */
    public static final String SQS_QUEUE_POLICY_UPDATE_SNAPSHOT_ATTR = "__FlociSqsQueuePolicyUpdateSnapshot";

    /**
     * Holds the value, settings and managed tags an SSM parameter carried before an in-place
     * update changed them, with the resource's attributes from before, so a failed stack update
     * can put them back. Written by {@code SsmCfnProvisioner} before its put and spent by its
     * {@code rollbackUpdate}; a rename leaves its rollback to {@link #REPLACEMENT_CLEANUP_ATTR}.
     */
    public static final String SSM_PARAMETER_UPDATE_SNAPSHOT_ATTR = "__FlociSsmParameterUpdateSnapshot";

    /**
     * Holds the settings a Cognito user pool or user pool client had before an in-place update
     * changed them, so a failed stack update can put them back. Written by
     * {@code CognitoCfnProvisioner} before its update call and spent by its {@code rollbackUpdate}.
     */
    public static final String COGNITO_UPDATE_SNAPSHOT_ATTR = "__FlociCognitoUpdateSnapshot";

    /**
     * Holds the settings and tags a serverless cache had before an in-place update changed them,
     * so a failed stack update can put them back. Written by {@code ElastiCacheServerlessCfnProvisioner}
     * before its modify call and spent by its {@code rollbackUpdate}.
     */
    public static final String SERVERLESS_CACHE_UPDATE_SNAPSHOT_ATTR = "__FlociServerlessCacheUpdateSnapshot";

    /**
     * Holds the configuration an Auto Scaling group carried before an in-place update changed it,
     * so a failed stack update can restore it.
     */
    public static final String ASG_UPDATE_SNAPSHOT_ATTR = "__FlociAsgUpdateSnapshot";

    /**
     * Holds the settings an ECS cluster carried before an in-place update changed its
     * {@code ClusterSettings}, so a failed stack update can restore them.
     */
    public static final String ECS_CLUSTER_SETTINGS_SNAPSHOT_ATTR = "__FlociEcsClusterSettingsSnapshot";

    /**
     * Holds the comment, networks, query logging configuration and tags of a Route 53 hosted zone before an
     * in-place update, so a failed stack update can put them back.
     */
    public static final String HOSTED_ZONE_UPDATE_SNAPSHOT_ATTR = "__FlociRoute53HostedZoneUpdateSnapshot";

    /** Holds a CloudFront connection group as it was before an in-place update, for its rollback. */
    public static final String CONNECTION_GROUP_UPDATE_SNAPSHOT_ATTR = "__FlociConnectionGroupUpdateSnapshot";

    /**
     * Holds what else an ECS cluster carried before an in-place update, or the UpdateService request
     * that puts an ECS service back with what no request can, so a failed stack update can undo it.
     */
    public static final String ECS_UPDATE_SNAPSHOT_ATTR = "__FlociEcsUpdateSnapshot";

    /**
     * Holds the version a launch template created during an in-place update and the prior version,
     * so a failed stack update can roll it back.
     */
    public static final String LAUNCH_TEMPLATE_UPDATE_SNAPSHOT_ATTR = "__FlociLaunchTemplateUpdateSnapshot";

    /**
     * Holds the settings a Lambda MicroVMs network connector had before an in-place update changed
     * them, so a failed stack update can put them back. Written by {@code LambdaMicrovmsCfnProvisioner}
     * before its update call and spent by its {@code rollbackUpdate}.
     */
    public static final String NETWORK_CONNECTOR_UPDATE_SNAPSHOT_ATTR = "__FlociNetworkConnectorUpdateSnapshot";

    /**
     * Holds the mutable configuration an EFS file system carried before an in-place update changed
     * it (throughput, backup, lifecycle, policy, protection and tags), so a failed stack update can
     * put it back. Written by {@code EfsCfnProvisioner} before it reconciles and spent by its
     * {@code rollbackUpdate}.
     */
    public static final String EFS_FILE_SYSTEM_UPDATE_SNAPSHOT_ATTR = "__FlociEfsFileSystemUpdateSnapshot";

    /**
     * Holds the security groups an EFS mount target carried before an in-place update changed them,
     * so a failed stack update can put them back.
     */
    public static final String EFS_MOUNT_TARGET_UPDATE_SNAPSHOT_ATTR = "__FlociEfsMountTargetUpdateSnapshot";

    /**
     * Holds the tags an EFS access point carried before an in-place update changed them, so a
     * failed stack update can put them back.
     */
    public static final String EFS_ACCESS_POINT_UPDATE_SNAPSHOT_ATTR = "__FlociEfsAccessPointUpdateSnapshot";

    /** The complete standalone API Gateway V2 authorizer before an in-place update. */
    public static final String API_AUTHORIZER_UPDATE_SNAPSHOT_ATTR = "__FlociApiAuthorizerUpdateSnapshot";

    private CfnRollback() {
    }

    /**
     * Runs one compensating IAM call while unwinding a failed provision. The stack must report the
     * primary failure, so a cleanup failure is attached to it as suppressed and logged rather than
     * thrown. Returns false when the cleanup itself failed, leaving the caller to keep the
     * resource marked as stack-owned.
     */
    public static boolean attemptIamCleanup(RuntimeException primaryFailure, String description, Runnable cleanup) {
        try {
            cleanup.run();
            return true;
        } catch (RuntimeException cleanupFailure) {
            primaryFailure.addSuppressed(cleanupFailure);
            LOG.warnv("IAM rollback cleanup failed while attempting to {0}: {1}",
                    description, cleanupFailure.getMessage());
            return false;
        }
    }

    /**
     * The failure to throw when an undo collected the failures of its steps as suppressed ones of
     * {@code failure}: the first of them, with the others attached to it, or {@code failure} itself
     * where none was collected or the first is not a runtime exception.
     */
    public static RuntimeException firstFailure(IllegalStateException failure) {
        Throwable[] collected = failure.getSuppressed();
        if (collected.length == 0) {
            return failure;
        }
        for (int i = 1; i < collected.length; i++) {
            collected[0].addSuppressed(collected[i]);
        }
        return collected[0] instanceof RuntimeException runtime ? runtime : failure;
    }

    /**
     * Carries the snapshot of an in-place update whose own undo did not complete onto the previous
     * resource the engine restores, for a provisioner's {@code mergeFailedUpdateResourceTracking}:
     * with the state the update started from, a ContinueUpdateRollback tries the restore again
     * instead of finding nothing to undo. An undo that completed spent its snapshot and left no
     * {@link #UPDATE_ROLLBACK_FAILURE_ATTR}, so nothing is carried.
     */
    public static void carryFailedUndoSnapshot(StackResource previous, StackResource attempted,
                                               String... snapshotAttrs) {
        if (!attempted.getAttributes().containsKey(UPDATE_ROLLBACK_FAILURE_ATTR)) {
            return;
        }
        for (String attr : snapshotAttrs) {
            String snapshot = attempted.getAttributes().get(attr);
            if (snapshot != null) {
                previous.getAttributes().put(attr, snapshot);
            }
        }
    }

    /**
     * Runs the steps that follow a create or change a reused entity in place. If one of them
     * throws, what this provision did is undone before the failure propagates: a created entity is
     * deleted again by {@code undoCreate}, a reused one is put back by {@code undoInPlace}, which
     * restores the provisioner's snapshot and is a no-op when there is none. The engine only removes
     * a failed create it can see, and on a failed update it restores the previous resource metadata
     * and discards the attempted one, so the undo has to happen here. Where that fails, the engine
     * keeps the attempted one with its snapshot instead, for the next operation to undo.
     *
     * <p>A compensation that fails is reported, never hidden, and is attached to the failure as
     * suppressed unless it rethrows that same exception. A created entity carries
     * {@link #ROLLBACK_OWNED_ATTR} while the steps run, so the engine's create rollback deletes it
     * (and reports that failing) if the undo here could not, and during an update the entity is
     * also listed in the cleanup record, which the engine carries onto the restored resource and
     * runs before the next committed update or the stack delete; a reused entity keeps its snapshot
     * and the reason lands in {@link #UPDATE_ROLLBACK_FAILURE_ATTR}, so the rollback walker reports
     * UPDATE_ROLLBACK_FAILED instead of claiming the prior state is live.
     *
     * <p>Putting a reused entity back takes what the rollback of the stack does ({@link ProvisionContext#mayUndo}).
     * Where the steps are done and the provision fails after them, as where it cannot read what the entity has now,
     * that rollback undoes them ({@link ProvisionContext#noteChange}).
     */
    public static void guarded(StackResource r, ProvisionContext ctx, boolean created, Runnable undoCreate,
                               Runnable undoInPlace, Runnable steps) {
        guarded(r, ctx, created, undoCreate, undoInPlace, steps, () -> false);
    }

    /**
     * As above, for a provisioner that can tell whether the steps failed before they changed the reused entity: then
     * nothing is put back, and nothing asked for. That it needs no permission is Floci's reading, AWS does not say.
     */
    static void guarded(StackResource r, ProvisionContext ctx, boolean created, Runnable undoCreate,
                        Runnable undoInPlace, Runnable steps, BooleanSupplier unchanged) {
        if (created) {
            r.getAttributes().put(ROLLBACK_OWNED_ATTR, "true");
        }
        try {
            steps.run();
            r.getAttributes().remove(ROLLBACK_OWNED_ATTR);
            if (!created) {
                ctx.noteChange(true);
            }
        } catch (RuntimeException e) {
            if (created) {
                removeCreated(r, ctx, r.getPhysicalId(), e, undoCreate);
            } else if (!isUnchanged(unchanged) && ctx.mayUndo(r)) {
                try {
                    keepingRecords(r, () -> {
                        undoInPlace.run();
                        return true;
                    });
                    ctx.noteChange(false);
                } catch (RuntimeException undo) {
                    if (undo != e) {
                        e.addSuppressed(undo);
                    }
                    String reason = "Could not restore " + r.getPhysicalId() + " for " + r.getLogicalId()
                            + " after a failed update: " + undo.getMessage();
                    LOG.warn(reason);
                    r.getAttributes().put(UPDATE_ROLLBACK_FAILURE_ATTR, reason);
                }
            }
            throw e;
        }
    }

    /**
     * Runs {@code undo}, and where it throws gives {@code r} back the records that it had taken from it: only they tell
     * the next try what to put back. One that it wrote again stays as written.
     */
    static boolean keepingRecords(StackResource r, BooleanSupplier undo) {
        String physicalId = r.getPhysicalId();
        Map<String, String> records = new HashMap<>(r.getAttributes());
        records.keySet().removeIf(key -> ReplacementCleanup.restoredOnRevert(key)
                || REPLACEMENT_CLEANUP_ATTR.equals(key));
        try {
            return undo.getAsBoolean();
        } catch (RuntimeException e) {
            if (Objects.equals(physicalId, r.getPhysicalId())) {
                records.forEach(r.getAttributes()::putIfAbsent);
            }
            throw e;
        }
    }

    /**
     * Runs {@code undo}. One that fails may have put part of the update back, so {@code r} still owes it, and the next
     * update does all of it where a rollback skips that.
     */
    static boolean owedUntilDone(StackResource r, BooleanSupplier undo) {
        try {
            return undo.getAsBoolean();
        } catch (RuntimeException failure) {
            CfnHandlerWork.oweUndo(r);
            throw failure;
        }
    }

    /**
     * Whether a failed update changed nothing yet of a resource that has the {@code snapshot} of an earlier one, whose
     * rollback was skipped. Then {@code r} has the attributes {@code found} again, that snapshot with them, and the
     * stack sees by the values themselves that this update wrote nothing ({@link CfnHandlerWork#recordedNothing}).
     */
    static boolean leftAsFound(StackResource r, Map<String, String> found, String snapshot,
                               BooleanSupplier unchanged) {
        if (!found.containsKey(snapshot) || !isUnchanged(unchanged)) {
            return false;
        }
        r.setAttributes(new HashMap<>(found));
        return true;
    }

    /**
     * Runs the {@code steps} that finish a resource this provision has made and that goes by its name, as
     * {@link #guarded} does. {@code gone} tells that it is there no more: someone may have deleted it meanwhile, and
     * another one may have its name. That one is not the stack's, so the create fails and leaves it alone.
     */
    static void guardedCreate(StackResource r, ProvisionContext ctx, BooleanSupplier gone, Runnable undoCreate,
                              Runnable steps) {
        r.getAttributes().put(ROLLBACK_OWNED_ATTR, "true");
        try {
            steps.run();
            requireThere(r.getResourceType(), r.getPhysicalId(), gone);
            r.getAttributes().remove(ROLLBACK_OWNED_ATTR);
        } catch (RuntimeException e) {
            removeCreated(r, ctx, r.getPhysicalId(), e, gone, undoCreate);
            throw e;
        }
    }

    /** Refuses to go on with a resource that is {@code gone} since this provision made it. */
    static void requireThere(String type, String name, BooleanSupplier gone) {
        if (gone.getAsBoolean()) {
            throw CfnExceptions.notFound(type, name);
        }
    }

    /**
     * Runs {@code first}, which ends with the first request of a provision that changes anything. Where it fails, what
     * an update started from is as it was, and the rollback of the stack leaves it alone.
     */
    static <T> T firstWrite(StackResource r, ProvisionContext ctx, Supplier<T> first) {
        try {
            return first.get();
        } catch (RuntimeException e) {
            if (ctx.isUpdate()) {
                r.getAttributes().put(UPDATE_ROLLBACK_RESTORED_ATTR, "true");
            }
            throw e;
        }
    }

    /**
     * Has {@code delete} take away {@code physicalId}, which this provision made before it failed with {@code failure},
     * once it has asked for what that takes. A create that is refused it leaves the entity to the rollback of the stack,
     * which asks again. For an update one that is refused, or that fails, is reported {@code DELETE_FAILED} and owed to
     * the next cleanup, and the resource is the one before it again, so that the rollback does not fail, as in
     * {@link CfnResourceDispatcher#rollbackUpdate(StackResource, String, Consumer)}. An entity under the physical ID of
     * that one is what the resource has, and it does fail the rollback when it stays.
     */
    static void removeCreated(StackResource r, ProvisionContext ctx, String physicalId, RuntimeException failure,
                              Runnable delete) {
        removeCreated(r, ctx, physicalId, failure, () -> false, delete);
    }

    /**
     * As above, for an entity whose name another one has once it is {@code gone}. Then nothing is left to take away, so
     * nothing is asked for, and the stack is not left with a name that is another's.
     */
    static void removeCreated(StackResource r, ProvisionContext ctx, String physicalId, RuntimeException failure,
                              BooleanSupplier gone, Runnable delete) {
        Map<String, String> known = ctx.knownOf(r, physicalId);
        RuntimeException undone;
        try {
            Optional<String> refusal = gone.getAsBoolean() ? Optional.empty()
                    : ctx.removalRefusal(r, physicalId, known);
            if (refusal.isEmpty()) {
                delete.run();
                r.getAttributes().remove(ROLLBACK_OWNED_ATTR);
                if (!ctx.isUpdate()) {
                    r.getAttributes().put(ROLLBACK_DELETED_ATTR, "true");
                }
                return;
            }
            undone = new CfnRequestRefusedException(r.getResourceType(), null, refusal.get());
        } catch (RuntimeException e) {
            undone = e;
        }
        if (undone != failure) {
            failure.addSuppressed(undone);
        }
        String reason = "Could not remove " + physicalId + ", created for " + r.getLogicalId()
                + " by a failed update: " + undone.getMessage();
        LOG.warn(reason);
        if (!ctx.isUpdate()) {
            // The create rollback deletes what the resource names and owns, so it tries again.
            r.setPhysicalId(physicalId);
            r.getAttributes().put(ROLLBACK_OWNED_ATTR, "true");
            r.getAttributes().put(UPDATE_ROLLBACK_FAILURE_ATTR, reason);
            return;
        }
        // The engine restores the previous resource and keeps only what the cleanup record carries, so the
        // replacement is listed there for the next cleanup.
        ReplacementCleanup.recordOrphan(r, physicalId, r.getResourceType(), ctx.region(), known);
        if (physicalId.equals(ctx.priorPhysicalId())) {
            r.getAttributes().put(UPDATE_ROLLBACK_FAILURE_ATTR, reason);
        } else {
            r.getAttributes().remove(ROLLBACK_OWNED_ATTR);
            reportLeftover(ctx, physicalId, undone);
        }
    }

    /** Reports what an update made and could not take away again, which the next cleanup deletes. */
    static void reportLeftover(ProvisionContext ctx, String physicalId, Throwable reason) {
        ProvisionContext.report(ctx.progress(), physicalId, "DELETE_FAILED",
                Objects.requireNonNullElse(reason.getMessage(), reason.getClass().getSimpleName()));
    }

    /**
     * Leaves to the rollback of the stack what a provisioner could not undo of its own failed update: that asks the
     * provisioner's {@code rollbackUpdate}, which has to find on the resource what is to be put back, and where that
     * fails too, the stack ends in UPDATE_ROLLBACK_FAILED with its reason, for ContinueUpdateRollback to try again.
     */
    static void leaveUndo(StackResource r, RuntimeException failure, RuntimeException undoFailure) {
        if (undoFailure != failure) {
            failure.addSuppressed(undoFailure);
        }
        LOG.warnv("The failed update of {0} is not undone: {1}", r.getLogicalId(), undoFailure.getMessage());
        CfnHandlerWork.oweUndo(r);
    }

    /** One that cannot be read, as it is gone, counts as changed. */
    private static boolean isUnchanged(BooleanSupplier unchanged) {
        try {
            return unchanged.getAsBoolean();
        } catch (RuntimeException e) {
            LOG.debugv("Could not tell whether a failed update changed anything: {0}", e.getMessage());
            return false;
        }
    }

    /**
     * Records that an update created the entity because the one at the prior physical id was gone,
     * so {@link #undoCreatedByUpdate} can delete it and name the prior id again.
     */
    public static void recordCreatedByUpdate(StackResource r, ProvisionContext ctx, String snapshotAttr) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", ctx.region());
        snapshot.put("createdId", r.getPhysicalId());
        snapshot.put("priorId", ctx.priorPhysicalId());
        r.getAttributes().put(snapshotAttr, snapshot.toString());
        ctx.undoneByDelete(r);
    }

    /** The update snapshot held in {@code snapshotAttr}, or null when the resource carries none. */
    public static JsonNode updateSnapshot(StackResource resource, String snapshotAttr) {
        String raw = resource.getAttributes().get(snapshotAttr);
        if (raw == null) {
            return null;
        }
        try {
            return MAPPER.readTree(raw);
        } catch (JacksonException e) {
            throw new IllegalStateException("Could not read the update snapshot " + snapshotAttr + " for "
                    + resource.getLogicalId(), e);
        }
    }

    /** A snapshotted string, or null when the field is absent or JSON null. */
    public static String snapshotText(JsonNode snapshot, String field) {
        JsonNode value = snapshot.get(field);
        return value == null || value.isNull() ? null : JsonNodes.asText(value);
    }

    /**
     * Notes in the {@code snapshot} of an update whether it changes the tags alone. Whoever rolls such an update back
     * is asked for the right to the tags alone, so its undo leaves the rest as it is by then. {@link #takeTagsAlone}
     * reads the note.
     */
    static void noteTagsAlone(ObjectNode snapshot, StackResource resource, ProvisionContext ctx) {
        if (ctx.changesTagsAlone(resource)) {
            snapshot.put(TAGS_ALONE, true);
        }
    }

    /**
     * Whether {@code snapshot} is one of an update that changed the tags alone. The note goes from it, as a snapshot
     * can be the JSON of a service's model.
     */
    static boolean takeTagsAlone(JsonNode snapshot) {
        return snapshot instanceof ObjectNode noted && noted.remove(TAGS_ALONE) != null;
    }

    /**
     * Records the tags an in-place update is about to reconcile under {@code tagKeys} and
     * {@code tags} of {@code snapshot}: every key it manages, and the value {@code current} holds
     * for it. A managed key the resource did not carry is listed without a value, so the rollback
     * removes it. {@link #snapshotTagKeys} and {@link #snapshotTags} read them back.
     */
    public static void putTagSnapshot(ObjectNode snapshot, Collection<String> managedKeys,
                                      Map<String, String> current) {
        SortedSet<String> keys = new TreeSet<>(managedKeys);
        keys.forEach(snapshot.putArray("tagKeys")::add);
        ObjectNode tags = snapshot.putObject("tags");
        valuesOf(current, keys).forEach(tags::put);
    }

    /** As above, with no key where the update leaves the tags of {@code resource}: its rollback leaves them, too. */
    static void putTagSnapshot(ObjectNode snapshot, StackResource resource, ProvisionContext ctx,
                               Collection<String> managedKeys, Map<String, String> current) {
        putTagSnapshot(snapshot, ctx.leavesTags(resource) ? List.of() : managedKeys, current);
    }

    /** The tag keys {@link #putTagSnapshot} recorded as managed by the update. */
    public static List<String> snapshotTagKeys(JsonNode snapshot) {
        List<String> keys = new ArrayList<>();
        snapshot.path("tagKeys").forEach(key -> keys.add(JsonNodes.asText(key)));
        return keys;
    }

    /**
     * The values {@code current} holds for {@code keys}, in the keys' order: the one filter the tag
     * snapshots all restore from, which keeps a key's null value as no value rather than the text
     * "null".
     */
    public static Map<String, String> valuesOf(Map<String, String> current, Collection<String> keys) {
        Map<String, String> values = new LinkedHashMap<>();
        for (String key : keys) {
            if (current.containsKey(key)) {
                values.put(key, current.get(key));
            }
        }
        return values;
    }

    /** The tags {@link #putTagSnapshot} recorded, which are what the rollback puts back. */
    public static Map<String, String> snapshotTags(JsonNode snapshot) {
        Map<String, String> tags = new LinkedHashMap<>();
        snapshot.path("tags").properties().forEach(tag -> tags.put(tag.getKey(), tag.getValue().stringValue(null)));
        return tags;
    }

    /**
     * Undoes an update {@link #recordCreatedByUpdate} recorded: deletes the created entity with
     * {@code deleteInRegion}, which takes its id and region, names the prior id again as the physical
     * id and in {@code idAttribute}, and spends the snapshot. Returns false, changing nothing, when
     * the update did not create the entity. A null {@code idAttribute} is for a type that publishes
     * no attribute for its id: only the physical id names the prior entity again.
     */
    public static boolean undoCreatedByUpdate(StackResource resource, JsonNode snapshot, String snapshotAttr,
                                              String idAttribute, BiConsumer<String, String> deleteInRegion) {
        String createdId = snapshotText(snapshot, "createdId");
        if (createdId == null) {
            return false;
        }
        // Deleted before the resource names the prior id again, so a failed delete leaves the
        // resource naming the created entity and deleting the stack still removes it.
        deleteInRegion.accept(createdId, JsonNodes.asText(snapshot.path("region")));
        String priorId = JsonNodes.asText(snapshot.path("priorId"));
        resource.setPhysicalId(priorId);
        if (idAttribute != null) {
            resource.getAttributes().put(idAttribute, priorId);
        }
        resource.getAttributes().remove(snapshotAttr);
        return true;
    }

    /**
     * Drives a resource's tags to {@code desired} through its service's {@code untag} and {@code tag}:
     * the one path an update and its rollback take. Only {@code managedKeys} absent from
     * {@code desired} are removed, so a tag added outside the stack stays.
     */
    public static void reconcileTags(Collection<String> managedKeys, Map<String, String> desired,
                                     Consumer<List<String>> untag, Consumer<Map<String, String>> tag) {
        untagDropped(managedKeys, desired, untag);
        tagDesired(desired, tag);
    }

    /**
     * The removing half of {@link #reconcileTags}: the {@code managedKeys} absent from {@code desired} come off.
     * For a principal whose tags decide what it may do, this is the part that belongs with the other removals of a
     * rollback, and {@link #tagDesired} the part that waits until those worked.
     */
    public static void untagDropped(Collection<String> managedKeys, Map<String, String> desired,
                                    Consumer<List<String>> untag) {
        List<String> dropped = managedKeys.stream().filter(key -> !desired.containsKey(key)).toList();
        if (!dropped.isEmpty()) {
            untag.accept(dropped);
        }
    }

    /** The putting half of {@link #reconcileTags}: {@code desired} is written when it holds anything. */
    public static void tagDesired(Map<String, String> desired, Consumer<Map<String, String>> tag) {
        if (!desired.isEmpty()) {
            tag.accept(desired);
        }
    }

    /**
     * As above, but asks for nothing {@code current} already has. For a service whose tag requests need a permission:
     * undoing an update that was refused before it reached the tags must not need the right to change them.
     */
    static void reconcileTags(Map<String, String> current, Collection<String> managedKeys, Map<String, String> desired,
                              Consumer<List<String>> untag, Consumer<Map<String, String>> tag) {
        List<String> dropped = managedKeys.stream()
                .filter(key -> current.containsKey(key) && !desired.containsKey(key)).toList();
        Map<String, String> changed = new LinkedHashMap<>(desired);
        changed.entrySet().removeAll(current.entrySet());
        reconcileTags(dropped, changed, untag, tag);
    }
}
