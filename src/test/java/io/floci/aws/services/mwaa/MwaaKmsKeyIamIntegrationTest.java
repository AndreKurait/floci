package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GrantListEntry;
import software.amazon.awssdk.services.kms.model.KmsException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.SignedRestRequests.denied;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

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

    private final AwsRequestSigner admin = AwsRequestSigner.signedAs("test", "test", "airflow");

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void anEnvironmentWithACustomerManagedKeyHasTheCallersKmsRequestsDecidedAndMwaasGrantsMade() throws Exception {
        KmsClient kms = kms("test", "test");
        String key = kms.createKey().keyMetadata().arn();
        String keyId = AwsArnUtils.parse(key).resourceId();
        cleanup.register(() -> kms.scheduleKeyDeletion(request -> request.keyId(key).pendingWindowInDays(7)));
        String account = AwsArnUtils.parse(key).accountId();
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String name = "mwaa-cmk-" + suffix;
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":"
                + "{\"AWS\":\"arn:aws:iam::" + account + ":root\"},\"Action\":\"sts:AssumeRole\"}]}";
        String role = RequestScopes.callAs(account, () -> iam.createRole(name, "/", trust, null, 3600, Map.of()))
                .getArn();
        cleanup.register(() -> RequestScopes.runAs(account, () -> iam.deleteRole(name)));
        String path = "/environments/" + name;
        String body = environment(role, keyId);
        String create = "{\"Effect\":\"Allow\",\"Action\":[\"airflow:CreateEnvironment\","
                + "\"airflow:DeleteEnvironment\"],\"Resource\":\"*\"}";
        String pass = "{\"Effect\":\"Allow\",\"Action\":\"iam:PassRole\",\"Resource\":\"" + role + "\"}";
        String describe = "{\"Effect\":\"Allow\",\"Action\":\"kms:DescribeKey\",\"Resource\":\"" + key + "\"}";
        String grant = grant(key, PRINCIPAL);
        String deny = "{\"Effect\":\"Deny\",\"Action\":\"kms:CreateGrant\",\"Resource\":\"" + key + "\"}";
        try (SignedIamUsers.User none = user(create, pass);
             SignedIamUsers.User describer = user(create, pass, describe);
             SignedIamUsers.User elsewhere = user(create, pass, describe, grant(key, "aps.us-east-1.amazonaws.com"));
             SignedIamUsers.User denier = user(create, pass, describe, grant, deny);
             SignedIamUsers.User granter = user(create, pass, describe, grant)) {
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
            try {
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
                KmsClient own = kms(granter.accessKeyId(), granter.secretAccessKey());
                KmsException refused = assertThrows(KmsException.class, () -> own.createGrant(request -> request
                        .keyId(key).granteePrincipal(PRINCIPAL).operationsWithStrings("Decrypt")));
                assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
                assertEquals(4, kms.listGrants(request -> request.keyId(key)).grants().size());
            } finally {
                send(admin, "DELETE", path, null);
            }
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

    private SignedIamUsers.User user(String... statements) throws Exception {
        return SignedIamUsers.createUser(endpoint, "mwaa-cmk-", "access",
                "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}");
    }

    /** Refused because AWS KMS refuses Amazon MWAA's request on the caller's behalf, as Amazon MWAA answers it. */
    private static void refusedByKms(Response response, String action) {
        denied(response, action);
        response.then().body("__type", equalTo("AccessDeniedException"));
    }

    private Response send(SignedIamUsers.User user, String method, String path, String body) throws Exception {
        return send(user.signer("airflow"), method, path, body);
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body) throws Exception {
        return SignedRestRequests.send(endpoint, signer, method, path, body, "application/json");
    }

    /** {@code body} put to {@code path} by {@code user}, signed in the query string. */
    private Response querySigned(SignedIamUsers.User user, String path, String body) throws Exception {
        URI signed = user.signer("airflow").presignedUri("PUT", endpoint.resolve(path), Map.of(),
                body.getBytes(StandardCharsets.UTF_8));
        RequestSpecification request = given().urlEncodingEnabled(false).contentType("application/json").body(body);
        return request.request("PUT", signed);
    }

    private KmsClient kms(String accessKeyId, String secretAccessKey) {
        KmsClient client = AwsTestClients.create(KmsClient.builder(), accessKeyId, secretAccessKey, Region.US_EAST_1,
                endpoint);
        cleanup.register(client::close);
        return client;
    }
}
