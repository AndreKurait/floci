package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackResourceDetail;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.AliasListEntry;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Which key an alias names once a failed update of it has rolled back. */
@QuarkusTest
class CloudFormationKmsAliasRollbackIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {
              "KeyA": {"Type": "AWS::KMS::Key", "Properties": {}},
              "KeyB": {"Type": "AWS::KMS::Key", "Properties": {}},
              "Alias": {"Type": "AWS::KMS::Alias", "Properties": {
                "AliasName": "%1$s", "TargetKeyId": {"Ref": "%2$s"}
              }}%3$s
            }}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-kms-alias-rollback");

    @Test
    void failedUpdateKeepsTheAliasOnTheKeyItNamed() {
        String alias = "alias/" + stack.name();
        stack.create(TEMPLATE.formatted(alias, "KeyA", ""));
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());
        KmsClient kms = stack.client(KmsClient.builder());

        stack.update(TEMPLATE.formatted(alias, "KeyB", CfnStackWaits.failingResourceAfter("Alias")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: a failed update that repointed an alias leaving it on the key the update chose, which then
        // resolves the alias for every caller and every key policy that names it, or that left the stack in
        // UPDATE_ROLLBACK_FAILED.
        assertEquals(List.of(alias), aliasesOf(kms, physicalId(cfn, "KeyA")));
        assertEquals(List.of(), aliasesOf(kms, physicalId(cfn, "KeyB")));
        StackResourceDetail detail = cfn.describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId("Alias")).stackResourceDetail();
        assertEquals("CREATE_COMPLETE", detail.resourceStatusAsString(), detail.resourceStatusReason());
        assertEquals(alias, detail.physicalResourceId());
    }

    @Test
    void failedUpdateThatRenamedTheAliasRemovesTheNewNameAndKeepsTheOldOne() {
        String first = "alias/" + stack.name() + "-first";
        String renamed = "alias/" + stack.name() + "-renamed";
        stack.create(TEMPLATE.formatted(first, "KeyA", ""));
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());
        KmsClient kms = stack.client(KmsClient.builder());

        stack.update(TEMPLATE.formatted(renamed, "KeyA", CfnStackWaits.failingResourceAfter("Alias")),
                "UPDATE_ROLLBACK_COMPLETE");

        // Catches: the new name staying on the key after the rollback, the old name being taken with it, or the
        // resource still naming the alias the update made.
        assertEquals(List.of(first), aliasesOf(kms, physicalId(cfn, "KeyA")));
        assertEquals(first, physicalId(cfn, "Alias"));
    }

    @Test
    void aRenamedAliasLeavesOnlyItsNewNameOnceTheUpdateCommits() {
        String first = "alias/" + stack.name() + "-first";
        String renamed = "alias/" + stack.name() + "-renamed";
        stack.create(TEMPLATE.formatted(first, "KeyA", ""));
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());
        KmsClient kms = stack.client(KmsClient.builder());

        stack.update(TEMPLATE.formatted(renamed, "KeyA", ""), "UPDATE_COMPLETE");

        // Catches: the old name staying on the key after the update committed, where it keeps resolving for every
        // caller and every key policy that names it although the stack no longer holds it.
        assertEquals(List.of(renamed), aliasesOf(kms, physicalId(cfn, "KeyA")));
        assertEquals(renamed, physicalId(cfn, "Alias"));
    }

    @Test
    void aRenamedAliasUnderRetainKeepsItsOldName() {
        String first = "alias/" + stack.name() + "-first";
        String renamed = "alias/" + stack.name() + "-renamed";
        String retaining = TEMPLATE.replace("\"Type\": \"AWS::KMS::Alias\",",
                "\"Type\": \"AWS::KMS::Alias\", \"UpdateReplacePolicy\": \"Retain\",");
        stack.create(retaining.formatted(first, "KeyA", ""));
        CloudFormationClient cfn = stack.client(CloudFormationClient.builder());
        KmsClient kms = stack.client(KmsClient.builder());

        stack.update(retaining.formatted(renamed, "KeyA", ""), "UPDATE_COMPLETE");

        // Catches: a cleanup that deletes the old alias although UpdateReplacePolicy asks to retain what a
        // replacement displaces.
        List<String> names = aliasesOf(kms, physicalId(cfn, "KeyA")).stream().sorted().toList();
        assertEquals(List.of(first, renamed).stream().sorted().toList(), names);
        kms.deleteAlias(request -> request.aliasName(first));
    }

    private String physicalId(CloudFormationClient cfn, String logicalId) {
        return cfn.describeStackResource(request -> request.stackName(stack.name()).logicalResourceId(logicalId))
                .stackResourceDetail().physicalResourceId();
    }

    private static List<String> aliasesOf(KmsClient kms, String keyId) {
        return kms.listAliases(request -> request.keyId(keyId)).aliases().stream()
                .map(AliasListEntry::aliasName).toList();
    }
}
