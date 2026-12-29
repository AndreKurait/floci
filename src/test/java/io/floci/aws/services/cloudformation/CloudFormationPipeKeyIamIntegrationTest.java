package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.serviceTrust;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/** A stack's pipe is given a customer managed key only where the pipe's execution role may use it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationPipeKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String PIPES = allow("pipes:*", "iam:PassRole");
    private static final List<String> NEEDED = List.of("kms:DescribeKey", "kms:GenerateDataKey", "kms:Decrypt");

    // Catches: a stack that makes a pipe under a key its role may not use, or that asks the stack's caller instead.
    @Test
    void aStacksPipeUnderAKeyNeedsTheRightOfItsRoleToUseTheKey() {
        String key = key();
        createAs(caller(STACKS_ONLY, PIPES, allow("kms:*")), pipe(role(statement("Allow", NEEDED.subList(0, 2), key)),
                key), null);
        assertThat(terminal(), equalTo("ROLLBACK_COMPLETE"));
        assertRefusal("kms:Decrypt", key);
        read().statusCode(404);
        deleteStack(root);

        String role = role(statement("Allow", NEEDED, key));
        createAs(caller(STACKS_ONLY, PIPES), pipe(role, key), null);
        assertThat(terminal(), equalTo("CREATE_COMPLETE"));
        read().statusCode(200).body("KmsKeyIdentifier", equalTo(key)).body("RoleArn", equalTo(role));
        deleteStack(root);
    }

    // Catches: an update that gives the pipe a role that may not use its key, or a rollback that leaves it that role.
    @Test
    void anUpdateToARoleThatMayNotUseTheKeyIsRolledBack() {
        String key = key();
        String role = role(statement("Allow", NEEDED, key));
        deploy("CreateStack", root, pipe(role, key), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, PIPES, allow("kms:*")), pipe(role(allow("sqs:*")), key),
                "UPDATE_ROLLBACK_COMPLETE");
        assertRefusal(NEEDED.getFirst(), key);
        read().statusCode(200).body("KmsKeyIdentifier", equalTo(key)).body("RoleArn", equalTo(role));
        deleteStack(root);
    }

    private void assertRefusal(String action, String key) {
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action + " on resource: " + key));
    }

    private String pipe(String role, String key) {
        return resource("AWS::Pipes::Pipe", """
                "Name": "%s", "Source": "arn:aws:sqs:us-east-1:%s:source", "DesiredState": "STOPPED",
                "Target": "arn:aws:sqs:us-east-1:%s:target", "RoleArn": "%s", "KmsKeyIdentifier": "%s\""""
                .formatted(name(), account, account, role, key));
    }

    private String name() {
        return "keyed-" + suffix;
    }

    private String role(String statements) {
        return EnforcementFixtures.createRole(cleanup, port(), account, "/", EnforcementFixtures.uniqueName("pipe-"),
                serviceTrust("pipes.amazonaws.com"), policyOf(statements));
    }

    private String key() {
        return EnforcementFixtures.createKmsKeyNamed(port(), auth(account, "kms"), "alias/pipes-" + suffix);
    }

    private ValidatableResponse read() {
        return given().header("Authorization", auth(account, "pipes")).get("/v1/pipes/" + name()).then();
    }
}
