package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.createBucket;
import static io.floci.aws.testing.EnforcementFixtures.createKmsKeyNamed;
import static io.floci.aws.testing.EnforcementFixtures.createUser;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.putUserPolicy;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * The tag compliance report of an organization is delivered with its caller's credentials: "the identity that you use
 * to call the StartReportCreation API must have access to an Amazon Simple Storage Service (Amazon S3) bucket"
 * (Tagging AWS Resources and Tag Editor user guide, "Evaluating organization-wide compliance").
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class TagComplianceReportIamIntegrationTest {

    private static final String ACCOUNT = "555500001921";
    private static final String CALLED_VIA = "\"aws:CalledViaLast\":\"tagpolicies.tag.amazonaws.com\"";
    private static final String OPERATIONS = """
            {"Effect":"Allow","Action":["tag:StartReportCreation","tag:DescribeReportCreation"],"Resource":"*"}""";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String bucket;
    private String organization;
    private String user;
    private String key;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void setUp() {
        organization = organizations("CreateOrganization", "{\"FeatureSet\":\"ALL\"}").extract()
                .path("Organization.Id");
        cleanup.register(() -> organizations("DeleteOrganization", "{}"));
        String root = organizations("ListRoots", "{}").extract().path("Roots[0].Id");
        organizations("EnablePolicyType", "{\"RootId\":\"" + root + "\",\"PolicyType\":\"TAG_POLICY\"}");
        organizations("EnableAWSServiceAccess", "{\"ServicePrincipal\":\"tagpolicies.tag.amazonaws.com\"}");
        String policy = organizations("CreatePolicy", """
                {"Name":"cost","Description":"","Type":"TAG_POLICY","Content":
                 "{\\"tags\\":{\\"cost\\":{\\"tag_key\\":{\\"@@assign\\":\\"Cost\\"}}}}"}""").extract()
                .path("Policy.PolicySummary.Id");
        cleanup.register(() -> organizations("DeletePolicy", "{\"PolicyId\":\"" + policy + "\"}"));
        String attachment = "{\"PolicyId\":\"" + policy + "\",\"TargetId\":\"" + root + "\"}";
        organizations("AttachPolicy", attachment);
        cleanup.register(() -> organizations("DetachPolicy", attachment));

        bucket = uniqueName("tag-report-");
        createBucket(cleanup, endpoint.getPort(), auth(ACCOUNT, "s3"), bucket);
        user = uniqueName("tag-reporter-");
        key = createUser(cleanup, endpoint.getPort(), auth(ACCOUNT, "iam"), user).accessKeyId();
    }

    @Test
    void theGuidesPolicyDeliversTheReportAndNoneOfItsStatementsCanBeLeftOut() {
        allow(OPERATIONS);
        refused("s3:GetBucketAcl");
        allow(OPERATIONS + "," + readAcl());
        refused("s3:PutObject");
        allow(OPERATIONS + "," + copy());
        refused("s3:GetBucketAcl");
        report().body("Status", equalTo("NO REPORT"));

        allow(OPERATIONS + "," + readAcl() + "," + copy());
        start().statusCode(200);
        String location = report().body("Status", equalTo("SUCCEEDED")).extract().path("S3Location");
        given().header("Authorization", auth(ACCOUNT, "s3")).get("/" + location.substring("s3://".length())).then()
                .statusCode(200).body(containsString("AccountId,Region,ResourceType"));
    }

    @Test
    void theBucketsPolicyRefusesTheCaller() {
        allow(OPERATIONS + "," + statement("Allow", "s3:*", "*"));
        given().header("Authorization", auth(ACCOUNT, "s3")).body(policyOf("""
                {"Effect":"Deny","Principal":"*","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/AwsTagPolicies/*"}
                """.formatted(bucket))).put("/" + bucket + "?policy").then().statusCode(200);
        refused("s3:PutObject");
    }

    @Test
    void theCallerNeedsTheKeyOfAnEncryptedBucket() {
        String kmsKey = createKmsKeyNamed(endpoint.getPort(), auth(ACCOUNT, "kms"), uniqueName("alias/tag-report-"));
        given().header("Authorization", auth(ACCOUNT, "s3")).contentType("application/xml").body("""
                <ServerSideEncryptionConfiguration><Rule><ApplyServerSideEncryptionByDefault>
                <SSEAlgorithm>aws:kms</SSEAlgorithm><KMSMasterKeyID>%s</KMSMasterKeyID>
                </ApplyServerSideEncryptionByDefault></Rule></ServerSideEncryptionConfiguration>""".formatted(kmsKey))
                .put("/" + bucket + "?encryption").then().statusCode(200);

        allow(OPERATIONS + "," + readAcl() + "," + copy());
        start().statusCode(200);
        report().body("Status", equalTo("FAILED")).body("ErrorMessage", containsString("kms:GenerateDataKey"));

        allow(OPERATIONS + "," + readAcl() + "," + copy() + "," + """
                {"Effect":"Allow","Action":"kms:GenerateDataKey","Resource":"%s","Condition":
                {"StringEquals":{"aws:CalledViaFirst":"tagpolicies.tag.amazonaws.com"}}}""".formatted(kmsKey));
        start().statusCode(200);
        report().body("Status", equalTo("SUCCEEDED"));
    }

    /** The guide's statement {@code GetBucketAclForReportDelivery}. */
    private String readAcl() {
        return """
                {"Effect":"Allow","Action":"s3:GetBucketAcl","Resource":"arn:aws:s3:::%s",
                "Condition":{"StringEquals":{%s}}}""".formatted(bucket, CALLED_VIA);
    }

    /** The guide's statement {@code PutObjectForReportDelivery}. */
    private String copy() {
        return """
                {"Effect":"Allow","Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/AwsTagPolicies/%s/*",
                "Condition":{"StringEquals":{%s},
                "StringLike":{"s3:x-amz-copy-source":"*/tag-policy-compliance-reports/*"}}}"""
                .formatted(bucket, organization, CALLED_VIA);
    }

    private void allow(String statements) {
        putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), user, "report", policyOf(statements));
    }

    private void refused(String action) {
        start().statusCode(400).body("__type", equalTo("InvalidParameterException"))
                .body("Message", containsString(action));
    }

    private ValidatableResponse start() {
        return tagging("StartReportCreation", "{\"S3Bucket\":\"" + bucket + "\"}");
    }

    private ValidatableResponse report() {
        return tagging("DescribeReportCreation", "{}").statusCode(200);
    }

    private ValidatableResponse tagging(String action, String body) {
        return given().header("Authorization", auth(key, "tagging"))
                .header("X-Amz-Target", "ResourceGroupsTaggingAPI_20170126." + action)
                .contentType("application/x-amz-json-1.1").body(body).post("/").then();
    }

    private static ValidatableResponse organizations(String action, String body) {
        return OrganizationsRequests.request(ACCOUNT, action, body).post("/").then().statusCode(200);
    }
}
