package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.efs.EfsClient;
import software.amazon.awssdk.services.efs.model.FileSystemDescription;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * The key of a stack's EFS file system, or of the new destination of its replication, is used as who the stack acts as:
 * its service role, or the caller of the operation without one.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationEfsKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String EFS = allow("elasticfilesystem:*");
    private static final List<String> NEEDED =
            List.of("kms:DescribeKey", "kms:GenerateDataKeyWithoutPlaintext", "kms:CreateGrant");

    // Catches: a stack that makes a file system under a key neither its role nor its caller may use.
    @Test
    void aStacksFileSystemUnderAKeyNeedsTheRightToUseTheKey() {
        assertNeedsTheKey(files("\"Encrypted\": true, \"KmsKeyId\": \"alias/files-" + suffix + "\""), 1);
    }

    // Catches: a stack that makes the destination of a replication under a key its caller may not use.
    @Test
    void theNewDestinationOfAStacksReplicationNeedsItToo() {
        assertNeedsTheKey(files("\"ReplicationConfiguration\": {\"Destinations\": [{\"Region\": \"us-east-1\", "
                + "\"KmsKeyId\": \"alias/files-" + suffix + "\"}]}"), 2);
    }

    // Catches: a file system replaced at every update of a stack that names its key by an alias, or one that stays when
    // the template names another key.
    @Test
    void anUpdateThatLeavesTheAliasOfTheKeyKeepsTheFileSystem() {
        String key = key("files");
        String other = key("others");
        String named = "\"Encrypted\": true, \"KmsKeyId\": \"alias/%s-" + suffix + "\", \"FileSystemTags\": "
                + "[{\"Key\": \"step\", \"Value\": \"%s\"}]";
        deploy("CreateStack", root, files(named.formatted("files", "one")), "CREATE_COMPLETE");
        FileSystemDescription made = fileSystems().getFirst();
        assertEquals(key, made.kmsKeyId());

        deploy("UpdateStack", root, files(named.formatted("files", "two")), "UPDATE_COMPLETE");
        assertEquals(List.of(made.fileSystemId()),
                fileSystems().stream().map(FileSystemDescription::fileSystemId).toList());
        assertEquals("two", fileSystems().getFirst().tags().stream().filter(tag -> tag.key().equals("step"))
                .findFirst().orElseThrow().value());

        deploy("UpdateStack", root, files(named.formatted("others", "two")), "UPDATE_COMPLETE");
        assertEquals(List.of(other), fileSystems().stream().map(FileSystemDescription::kmsKeyId).toList());
        assertNotEquals(made.fileSystemId(), fileSystems().getFirst().fileSystemId());
        deleteStack(root);
    }

    // Catches: an update that fails, or replaces the file system, where neither template names a key.
    @Test
    void anUpdateOfAFileSystemWithoutAKeyKeepsIt() {
        String tagged = "\"Encrypted\": true, \"FileSystemTags\": [{\"Key\": \"step\", \"Value\": \"%s\"}]";
        deploy("CreateStack", root, files(tagged.formatted("one")), "CREATE_COMPLETE");
        String made = fileSystems().getFirst().fileSystemId();
        deploy("UpdateStack", root, files(tagged.formatted("two")), "UPDATE_COMPLETE");
        assertEquals(List.of(made), fileSystems().stream().map(FileSystemDescription::fileSystemId).toList());

        deploy("UpdateStack", root, files(tagged.formatted("two") + ", \"KmsKeyId\": \"" + key("files") + "\""),
                "UPDATE_COMPLETE");
        assertNotEquals(made, fileSystems().getFirst().fileSystemId());
        deleteStack(root);
    }

    private void assertNeedsTheKey(String template, int made) {
        String key = key("files");
        for (String missing : NEEDED) {
            createAs(caller(STACKS_ONLY, EFS, statement("Allow",
                    NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key)), template, null);
            assertEquals("ROLLBACK_COMPLETE", terminal());
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("is not authorized to perform: " + missing + " on resource: " + key));
            deleteStack(root);
            assertEquals(List.of(), fileSystems());
        }
        createAs(root, template, serviceRole(EnforcementFixtures.uniqueName("files"),
                String.join(",", EFS, statement("Allow", NEEDED, key))));
        assertEquals("CREATE_COMPLETE", terminal());
        assertEquals(made, fileSystems().size());
        assertEquals(1, fileSystems().stream().filter(files -> key.equals(files.kmsKeyId())).count());
        deleteStack(root);
    }

    private static String files(String properties) {
        return """
                {"Resources": {"Files": {"Type": "AWS::EFS::FileSystem", "Properties": {%s}}}}""".formatted(properties);
    }

    private String key(String alias) {
        return EnforcementFixtures.createKmsKeyNamed(port(), auth(account, "kms"), "alias/" + alias + "-" + suffix);
    }

    private List<FileSystemDescription> fileSystems() {
        try (EfsClient efs = AwsTestClients.create(EfsClient.builder(), account, Region.US_EAST_1)) {
            return efs.describeFileSystems().fileSystems();
        }
    }
}
