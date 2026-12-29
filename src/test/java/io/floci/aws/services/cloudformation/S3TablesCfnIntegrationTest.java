package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;

import static io.floci.aws.testing.S3TablesRequests.s3tables;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Provisions an {@code AWS::S3Tables::TableBucket} and its {@code AWS::S3Tables::Namespace}
 * resources through CloudFormation stacks, and checks them against what the S3 Tables API serves.
 */
@QuarkusTest
class S3TablesCfnIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260905/us-east-1/cloudformation/aws4_request";

    private static final String TEMPLATE = """
        {
          "Conditions": {"Always": {"Fn::Equals": ["a", "a"]}},
          "Resources": {
            "TableBucket": {
              "Type": "AWS::S3Tables::TableBucket",
              "Properties": {
                "TableBucketName": "%s",
                "EncryptionConfiguration": {"Fn::If": ["Always", %s, {"Ref": "AWS::NoValue"}]},
                "Tags": [{"Key": "stack", "Value": "%s"}]
              }
            },
            "RawNamespace": {
              "Type": "AWS::S3Tables::Namespace",
              "Properties": {
                "TableBucketARN": {"Fn::GetAtt": ["TableBucket", "TableBucketARN"]},
                "Namespace": "raw"
              }
            },
            "AnalyticsNamespace": {
              "Type": "AWS::S3Tables::Namespace",
              "Properties": {
                "TableBucketARN": {"Fn::GetAtt": ["TableBucket", "TableBucketARN"]},
                "Namespace": "analytics"
              }
            }%s
          },
          "Outputs": {
            "BucketRef": {"Value": {"Ref": "TableBucket"}},
            "BucketArn": {"Value": {"Fn::GetAtt": ["TableBucket", "TableBucketARN"]}},
            "RawRef": {"Value": {"Ref": "RawNamespace"}}
          }
        }
        """;

    private static final String AES = "{\"SSEAlgorithm\": \"AES256\"}";

    private static final String FAILING_NAMESPACE = """
        ,
            "Orphan": {
              "Type": "AWS::S3Tables::Namespace",
              "DependsOn": "TableBucket",
              "Properties": {
                "TableBucketARN": "arn:aws:s3tables:us-east-1:000000000000:bucket/no-such-bucket",
                "Namespace": "orphan"
              }
            }""";

    @Test
    void createUpdateAndDeleteATableBucketWithItsNamespaces() {
        String name = "s3tables-cfn-" + System.nanoTime();
        try {
            CfnRequests.deploy("CreateStack", name, TEMPLATE.formatted(name, underAKey(), "v1", ""),
                    CFN_AUTH, "CREATE_COMPLETE");
            XmlPath created = CfnRequests.describe(name, CFN_AUTH);
            String arn = CfnRequests.output(created, "BucketArn");

            assertEquals(arn, CfnRequests.output(created, "BucketRef"));
            assertEquals(arn + "|raw", CfnRequests.output(created, "RawRef"));
            get("/buckets/", arn, "").statusCode(200).body("arn", equalTo(arn)).body("name", equalTo(name));
            get("/buckets/", arn, "/encryption").statusCode(200)
                    .body("encryptionConfiguration.sseAlgorithm", equalTo("aws:kms"));
            namespaces(arn);
            get("/tag/", arn, "").statusCode(200).body("tags.stack", equalTo("v1"));

            CfnRequests.deploy("UpdateStack", name, TEMPLATE.formatted(name, AES, "v2", ""),
                    CFN_AUTH, "UPDATE_COMPLETE");

            get("/buckets/", arn, "/encryption").statusCode(200)
                    .body("encryptionConfiguration.sseAlgorithm", equalTo("AES256"));
            get("/tag/", arn, "").statusCode(200).body("tags.stack", equalTo("v2"));
            namespaces(arn);

            deleteStack(name);

            get("/buckets/", arn, "").statusCode(404);
            get("/namespaces/", arn, "").statusCode(404);
        } finally {
            deleteStack(name);
        }
    }

    @Test
    void aFailedUpdateRestoresTheBucketSettings() {
        String name = "s3tables-cfn-rb-" + System.nanoTime();
        try {
            CfnRequests.deploy("CreateStack", name, TEMPLATE.formatted(name, AES, "v1", ""),
                    CFN_AUTH, "CREATE_COMPLETE");
            String arn = CfnRequests.output(CfnRequests.describe(name, CFN_AUTH), "BucketArn");

            CfnRequests.deploy("UpdateStack", name, TEMPLATE.formatted(name, underAKey(), "v2", FAILING_NAMESPACE),
                    CFN_AUTH, "UPDATE_ROLLBACK_COMPLETE");

            get("/buckets/", arn, "/encryption").statusCode(200)
                    .body("encryptionConfiguration.sseAlgorithm", equalTo("AES256"));
            get("/tag/", arn, "").statusCode(200).body("tags.stack", equalTo("v1"));
        } finally {
            deleteStack(name);
        }
    }

    @Test
    void anotherNameReplacesTheBucketWithItsNamespacesAndAFailedUpdateKeepsThem() {
        String name = "s3tables-cfn-repl-" + System.nanoTime();
        try {
            CfnRequests.deploy("CreateStack", name, TEMPLATE.formatted(name, AES, "v1", ""),
                    CFN_AUTH, "CREATE_COMPLETE");
            String old = CfnRequests.output(CfnRequests.describe(name, CFN_AUTH), "BucketArn");

            CfnRequests.deploy("UpdateStack", name, TEMPLATE.formatted(name + "-b", AES, "v2", ""),
                    CFN_AUTH, "UPDATE_COMPLETE");
            String arn = CfnRequests.output(CfnRequests.describe(name, CFN_AUTH), "BucketArn");
            assertEquals(old + "-b", arn);
            get("/buckets/", old, "").statusCode(404);
            namespaces(arn);

            CfnRequests.deploy("UpdateStack", name, TEMPLATE.formatted(name + "-c", AES, "v3", FAILING_NAMESPACE),
                    CFN_AUTH, "UPDATE_ROLLBACK_COMPLETE");
            get("/buckets/", old + "-c", "").statusCode(404);
            namespaces(arn);
            get("/tag/", arn, "").statusCode(200).body("tags.stack", equalTo("v2"));
        } finally {
            deleteStack(name);
        }
    }

    @Test
    void anInvalidEncryptionConfigurationCreatesNoBucket() {
        String name = "s3tables-cfn-bad-" + System.nanoTime();
        try {
            CfnRequests.deploy("CreateStack", name,
                    TEMPLATE.formatted(name, "{\"SSEAlgorithm\": \"aws:kms\"}", "v1", ""),
                    CFN_AUTH, "ROLLBACK_COMPLETE");

            s3tables().queryParam("prefix", name).get("/buckets").then().statusCode(200)
                    .body("tableBuckets", empty());
        } finally {
            deleteStack(name);
        }
    }

    private static final String SETTINGS_TEMPLATE = """
        {
          "Resources": {
            "TableBucket": {
              "Type": "AWS::S3Tables::TableBucket",
              "Properties": {
                "TableBucketName": "%s"%s
              }
            }%s
          },
          "Outputs": {"BucketArn": {"Value": {"Fn::GetAtt": ["TableBucket", "TableBucketARN"]}}}
        }
        """;
    private static final String TIERED_AND_METERED = """
        ,
                "StorageClassConfiguration": {"StorageClass": "INTELLIGENT_TIERING"},
                "MetricsConfiguration": {"Status": "Enabled"}""";
    private static final String STANDARD_AND_UNMETERED = """
        ,
                "StorageClassConfiguration": {"StorageClass": "STANDARD"},
                "MetricsConfiguration": {"Status": "Disabled"}""";

    // Catches: a StorageClassConfiguration or MetricsConfiguration that the stack accepts and the bucket never gets.
    @Test
    void aBucketsStorageClassAndMetricsAreAppliedUpdatedRestoredAndDropped() {
        String name = "s3tables-cfn-set-" + System.nanoTime();
        try {
            CfnRequests.deploy("CreateStack", name, SETTINGS_TEMPLATE.formatted(name, TIERED_AND_METERED, ""),
                    CFN_AUTH, "CREATE_COMPLETE");
            String arn = CfnRequests.output(CfnRequests.describe(name, CFN_AUTH), "BucketArn");
            get("/buckets/", arn, "/storage-class").statusCode(200)
                    .body("storageClassConfiguration.storageClass", equalTo("INTELLIGENT_TIERING"));
            get("/buckets/", arn, "/metrics").statusCode(200);

            CfnRequests.deploy("UpdateStack", name,
                    SETTINGS_TEMPLATE.formatted(name, STANDARD_AND_UNMETERED, FAILING_NAMESPACE),
                    CFN_AUTH, "UPDATE_ROLLBACK_COMPLETE");
            get("/buckets/", arn, "/storage-class").statusCode(200)
                    .body("storageClassConfiguration.storageClass", equalTo("INTELLIGENT_TIERING"));
            get("/buckets/", arn, "/metrics").statusCode(200);

            CfnRequests.deploy("UpdateStack", name, SETTINGS_TEMPLATE.formatted(name, STANDARD_AND_UNMETERED, ""),
                    CFN_AUTH, "UPDATE_COMPLETE");
            get("/buckets/", arn, "/storage-class").statusCode(200)
                    .body("storageClassConfiguration.storageClass", equalTo("STANDARD"));
            get("/buckets/", arn, "/metrics").statusCode(404);

            CfnRequests.deploy("UpdateStack", name, SETTINGS_TEMPLATE.formatted(name, TIERED_AND_METERED, ""),
                    CFN_AUTH, "UPDATE_COMPLETE");
            get("/buckets/", arn, "/metrics").statusCode(200);

            CfnRequests.deploy("UpdateStack", name, SETTINGS_TEMPLATE.formatted(name, "", ""),
                    CFN_AUTH, "UPDATE_COMPLETE");
            get("/buckets/", arn, "/metrics").statusCode(404);
            get("/buckets/", arn, "/storage-class").statusCode(200)
                    .body("storageClassConfiguration.storageClass", equalTo("INTELLIGENT_TIERING"));
        } finally {
            deleteStack(name);
        }
    }

    private static final String REMOVAL_AFTER_3_AND_10 = """
        ,
                "UnreferencedFileRemoval": {"Status": "Enabled", "UnreferencedDays": 3, "NoncurrentDays": 10}""";
    private static final String NO_REMOVAL_AFTER_5_AND_20 = """
        ,
                "UnreferencedFileRemoval": {"Status": "Disabled", "UnreferencedDays": 5, "NoncurrentDays": 20}""";

    // Catches: an UnreferencedFileRemoval that the stack accepts and the bucket never gets.
    @Test
    void aBucketsUnreferencedFileRemovalIsAppliedUpdatedAndRestored() {
        String name = "s3tables-cfn-ufr-" + System.nanoTime();
        try {
            CfnRequests.deploy("CreateStack", name, SETTINGS_TEMPLATE.formatted(name, REMOVAL_AFTER_3_AND_10, ""),
                    CFN_AUTH, "CREATE_COMPLETE");
            String arn = CfnRequests.output(CfnRequests.describe(name, CFN_AUTH), "BucketArn");
            unreferencedFileRemoval(arn, "enabled", 3, 10);

            CfnRequests.deploy("UpdateStack", name,
                    SETTINGS_TEMPLATE.formatted(name, NO_REMOVAL_AFTER_5_AND_20, FAILING_NAMESPACE),
                    CFN_AUTH, "UPDATE_ROLLBACK_COMPLETE");
            unreferencedFileRemoval(arn, "enabled", 3, 10);

            CfnRequests.deploy("UpdateStack", name, SETTINGS_TEMPLATE.formatted(name, NO_REMOVAL_AFTER_5_AND_20, ""),
                    CFN_AUTH, "UPDATE_COMPLETE");
            unreferencedFileRemoval(arn, "disabled", 5, 20);

            CfnRequests.deploy("UpdateStack", name, SETTINGS_TEMPLATE.formatted(name, "", ""),
                    CFN_AUTH, "UPDATE_COMPLETE");
            unreferencedFileRemoval(arn, "disabled", 5, 20);
        } finally {
            deleteStack(name);
        }
    }

    // Catches: a bucket made without the property that an update then cannot configure.
    @Test
    void anUpdateConfiguresTheUnreferencedFileRemovalOfABucketMadeWithout() {
        String name = "s3tables-cfn-ufr-new-" + System.nanoTime();
        try {
            CfnRequests.deploy("CreateStack", name, SETTINGS_TEMPLATE.formatted(name, "", ""),
                    CFN_AUTH, "CREATE_COMPLETE");
            String arn = CfnRequests.output(CfnRequests.describe(name, CFN_AUTH), "BucketArn");
            get("/buckets/", arn, "/maintenance").statusCode(200)
                    .body("configuration.icebergUnreferencedFileRemoval", nullValue());

            CfnRequests.deploy("UpdateStack", name, SETTINGS_TEMPLATE.formatted(name, REMOVAL_AFTER_3_AND_10, ""),
                    CFN_AUTH, "UPDATE_COMPLETE");
            unreferencedFileRemoval(arn, "enabled", 3, 10);
        } finally {
            deleteStack(name);
        }
    }

    @Test
    void anInvalidUnreferencedFileRemovalCreatesNoBucket() {
        String name = "s3tables-cfn-ufr-bad-" + System.nanoTime();
        try {
            CfnRequests.deploy("CreateStack", name, SETTINGS_TEMPLATE.formatted(name,
                    ", \"UnreferencedFileRemoval\": {\"Status\": \"Paused\"}", ""), CFN_AUTH, "ROLLBACK_COMPLETE");

            s3tables().queryParam("prefix", name).get("/buckets").then().statusCode(200)
                    .body("tableBuckets", empty());
        } finally {
            deleteStack(name);
        }
    }

    private static void unreferencedFileRemoval(String arn, String status, int unreferencedDays, int noncurrentDays) {
        get("/buckets/", arn, "/maintenance").statusCode(200)
                .body("configuration.icebergUnreferencedFileRemoval.status", equalTo(status))
                .body("configuration.icebergUnreferencedFileRemoval.settings.icebergUnreferencedFileRemoval"
                        + ".unreferencedDays", equalTo(unreferencedDays))
                .body("configuration.icebergUnreferencedFileRemoval.settings.icebergUnreferencedFileRemoval"
                        + ".noncurrentDays", equalTo(noncurrentDays));
    }

    private static void namespaces(String arn) {
        get("/namespaces/", arn, "").statusCode(200)
                .body("namespaces.namespace.flatten()", containsInAnyOrder("raw", "analytics"));
    }

    private static ValidatableResponse get(String prefix, String arn, String suffix) {
        String path = prefix + URLEncoder.encode(arn, StandardCharsets.UTF_8) + suffix;
        return s3tables().urlEncodingEnabled(false).get(path).then();
    }

    private static void deleteStack(String name) {
        CfnRequests.cfn("DeleteStack", name).header("Authorization", CFN_AUTH)
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(name, CFN_AUTH);
    }

    /** The encryption with a new key of the stack's account. */
    private static String underAKey() {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), "000000000000", Region.US_EAST_1)) {
            return "{\"SSEAlgorithm\": \"aws:kms\", \"KMSKeyArn\": \"" + kms.createKey().keyMetadata().arn() + "\"}";
        }
    }
}
