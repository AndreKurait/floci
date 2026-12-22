package io.floci.aws.core.common;

import io.floci.aws.testing.PartitionMatrix;
import io.floci.aws.testing.PartitionMatrix.PartitionCase;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The hand-written ARN patterns that name no partition constant accept the ARN of every partition AWS publishes. Each
 * row names a pattern and builds the ARN it must match from a partition and its region, so a pattern that is ever
 * narrowed to {@code aws} (or to {@code aws} and {@code aws-cn}) fails here for the partition it drops.
 */
class ArnPatternsEveryPartitionTest {

    private static final String ACCOUNT = "123456789012";

    private record Row(String owner, String field, boolean prefixOnly, BiFunction<String, String, String> arn) {
        static Row of(String owner, String field, BiFunction<String, String, String> arn) {
            return new Row(owner, field, false, arn);
        }
    }

    private static final List<Row> ROWS = List.of(
            Row.of("io.floci.aws.core.common.PassedRoles", "ROLE_ARN", (p, r) -> iam(p, "role/app")),
            Row.of("io.floci.aws.services.bedrockagentcore.BedrockAgentCoreHarnessService", "HARNESS_ARN",
                    (p, r) -> "arn:" + p + ":bedrock-agentcore:" + r + ":" + ACCOUNT + ":harness/harnessa-abcdefghij"),
            Row.of("io.floci.aws.services.cloudformation.CloudFormationService", "STACK_NAME",
                    (p, r) -> "arn:" + p + ":cloudformation:" + r + ":" + ACCOUNT + ":stack/s/1111"),
            Row.of("io.floci.aws.services.cloudwatch.metrics.ResourceMetricsConfigurationService", "ARN_PATTERN",
                    (p, r) -> "arn:" + p + ":ec2:" + r + ":" + ACCOUNT + ":instance/i-1"),
            Row.of("io.floci.aws.services.controlcatalog.ControlCatalogService", "CONTROL_ARN",
                    (p, r) -> "arn:" + p + ":controlcatalog:" + r + "::control/abc"),
            Row.of("io.floci.aws.services.dsql.DsqlClusterPolicies", "IAM_ARN", (p, r) -> iam(p, "root")),
            Row.of("io.floci.aws.services.dsql.DsqlClusterPolicies", "SESSION_ARN",
                    (p, r) -> "arn:" + p + ":sts::" + ACCOUNT + ":assumed-role/app/session"),
            Row.of("io.floci.aws.services.emr.EmrSessions", "ROLE_ARN_PATTERN", (p, r) -> iam(p, "role/app")),
            Row.of("io.floci.aws.services.emrserverless.EmrServerlessJobRunService", "ROLE_ARN_PATTERN",
                    (p, r) -> iam(p, "role/app")),
            Row.of("io.floci.aws.services.firehose.FirehoseService", "SSE_KEY_ARN_PATTERN",
                    (p, r) -> "arn:" + p + ":kms:" + r + ":" + ACCOUNT + ":key/abc"),
            Row.of("io.floci.aws.services.firehose.RedshiftDestinationValidator", "ROLE_ARN_REGEX",
                    (p, r) -> iam(p, "role/app")),
            Row.of("io.floci.aws.services.firehose.RedshiftDestinationValidator", "SECRET_ARN_REGEX",
                    (p, r) -> "arn:" + p + ":secretsmanager:" + r + ":" + ACCOUNT + ":secret:abc"),
            new Row("io.floci.aws.services.lambda.LambdaArnUtils", "MODEL_ARN_START", true,
                    (p, r) -> "arn:" + p + ":lambda:" + r),
            Row.of("io.floci.aws.services.lambda.LambdaArnUtils", "DURABLE_EXECUTION_ARN",
                    (p, r) -> "arn:" + p + ":lambda:" + r + ":" + ACCOUNT
                            + ":function:fn:$LATEST/durable-execution/name/id"),
            Row.of("io.floci.aws.services.lambda.LambdaCodeSigningConfigService", "CODE_SIGNING_CONFIG_ARN",
                    (p, r) -> "arn:" + p + ":lambda:" + r + ":" + ACCOUNT
                            + ":code-signing-config:csc-0123456789abcdef0"),
            Row.of("io.floci.aws.services.lambda.LambdaLayerPolicyService", "PRINCIPAL_PATTERN",
                    (p, r) -> iam(p, "root")),
            Row.of("io.floci.aws.services.lambda.LambdaService", "ROLE_ARN_PATTERN", (p, r) -> iam(p, "role/app")),
            Row.of("io.floci.aws.services.lambda.LambdaService", "KMS_KEY_ARN_PATTERN",
                    (p, r) -> "arn:" + p + ":kms:" + r + ":" + ACCOUNT + ":key/abc"),
            Row.of("io.floci.aws.services.lambda.LambdaService", "DURABLE_KMS_KEY_ARN_PATTERN",
                    (p, r) -> "arn:" + p + ":kms:" + r + ":" + ACCOUNT + ":key/abc"),
            Row.of("io.floci.aws.services.lambda.LambdaService", "EVENT_SOURCE_ARN_PATTERN",
                    (p, r) -> "arn:" + p + ":sqs:" + r + ":" + ACCOUNT + ":queue"),
            Row.of("io.floci.aws.services.lambdaweb.LambdaWebService", "WEB_FUNCTION_ARN",
                    (p, r) -> "arn:" + p + ":lambda:" + r + ":" + ACCOUNT + ":web-function/fn"),
            Row.of("io.floci.aws.services.lambdaweb.LambdaWebService", "RESOURCE_ARN",
                    (p, r) -> "arn:" + p + ":lambda:" + r + ":" + ACCOUNT + ":web-function/fn"),
            Row.of("io.floci.aws.services.lambdaweb.LambdaWebService", "NETWORK_CONNECTOR_ARN",
                    (p, r) -> "arn:" + p + ":lambda:" + r + ":" + ACCOUNT + ":network-connector:net:1"),
            Row.of("io.floci.aws.services.ses.SesIdentityCertificateService", "CERTIFICATE_ARN",
                    (p, r) -> "arn:" + p + ":acm:" + r + ":" + ACCOUNT + ":certificate/abc"));

    private static String iam(String partition, String resource) {
        return "arn:" + partition + ":iam::" + ACCOUNT + ":" + resource;
    }

    @Test
    void everyPatternAcceptsTheArnOfEveryPartition() throws Exception {
        List<String> refused = new ArrayList<>();
        for (Row row : ROWS) {
            Field field = Class.forName(row.owner()).getDeclaredField(row.field());
            field.setAccessible(true);
            Object value = field.get(null);
            Pattern pattern = value instanceof Pattern compiled ? compiled : Pattern.compile((String) value);
            for (PartitionCase partitionCase : PartitionMatrix.all()) {
                String arn = row.arn().apply(partitionCase.partition(), partitionCase.region());
                boolean accepted = row.prefixOnly() ? pattern.matcher(arn).lookingAt() : pattern.matcher(arn).matches();
                if (!accepted) {
                    refused.add(row.owner().substring(row.owner().lastIndexOf('.') + 1) + "." + row.field()
                            + " refuses " + arn);
                }
            }
        }
        assertTrue(refused.isEmpty(), refused.toString());
    }
}
