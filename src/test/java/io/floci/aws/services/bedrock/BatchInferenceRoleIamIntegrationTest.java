package io.floci.aws.services.bedrock;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AutoClose;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.bedrock.BedrockClient;
import software.amazon.awssdk.services.bedrock.model.CreateModelInvocationJobRequest;
import software.amazon.awssdk.services.bedrock.model.GetModelInvocationJobResponse;
import software.amazon.awssdk.services.bedrock.model.ModelInvocationJobStatus;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.s3.S3Client;

import java.time.Duration;
import java.util.List;
import java.util.function.Consumer;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.trustPolicy;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Under IAM enforcement a batch inference job lists and reads its input, invokes an inference profile and writes its
 * output as its service role, which has to trust Bedrock, and fails with the refusal of the first it is not allowed.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class BatchInferenceRoleIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "111122223333";
    private static final String MODEL = "amazon.nova-micro-v1:0";
    private static final String PROFILE = "us." + MODEL;
    private static final String PROFILE_ARN = "arn:aws:bedrock:us-east-1:" + ACCOUNT + ":inference-profile/" + PROFILE;
    private static final String BEDROCK = "bedrock.amazonaws.com";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = EnforcementFixtures.uniqueName("batch-role");
    private final String bucketArn = "arn:aws:s3:::" + name;
    private final String list = statement("Allow", "s3:ListBucket", bucketArn);
    private final String read = statement("Allow", "s3:GetObject", bucketArn + "/in/*");
    private final String write = statement("Allow", "s3:PutObject", bucketArn + "/out/*");
    @AutoClose
    private BedrockClient bedrock;
    @AutoClose
    private IamClient iam;
    @AutoClose
    private S3Client s3;

    @BeforeEach
    void setUp() {
        bedrock = AwsTestClients.create(BedrockClient.builder(), ACCOUNT, Region.US_EAST_1);
        iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.US_EAST_1);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1);
        EnforcementFixtures.createBucket(cleanup, RestAssured.port, auth(ACCOUNT, "s3"), name);
        put(s3, name);
    }

    @Test
    void aJobNeedsEachOfItsRolesS3Permissions() {
        String role = role(serviceTrust(BEDROCK), statement("Allow", "s3:GetObject", "arn:aws:s3:::none/*"));
        assertFailed("s3:ListBucket", run(role, r -> { }));

        allow(list);
        assertFailed("s3:GetObject", run(role, r -> { }));

        allow(list, read);
        assertFailed("s3:PutObject", run(role, r -> { }));
        assertEquals(List.of(), s3.listObjectsV2(r -> r.bucket(name).prefix("out/")).contents());

        allow(list, read, write);
        assertCompleted(run(role, r -> { }));
        assertEquals(2, s3.listObjectsV2(r -> r.bucket(name).prefix("out/")).contents().size());
    }

    @Test
    void aRoleThatIsMissingOrDoesNotTrustBedrockFailsTheJob() {
        String missing = "arn:aws:iam::" + ACCOUNT + ":role/" + name + "-missing";
        assertEquals(ModelInvocationJobStatus.FAILED, run(missing, r -> { }).status());

        String role = role(trustPolicy("{\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":root\"}"),
                list + "," + read + "," + write);
        assertEquals(ModelInvocationJobStatus.FAILED, run(role, r -> { }).status());

        iam.updateAssumeRolePolicy(r -> r.roleName(name).policyDocument(serviceTrust(BEDROCK)));
        assertCompleted(run(role, r -> { }));
    }

    @Test
    void anInferenceProfileTakesTheRolesGrantOnItAndOnItsModels() {
        String role = role(serviceTrust(BEDROCK), list + "," + read + "," + write);
        assertFailed("bedrock:InvokeModel", run(role, r -> r.modelId(PROFILE)));

        String profile = statement("Allow", "bedrock:InvokeModel", PROFILE_ARN);
        allow(list, read, write, profile);
        assertFailed("foundation-model/" + MODEL, run(role, r -> r.modelId(PROFILE)));

        allow(list, read, write, profile,
                statement("Allow", "bedrock:InvokeModel", "arn:aws:bedrock:*::foundation-model/" + MODEL));
        assertCompleted(run(role, r -> r.modelId(PROFILE)));
        assertCompleted(run(role, r -> r.modelId(PROFILE_ARN)));
    }

    @Test
    void anInferenceProfilesModelsAreCheckedWithItsArnEachInItsOwnRegion() {
        String everything = list + "," + read + "," + write;
        String throughProfile = """
                {"Effect":"Allow","Action":"bedrock:InvokeModel","Resource":"arn:aws:bedrock:*::foundation-model/*",
                 "Condition":{"StringEquals":{"bedrock:InferenceProfileArn":"%s"}}}""".formatted(PROFILE_ARN);
        String role = role(serviceTrust(BEDROCK), everything + ","
                + statement("Allow", "bedrock:InvokeModel", PROFILE_ARN) + "," + throughProfile);
        assertCompleted(run(role, r -> r.modelId(PROFILE)));

        allow(everything, statement("Allow", "bedrock:InvokeModel", "*"), """
                {"Effect":"Deny","Action":"bedrock:InvokeModel","Resource":"*",
                 "Condition":{"StringEquals":{"aws:RequestedRegion":"us-west-2"}}}""");
        assertFailed("us-west-2::foundation-model/" + MODEL, run(role, r -> r.modelId(PROFILE)));
    }

    @Test
    void anApplicationInferenceProfileTakesTheRolesGrantOnItsModelToo() {
        String model = "arn:aws:bedrock:us-east-1::foundation-model/" + MODEL;
        String profile = bedrock.createInferenceProfile(r -> r.inferenceProfileName(name)
                .modelSource(source -> source.copyFrom(model))).inferenceProfileArn();
        cleanup.register(() -> bedrock.deleteInferenceProfile(r -> r.inferenceProfileIdentifier(profile)));
        String everything = list + "," + read + "," + write + "," + statement("Allow", "bedrock:InvokeModel", profile);
        String role = role(serviceTrust(BEDROCK), everything);
        assertFailed(model, run(role, r -> r.modelId(profile)));

        allow(everything, statement("Allow", "bedrock:InvokeModel", model));
        assertCompleted(run(role, r -> r.modelId(profile)));
    }

    @Test
    void aJobOverACustomModelTakesItsCallersGrantOnThatModel() {
        String model = "arn:aws:bedrock:us-east-1:" + ACCOUNT + ":custom-model/" + MODEL + "/abcdefghijkl";
        String role = role(serviceTrust(BEDROCK), list + "," + read + "," + write);
        String create = "bedrock:CreateModelInvocationJob";
        String others = statement("Allow", create, "arn:aws:bedrock:us-east-1:" + ACCOUNT + ":model-invocation-job/*")
                + "," + statement("Allow", create, "arn:aws:bedrock:*::foundation-model/*")
                + "," + statement("Allow", "iam:PassRole", role);
        EnforcementFixtures.UserCredentials user = EnforcementFixtures.createUser(cleanup, RestAssured.port,
                auth(ACCOUNT, "iam"), name);
        iam.putUserPolicy(r -> r.userName(name).policyName("p").policyDocument(policyOf(others)));
        try (BedrockClient caller = AwsTestClients.create(BedrockClient.builder(), user.accessKeyId(),
                user.secretAccessKey(), Region.US_EAST_1)) {
            AwsServiceException refused = AwsSdkErrors.assertAwsError("AccessDeniedException", 403,
                    () -> create(caller, role, r -> r.modelId(model)));
            assertTrue(refused.getMessage().contains("on resource: " + model), refused.getMessage());
            ended(create(caller, role, r -> { }));

            iam.putUserPolicy(r -> r.userName(name).policyName("p")
                    .policyDocument(policyOf(others + "," + statement("Allow", create, model))));
            ended(create(caller, role, r -> r.modelId(model)));
        }
    }

    // Catches: only a profile Floci holds is asked for, while the runtime answers for the ARN of any other.
    @Test
    void anInferenceProfilesArnOfAnotherRegionOrAccountTakesTheRolesGrantToo() {
        String role = role(serviceTrust(BEDROCK), list + "," + read + "," + write);
        for (String arn : List.of("arn:aws:bedrock:us-west-2:" + ACCOUNT + ":inference-profile/" + PROFILE,
                "arn:aws:bedrock:us-west-2:" + ACCOUNT + ":application-inference-profile/abcdefghijkl",
                "arn:aws:bedrock:us-east-1:" + OTHER_ACCOUNT + ":application-inference-profile/abcdefghijkl")) {
            assertFailed("bedrock:InvokeModel", run(role, r -> r.modelId(arn)));
        }
    }

    // Catches: a cross-Region profile the catalog leaves out is taken for a model, for which nothing is asked.
    @Test
    void aCrossRegionProfileTheCatalogLeavesOutTakesTheRolesGrantToo() {
        String everything = list + "," + read + "," + write;
        String role = role(serviceTrust(BEDROCK), everything);
        for (String profile : List.of("us.anthropic.claude-3-haiku-20240307-v1:0", "us-gov.amazon.nova-micro-v1:0")) {
            allow(everything);
            assertFailed("inference-profile/" + profile, run(role, r -> r.modelId(profile)));

            allow(everything, invokeProfile(profile));
            assertCompleted(run(role, r -> r.modelId(profile)));
        }
    }

    @Test
    void aGlobalProfileTheCatalogLeavesOutTakesTheRolesGrantOnItsModelToo() {
        String everything = list + "," + read + "," + write;
        String model = "amazon.nova-2-lite-v1:0";
        String profile = "global." + model;
        String role = role(serviceTrust(BEDROCK), everything);
        assertFailed("inference-profile/" + profile, run(role, r -> r.modelId(profile)));

        allow(everything, invokeProfile(profile));
        assertFailed("foundation-model/" + model, run(role, r -> r.modelId(profile)));

        allow(everything, invokeProfile(profile),
                statement("Allow", "bedrock:InvokeModel", "arn:aws:bedrock:us-east-1::foundation-model/" + model));
        assertFailed("arn:aws:bedrock:::foundation-model/" + model, run(role, r -> r.modelId(profile)));

        allow(everything, invokeProfile(profile),
                statement("Allow", "bedrock:InvokeModel", "arn:aws:bedrock:*::foundation-model/" + model));
        assertCompleted(run(role, r -> r.modelId(profile)));
    }

    @Test
    void aModelTheCatalogLeavesOutTakesNoGrant() {
        String role = role(serviceTrust(BEDROCK), list + "," + read + "," + write);
        for (String model : List.of("anthropic.claude-3-haiku-20240307-v1:0", "openai.gpt-6.1-terra",
                "ai21.jamba-1-5-mini-v1:0")) {
            assertCompleted(run(role, r -> r.modelId(model)));
        }
    }

    @Test
    void anotherAccountsBucketTakesItsPolicyToo() {
        String other = name + "-other";
        String role = role(serviceTrust(BEDROCK), list + "," + read + "," + write + ","
                + statement("Allow", "s3:*", "arn:aws:s3:::" + other) + ","
                + statement("Allow", "s3:*", "arn:aws:s3:::" + other + "/*"));
        EnforcementFixtures.createBucket(cleanup, RestAssured.port, auth(OTHER_ACCOUNT, "s3"), other);
        try (S3Client owner = AwsTestClients.create(S3Client.builder().forcePathStyle(true), OTHER_ACCOUNT,
                Region.US_EAST_1)) {
            put(owner, other);
            Consumer<CreateModelInvocationJobRequest.Builder> fromOther = r -> r.inputDataConfig(
                    i -> i.s3InputDataConfig(s -> s.s3Uri("s3://" + other + "/in/").s3BucketOwner(OTHER_ACCOUNT)));
            assertFailed("s3:ListBucket", run(role, fromOther));

            owner.putBucketPolicy(r -> r.bucket(other).policy(policyOf("""
                    {"Effect":"Allow","Principal":{"AWS":"%s"},"Action":["s3:ListBucket","s3:GetObject"],
                     "Resource":["arn:aws:s3:::%s","arn:aws:s3:::%s/in/*"]}""".formatted(role, other, other))));
            assertCompleted(run(role, fromOther));
        }
    }

    private static String invokeProfile(String id) {
        return statement("Allow", "bedrock:InvokeModel",
                "arn:aws:bedrock:us-east-1:" + ACCOUNT + ":inference-profile/" + id);
    }

    private String role(String trust, String statements) {
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/", name, trust,
                policyOf(statements));
    }

    private void allow(String... statements) {
        iam.putRolePolicy(r -> r.roleName(name).policyName("p").policyDocument(policyOf(String.join(",", statements))));
    }

    /** The job of {@code role} once it has ended: over this test's bucket and its model, unless changed. */
    private GetModelInvocationJobResponse run(String role, Consumer<CreateModelInvocationJobRequest.Builder> change) {
        return ended(create(bedrock, role, change));
    }

    /** The job once it has ended: until then it can still write to the bucket, which the clean-up empties. */
    private GetModelInvocationJobResponse ended(String arn) {
        return await("Batch inference job " + arn)
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(20))
                .atMost(Duration.ofSeconds(30))
                .until(() -> bedrock.getModelInvocationJob(r -> r.jobIdentifier(arn)), job -> job.endTime() != null);
    }

    private String create(BedrockClient client, String role, Consumer<CreateModelInvocationJobRequest.Builder> change) {
        return client.createModelInvocationJob(r -> {
            r.jobName("batch-role").roleArn(role).modelId(MODEL)
                    .inputDataConfig(i -> i.s3InputDataConfig(s -> s.s3Uri("s3://" + name + "/in/")))
                    .outputDataConfig(o -> o.s3OutputDataConfig(s -> s.s3Uri("s3://" + name + "/out/")));
            change.accept(r);
        }).jobArn();
    }

    private static void put(S3Client client, String bucket) {
        client.putObject(r -> r.bucket(bucket).key("in/x.jsonl"), RequestBody.fromString("{\"modelInput\":{}}"));
    }

    private static void assertFailed(String refused, GetModelInvocationJobResponse job) {
        assertEquals(ModelInvocationJobStatus.FAILED, job.status());
        assertTrue(job.message().contains(refused), job.message());
    }

    private static void assertCompleted(GetModelInvocationJobResponse job) {
        assertEquals(ModelInvocationJobStatus.COMPLETED, job.status(), job.message());
    }
}
