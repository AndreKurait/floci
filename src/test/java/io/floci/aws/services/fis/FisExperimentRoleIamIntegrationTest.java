package io.floci.aws.services.fis;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.KinesisTestStreams;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.KinesisException;
import software.amazon.awssdk.services.kinesis.model.ProvisionedThroughputExceededException;
import software.amazon.awssdk.services.kinesis.model.ShardIteratorType;

import java.util.EnumSet;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** With IAM enforcement on, an experiment injects only the faults that its role may inject. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class FisExperimentRoleIamIntegrationTest {

    private static final String ACCOUNT = "000000000314";
    private static final String REGION = "us-east-1";
    private static final String TARGET_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/checkout";
    private static final String EXPERIMENTS = "arn:aws:fis:*:*:experiment/*";
    private static final String FIS_TRUST = serviceTrust("fis.amazonaws.com");
    private static final String SINGLE = "single-account";
    private static final String MULTI = "multi-account";
    private static final String THROTTLE_EC2 = """
            {"actionId":"aws:fis:inject-api-throttle-error","targets":{"Roles":"faulted"},"parameters":{
             "service":"ec2","operations":"DescribeInstances,RunInstances","percentage":"50","duration":"PT10M"}}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anInjectApiActionNeedsItsPermissionOnTheExperiment() {
        String allowed = """
                {"Effect":"Allow","Action":"fis:InjectApi%s","Resource":"%s","Condition":{
                  "StringEquals":{"fis:Service":"ec2","aws:ResourceTag/purpose":"test"},
                  "NumericLessThanEquals":{"fis:Percentage":"%s"},
                  "ForAllValues:StringEquals":{"fis:Operations":["DescribeInstances","RunInstances"],
                    "fis:Targets":["%s"]},
                  "Null":{"fis:Operations":"false","fis:Targets":"false"}}}""";

        assertRuns(throttleEc2(role(FIS_TRUST, allowed.formatted("ThrottleError", EXPERIMENTS, "50", TARGET_ROLE))));
        for (String other : new String[]{
                allowed.formatted("InternalError", EXPERIMENTS, "50", TARGET_ROLE),
                allowed.formatted("ThrottleError", "arn:aws:fis:*:*:experiment-template/*", "50", TARGET_ROLE),
                allowed.formatted("ThrottleError", EXPERIMENTS, "49", TARGET_ROLE),
                allowed.formatted("ThrottleError", EXPERIMENTS, "50", TARGET_ROLE + "-other")}) {
            assertRefused(throttleEc2(role(FIS_TRUST, other)), "fis:InjectApiThrottleError");
        }
    }

    @Test
    void theRoleHasToTrustAwsFisForTheExperiment() {
        String allowed = statement("Allow", "fis:InjectApi*", EXPERIMENTS);
        String confusedDeputy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"fis.amazonaws.com"},
                  "Action":"sts:AssumeRole","Condition":{"StringEquals":{"aws:SourceAccount":"%s"},
                  "ArnLike":{"aws:SourceArn":"arn:aws:fis:%s:%s:experiment/*"}}}]}""";

        assertRuns(throttleEc2(role(confusedDeputy.formatted(ACCOUNT, REGION, ACCOUNT), allowed)));
        assertRefused(throttleEc2(role(confusedDeputy.formatted(ACCOUNT, "eu-west-1", ACCOUNT), allowed)),
                "does not trust fis.amazonaws.com");
        assertRefused(throttleEc2(role(serviceTrust("ec2.amazonaws.com"), allowed)),
                "does not trust fis.amazonaws.com");
        assertRefused(throttleEc2("arn:aws:iam::" + ACCOUNT + ":role/missing"), "does not exist");
    }

    @ParameterizedTest
    @EnumSource(FisStreamFault.Kind.class)
    void aStreamIsImpairedOnlyByARoleThatMayInjectTheError(FisStreamFault.Kind kind) {
        String stream = uniqueName("orders-");
        String streamArn = "arn:aws:kinesis:" + REGION + ":" + ACCOUNT + ":stream/" + stream;
        String targets = """
                {"faulted":{"resourceType":"aws:kinesis:stream","resourceArns":["%s"],"selectionMode":"ALL"}}"""
                .formatted(streamArn);
        String action = """
                {"actionId":"%s","targets":{"KinesisStreams":"faulted"},
                 "parameters":{"percentage":"100","duration":"PT10M"}}""".formatted(kind.actionId());
        String allowed = """
                {"Effect":"Allow","Action":"kinesis:InjectApiError","Resource":"*","Condition":{
                  "StringEquals":{"kinesis:FisActionId":"%s"},"NumericEquals":{"kinesis:FisInjectPercentage":"100"},
                  "ForAllValues:ArnLike":{"kinesis:FisTargetArns":"%s"},"Null":{"kinesis:FisTargetArns":"false"}}}""";
        try (KinesisClient kinesis = AwsTestClients.create(KinesisClient.builder(), ACCOUNT, Region.of(REGION))) {
            kinesis.createStream(request -> request.streamName(stream).shardCount(1));
            cleanup.register(() -> {
                try (KinesisClient owner = AwsTestClients.create(KinesisClient.builder(), ACCOUNT,
                        Region.of(REGION))) {
                    owner.deleteStream(request -> request.streamName(stream));
                }
            });

            for (FisStreamFault.Kind other : EnumSet.complementOf(EnumSet.of(kind))) {
                assertRefused(run(role(FIS_TRUST, allowed.formatted(other.actionId(), streamArn)), SINGLE, null,
                        targets, action), "kinesis:InjectApiError");
            }
            putRecord(kinesis, stream);
            String iterator = kinesis.getShardIterator(request -> request.streamName(stream)
                    .shardId(KinesisTestStreams.shardId(0)).shardIteratorType(ShardIteratorType.TRIM_HORIZON))
                    .shardIterator();
            assertEquals(1, kinesis.getRecords(request -> request.shardIterator(iterator)).records().size());

            assertRuns(run(role(FIS_TRUST, allowed.formatted(kind.actionId(), streamArn)), SINGLE, null, targets,
                    action));
            KinesisException failed = assertThrows(KinesisException.class,
                    () -> kinesis.getRecords(request -> request.shardIterator(iterator)));
            assertEquals(kind.error().getErrorCode(), failed.awsErrorDetails().errorCode());
            if (kind == FisStreamFault.Kind.THROUGHPUT_EXCEEDED) {
                assertThrows(ProvisionedThroughputExceededException.class, () -> putRecord(kinesis, stream));
            } else {
                putRecord(kinesis, stream);
            }
        }
    }

    @Test
    void aMultiAccountExperimentInjectsAsTheRoleOfTheTargetAccount() {
        String experimentRole = role(FIS_TRUST, statement("Allow", "sts:AssumeRole", "*"));
        String trust = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                  "Action":"sts:AssumeRole","Condition":{"StringLike":{
                  "sts:ExternalId":"arn:aws:fis:%s:%s:experiment/*"}}}]}""";
        String trusting = trust.formatted(experimentRole, REGION, ACCOUNT);
        String allowed = statement("Allow", "fis:InjectApiThrottleError", EXPERIMENTS);

        assertRuns(multiAccount(experimentRole, role(trusting, allowed)));
        assertRefused(multiAccount(experimentRole, role(trusting, statement("Allow", "ec2:*", "*"))),
                "fis:InjectApiThrottleError");
        assertRefused(multiAccount(experimentRole, role(trust.formatted(experimentRole, "eu-west-1", ACCOUNT),
                allowed)), "sts:AssumeRole");
    }

    private String role(String trust, String statement) {
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/", uniqueName("fis-"), trust,
                policyOf(statement));
    }

    private JsonPath throttleEc2(String roleArn) {
        return run(roleArn, SINGLE, null, targetRole(), THROTTLE_EC2);
    }

    private JsonPath multiAccount(String roleArn, String accountRoleArn) {
        return run(roleArn, MULTI, accountRoleArn, targetRole(), THROTTLE_EC2);
    }

    private static String targetRole() {
        return """
                {"faulted":{"resourceType":"aws:iam:role","resourceArns":["%s"],"selectionMode":"ALL"}}"""
                .formatted(TARGET_ROLE);
    }

    /** The experiment, read after its start, of a template that holds {@code action} as "fault". */
    private JsonPath run(String roleArn, String accountTargeting, String accountRoleArn, String targets,
                         String action) {
        String template = fis().body("""
                {"clientToken":"%s","description":"faults","roleArn":"%s","stopConditions":[{"source":"none"}],
                 "experimentOptions":{"accountTargeting":"%s"},"targets":%s,"actions":{"fault":%s}}"""
                .formatted(UUID.randomUUID(), roleArn, accountTargeting, targets, action))
                .post("/experimentTemplates").then().statusCode(200).extract().path("experimentTemplate.id");
        cleanup.register(() -> fis().delete("/experimentTemplates/" + template).then().statusCode(200));
        if (accountRoleArn != null) {
            fis().body("""
                    {"clientToken":"%s","roleArn":"%s"}""".formatted(UUID.randomUUID(), accountRoleArn))
                    .post("/experimentTemplates/" + template + "/targetAccountConfigurations/" + ACCOUNT)
                    .then().statusCode(200);
        }
        String experiment = fis().body("""
                {"clientToken":"%s","experimentTemplateId":"%s","tags":{"purpose":"test"}}"""
                .formatted(UUID.randomUUID(), template))
                .post("/experiments").then().statusCode(200).extract().path("experiment.id");
        cleanup.register(() -> fis().delete("/experiments/" + experiment).then().statusCode(200));
        return fis().get("/experiments/" + experiment).then().statusCode(200).extract().jsonPath();
    }

    private static RequestSpecification fis() {
        return given().contentType("application/json").header("Authorization", auth(ACCOUNT, REGION, "fis"));
    }

    private static void assertRuns(JsonPath experiment) {
        assertEquals("running", experiment.getString("experiment.state.status"), experiment::prettify);
        assertEquals("running", experiment.getString("experiment.actions.fault.state.status"));
    }

    private static void assertRefused(JsonPath experiment, String reason) {
        assertEquals("failed", experiment.getString("experiment.state.status"), experiment::prettify);
        assertThat(experiment.getString("experiment.state.reason"), containsString(reason));
        assertEquals("AuthorizationFailure", experiment.getString("experiment.state.error.code"));
        assertEquals(ACCOUNT, experiment.getString("experiment.state.error.accountId"));
        assertEquals("fault", experiment.getString("experiment.state.error.location"));
        assertEquals("failed", experiment.getString("experiment.actions.fault.state.status"));
    }

    private static void putRecord(KinesisClient kinesis, String stream) {
        kinesis.putRecord(request -> request.streamName(stream).partitionKey("k")
                .data(SdkBytes.fromUtf8String("v")));
    }
}
