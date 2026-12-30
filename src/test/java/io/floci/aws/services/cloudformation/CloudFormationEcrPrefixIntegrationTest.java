package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.EncryptionType;
import software.amazon.awssdk.services.ecr.model.ImageTagMutability;
import software.amazon.awssdk.services.ecr.model.PullThroughCacheRule;
import software.amazon.awssdk.services.ecr.model.PullThroughCacheRuleNotFoundException;
import software.amazon.awssdk.services.ecr.model.RCTAppliedFor;
import software.amazon.awssdk.services.ecr.model.RepositoryCreationTemplate;
import software.amazon.awssdk.services.ecr.model.Tag;

import java.time.Instant;
import java.util.List;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A pull through cache rule and a repository creation template follow the stack that declares them. */
@QuarkusTest
class CloudFormationEcrPrefixIntegrationTest {

    private static final String SETTINGS = """
            , "Description": "for the team", "ImageTagMutability": "IMMUTABLE_WITH_EXCLUSION",
            "ImageTagMutabilityExclusionFilters": [{"ImageTagMutabilityExclusionFilterType": "WILDCARD",
              "ImageTagMutabilityExclusionFilterValue": "dev-*"}],
            "ResourceTags": [{"Key": "env", "Value": "dev"}], "EncryptionConfiguration": {"EncryptionType": "KMS"},
            "CustomRoleArn": {"Fn::Sub": "arn:${AWS::Partition}:iam::${AWS::AccountId}:role/ecr"}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-ecr-prefix");

    @Test
    void theRuleAndTheTemplateFollowTheStack() {
        Stack created = stack.create(template("one", "public.ecr.aws", "PULL_THROUGH_CACHE", SETTINGS, ""));
        assertEquals("one", output(created, "Rule"));
        assertEquals("one", output(created, "Template"));
        assertEquals("public.ecr.aws", rule("one").upstreamRegistryUrl());
        RepositoryCreationTemplate first = held("one");
        assertSettings(first);
        assertEquals(List.of(RCTAppliedFor.PULL_THROUGH_CACHE), first.appliedFor());
        assertTime(first.createdAt(), output(created, "CreatedAt"));
        assertTime(first.updatedAt(), output(created, "UpdatedAt"));

        stack.update(template("one", "public.ecr.aws", "REPLICATION", "", CfnStackWaits.failingResourceAfter("Template")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertSettings(held("one"));
        assertEquals(List.of(RCTAppliedFor.PULL_THROUGH_CACHE), held("one").appliedFor());

        stack.update(template("one", "public.ecr.aws", "REPLICATION", "", ""), "UPDATE_COMPLETE");
        RepositoryCreationTemplate plain = held("one");
        assertNull(plain.description());
        assertNull(plain.customRoleArn());
        assertEquals(ImageTagMutability.MUTABLE, plain.imageTagMutability());
        assertEquals(EncryptionType.AES256, plain.encryptionConfiguration().encryptionType());
        assertEquals(List.of(RCTAppliedFor.REPLICATION), plain.appliedFor());
        assertEquals(first.createdAt(), plain.createdAt());

        stack.update(template("one", "quay.io", "REPLICATION", "", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(CfnStackWaits.failedResourceReason(stack.name()).contains("Rename one and update the stack again"));
        assertEquals("public.ecr.aws", rule("one").upstreamRegistryUrl());

        stack.update(template("two", "quay.io", "REPLICATION", "", CfnStackWaits.failingResourceAfter("Template")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertGone("two");
        assertEquals("public.ecr.aws", rule("one").upstreamRegistryUrl());

        Stack replaced = stack.update(template("two", "quay.io", "REPLICATION", "", ""), "UPDATE_COMPLETE");
        assertEquals("two", output(replaced, "Rule"));
        assertEquals("quay.io", rule("two").upstreamRegistryUrl());
        assertEquals("two", held("two").prefix());
        assertGone("one");

        CfnStackWaits.deleteStack(stack.name());
        assertGone("two");
    }

    private static void assertSettings(RepositoryCreationTemplate template) {
        assertEquals("for the team", template.description());
        assertEquals(ImageTagMutability.IMMUTABLE_WITH_EXCLUSION, template.imageTagMutability());
        assertEquals("dev-*", template.imageTagMutabilityExclusionFilters().getFirst().filter());
        assertEquals(List.of(Tag.builder().key("env").value("dev").build()), template.resourceTags());
        assertEquals(EncryptionType.KMS, template.encryptionConfiguration().encryptionType());
        assertTrue(template.customRoleArn().endsWith(":role/ecr"), template.customRoleArn());
    }

    /** In milliseconds, as AWS's evaluation suite records it. */
    private static void assertTime(Instant expected, String published) {
        assertEquals(expected, Instant.parse(published));
        assertTrue(published.matches("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d{3}Z"), published);
    }

    private void assertGone(String prefix) {
        assertThrows(PullThroughCacheRuleNotFoundException.class, () -> rule(prefix));
        assertEquals(List.of(), ecr().describeRepositoryCreationTemplates(request -> request.prefixes(prefix))
                .repositoryCreationTemplates());
    }

    private PullThroughCacheRule rule(String prefix) {
        return ecr().describePullThroughCacheRules(request -> request.ecrRepositoryPrefixes(prefix))
                .pullThroughCacheRules().getFirst();
    }

    private RepositoryCreationTemplate held(String prefix) {
        return ecr().describeRepositoryCreationTemplates(request -> request.prefixes(prefix))
                .repositoryCreationTemplates().getFirst();
    }

    private EcrClient ecr() {
        return stack.client(EcrClient.builder());
    }

    private static String template(String prefix, String upstream, String appliedFor, String settings, String more) {
        return """
                {"Resources": {
                  "Rule": {"Type": "AWS::ECR::PullThroughCacheRule",
                    "Properties": {"EcrRepositoryPrefix": "%1$s", "UpstreamRegistryUrl": "%2$s"}},
                  "Template": {"Type": "AWS::ECR::RepositoryCreationTemplate", "DependsOn": "Rule",
                    "Properties": {"Prefix": "%1$s", "AppliedFor": ["%3$s"]%4$s}}%5$s},
                 "Outputs": {"Rule": {"Value": {"Ref": "Rule"}}, "Template": {"Value": {"Ref": "Template"}},
                  "CreatedAt": {"Value": {"Fn::GetAtt": "Template.CreatedAt"}},
                  "UpdatedAt": {"Value": {"Fn::GetAtt": "Template.UpdatedAt"}}}}"""
                .formatted(prefix, upstream, appliedFor, settings, more);
    }
}
