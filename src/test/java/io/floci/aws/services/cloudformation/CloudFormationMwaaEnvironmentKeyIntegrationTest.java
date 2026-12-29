package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GrantListEntry;

import java.util.List;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A stack names the customer managed key of an Amazon MWAA environment as whoever runs the stack operation, and the
 * key's permissions that Amazon MWAA asks of anyone who creates an environment with one ({@code kms:DescribeKey} and
 * {@code kms:CreateGrant}) must allow that identity. They are decided before the key is read or anything is stored, so
 * a refusal leaves no environment and no grant; a key that does not exist is refused as a direct request refuses it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationMwaaEnvironmentKeyIntegrationTest extends StackKeyCallerContract {

    private static final List<String> GRANTS = List.of("mwaa-grant-for-env-mgmt-role-", "mwaa-grant-for-lambda-exec-",
            "mwaa-grant-for-cfn-mgmt-", "mwaa-fargate-access-for-");

    CloudFormationMwaaEnvironmentKeyIntegrationTest() {
        super("airflow:*");
    }

    @Test
    void aUserDeniedOnlyTheGrantIsRefusedTheKeyOfAnEnvironmentItsStackCreates() {
        String key = key();
        createAs(caller(denied("kms:CreateGrant", key)), template(key), null);
        assertRefused("ROLLBACK_COMPLETE", "kms:CreateGrant");
        assertNotMade(key);
    }

    @Test
    void aKeyThatDoesNotExistIsRefusedAsADirectRequestRefusesIt() {
        String key = "arn:aws:kms:us-east-1:" + account + ":key/00000000-0000-4000-8000-000000000000";
        createAs(caller(everything()), template(key), null);
        assertRefused("ROLLBACK_COMPLETE", "does not exist");
        environment().statusCode(404);
    }

    /** An environment run as a role the account's root may assume. */
    @Override
    String template(String key) {
        String role = EnforcementFixtures.createRole(cleanup, port(), account, "/", "mwaa-exec-" + suffix,
                IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        return """
                {"Resources": {"Airflow": {"Type": "AWS::MWAA::Environment", "Properties": {
                  "Name": "env-%s", "AirflowVersion": "2.10.3", "KmsKey": "%s", "DagS3Path": "dags",
                  "SourceBucketArn": "arn:aws:s3:::mwaa-cfn-key-it", "ExecutionRoleArn": "%s",
                  "NetworkConfiguration": {"SubnetIds": ["subnet-1", "subnet-2"], "SecurityGroupIds": ["sg-1"]}}}}}
                """.formatted(suffix, key, role);
    }

    @Override
    String refusal() {
        return "kms:DescribeKey";
    }

    /** The refused stack left nothing behind: no environment, and no grant on {@code key}. */
    @Override
    void assertNotMade(String key) {
        environment().statusCode(404);
        assertEquals(List.of(), grantNames(key));
    }

    @Override
    void assertMadeWith(String key) {
        environment().statusCode(200).body("Environment.KmsKey", equalTo(key));
        assertEquals(GRANTS.stream().map(prefix -> prefix + "env-" + suffix).sorted().toList(), grantNames(key));
    }

    private ValidatableResponse environment() {
        return given().header("Authorization", auth(account, "airflow")).contentType("application/json")
                .get("/environments/env-" + suffix).then();
    }

    private List<String> grantNames(String key) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1)) {
            Stream<GrantListEntry> grants = kms.listGrants(request -> request.keyId(key)).grants().stream();
            return grants.map(GrantListEntry::name).sorted().toList();
        }
    }
}
