package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.DescribeSecretResponse;
import software.amazon.awssdk.services.secretsmanager.model.ResourceNotFoundException;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What a replaced {@code AWS::SecretsManager::Secret} (a changed or dropped {@code Name}) leaves of the old
 * secret: it holds a value, so a committed update sends it to wait out its recovery window as DeleteSecret does,
 * and a failed one removes only the secret it created.
 */
@QuarkusTest
class CloudFormationSecretReplacementIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-secret-replace");

    private SecretsManagerClient secrets() {
        return stack.client(SecretsManagerClient.builder());
    }

    private String secretName(String role) {
        return stack.name() + "/" + role;
    }

    private static String template(String name, String value, String resourceAttributes, String extraResources) {
        String nameProperty = name == null ? "" : "\"Name\": \"" + name + "\", ";
        return """
                {"Resources": {
                  "Secret": {"Type": "AWS::SecretsManager::Secret"%s,
                    "Properties": {%s"SecretString": "%s"}}%s
                }}""".formatted(resourceAttributes, nameProperty, value, extraResources);
    }

    private DescribeSecretResponse describe(String secretId) {
        return secrets().describeSecret(request -> request.secretId(secretId));
    }

    private String value(String secretId) {
        return secrets().getSecretValue(request -> request.secretId(secretId)).secretString();
    }

    /** Removes a secret the stack no longer owns, which the stack's own delete does not reach. */
    private void forceDelete(String secretId) {
        try {
            secrets().deleteSecret(request -> request.secretId(secretId).forceDeleteWithoutRecovery(true));
        } catch (ResourceNotFoundException expected) {
            // Already gone, which is what this cleanup is for.
        }
    }

    @Test
    void aRenamedSecretWaitsOutItsRecoveryWindowAndCanBeRestored() {
        String before = secretName("before");
        String after = secretName("after");
        stack.create(template(before, "precious", "", ""));
        try {
            stack.update(template(after, "precious", "", ""), "UPDATE_COMPLETE");

            // Catches: a renamed secret left the old one live, or removed it at once with its value, where
            // DeleteSecret keeps a secret for its recovery window so that a mistaken rename can be undone.
            DescribeSecretResponse retired = describe(before);
            assertNotNull(retired.deletedDate(), "the old secret was left live");
            assertTrue(retired.deletedDate().isAfter(Instant.now().plus(Duration.ofDays(6))),
                    "the old secret's deletion is not scheduled after a recovery window: " + retired.deletedDate());
            assertNull(describe(after).deletedDate());
            assertEquals("precious", value(after));

            secrets().restoreSecret(request -> request.secretId(before));
            assertEquals("precious", value(before));
        } finally {
            forceDelete(before);
        }
    }

    @Test
    void aRolledBackRenameDeletesTheNewSecretAndLeavesTheOldOneLive() {
        String before = secretName("before");
        String after = secretName("after");
        stack.create(template(before, "precious", "", ""));
        try {
            stack.update(template(after, "other", "", CfnStackWaits.failingResourceAfter("Secret")),
                    "UPDATE_ROLLBACK_COMPLETE");

            // Catches: a failed rename left the secret it had created under the new name, or scheduled the old
            // one, which the failed update never replaced, for deletion.
            assertNull(describe(before).deletedDate(), "the old secret was scheduled for deletion");
            assertEquals("precious", value(before));
            assertThrows(ResourceNotFoundException.class, () -> describe(after));
        } finally {
            forceDelete(before);
            forceDelete(after);
        }
    }

    @Test
    void aDroppedExplicitNameReplacesTheSecretAndSchedulesTheOldOne() {
        String before = secretName("before");
        stack.create(template(before, "precious", "", ""));
        try {
            stack.update(template(null, "precious", "", ""), "UPDATE_COMPLETE");

            // Catches: an explicit name dropped from the template left the old secret live beside the
            // generated one the stack now uses.
            assertNotNull(describe(before).deletedDate(), "the old secret was left live");
        } finally {
            forceDelete(before);
        }
    }

    @Test
    void aRetainedReplacementKeepsTheOldSecretLive() {
        String before = secretName("before");
        stack.create(template(before, "precious", ", \"UpdateReplacePolicy\": \"Retain\"", ""));
        try {
            stack.update(template(secretName("after"), "precious", ", \"UpdateReplacePolicy\": \"Retain\"", ""),
                    "UPDATE_COMPLETE");

            // Catches: UpdateReplacePolicy Retain ignored for a secret, so the old one was scheduled for deletion.
            assertNull(describe(before).deletedDate(), "the retained secret was scheduled for deletion");
            assertEquals("precious", value(before));
        } finally {
            forceDelete(before);
        }
    }
}
