package io.floci.aws.services.iam;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The owner of a stored bucket in what a service may do on it as the role it was given. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class ServiceRoleBucketOwnerIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "222222222222";
    private static final String STREAM = "arn:aws:firehose:us-east-1:" + ACCOUNT + ":deliverystream/loads";

    @Inject
    ServiceRoleAuthorizer authorizer;

    @ParameterizedTest
    @CsvSource({"aws:ResourceAccount, global", "s3:ResourceAccount, s3"})
    void aDenyOnTheOwnersAccountRefusesTheRoleOnThatAccountsBucketAlone(String key, String suffix) {
        String own = "service-role-owner-own-" + suffix;
        String others = "service-role-owner-others-" + suffix;
        String role = "arn:aws:iam::" + ACCOUNT + ":role/" + own;
        iam("CreateRole", own, "AssumeRolePolicyDocument", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"firehose.amazonaws.com"},"Action":"sts:AssumeRole"}]}""");
        String allow = "{\"Effect\":\"Allow\",\"Action\":\"s3:PutObject\",\"Resource\":\"*\"}";
        putRolePolicy(own, allow);
        createBucket(ACCOUNT, own);
        createBucket(OTHER_ACCOUNT, others);
        given().header("Authorization", auth(OTHER_ACCOUNT, "s3")).contentType("application/json")
                .body("""
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                        "Action":"s3:PutObject","Resource":"arn:aws:s3:::%s/*"}]}""".formatted(role, others))
                .put("/" + others + "?policy").then().statusCode(200);
        assertTrue(mayWrite(role, own));
        assertTrue(mayWrite(role, others));

        putRolePolicy(own, allow + ",{\"Effect\":\"Deny\",\"Action\":\"s3:PutObject\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"" + key + "\":\"" + OTHER_ACCOUNT + "\"}}}");

        assertTrue(mayWrite(role, own));
        assertFalse(mayWrite(role, others));
        assertFalse(mayWrite(role, "service-role-owner-none-" + suffix), "a bucket nobody owns");
    }

    private boolean mayWrite(String role, String bucket) {
        return RequestScopes.callAsService(ACCOUNT, "us-east-1", () -> authorizer.refusal(role, ACCOUNT,
                "firehose.amazonaws.com", STREAM,
                List.of(new Permission("s3:PutObject", "arn:aws:s3:::" + bucket + "/staged")))).isEmpty();
    }

    private static void putRolePolicy(String role, String statements) {
        iam("PutRolePolicy", role, "PolicyDocument",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + statements + "]}");
    }

    private static void iam(String action, String role, String member, String document) {
        given().header("Authorization", auth(ACCOUNT, "iam"))
                .formParam("Action", action).formParam("RoleName", role).formParam("PolicyName", "load")
                .formParam(member, document)
                .post("/").then().statusCode(200);
    }

    private static void createBucket(String account, String bucket) {
        given().header("Authorization", auth(account, "s3")).put("/" + bucket).then().statusCode(200);
    }

    private static String auth(String account, String service) {
        return "AWS4-HMAC-SHA256 Credential=" + account + "/20261224/us-east-1/" + service + "/aws4_request";
    }
}
