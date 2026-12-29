package io.floci.aws.services.lambdaweb;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.restassured.RestAssured.given;

/** What an account needs to create Web Function revisions under a customer managed key, for tests that do. */
public final class LambdaWebRevisionKeyFixture {

    /** The object {@link #createCode} puts into its bucket. */
    public static final String CODE = "app.zip";

    private LambdaWebRevisionKeyFixture() {
    }

    /** Creates, in {@code account}, the versioned {@code bucket} with the code, which it lets Lambda read. */
    public static void createCode(PartitionCleanup cleanup, int port, String account, String bucket) {
        String s3 = auth(account, "s3");
        EnforcementFixtures.createBucketWithPolicy(cleanup, port, s3, bucket, policyOf("""
                {"Effect":"Allow","Principal":{"Service":"lambda.amazonaws.com"},"Action":"s3:GetObjectVersion",
                 "Resource":"arn:aws:s3:::%s/*"}""".formatted(bucket)));
        EnforcementFixtures.enableVersioning(port, s3, bucket);
        given().port(port).header("Authorization", s3).contentType("application/zip")
                .body(LambdaCodeFixtures.nodeJsZip("")).put("/" + bucket + "/" + CODE).then().statusCode(200);
    }

    /** A new key of the account, which its policy lets IAM decide on, and Lambda use as the statements say. */
    public static String createKey(String account, String... lambda) {
        String administers = """
                {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"kms:*","Resource":"*"}"""
                .formatted(account);
        try (KmsClient kms = kms(account, Region.US_EAST_1)) {
            return kms.createKey(create -> create.policy(policyOf(lambda.length == 0 ? administers
                    : administers + "," + String.join(",", lambda)))).keyMetadata().arn();
        }
    }

    /** A key policy's statement letting Lambda decrypt where {@code conditionKey} is like {@code value}. */
    public static String lambdaDecrypts(String conditionKey, String value) {
        return """
                {"Effect":"Allow","Principal":{"Service":"lambda.amazonaws.com"},"Action":"kms:Decrypt","Resource":"*",
                 "Condition":{"StringLike":{"%s":"%s"}}}""".formatted(conditionKey, value);
    }

    public static KmsClient kms(String account, Region region) {
        return AwsTestClients.create(KmsClient.builder(), account, region);
    }
}
