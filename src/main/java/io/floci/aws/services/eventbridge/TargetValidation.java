package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.ecs.EcsResourceType;
import io.floci.aws.services.eventbridge.model.AwsVpcConfiguration;
import io.floci.aws.services.eventbridge.model.BatchParameters;
import io.floci.aws.services.eventbridge.model.EcsParameters;
import io.floci.aws.services.eventbridge.model.NetworkConfiguration;
import io.floci.aws.services.eventbridge.model.RedshiftDataParameters;
import io.floci.aws.services.eventbridge.model.Target;
import io.floci.aws.services.iam.IamAuthorizedActions;
import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What PutTargets refuses of targets that keep to EventBridge's API model: two under one ID, an ARN that is none,
 * parameters of another kind of target, and an Amazon ECS task EventBridge could not run. One such target refuses the
 * whole request. The refusals and their texts are those AWS's emulator evaluation suite records of EventBridge.
 */
final class TargetValidation {

    private static final int MAX_TASK_COUNT = 10;
    private static final int MAX_SUBNETS = 16;
    private static final String FIFO = ".fifo";

    private TargetValidation() {
    }

    /** Refuses {@code targets} put on a rule of {@code account} if one of them is refused. */
    static void require(List<Target> targets, String account) {
        Set<String> ids = new HashSet<>();
        for (Target target : targets) {
            if (!ids.add(target.getId())) {
                throw EventBridgeErrors.validation("Parameter targets is not valid. Reason: More than one target with "
                        + "Id '" + target.getId() + "' is provided.");
            }
        }
        targets.forEach(target -> require(target, account));
    }

    private static void require(Target target, String account) {
        String arn = target.getArn();
        boolean ecs = AwsArnUtils.isArnFor(arn, "ecs");
        if (!AwsArnUtils.isArn(arn) || ecs && !AwsArnUtils.isArnFor(arn, "ecs", EcsResourceType.CLUSTER.stem())) {
            throw EventBridgeErrors.malformedArn(arn);
        }
        if (ecs && AwsArnUtils.isForeignAccount(AwsArnUtils.parse(arn), account)) {
            throw new AwsException("AccessDeniedException", "Access to the resource " + arn
                    + " is denied. Reason: Adding cross-account target is not permitted.", 400);
        }
        if (target.getEcsParameters() != null && !ecs) {
            throw notSupported("EcsParameters", target);
        }
        if (target.getHttpParameters() != null && !takesHttpParameters(arn)) {
            throw notSupported("HttpParameters", target);
        }
        if (target.getKinesisParameters() != null && !AwsArnUtils.isArnFor(arn, "kinesis")) {
            throw EventBridgeErrors.validation("Kinesis Parameters for target " + target.getId() + " is invalid.");
        }
        if (AwsArnUtils.isArnFor(arn, "sns") && arn.endsWith(FIFO)) {
            throw EventBridgeErrors.validation("SNS FIFO is not a supported service for a target.");
        }
        Target.DeadLetterConfig deadLetters = target.getDeadLetterConfig();
        if (deadLetters != null && AwsArnUtils.isArnFor(deadLetters.arn(), "sqs") && deadLetters.arn().endsWith(FIFO)) {
            throw EventBridgeErrors.validation("SQS FIFO is not supported by Dead Letter Queues.");
        }
        if (target.getBatchParameters() != null) {
            requireJob(target.getBatchParameters());
        }
        if (target.getRedshiftDataParameters() != null) {
            requireStatement(target.getRedshiftDataParameters(), target.getId());
        }
        if (ecs) {
            requireTask(target);
        }
    }

    /**
     * Refuses {@code target} on a rule of {@code account} without the role that is the only way the rule reaches it.
     * AWS always does; without IAM enforcement a target works without a role here, so only enforcement asks for it.
     */
    static void requireRole(Target target, String account) {
        String arn = target.getArn();
        if (target.getRoleArn() != null) {
            return;
        }
        AwsArnUtils.Arn named = AwsArnUtils.parse(arn);
        if (IamAuthorizedActions.ruleTargets().needRole(named.service())
                || AwsArnUtils.isArnFor(arn, "lambda") && AwsArnUtils.isForeignAccount(named, account)) {
            throw EventBridgeErrors.validation("RoleArn is required for target " + arn + ".");
        }
    }

