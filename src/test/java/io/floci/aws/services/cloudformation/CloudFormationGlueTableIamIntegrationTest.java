package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** What whoever runs a stack needs for its {@code AWS::Glue::Table}. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationGlueTableIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String GLUE = allow("glue:CreateDatabase", "glue:DeleteDatabase", "glue:CreateTable",
            "glue:UpdateTable", "glue:DeleteTable");

    @Test
    void theTableATemplateNamesItselfIsTheOneCheckedAndCreated() {
        String refused = statement("Deny", "glue:CreateTable",
                "arn:aws:glue:us-east-1:" + account + ":table/named/refused");
        assertCreateRefused(caller(STACKS_ONLY, GLUE, refused), named("refused", "mine"), "glue:CreateTable",
                "table/named/refused");
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, GLUE, refused), named("mine", "refused"), "CREATE_COMPLETE");
        table("mine").statusCode(200);
        table("refused").statusCode(400);
        deleteStack(root);
    }

    @Test
    void theFilesOfAnIcebergTableAreWrittenAsWhoeverTheStackActsAs() {
        String bucket = "iceberg-" + suffix;
        String files = "arn:aws:s3:::" + bucket + "/t/metadata/*";
        try (S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, Region.US_EAST_1,
                baseUri)) {
            s3.createBucket(request -> request.bucket(bucket));
            Map<String, String> writer = caller(STACKS_ONLY, GLUE, allow("iam:PassRole"),
                    statement("Allow", "s3:PutObject", files));
            assertCreateRefused(caller(STACKS_ONLY, GLUE, allow("s3:GetObject")), iceberg(bucket, "one", "a"),
                    "s3:PutObject", bucket + "/t/metadata/");
            deleteStack(root);
            createAs(writer, iceberg(bucket, "one", "a"), serviceRole("glue", GLUE));
            assertEquals("ROLLBACK_COMPLETE", terminal());
            assertThat(stackEvents(), containsString("s3:PutObject"));
            deleteStack(root);
            assertEquals(0, objects(s3, bucket));

            deploy("CreateStack", writer, iceberg(bucket, "one", "a"), "CREATE_COMPLETE");
            assertEquals(1, objects(s3, bucket));
            deploy("UpdateStack", writer, iceberg(bucket, "two", "a"), "UPDATE_COMPLETE");
            deploy("UpdateStack", writer, iceberg(bucket, "two", "b"), "UPDATE_ROLLBACK_COMPLETE");
            assertThat(stackEvents(), containsString("s3:GetObject"));
            assertEquals(1, objects(s3, bucket));
            deploy("UpdateStack", caller(STACKS_ONLY, GLUE, allow("s3:GetObject", "s3:PutObject")),
                    iceberg(bucket, "two", "b"), "UPDATE_COMPLETE");
            assertEquals(2, objects(s3, bucket));
            deleteStack(root);
        }
    }

    private static int objects(S3Client s3, String bucket) {
        return s3.listObjectsV2(request -> request.bucket(bucket)).keyCount();
    }

    private String iceberg(String bucket, String description, String owner) {
        return """
                {"Resources":{"Database":{"Type":"AWS::Glue::Database","Properties":{"CatalogId":"%1$s",
                  "DatabaseInput":{"Name":"named"}}},
                 "Table":{"Type":"AWS::Glue::Table","Properties":{"CatalogId":"%1$s","DatabaseName":{"Ref":"Database"},
                  "Name":"t","TableInput":{"Description":"%3$s"},"OpenTableFormatInput":{"IcebergInput":{
                    "MetadataOperation":"CREATE","IcebergTableInput":{"Location":"s3://%2$s/t",
                      "Properties":{"owner":"%4$s"},"Schema":{"Fields":[
                        {"Id":1,"Name":"id","Type":"int","Required":false}]}}}}}}}}"""
                .formatted(account, bucket, description, owner);
    }

    private ValidatableResponse table(String name) {
        return given().header("Authorization", auth(account, "glue")).header("X-Amz-Target", "AWSGlue.GetTable")
                .contentType("application/x-amz-json-1.1")
                .body("{\"DatabaseName\":\"named\",\"Name\":\"" + name + "\"}").when().post("/").then();
    }

    private String named(String own, String input) {
        return """
                {"Resources":{"Database":{"Type":"AWS::Glue::Database","Properties":{"CatalogId":"%1$s",
                  "DatabaseInput":{"Name":"named"}}},
                 "Table":{"Type":"AWS::Glue::Table","Properties":{"CatalogId":"%1$s","DatabaseName":{"Ref":"Database"},
                  "Name":"%2$s","TableInput":{"Name":"%3$s"}}}}}""".formatted(account, own, input);
    }
}
