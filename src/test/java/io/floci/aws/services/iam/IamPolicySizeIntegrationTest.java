package io.floci.aws.services.iam;

import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.UniqueNames;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * How long a managed policy and a role's trust policy can be. AWS's evaluation suite records both refusals, and that
 * white space is left out of a managed policy's size: {@code behavioral/iam} and
 * {@code wire/iam/trust-policy-size-quota.json} of {@code https://github.com/aws/aws-emulator-evaluation-suite}.
 */
@QuarkusTest
class IamPolicySizeIntegrationTest {

    private static final int MANAGED_POLICY = 6_144;
    private static final int TRUST_POLICY = 2_048;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aManagedPolicyCanHaveSixThousandOneHundredAndFortyFourCharacters() {
        String longest = policy(MANAGED_POLICY);
        String arn = createPolicy(longest);
        assertEquals(longest, document(iam("GetPolicyVersion").formParam("PolicyArn", arn).formParam("VersionId", "v1"),
                "GetPolicyVersionResponse.GetPolicyVersionResult.PolicyVersion.Document"));

        String name = name();
        refused("Cannot exceed quota for PolicySize: 6144", iam("CreatePolicy").formParam("PolicyName", name)
                .formParam("PolicyDocument", policy(MANAGED_POLICY + 1)));
        refused("Cannot exceed quota for PolicySize: 6144", iam("CreatePolicyVersion").formParam("PolicyArn", arn)
                .formParam("PolicyDocument", policy(MANAGED_POLICY + 1)).formParam("SetAsDefault", "true"));

        // Neither left anything behind: the name is free, and the policy has the one version it had.
        iam("GetPolicy").formParam("PolicyArn", arn.substring(0, arn.lastIndexOf('/') + 1) + name)
            .when().post("/").then().statusCode(404);
        sent(iam("ListPolicyVersions").formParam("PolicyArn", arn))
                .body("ListPolicyVersionsResponse.ListPolicyVersionsResult.Versions.member.VersionId", equalTo("v1"));
    }

    @Test
    void whiteSpaceIsLeftOutOfAManagedPolicysSize() {
        String padded = policy(MANAGED_POLICY).replace("},{", "},\n" + " ".repeat(4_000) + "{");
        String arn = createPolicy(padded);

        assertEquals(padded, document(iam("GetPolicyVersion").formParam("PolicyArn", arn).formParam("VersionId", "v1"),
                "GetPolicyVersionResponse.GetPolicyVersionResult.PolicyVersion.Document"));
    }

    @Test
    void aTrustPolicyCanHaveTwoThousandAndFortyEightCharacters() {
        String name = name();
        refused("Cannot exceed quota for ACLSizePerRole: 2048", iam("CreateRole").formParam("RoleName", name)
                .formParam("AssumeRolePolicyDocument", trust(TRUST_POLICY + 1)));
        iam("GetRole").formParam("RoleName", name).when().post("/").then().statusCode(404);

        sent(iam("CreateRole").formParam("RoleName", name)
                .formParam("AssumeRolePolicyDocument", trust(TRUST_POLICY).replace("},{", "},   \n   {")));
        cleanup.register(() -> sent(iam("DeleteRole").formParam("RoleName", name)));
        String longest = trust(TRUST_POLICY);
        sent(iam("UpdateAssumeRolePolicy").formParam("RoleName", name).formParam("PolicyDocument", longest));

        refused("Cannot exceed quota for ACLSizePerRole: 2048", iam("UpdateAssumeRolePolicy")
                .formParam("RoleName", name).formParam("PolicyDocument", trust(TRUST_POLICY + 1)));
        assertEquals(longest, document(iam("GetRole").formParam("RoleName", name),
                "GetRoleResponse.GetRoleResult.Role.AssumeRolePolicyDocument"));
    }

    private String createPolicy(String document) {
        String arn = sent(iam("CreatePolicy").formParam("PolicyName", name()).formParam("PolicyDocument", document))
                .extract().path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> sent(iam("DeletePolicy").formParam("PolicyArn", arn)));
        return arn;
    }

    /** Two statements of a policy with {@code size} characters, none of them white space. */
    private static String policy(int size) {
        return ofSize(size, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*"},\
                {"Effect":"Deny","Action":"s3:GetObject","Resource":"arn:aws:s3:::policy-size/%s"}]}""");
    }

    private static String trust(int size) {
        return ofSize(size, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ec2.amazonaws.com"},\
                "Action":"sts:AssumeRole"},{"Effect":"Deny","Principal":{"Service":"ec2.amazonaws.com"},\
                "Action":"sts:AssumeRole","Condition":{"StringEquals":{"sts:ExternalId":"%s"}}}]}""");
    }

    private static String ofSize(int size, String template) {
        return template.formatted("x".repeat(size - template.length() + "%s".length()));
    }

    private static String document(RequestSpecification request, String path) {
        return URLDecoder.decode(sent(request).extract().<String>path(path), StandardCharsets.UTF_8);
    }

    private static void refused(String message, RequestSpecification request) {
        request.when().post("/").then().statusCode(409)
                .body("ErrorResponse.Error.Code", equalTo("LimitExceeded"))
                .body("ErrorResponse.Error.Message", equalTo(message));
    }

    private static ValidatableResponse sent(RequestSpecification request) {
        return request.when().post("/").then().statusCode(200);
    }

    private static RequestSpecification iam(String action) {
        return given().header("Authorization",
                "AWS4-HMAC-SHA256 Credential=test/20261229/us-east-1/iam/aws4_request").formParam("Action", action);
    }

    private static String name() {
        return "policy-size-" + UniqueNames.Hex8.suffix();
    }
}
