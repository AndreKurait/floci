package io.floci.aws.services.iam;

import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.UniqueNames;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.LinkedHashMap;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/** {@code floci.services.iam.role-trust-policy-length} stands for an account whose quota AWS raised. */
@QuarkusTest
@TestProfile(IamRaisedTrustPolicyLengthIntegrationTest.Raised.class)
class IamRaisedTrustPolicyLengthIntegrationTest {

    private static final int LENGTH = 4_096;

    public static final class Raised implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.services.iam.role-trust-policy-length", String.valueOf(LENGTH));
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aTrustPolicyCanHaveAsManyCharactersAsTheQuotaWasRaisedTo() {
        String name = "raised-trust-" + UniqueNames.Hex8.suffix();
        iam("CreateRole", "RoleName", name, "AssumeRolePolicyDocument", trust(LENGTH)).statusCode(200);
        cleanup.register(() -> iam("DeleteRole", "RoleName", name).statusCode(200));

        iam("UpdateAssumeRolePolicy", "RoleName", name, "PolicyDocument", trust(LENGTH + 1)).statusCode(409)
                .body("ErrorResponse.Error.Code", equalTo("LimitExceeded"))
                .body("ErrorResponse.Error.Message", equalTo("Cannot exceed quota for ACLSizePerRole: 4096"));
        iam("GetAccountSummary").statusCode(200)
                .body("GetAccountSummaryResponse.GetAccountSummaryResult.SummaryMap.entry"
                        + ".find { it.key == 'AssumeRolePolicySizeQuota' }.value", equalTo("4096"));
    }

    private static String trust(int length) {
        String around = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ec2.amazonaws.com"},\
                "Action":"sts:AssumeRole","Condition":{"StringEquals":{"sts:ExternalId":""}}}]}""";
        return around.replace("Id\":\"\"", "Id\":\"" + "x".repeat(length - around.length()) + "\"");
    }

    private static ValidatableResponse iam(String action, String... parameters) {
        return given().header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=test/20261229/us-east-1/iam/aws4_request")
                .formParam("Action", action).formParams(form(parameters)).when().post("/").then();
    }

    private static Map<String, String> form(String... parameters) {
        Map<String, String> form = new LinkedHashMap<>();
        for (int at = 0; at < parameters.length; at += 2) {
            form.put(parameters[at], parameters[at + 1]);
        }
        return form;
    }
}