    private static void requireJob(BatchParameters job) {
        Object size = job.getArrayProperties() == null ? null : job.getArrayProperties().get("Size");
        if (size instanceof Number number && (number.longValue() < 2 || number.longValue() > 10_000)) {
            throw EventBridgeErrors.validation("Parameter ArrayProperties is not valid. Reason: Size must be in "
                    + "between 2 and 10000.");
        }
        JsonNode attempts = job.getRetryStrategy() == null ? null : job.getRetryStrategy().get("Attempts");
        if (attempts != null && attempts.isIntegralNumber()
                && (JsonNodes.asInt(attempts, 0) < 1 || JsonNodes.asInt(attempts, 0) > 10)) {
            throw EventBridgeErrors.validation("Parameter RetryStrategy is not valid. Reason: Attempts must be in "
                    + "between 1 and 10.");
        }
    }

    private static void requireStatement(RedshiftDataParameters data, String id) {
        if (data.getSql() != null && data.getSqls() != null) {
            throw EventBridgeErrors.validation("Parameter(s) not valid for target " + id + ". Reason: Either "
                    + "RedshiftDataParameters.sql or RedshiftDataParameters.sqls need to be provided, but not both");
        }
        if (data.getDbUser() != null && data.getSecretManagerArn() != null) {
            throw EventBridgeErrors.validation("Parameter(s) not valid for target " + id + ". Reason: Either "
                    + "RedshiftDataParameters.dBUser or RedshiftDataParameters.secretsManagerArn could be provided, "
                    + "but not both");
        }
    }

    private static boolean takesHttpParameters(String arn) {
        return AwsArnUtils.isArnFor(arn, "execute-api")
                || AwsArnUtils.isArnFor(arn, "events", EventBridgeResourceType.API_DESTINATION.stem());
    }

    private static void requireTask(Target target) {
        EcsParameters task = target.getEcsParameters();
        String id = target.getId();
        if (task == null) {
            throw EventBridgeErrors.validation("Parameter(s) EcsParameters must be specified for target: " + id + ".");
        }
        String definition = task.getTaskDefinitionArn();
        if (!AwsArnUtils.isArnFor(definition, "ecs", EcsResourceType.TASK_DEFINITION.stem())) {
            throw notValid("TaskDefinitionArn", id);
        }
        if (!AwsArnUtils.parse(definition).region().equals(AwsArnUtils.parse(target.getArn()).region())) {
            throw EventBridgeErrors.validation("Region of " + target.getArn() + " does not match region of "
                    + definition + ".");
        }
        if (task.getTaskCount() != null && task.getTaskCount() > MAX_TASK_COUNT) {
            throw notValid("TaskCount", id);
        }
        NetworkConfiguration network = task.getNetworkConfiguration();
        AwsVpcConfiguration vpc = network == null ? null : network.getAwsvpcConfiguration();
        if ("FARGATE".equals(task.getLaunchType()) && network == null) {
            throw EventBridgeErrors.validation("Parameter NetworkConfiguration must be specified for target " + id
                    + " when launch type is FARGATE");
        }
        if (vpc != null && vpc.getSubnets() != null
                && (vpc.getSubnets().isEmpty() || vpc.getSubnets().size() > MAX_SUBNETS)) {
            throw EventBridgeErrors.validation("Parameter Subnets is not valid. Reason: size must be in between 1 and "
                    + MAX_SUBNETS + ".");
        }
        if ("EC2".equals(task.getLaunchType())) {
            if (task.getPlatformVersion() != null) {
                throw notOnEc2("PlatformVersion", id);
            }
            if (vpc != null && "ENABLED".equals(vpc.getAssignPublicIp())) {
                throw notOnEc2("AssignPublicIp", id);
            }
        }
    }

    private static AwsException notSupported(String parameters, Target target) {
        return EventBridgeErrors.validation("Parameter(s) " + parameters + " not supported for target: "
                + target.getId() + ".");
    }

    private static AwsException notValid(String parameter, String targetId) {
        return EventBridgeErrors.validation("Parameter(s) " + parameter + " not valid for target: " + targetId + ".");
    }

    private static AwsException notOnEc2(String parameter, String targetId) {
        return EventBridgeErrors.validation("Parameter " + parameter + " for target " + targetId
                + " is not supported when launch type is EC2");
    }
}
