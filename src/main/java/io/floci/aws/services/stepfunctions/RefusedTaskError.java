package io.floci.aws.services.stepfunctions;

import java.util.Set;

/**
 * The error a task fails with when its service refuses the call as not authorized. Step Functions reports what the SDK
 * it calls the service with raises: the exception the operation declares for a refusal in the service's API model, or
 * else the base exception of the service's client. An optimized integration's base exception is named as the AWS SDK
 * for Java 1 names it ({@code AWSLambdaException}, {@code AmazonSQSException}), an {@code aws-sdk} integration's as the
 * AWS SDK for Java 2 does ({@code SqsException}). AWS's evaluation suite records the names of the optimized Lambda,
 * DynamoDB, SQS, SNS, EventBridge, ECS and {@code states:startExecution} integrations and of the {@code aws-sdk} ones
 * of {@code sfn} and {@code secretsmanager}; the others follow the same rule.
 */
final class RefusedTaskError {

    /** A refused invocation by a task whose {@code Resource} is a function's ARN or {@code lambda:invoke}. */
    static final String LAMBDA_FUNCTION = "Lambda.AWSLambdaException";

    private static final Set<String> REFUSALS = Set.of("AccessDenied", "AccessDeniedException");

    private RefusedTaskError() {
    }

    /**
     * The error of a refused call.
     *
     * @param errorPrefix the integration's prefix, dot included, such as {@code DynamoDB.} for the optimized one and
     *                    {@code DynamoDb.} for the {@code aws-sdk} one
     */
    static String of(String errorPrefix) {
        return errorPrefix + switch (errorPrefix) {
            case "DynamoDB." -> "AmazonDynamoDBException";
            case "EMR." -> "AmazonElasticMapReduceException";
            case "EventBridge." -> "AmazonEventBridgeException";
            case "SQS." -> "AmazonSQSException";
            case "StepFunctions." -> "AWSStepFunctionsException";
            case "SNS.", "Sns." -> "AuthorizationErrorException";
            // Declared by each operation these integrations call. An HTTP task calls no service with an SDK.
            case "ECS.", "Ecs.", "RdsData.", "States.Http." -> "AccessDeniedException";
            default -> errorPrefix.substring(0, errorPrefix.length() - 1) + "Exception";
        };
    }

    /** The error of a call the service answers with {@code errorCode}, named as {@link #of} when that is a refusal. */
    static String named(String errorPrefix, String errorCode) {
        return REFUSALS.contains(errorCode) ? of(errorPrefix) : errorPrefix + errorCode;
    }
}
