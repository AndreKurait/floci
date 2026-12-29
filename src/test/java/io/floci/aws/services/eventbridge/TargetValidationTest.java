package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.eventbridge.model.BatchParameters;
import io.floci.aws.services.eventbridge.model.EcsParameters;
import io.floci.aws.services.eventbridge.model.HttpParameters;
import io.floci.aws.services.eventbridge.model.RedshiftDataParameters;
import io.floci.aws.services.eventbridge.model.Target;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class TargetValidationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:orders";
    private static final String CLUSTER = "arn:aws:ecs:us-east-1:000000000000:cluster/jobs";
    private static final String TASK = "arn:aws:ecs:us-east-1:000000000000:task-definition/job";

    @Test
    void refusesTwoTargetsOfOneId() {
        assertRefused("ValidationException",
                "Parameter targets is not valid. Reason: More than one target with Id 'a' is provided.",
                List.of(target("a", QUEUE), target("b", QUEUE), target("a", QUEUE + "-2")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"orders", "arn:aws:ecs:us-east-1:000000000000:service/jobs/web",
            "arn:aws:ecs:us-east-1:000000000000:task-definition/job:1"})
    void refusesAnArnThatNamesNoTarget(String arn) {
        assertRefused("ValidationException",
                "Parameter " + arn + " is not valid. Reason: Provided Arn is not in correct format.",
                List.of(target("ok", QUEUE), target("t", arn)));
    }

    @Test
    void refusesAClusterOfAnotherAccount() {
        String cluster = CLUSTER.replace(ACCOUNT, "111122223333");
        assertRefused("AccessDeniedException", "Access to the resource " + cluster
                + " is denied. Reason: Adding cross-account target is not permitted.",
                List.of(ecs(cluster, "'TaskDefinitionArn': '" + TASK.replace(ACCOUNT, "111122223333") + "'")));
        assertDoesNotThrow(() -> TargetValidation.require(List.of(
                target("t", QUEUE.replace(ACCOUNT, "111122223333"))), ACCOUNT));
    }

    @Test
    void refusesTheParametersOfAnotherKindOfTarget() {
        assertRefused("ValidationException", "Parameter(s) EcsParameters not supported for target: t.",
                List.of(ecs(QUEUE, "'TaskDefinitionArn': '" + TASK + "'")));
        Target http = target("t", QUEUE);
        http.setHttpParameters(new HttpParameters());
        assertRefused("ValidationException", "Parameter(s) HttpParameters not supported for target: t.", List.of(http));
        Target kinesis = target("t", QUEUE);
        kinesis.setKinesisParameters(new Target.KinesisParameters("$.id"));
        assertRefused("ValidationException", "Kinesis Parameters for target t is invalid.", List.of(kinesis));
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:execute-api:us-east-1:000000000000:a1b2c3d4e5/prod/GET/orders",
            "arn:aws:events:us-east-1:000000000000:api-destination/orders/11111111-2222-3333-4444-555555555555"})
    void takesHttpParametersOnAnApi(String arn) {
        Target http = target("t", arn);
        http.setHttpParameters(new HttpParameters());
        assertDoesNotThrow(() -> TargetValidation.require(List.of(http), ACCOUNT));
    }

    @Test
    void takesKinesisParametersOnAStream() {
        Target kinesis = target("t", "arn:aws:kinesis:us-east-1:000000000000:stream/orders");
        kinesis.setKinesisParameters(new Target.KinesisParameters("$.id"));
        assertDoesNotThrow(() -> TargetValidation.require(List.of(kinesis), ACCOUNT));
    }

    @Test
    void refusesAClusterWithoutATask() {
        assertRefused("ValidationException", "Parameter(s) EcsParameters must be specified for target: t.",
                List.of(target("t", CLUSTER)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "'TaskDefinitionArn': 'job' | Parameter(s) TaskDefinitionArn not valid for target: t.",
            "'TaskDefinitionArn': 'job:1' | Parameter(s) TaskDefinitionArn not valid for target: t.",
            "'TaskDefinitionArn': 'arn:aws:ecs:eu-west-1:000000000000:task-definition/job' | Region of " + CLUSTER
                    + " does not match region of arn:aws:ecs:eu-west-1:000000000000:task-definition/job.",
            "'TaskDefinitionArn': '" + TASK + "', 'TaskCount': 11 | Parameter(s) TaskCount not valid for target: t.",
            "'TaskDefinitionArn': '" + TASK + "', 'LaunchType': 'FARGATE' | Parameter NetworkConfiguration must be "
                    + "specified for target t when launch type is FARGATE",
            "'TaskDefinitionArn': '" + TASK + "', 'LaunchType': 'FARGATE', 'NetworkConfiguration': "
                    + "{'awsvpcConfiguration': {'Subnets': []}} | Parameter Subnets is not valid. Reason: size must be "
                    + "in between 1 and 16.",
            "'TaskDefinitionArn': '" + TASK + "', 'LaunchType': 'EC2', 'PlatformVersion': 'LATEST' | Parameter "
                    + "PlatformVersion for target t is not supported when launch type is EC2",
            "'TaskDefinitionArn': '" + TASK + "', 'LaunchType': 'EC2', 'NetworkConfiguration': "
                    + "{'awsvpcConfiguration': {'Subnets': ['subnet-1'], 'AssignPublicIp': 'ENABLED'}} | Parameter "
                    + "AssignPublicIp for target t is not supported when launch type is EC2"
    })
    void refusesATaskEventBridgeCouldNotRun(String parameters, String message) {
        assertRefused("ValidationException", message, List.of(target("ok", QUEUE), ecs(CLUSTER, parameters)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "'TaskDefinitionArn': '" + TASK + "'",
            "'TaskDefinitionArn': '" + TASK + ":1', 'TaskCount': 10, 'LaunchType': 'EC2'",
            "'TaskDefinitionArn': '" + TASK + ":1', 'LaunchType': 'FARGATE', 'PlatformVersion': 'LATEST', "
                    + "'NetworkConfiguration': {'awsvpcConfiguration': {'Subnets': ['subnet-1'], "
                    + "'AssignPublicIp': 'ENABLED'}}, "
                    + "'CapacityProviderStrategy': [{'capacityProvider': 'FARGATE', 'weight': 1}]",
            "'TaskDefinitionArn': '" + TASK + ":1', 'PlatformVersion': 'LATEST', "
                    + "'CapacityProviderStrategy': [{'capacityProvider': 'FARGATE_SPOT', 'weight': 1}]"
    })
    void takesATaskEventBridgeRuns(String parameters) {
        assertDoesNotThrow(() -> TargetValidation.require(List.of(ecs(CLUSTER, parameters)), ACCOUNT));
    }

    @Test
    void refusesFifoTopicsAndFifoDeadLetterQueues() {
        assertRefused("ValidationException", "SNS FIFO is not a supported service for a target.",
                List.of(target("t", "arn:aws:sns:us-east-1:000000000000:orders.fifo")));
        Target queue = target("t", QUEUE + ".fifo");
        assertDoesNotThrow(() -> TargetValidation.require(List.of(queue), ACCOUNT));
        queue.setDeadLetterConfig(new Target.DeadLetterConfig(QUEUE + "-dlq.fifo"));
        assertRefused("ValidationException", "SQS FIFO is not supported by Dead Letter Queues.", List.of(queue));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', nullValues = "taken", value = {
            "{'ArrayProperties': {'Size': 1}} | Parameter ArrayProperties is not valid. Reason: Size must be in "
                    + "between 2 and 10000.",
            "{'ArrayProperties': {'Size': 2}} | taken",
            "{'RetryStrategy': {'Attempts': 11}} | Parameter RetryStrategy is not valid. Reason: Attempts must be in "
                    + "between 1 and 10.",
            "{'RetryStrategy': {'Attempts': 10}} | taken"
    })
    void holdsABatchJobToItsLimits(String parameters, String message) {
        Target job = target("t", "arn:aws:batch:us-east-1:000000000000:job-queue/jobs");
        job.setBatchParameters(JacksonConfig.jsonMapper().readValue(parameters.replace('\'', '"'),
                BatchParameters.class));
        assertAnswer(message, job);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', nullValues = "taken", value = {
            "{'Sql': 'select 1', 'Sqls': ['select 1']} | Parameter(s) not valid for target t. Reason: Either "
                    + "RedshiftDataParameters.sql or RedshiftDataParameters.sqls need to be provided, but not both",
            "{'DbUser': 'a', 'SecretManagerArn': 'b', 'Sql': 'select 1'} | Parameter(s) not valid for target t. "
                    + "Reason: Either RedshiftDataParameters.dBUser or RedshiftDataParameters.secretsManagerArn could "
                    + "be provided, but not both",
            "{'DbUser': 'a', 'Sql': 'select 1'} | taken",
            "{'SecretManagerArn': 'b', 'Sqls': ['select 1']} | taken"
    })
    void takesOneFormOfARedshiftStatement(String parameters, String message) {
        Target statement = target("t", "arn:aws:redshift:us-east-1:000000000000:cluster:reports");
        statement.setRedshiftDataParameters(JacksonConfig.jsonMapper().readValue(parameters.replace('\'', '"'),
                RedshiftDataParameters.class));
        assertAnswer(message, statement);
    }

    @ParameterizedTest
    @ValueSource(strings = {CLUSTER, "arn:aws:states:us-east-1:000000000000:stateMachine:orders",
            "arn:aws:events:us-east-1:000000000000:event-bus/orders", "arn:aws:kinesis:us-east-1:000000000000:stream/a",
            "arn:aws:batch:us-east-1:000000000000:job-queue/jobs", "arn:aws:lambda:us-east-1:111122223333:function:f"})
    void asksForTheRoleARuleReachesTheTargetAs(String arn) {
        Target target = target("t", arn);
        AwsException refused = assertThrows(AwsException.class, () -> TargetValidation.requireRole(target, ACCOUNT));
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals("RoleArn is required for target " + arn + ".", refused.getMessage());
        target.setRoleArn("arn:aws:iam::000000000000:role/events");
        assertDoesNotThrow(() -> TargetValidation.requireRole(target, ACCOUNT));
    }

    @ParameterizedTest
    @ValueSource(strings = {QUEUE, "arn:aws:sqs:us-east-1:111122223333:orders",
            "arn:aws:lambda:us-east-1:000000000000:function:f", "arn:aws:sns:us-east-1:000000000000:orders",
            "arn:aws:logs:us-east-1:000000000000:log-group:/orders:*",
            "arn:aws:execute-api:us-east-1:000000000000:a1b2c3d4e5/prod/GET/orders"})
    void asksForNoRoleWhereTheTargetsOwnPolicyCanAllowTheRule(String arn) {
        assertDoesNotThrow(() -> TargetValidation.requireRole(target("t", arn), ACCOUNT));
    }

    private static void assertAnswer(String message, Target target) {
        if (message == null) {
            assertDoesNotThrow(() -> TargetValidation.require(List.of(target), ACCOUNT));
        } else {
            assertRefused("ValidationException", message, List.of(target));
        }
    }

    private static Target target(String id, String arn) {
        return new Target(id, arn, null, null);
    }

    private static Target ecs(String arn, String parameters) {
        Target target = target("t", arn);
        target.setEcsParameters(JacksonConfig.jsonMapper().readValue("{" + parameters.replace('\'', '"') + "}",
                EcsParameters.class));
        return target;
    }

    private static void assertRefused(String code, String message, List<Target> targets) {
        AwsException refused = assertThrows(AwsException.class, () -> TargetValidation.require(targets, ACCOUNT));
        assertEquals(code, refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }
}
