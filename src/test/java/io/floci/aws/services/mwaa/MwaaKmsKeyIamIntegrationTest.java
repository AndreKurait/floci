package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GrantListEntry;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.SignedRestRequests.denied;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An Amazon MWAA environment's customer managed key is one its creator has to be allowed to use:
 * {@code kms:DescribeKey} and {@code kms:CreateGrant} on it, as the generated table gives them for CreateEnvironment,
 * both decided before the key is read or anything is stored. A caller refused either gets AccessDeniedException in
 * AWS KMS's words and no environment and no grant; one allowed both gets the environment, and the key the four
 * grants Amazon MWAA makes, which only the environment's deletion retires. The grant is one a service integrated with
 * AWS KMS makes for its caller: {@code kms:GrantIsForAWSResource} is true on it and {@code kms:ViaService} names
 * Amazon MWAA, so a caller allowed {@code kms:CreateGrant} on those alone gets the environment, and is still refused
 * a grant of its own.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class MwaaKmsKeyIamIntegrationTest {

    private static final String PRINCIPAL = "airflow.us-east-1.amazonaws.com";

    @RegisterExtension
    final TestAccount account = new TestAccount();

    private final AwsRequestSigner admin = account.signer("airflow");

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void anEnvironmentWithACustomerManagedKeyHasTheCallersKmsRequestsDecidedAndMwaasGrantsMade() throws Exception {
        KmsClient kms = account.client(KmsClient.builder());
        String key = kms.createKey().keyMetadata().arn();
        String keyId = AwsArnUtils.parse(key).resourceId();
        String name = "mwaa-cmk";
        String role = account.role(IamTestPolicies.trust(account.id(), "\"sts:AssumeRole\""),
                IamTestPolicies.EMPTY_POLICY_DOCUMENT).arn();
        String path = "/environments/" + name;
        String body = environment(role, keyId);
        String create = statement("Allow", List.of("airflow:CreateEnvironment", "airflow:DeleteEnvironment"), "*");
        String pass = statement("Allow", "iam:PassRole", role);
        String describe = statement("Allow", "kms:DescribeKey", key);
        String grant = grant(key, PRINCIPAL);
        String deny = statement("Deny", "kms:CreateGrant", key);
        AccessKey none = user(create, pass);
        AccessKey describer = user(create, pass, describe);
        AccessKey elsewhere = user(create, pass, describe, grant(key, "aps.us-east-1.amazonaws.com"));
        AccessKey denier = user(create, pass, describe, grant, deny);
        AccessKey granter = user(create, pass, describe, grant);
        refusedByKms(send(none, "PUT", path, body), "kms:DescribeKey");
        refusedByKms(querySigned(none, path, body), "kms:DescribeKey");
        refusedByKms(send(describer, "PUT", path, body), "kms:CreateGrant");
        refusedByKms(send(elsewhere, "PUT", path, body), "kms:CreateGrant");
        refusedByKms(send(denier, "PUT", path, body), "kms:CreateGrant");
        send(admin, "GET", path, null).then().statusCode(404);
        assertEquals(List.of(), kms.listGrants(request -> request.keyId(key)).grants());

        // A key KMS holds nothing under is refused as the key rules refuse it, whoever asks; an environment with
        // no key asks nothing of AWS KMS.
        send(none, "PUT", path, environment(role, "11111111-2222-3333-4444-555555555555")).then()
                .statusCode(400).body("__type", equalTo("ValidationException"))
                .body(containsString("does not exist"));
        String plain = "/environments/" + name + "-plain";
        send(none, "PUT", plain, environment(role, null)).then().statusCode(200);
        send(admin, "DELETE", plain, null).then().statusCode(200);

        Response created = send(granter, "PUT", path, body);
        created.then().statusCode(200).body("Arn", containsString("environment/" + name));
        send(admin, "GET", path, null).then().statusCode(200).body("Environment.KmsKey", equalTo(keyId));
        List<GrantListEntry> grants = kms.listGrants(request -> request.keyId(key)).grants();
        assertEquals(Set.of("mwaa-grant-for-env-mgmt-role-" + name, "mwaa-grant-for-lambda-exec-" + name,
                "mwaa-grant-for-cfn-mgmt-" + name, "mwaa-fargate-access-for-" + name),
                grants.stream().map(GrantListEntry::name).collect(Collectors.toSet()));
        for (GrantListEntry made : grants) {
            assertEquals(PRINCIPAL, made.granteePrincipal());
            assertEquals(PRINCIPAL, made.retiringPrincipal());
        }
        KmsClient own = account.client(KmsClient.builder(), granter);
        assertAwsError("AccessDeniedException", 400, () -> own.createGrant(request -> request
                .keyId(key).granteePrincipal(PRINCIPAL).operationsWithStrings("Decrypt")));
        assertEquals(4, kms.listGrants(request -> request.keyId(key)).grants().size());
        send(admin, "DELETE", path, null);
        assertEquals(List.of(), kms.listGrants(request -> request.keyId(key)).grants());

        // The caller is decided before the key is read: a caller refused learns nothing of the key's state, and
        // one allowed is told the state in the service's words.
        kms.disableKey(request -> request.keyId(key));
        refusedByKms(send(none, "PUT", path, body), "kms:DescribeKey");
        send(granter, "PUT", path, body).then().statusCode(400).body("__type", equalTo("ValidationException"))
                .body(containsString("is not enabled"));
        send(admin, "GET", path, null).then().statusCode(404);
        assertEquals(List.of(), kms.listGrants(request -> request.keyId(key)).grants());
    }

    /** An environment of the execution role {@code role}, encrypted with {@code kmsKey} when there is one. */
    private static String environment(String role, String kmsKey) {
        return "{\"ExecutionRoleArn\":\"" + role + "\",\"SourceBucketArn\":\"arn:aws:s3:::mwaa-cmk\","
                + "\"DagS3Path\":\"dags\",\"NetworkConfiguration\":{\"SubnetIds\":[\"subnet-1\",\"subnet-2\"],"
                + "\"SecurityGroupIds\":[\"sg-1\"]}" + (kmsKey == null ? "" : ",\"KmsKey\":\"" + kmsKey + "\"") + "}";
    }

    /** The grant a service makes for its caller: on {@code key}, through the service {@code via} names. */
    private static String grant(String key, String via) {
        return "{\"Effect\":\"Allow\",\"Action\":\"kms:CreateGrant\",\"Resource\":\"" + key + "\","
                + "\"Condition\":{\"Bool\":{\"kms:GrantIsForAWSResource\":\"true\"},"
                + "\"StringEquals\":{\"kms:ViaService\":\"" + via + "\"}}}";
    }

    private AccessKey user(String... statements) {
        return account.user(policyOf(String.join(",", statements)));
    }

    /** Refused because AWS KMS refuses Amazon MWAA's request on the caller's behalf, as Amazon MWAA answers it. */
    private static void refusedByKms(Response response, String action) {
        denied(response, action);
        response.then().body("__type", equalTo("AccessDeniedException"));
    }

    private Response send(AccessKey user, String method, String path, String body) throws Exception {
        return send(TestAccount.signer(user, "airflow"), method, path, body);
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body) throws Exception {
        return SignedRestRequests.send(endpoint, signer, method, path, body, "application/json");
    }

    /** {@code body} put to {@code path} by {@code user}, signed in the query string. */
    private Response querySigned(AccessKey user, String path, String body) throws Exception {
        URI signed = TestAccount.signer(user, "airflow").presignedUri("PUT", endpoint.resolve(path), Map.of(),
                body.getBytes(StandardCharsets.UTF_8));
        RequestSpecification request = given().urlEncodingEnabled(false).contentType("application/json").body(body);
        return request.request("PUT", signed);
    }
}
