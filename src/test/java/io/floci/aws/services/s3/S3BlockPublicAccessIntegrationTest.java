package io.floci.aws.services.s3;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static io.floci.aws.testing.S3PublicAccessBlocks.configuration;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The write-time half of Block Public Access: {@code BlockPublicPolicy} and
 * {@code BlockPublicAcls} reject the call that would introduce public access.
 *
 * <p>AWS applies both whoever the caller is, so these run under the default configuration with
 * no {@code enforce-auth} and no IAM enforcement. The read-time half
 * ({@code RestrictPublicBuckets}, {@code IgnorePublicAcls}) only has meaning once anonymous
 * authorization runs at all, and is covered by
 * {@link S3BlockPublicAccessEnforcementIntegrationTest}.
 */
@QuarkusTest
class S3BlockPublicAccessIntegrationTest {

    private static final String PUBLIC_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Sid":"PublicRead","Effect":"Allow",
            "Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*"}]}
            """;

    private static final String SIGNED_BY_TEST_KEY =
            "AWS4-HMAC-SHA256 Credential=test/20260215/us-east-1/s3/aws4_request, SignedHeaders=host, Signature=abc";

    private static final String ACCOUNT_SCOPED_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Sid":"OneAccount","Effect":"Allow",
            "Principal":{"AWS":"arn:aws:iam::111122223333:root"},"Action":"s3:GetObject",
            "Resource":"arn:aws:s3:::%s/*"}]}
            """;

    @Test
    void blockPublicPolicyRejectsAPublicBucketPolicy() {
        String bucket = createBucket();
        putBucketPublicAccessBlock(bucket, false, false, true, false);

        given().body(PUBLIC_POLICY.formatted(bucket))
                .when().put("/" + bucket + "?policy")
                .then().statusCode(403)
                .body(containsString("AccessDenied"));
    }

    @Test
    void blockPublicPolicyLeavesANonPublicBucketPolicyAlone() {
        String bucket = createBucket();
        putBucketPublicAccessBlock(bucket, false, false, true, false);

        given().body(ACCOUNT_SCOPED_POLICY.formatted(bucket))
                .when().put("/" + bucket + "?policy")
                .then().statusCode(200);
    }

    @Test
    void blockPublicPolicyAcceptsFixedAccountAccessPointWildcard() {
        String bucket = createBucket();
        putBucketPublicAccessBlock(bucket, false, false, true, false);
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*",
                "Condition":{"ArnLike":{"s3:DataAccessPointArn":
                "arn:aws:s3:us-west-2:123456789012:accesspoint/*"}}}]}
                """.formatted(bucket);

        given().body(policy)
                .when().put("/" + bucket + "?policy")
                .then().statusCode(200);
    }

    @Test
    void blockPublicPolicyAcceptsFixedAccountPrincipalArnWildcard() {
        String bucket = createBucket();
        putBucketPublicAccessBlock(bucket, true, true, true, true);
        String fixedAccountWildcardPolicy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"AWS":"*"},"Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*",
                "Condition":{"ArnLike":{"aws:PrincipalArn":
                "arn:aws:iam::123456789012:role/app-*"}}}]}
                """.formatted(bucket);
        String wildcardAccountPolicy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"AWS":"*"},"Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*",
                "Condition":{"ArnLike":{"aws:PrincipalArn":
                "arn:aws:iam::*:role/app-*"}}}]}
                """.formatted(bucket);

        given().body(fixedAccountWildcardPolicy)
                .when().put("/" + bucket + "?policy")
                .then().statusCode(200);
        given().when().get("/" + bucket + "?policyStatus")
                .then().statusCode(200)
                .body(containsString("<IsPublic>false</IsPublic>"));
        given().body(wildcardAccountPolicy)
                .when().put("/" + bucket + "?policy")
                .then().statusCode(403)
                .body(containsString("AccessDenied"));
    }

    @Test
    void blockPublicPolicyAcceptsForAnyValueWithFixedPrincipalOrgId() {
        String bucket = createBucket();
        putBucketPublicAccessBlock(bucket, false, false, true, false);
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*",
                "Condition":{"ForAnyValue:StringLike":{"aws:PrincipalOrgID":["o-a1b2c3d4e5"]}}}]}
                """.formatted(bucket);

        given().body(policy)
                .when().put("/" + bucket + "?policy")
                .then().statusCode(200);
    }

    @Test
    void blockPublicPolicyRetainsFixedPrincipalOrgPathsCompatibility() {
        String bucket = createBucket();
        putBucketPublicAccessBlock(bucket, false, false, true, false);
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":"*","Action":"s3:GetObject","Resource":"arn:aws:s3:::%s/*",
                "Condition":{"ForAnyValue:StringLike":{"aws:PrincipalOrgPaths":
                ["o-a1b2c3d4e5/r-ab12/ou-ab12-11111111/"]}}}]}
                """.formatted(bucket);

        given().body(policy)
                .when().put("/" + bucket + "?policy")
                .then().statusCode(200);

        given().body(policy.replace("o-a1b2c3d4e5/r-ab12/ou-ab12-11111111/", "o-a1b2c3d4e5/*"))
                .when().put("/" + bucket + "?policy")
                .then().statusCode(403)
                .body(containsString("AccessDenied"));

        given().when().get("/" + bucket + "?policy")
                .then().statusCode(200)
                .body(containsString("o-a1b2c3d4e5/r-ab12/ou-ab12-11111111/"));
    }

    @Test
    void aPublicBucketPolicyIsRefusedWithoutBlockPublicPolicyConfigured() {
        String bucket = createBucket();

        given().body(PUBLIC_POLICY.formatted(bucket))
                .when().put("/" + bucket + "?policy")
                .then().statusCode(403)
                .body(containsString("AccessDenied"));
    }

    @Test
    void aPublicBucketPolicyIsAcceptedOnceBlockPublicPolicyIsDeleted() {
        String bucket = createBucket();
        deleteBucketPublicAccessBlock(bucket);

        given().body(PUBLIC_POLICY.formatted(bucket))
                .when().put("/" + bucket + "?policy")
                .then().statusCode(200);
    }

    @Test
    void blockPublicPolicyDoesNotRemoveAPolicyStoredBeforeItWasSet() {
        String bucket = createBucket();
        deleteBucketPublicAccessBlock(bucket);
        given().body(PUBLIC_POLICY.formatted(bucket))
                .when().put("/" + bucket + "?policy")
                .then().statusCode(200);

        putBucketPublicAccessBlock(bucket, false, false, true, false);

        given().when().get("/" + bucket + "?policy")
                .then().statusCode(200)
                .body(containsString("PublicRead"));
    }

    @Test
    void theAccountLevelSettingBlocksAPublicPolicyOnItsOwn() {
        String bucket = createBucket();
        putAccountPublicAccessBlock(false, false, true, false);
        try {
            given().body(PUBLIC_POLICY.formatted(bucket))
                    .when().put("/" + bucket + "?policy")
                    .then().statusCode(403)
                    .body(containsString("AccessDenied"));
        } finally {
            deleteAccountPublicAccessBlock();
        }
    }

    @Test
    void blockPublicPolicyNamesTheCallerAndTheSettingInItsRefusal() {
        String bucket = createBucket();
        putBucketPublicAccessBlock(bucket, false, false, true, false);

        given().header("Authorization", SIGNED_BY_TEST_KEY)
                .body(PUBLIC_POLICY.formatted(bucket))
                .when().put("/" + bucket + "?policy")
                .then().statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"))
                .body("Error.Message", equalTo(blockPublicPolicyRefusal(bucket)))
                .body("Error.Resource", equalTo("/" + bucket));
    }

    @Test
    void theAccountLevelSettingNamesTheCallerAndTheSettingInItsRefusal() {
        String bucket = createBucket();
        putBucketPublicAccessBlock(bucket, false, false, false, false);
        putAccountPublicAccessBlock(false, false, true, false);
        try {
            given().header("Authorization", SIGNED_BY_TEST_KEY)
                    .body(PUBLIC_POLICY.formatted(bucket))
                    .when().put("/" + bucket + "?policy")
                    .then().statusCode(403)
                    .body("Error.Code", equalTo("AccessDenied"))
                    .body("Error.Message", equalTo(blockPublicPolicyRefusal(bucket)));
        } finally {
            deleteAccountPublicAccessBlock();
        }
    }

    @Test
    void blockPublicAclsRejectsAPublicBucketAcl() {
        String bucket = createBucket();
        putBucketPublicAccessBlock(bucket, true, false, false, false);

        given().header("x-amz-acl", "public-read")
                .when().put("/" + bucket + "?acl")
                .then().statusCode(403)
                .body(containsString("AccessDenied"));
    }

    /**
     * A public ACL refused under {@code BlockPublicAcls} names the caller, the action, the bucket or object and the
     * setting, as AWS answers PutBucketAcl, PutObjectAcl and PutObject; a multipart initiation is answered with the
     * setting's clause alone (aws-emulator-evaluation-suite, public-access-block-blocks-public-acl,
     * acl-disabled-bucket-rejects-put-object-acl, block-public-acls-rejects-an-all-users-grant-header-on-put-object,
     * block-public-acls-rejects-a-public-read-create-multipart-upload).
     */
    @Test
    void blockPublicAclsNamesTheCallerAndTheSettingInItsRefusals() {
        String bucket = createBucket();
        given().body("hello").when().put("/" + bucket + "/object.txt").then().statusCode(200);
        putBucketPublicAccessBlock(bucket, true, false, false, false);

        given().header("Authorization", SIGNED_BY_TEST_KEY).header("x-amz-acl", "public-read")
                .when().put("/" + bucket + "?acl")
                .then().statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"))
                .body("Error.Message", equalTo(blockPublicAclsRefusal("s3:PutBucketAcl", bucket)))
                .body("Error.Resource", equalTo("/" + bucket));
        given().header("Authorization", SIGNED_BY_TEST_KEY).header("x-amz-acl", "public-read")
                .when().put("/" + bucket + "/object.txt?acl")
                .then().statusCode(403)
                .body("Error.Message", equalTo(blockPublicAclsRefusal("s3:PutObjectAcl", bucket + "/object.txt")))
                .body("Error.Resource", equalTo("/" + bucket + "/object.txt"));
        given().header("Authorization", SIGNED_BY_TEST_KEY)
                .header("x-amz-grant-read", "uri=\"http://acs.amazonaws.com/groups/global/AllUsers\"").body("hello")
                .when().put("/" + bucket + "/public.txt")
                .then().statusCode(403)
                .body("Error.Message", equalTo(blockPublicAclsRefusal("s3:PutObject", bucket + "/public.txt")));
        // The S3 user guide's own example of this refusal is a CopyObject, naming s3:CopyObject.
        given().header("Authorization", SIGNED_BY_TEST_KEY).header("x-amz-acl", "public-read")
                .header("x-amz-copy-source", "/" + bucket + "/object.txt")
                .when().put("/" + bucket + "/copy.txt")
                .then().statusCode(403)
                .body("Error.Message", equalTo(blockPublicAclsRefusal("s3:CopyObject", bucket + "/copy.txt")));
        given().header("Authorization", SIGNED_BY_TEST_KEY).header("x-amz-acl", "public-read")
                .when().post("/" + bucket + "/upload.bin?uploads")
                .then().statusCode(403)
                .body("Error.Code", equalTo("AccessDenied"))
                .body("Error.Message",
                        equalTo("public ACLs are prevented by the BlockPublicAcls setting in S3 Block Public Access."));
        given().header("x-amz-acl", "public-read")
                .when().put("/" + bucket + "?acl")
                .then().statusCode(403)
                .body("Error.Message", equalTo("Access Denied"));
    }

    @Test
    void blockPublicAclsLeavesAPrivateBucketAclAlone() {
        String bucket = createBucket();
        putBucketPublicAccessBlock(bucket, true, false, false, false);

        given().header("x-amz-acl", "private")
                .when().put("/" + bucket + "?acl")
                .then().statusCode(200);
    }

    @Test
    void blockPublicAclsRejectsAPublicObjectAcl() {
        String bucket = createBucket();
        given().body("hello").when().put("/" + bucket + "/object.txt").then().statusCode(200);
        putBucketPublicAccessBlock(bucket, true, false, false, false);

        given().header("x-amz-acl", "public-read")
                .when().put("/" + bucket + "/object.txt?acl")
                .then().statusCode(403)
                .body(containsString("AccessDenied"));
    }

    @Test
    void blockPublicAclsRejectsAPutObjectCarryingAPublicAcl() {
        String bucket = createBucket();
        putBucketPublicAccessBlock(bucket, true, false, false, false);

        given().header("x-amz-acl", "public-read").body("hello")
                .when().put("/" + bucket + "/public.txt")
                .then().statusCode(403)
                .body(containsString("AccessDenied"));
    }

    @Test
    void blockPublicAclsLeavesAPutObjectWithoutAPublicAclAlone() {
        String bucket = createBucket();
        putBucketPublicAccessBlock(bucket, true, false, false, false);

        given().body("hello")
                .when().put("/" + bucket + "/private.txt")
                .then().statusCode(200);
    }

    @Test
    void anAuthenticatedUsersAclCountsAsPublic() {
        String bucket = createBucket();
        putBucketPublicAccessBlock(bucket, true, false, false, false);

        given().header("x-amz-acl", "authenticated-read")
                .when().put("/" + bucket + "?acl")
                .then().statusCode(403)
                .body(containsString("AccessDenied"));
    }

    /**
     * S3 was recorded refusing the misspelled setting (aws-emulator-evaluation-suite,
     * {@code wire/s3/pab-remediation-put-document-mistakes.json}).
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "<PublicAccessBlockConfiguration><BlockPublicAcl>true</BlockPublicAcl></PublicAccessBlockConfiguration>",
            "<PublicAccessBlockConfiguration><BlockPublicAcls>true</BlockPublicAcls>",
            "<PublicAccessBlockConfiguration><BlockPublicAcls>true</BlockPublicAcls><IgnorePublicAcls>tr",
            "<PublicAccessBlockConfiguration><BlockPublicAcls>false</BlockPublicAcls></PublicAccessBlockConfiguration>x",
            "<Other><BlockPublicAcls>true</BlockPublicAcls></Other>",
            "{\"BlockPublicAcls\": true}",
            " "})
    void aBodyThatIsNotAWholeConfigurationLeavesTheSettingsOn(String body) {
        assertRefusedWithTheSettingsOn(body, "MalformedXML",
                "The XML you provided was not well-formed or did not validate against our published schema");
    }

    /** The refusal S3 was recorded with in the same case of the suite. */
    @Test
    void aRequestWithoutABodyLeavesTheSettingsOn() {
        assertRefusedWithTheSettingsOn("", "MissingRequestBodyError", "Request Body is empty");
    }

    /** The answer S3 was recorded with in the same case of the suite: each setting, also those left out. */
    @Test
    void aSettingOfTrueIsOnAndTheOthersAreAnsweredAsOff() {
        String bucket = createBucket();
        given().body("<PublicAccessBlockConfiguration><BlockPublicAcls>True</BlockPublicAcls>"
                + "</PublicAccessBlockConfiguration>")
                .when().put("/" + bucket + "?publicAccessBlock").then().statusCode(200);

        given().when().get("/" + bucket + "?publicAccessBlock").then().statusCode(200)
                .body("PublicAccessBlockConfiguration.BlockPublicAcls", equalTo("true"),
                        "PublicAccessBlockConfiguration.IgnorePublicAcls", equalTo("false"),
                        "PublicAccessBlockConfiguration.BlockPublicPolicy", equalTo("false"),
                        "PublicAccessBlockConfiguration.RestrictPublicBuckets", equalTo("false"));
        given().header("x-amz-acl", "public-read").when().put("/" + bucket + "?acl").then().statusCode(403);
    }

    /** The declaration, namespace, prefix and white space of the documents SDKs and other clients write. */
    @ParameterizedTest
    @ValueSource(strings = {
            "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<PublicAccessBlockConfiguration"
                    + " xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><IgnorePublicAcls>true</IgnorePublicAcls>"
                    + "</PublicAccessBlockConfiguration>\n",
            "<?xml version=\"1.0\" encoding=\"utf-16\"?><PublicAccessBlockConfiguration>"
                    + "<IgnorePublicAcls>true</IgnorePublicAcls></PublicAccessBlockConfiguration>",
            "\r\n<s3:PublicAccessBlockConfiguration xmlns:s3=\"http://s3.amazonaws.com/doc/2006-03-01/\">\r\n"
                    + "  <s3:IgnorePublicAcls>true</s3:IgnorePublicAcls>\r\n</s3:PublicAccessBlockConfiguration>"})
    void aWholeConfigurationIsTakenHoweverItIsWritten(String body) {
        String bucket = createBucket();
        given().body(body).when().put("/" + bucket + "?publicAccessBlock").then().statusCode(200);
        assertEquals(new S3BlockPublicAccessSettings(false, true, false, false), settings(bucket));
    }

    private static S3BlockPublicAccessSettings settings(String bucket) {
        return S3BlockPublicAccessSettings.parse(given().when().get("/" + bucket + "?publicAccessBlock")
                .then().statusCode(200).extract().asString());
    }

    private static void assertRefusedWithTheSettingsOn(String body, String code, String message) {
        String bucket = createBucket();
        putBucketPublicAccessBlock(bucket, true, true, true, true);
        given().body(body)
                .when().put("/" + bucket + "?publicAccessBlock")
                .then().statusCode(400)
                .body("Error.Code", equalTo(code))
                .body("Error.Message", equalTo(message));
        assertEquals(new S3BlockPublicAccessSettings(true, true, true, true), settings(bucket));
    }

    /**
     * The refusal AWS words for a public policy under {@code BlockPublicPolicy}, the same whether the
     * bucket's or the account's setting blocks it (aws-emulator-evaluation-suite,
     * {@code behavioral/s3/check_public_access_block_rejects_public_policy.py} and
     * {@code behavioral/s3control/check_account_public_access_block_blocks_public_bucket_policy_rejected.py}).
     * The {@code test} key is the account's root here.
     */
    private static String blockPublicPolicyRefusal(String bucket) {
        return "User: arn:aws:iam::000000000000:root is not authorized to perform: s3:PutBucketPolicy"
                + " on resource: \"arn:aws:s3:::" + bucket + "\" because public policies are prevented by the"
                + " BlockPublicPolicy setting in S3 Block Public Access.";
    }

    /** The refusal AWS words for a public ACL under {@code BlockPublicAcls}, the {@code test} key being the root. */
    private static String blockPublicAclsRefusal(String action, String resource) {
        return "User: arn:aws:iam::000000000000:root is not authorized to perform: " + action
                + " on resource: \"arn:aws:s3:::" + resource + "\" because public ACLs are prevented by the"
                + " BlockPublicAcls setting in S3 Block Public Access.";
    }

    private static String createBucket() {
        String bucket = "bpa-" + UUID.randomUUID();
        given().when().put("/" + bucket).then().statusCode(200);
        // These cases exercise ACL policy rather than the default ACL-disabled ownership mode.
        given().body("<OwnershipControls><Rule><ObjectOwnership>ObjectWriter</ObjectOwnership></Rule></OwnershipControls>")
                .when().put("/" + bucket + "?ownershipControls")
                .then().statusCode(200);
        return bucket;
    }

    private static void deleteBucketPublicAccessBlock(String bucket) {
        given().when().delete("/" + bucket + "?publicAccessBlock").then().statusCode(204);
    }

    private static void putBucketPublicAccessBlock(String bucket, boolean blockPublicAcls,
                                                   boolean ignorePublicAcls, boolean blockPublicPolicy,
                                                   boolean restrictPublicBuckets) {
        given().body(configuration(blockPublicAcls, ignorePublicAcls, blockPublicPolicy, restrictPublicBuckets))
                .when().put("/" + bucket + "?publicAccessBlock")
                .then().statusCode(200);
    }

    private static void putAccountPublicAccessBlock(boolean blockPublicAcls, boolean ignorePublicAcls,
                                                    boolean blockPublicPolicy, boolean restrictPublicBuckets) {
        given().header("x-amz-account-id", "000000000000")
                .body(configuration(blockPublicAcls, ignorePublicAcls, blockPublicPolicy, restrictPublicBuckets))
                .when().put("/v20180820/configuration/publicAccessBlock")
                .then().statusCode(200);
    }

    private static void deleteAccountPublicAccessBlock() {
        given().header("x-amz-account-id", "000000000000")
                .when().delete("/v20180820/configuration/publicAccessBlock")
                .then().statusCode(204);
    }
}
