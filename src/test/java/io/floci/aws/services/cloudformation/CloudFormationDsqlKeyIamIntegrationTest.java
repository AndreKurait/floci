package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The customer managed key of a stack's Aurora DSQL cluster is used as who the stack acts as: its service role, or the
 * caller of the operation without one.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationDsqlKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String DSQL = allow("dsql:*");
    private static final List<String> NEEDED =
            List.of("kms:Decrypt", "kms:Encrypt", "kms:GenerateDataKey", "kms:DescribeKey");

    // Catches: a stack that makes a cluster under a key neither its role nor its caller may use.
    @Test
    void aStacksClusterUnderAKeyNeedsTheRightToUseTheKey() {
        String key = key("first");
        String template = cluster("alias/first-" + suffix, 1);
        for (String missing : NEEDED) {
            createAs(caller(STACKS_ONLY, DSQL, statement("Allow",
                    NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key)), template, null);
            assertEquals("ROLLBACK_COMPLETE", terminal());
            assertRefusal(missing, key);
            deleteStack(root);
            assertEquals(List.of(), keys());
        }
        createAs(root, template, serviceRole(EnforcementFixtures.uniqueName("cluster"),
                String.join(",", DSQL, statement("Allow", NEEDED, key))));
        assertEquals("CREATE_COMPLETE", terminal());
        assertEquals(List.of(key), keys());
        deleteStack(root);
    }

    // Catches: an update that gives a cluster a key its caller may not use, or one that asks for the key where the
    // template leaves it as it was.
    @Test
    void anUpdateNeedsItForAKeyTheTemplateChangesAlone() {
        String first = key("first");
        String second = key("second");
        deploy("CreateStack", root, cluster("alias/first-" + suffix, 1), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, DSQL), cluster("alias/first-" + suffix, 2), "UPDATE_COMPLETE");
        assertEquals(List.of(first), keys());

        String next = cluster("alias/second-" + suffix, 2);
        deploy("UpdateStack", caller(STACKS_ONLY, DSQL, statement("Allow", NEEDED, first)), next,
                "UPDATE_ROLLBACK_COMPLETE");
        assertRefusal(NEEDED.getFirst(), second);
        assertEquals(List.of(first), keys());

        deploy("UpdateStack", caller(STACKS_ONLY, DSQL, statement("Allow", NEEDED, second)), next, "UPDATE_COMPLETE");
        assertEquals(List.of(second), keys());
        deleteStack(root);
    }

    private void assertRefusal(String action, String key) {
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action + " on resource: " + key));
    }

    private static String cluster(String key, int recoveryPeriodInDays) {
        return resource("AWS::DSQL::Cluster", """
                "DeletionProtectionEnabled": false, "KmsEncryptionKey": "%s", "RecoveryPeriodInDays": %d"""
                .formatted(key, recoveryPeriodInDays));
    }

    private String key(String alias) {
        return EnforcementFixtures.createKmsKeyNamed(port(), auth(account, "kms"), "alias/" + alias + "-" + suffix);
    }

    /** The key of each of the account's clusters. */
    private List<String> keys() {
        String dsql = auth(account, "dsql");
        String[] identifiers = given().header("Authorization", dsql).get("/cluster").then().statusCode(200).extract()
                .jsonPath().getObject("clusters.identifier", String[].class);
        return Arrays.stream(identifiers).map(identifier -> given().header("Authorization", dsql)
                .get("/cluster/" + identifier).then().statusCode(200).extract()
                .<String>path("encryptionDetails.kmsKeyArn")).toList();
    }
}
