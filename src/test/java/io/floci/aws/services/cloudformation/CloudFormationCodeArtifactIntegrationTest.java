package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.codeartifact.CodeartifactClient;
import software.amazon.awssdk.services.codeartifact.model.PackageGroupDescription;
import software.amazon.awssdk.services.codeartifact.model.PackageGroupOriginRestrictionMode;
import software.amazon.awssdk.services.codeartifact.model.PackageGroupOriginRestrictionType;
import software.amazon.awssdk.services.codeartifact.model.RepositoryDescription;
import software.amazon.awssdk.services.codeartifact.model.RepositoryExternalConnectionInfo;
import software.amazon.awssdk.services.codeartifact.model.RepositorySummary;
import software.amazon.awssdk.services.codeartifact.model.ResourceNotFoundException;
import software.amazon.awssdk.services.codeartifact.model.Tag;
import software.amazon.awssdk.services.codeartifact.model.UpstreamRepositoryInfo;

import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The CodeArtifact domain, repositories and package groups of a stack. */
@QuarkusTest
class CloudFormationCodeArtifactIntegrationTest {

    private static final PackageGroupOriginRestrictionType PUBLISH = PackageGroupOriginRestrictionType.PUBLISH;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-codeartifact");

    @Test
    void aDomainAndWhatItHoldsFollowTheTemplate() {
        CodeartifactClient codeArtifact = stack.client(CodeartifactClient.builder());
        String domain = stack.name();
        String connected = "\"ExternalConnections\": [\"public:npmjs\"],";
        Stack created = stack.create(template(domain, "old", connected, true, ""));
        String prefix = "arn:aws:codeartifact:us-east-1:000000000000:";
        assertEquals(prefix + "domain/" + domain, output(created, "Domain"));
        assertEquals(prefix + "repository/" + domain + "/app", output(created, "App"));
        assertEquals("000000000000", output(created, "Owner"));
        assertEquals("app", output(created, "Name"));
        assertStage(codeArtifact, created, domain, "old", List.of("public:npmjs"), List.of());

        String upstream = "\"Upstreams\": [\"shared\"],";
        stack.update(template(domain, "new", upstream, false, CfnStackWaits.failingResourceAfter("Root")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertStage(codeArtifact, created, domain, "old", List.of("public:npmjs"), List.of());

        stack.update(template(domain, "new", upstream, false, ""), "UPDATE_COMPLETE");
        assertStage(codeArtifact, created, domain, "new", List.of(), List.of("shared"));

        stack.update(template(domain, "old", connected, true, ""), "UPDATE_COMPLETE");
        assertStage(codeArtifact, created, domain, "old", List.of("public:npmjs"), List.of());

        CfnStackWaits.deleteStack(stack.name());
        assertThrows(ResourceNotFoundException.class, () -> codeArtifact.describeDomain(r -> r.domain(domain)));
    }

    @Test
    void theRootGroupKeepsWhatTheTemplateLeavesOutAndComesBackWhenItsCreateIsRolledBack() {
        CodeartifactClient codeArtifact = stack.client(CodeartifactClient.builder());
        CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
        String domain = stack.name();
        codeArtifact.createDomain(r -> r.domain(domain));
        try {
            String root = codeArtifact.updatePackageGroup(r -> r.domain(domain).packageGroup("/*")
                    .contactInfo("owners")).packageGroup().arn();
            codeArtifact.updatePackageGroupOriginConfiguration(r -> r.domain(domain).packageGroup("/*")
                    .restrictions(Map.of(PackageGroupOriginRestrictionType.EXTERNAL_UPSTREAM,
                            PackageGroupOriginRestrictionMode.BLOCK)));
            codeArtifact.tagResource(r -> r.resourceArn(root).tags(t -> t.key("owner").value("team")));
            List<Object> before = rootGroup(codeArtifact, domain);
            String fails = CfnStackWaits.failingResourceAfter("Group");

            CfnStackWaits.createStack(stacks, domain + "-first", group(domain, "/*", fails), "ROLLBACK_COMPLETE");
            assertEquals(before, rootGroup(codeArtifact, domain));
            CfnStackWaits.deleteStack(stacks, domain + "-first");

            stack.create(group(domain, "/npm/team/*", ""));
            stack.update(group(domain, "/*", fails), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(before, rootGroup(codeArtifact, domain));
            assertEquals("BLOCK", codeArtifact.describePackageGroup(r -> r.domain(domain).packageGroup("/npm/team/*"))
                    .packageGroup().originConfiguration().restrictions().get(PUBLISH).modeAsString());

            stack.update(group(domain, "/*", ""), "UPDATE_COMPLETE");
            UnaryOperator<Map<String, String>> own = tags -> StackTags.besideOwn(stack.name(), "Group", tags);
            List<Object> taken = List.of("owners", "stack", "BLOCK", "BLOCK", Map.of("owner", "team", "stage", "one"));
            assertEquals(taken, rootGroup(codeArtifact, domain, own));
            CfnStackWaits.deleteStack(stack.name());
            assertEquals(taken, rootGroup(codeArtifact, domain, own));
        } finally {
            CfnStackWaits.deleteStack(stack.name());
            codeArtifact.deleteDomain(r -> r.domain(domain));
        }
    }

    private static String group(String domain, String pattern, String more) {
        return """
                {"Resources": {"Group": {"Type": "AWS::CodeArtifact::PackageGroup", "Properties": {
                  "DomainName": "%s", "Pattern": "%s", "Description": "stack",
                  "OriginConfiguration": {"Restrictions": {"Publish": {"RestrictionMode": "BLOCK"}}},
                  "Tags": [{"Key": "stage", "Value": "one"}]}}%s}}""".formatted(domain, pattern, more);
    }

    /** The contact, description, publish and external restriction and the tags of the domain's root group. */
    private static List<Object> rootGroup(CodeartifactClient codeArtifact, String domain) {
        return rootGroup(codeArtifact, domain, UnaryOperator.identity());
    }

    private static List<Object> rootGroup(CodeartifactClient codeArtifact, String domain,
                                          UnaryOperator<Map<String, String>> tags) {
        PackageGroupDescription root = codeArtifact.describePackageGroup(r -> r.domain(domain).packageGroup("/*"))
                .packageGroup();
        return List.of(root.contactInfo(), String.valueOf(root.description()),
                root.originConfiguration().restrictions().get(PUBLISH).modeAsString(),
                root.originConfiguration().restrictions().get(PackageGroupOriginRestrictionType.EXTERNAL_UPSTREAM)
                        .modeAsString(),
                tags.apply(codeArtifact.listTagsForResource(r -> r.resourceArn(root.arn())).tags().stream()
                        .collect(Collectors.toMap(Tag::key, Tag::value))));
    }

    @Test
    void anotherAccountsDomainAndATakenNameFailTheStack() {
        CodeartifactClient codeArtifact = stack.client(CodeartifactClient.builder());
        CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
        String domain = stack.name();
        stack.create("""
                {"Resources": {"Domain": {"Type": "AWS::CodeArtifact::Domain", "Properties": {"DomainName": "%s"}}}}"""
                .formatted(domain));
        String foreign = """
                {"Resources": {"Repository": {"Type": "AWS::CodeArtifact::Repository", "Properties": {
                  "DomainName": "%s", "DomainOwner": "222222222222", "RepositoryName": "app"}}}}""".formatted(domain);
        assertFails(stacks, stack.name() + "-foreign", foreign, "222222222222 is another one");
        String taken = """
                {"Resources": {"Domain": {"Type": "AWS::CodeArtifact::Domain", "Properties": {
                  "DomainName": "%s"}}}}""".formatted(domain);
        assertFails(stacks, stack.name() + "-taken", taken, "already exists");
        assertEquals(domain, codeArtifact.describeDomain(r -> r.domain(domain)).domain().name());
    }

    @Test
    void aRepositoryWhoseConnectionIsRefusedIsRemovedAgain() {
        CodeartifactClient codeArtifact = stack.client(CodeartifactClient.builder());
        CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
        String domain = stack.name();
        codeArtifact.createDomain(r -> r.domain(domain));
        try {
            assertFails(stacks, domain + "-first", repository(domain, "first", "public:nowhere"), "externalConnection");
            assertEquals(List.of(), repositories(codeArtifact, domain));

            stack.create(repository(domain, "first", "public:npmjs"));
            stack.update(repository(domain, "second", "public:nowhere"), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(List.of("first"), repositories(codeArtifact, domain));
            stack.update(repository(domain, "second", "public:npmjs"), "UPDATE_COMPLETE");
            assertEquals(List.of("second"), repositories(codeArtifact, domain));
        } finally {
            CfnStackWaits.deleteStack(stack.name());
            codeArtifact.deleteDomain(r -> r.domain(domain));
        }
    }

    private static String repository(String domain, String name, String connection) {
        return """
                {"Resources": {"Repository": {"Type": "AWS::CodeArtifact::Repository", "Properties": {
                  "DomainName": "%s", "RepositoryName": "%s", "ExternalConnections": ["%s"]}}}}"""
                .formatted(domain, name, connection);
    }

    private static List<String> repositories(CodeartifactClient codeArtifact, String domain) {
        return codeArtifact.listRepositoriesInDomain(r -> r.domain(domain)).repositories().stream()
                .map(RepositorySummary::name).toList();
    }

    private static void assertFails(CloudFormationClient stacks, String name, String template, String reason) {
        CfnStackWaits.createStack(stacks, name, template, "ROLLBACK_COMPLETE");
        List<String> reasons = stacks.describeStackEvents(r -> r.stackName(name)).stackEvents().stream()
                .map(StackEvent::resourceStatusReason).filter(text -> text != null).toList();
        assertTrue(reasons.stream().anyMatch(text -> text.contains(reason)), reasons.toString());
        CfnStackWaits.deleteStack(stacks, name);
    }

    private static String template(String domain, String stage, String source, boolean policies, String more) {
        String policy = policies ? """
                "PermissionsPolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                  "Principal": {"AWS": "arn:aws:iam::000000000000:root"}, "Action": "codeartifact:Describe*",
                  "Resource": "*"}]},""" : "";
        String restrictions = policies ? """
                "Publish": {"RestrictionMode": "ALLOW_SPECIFIC_REPOSITORIES", "Repositories": ["app"]}"""
                : """
                "ExternalUpstream": {"RestrictionMode": "BLOCK"}""";
        String tags = """
                "Tags": [{"Key": "stage", "Value": "%s"}, {"Key": "kept", "Value": "1"}]""".formatted(stage);
        return """
                {"Resources": {
                  "Domain": {"Type": "AWS::CodeArtifact::Domain", "Properties": {%3$s
                    "DomainName": "%1$s", %5$s}},
                  "Shared": {"Type": "AWS::CodeArtifact::Repository", "Properties": {
                    "DomainName": {"Fn::GetAtt": ["Domain", "Name"]}, "RepositoryName": "shared"}},
                  "App": {"Type": "AWS::CodeArtifact::Repository", "DependsOn": "Shared", "Properties": {%3$s %4$s
                    "DomainName": {"Fn::GetAtt": ["Domain", "Name"]}, "RepositoryName": "app",
                    "DomainOwner": {"Ref": "AWS::AccountId"}, "Description": "%2$s", %5$s}},
                  "Group": {"Type": "AWS::CodeArtifact::PackageGroup", "DependsOn": "App", "Properties": {
                    "DomainName": {"Fn::GetAtt": ["Domain", "Name"]}, "Pattern": "/npm/team/*",
                    "ContactInfo": "%2$s", "OriginConfiguration": {"Restrictions": {%6$s}}, %5$s}},
                  "Root": {"Type": "AWS::CodeArtifact::PackageGroup", "DependsOn": "Group", "Properties": {
                    "DomainName": {"Fn::GetAtt": ["Domain", "Name"]}, "Pattern": "/*",
                    "Description": "%2$s"}}%7$s},
                 "Outputs": {
                  "Domain": {"Value": {"Ref": "Domain"}}, "App": {"Value": {"Ref": "App"}},
                  "Group": {"Value": {"Ref": "Group"}},
                  "Owner": {"Value": {"Fn::GetAtt": ["Domain", "Owner"]}},
                  "Name": {"Value": {"Fn::GetAtt": ["App", "Name"]}}}}"""
                .formatted(domain, stage, policy, source, tags, restrictions, more);
    }

    private static void assertStage(CodeartifactClient codeArtifact, Stack stack, String domain, String stage,
                                    List<String> connections, List<String> upstreams) {
        RepositoryDescription app = codeArtifact.describeRepository(r -> r.domain(domain).repository("app"))
                .repository();
        assertEquals(stage, app.description());
        assertEquals(connections, app.externalConnections().stream()
                .map(RepositoryExternalConnectionInfo::externalConnectionName).toList());
        assertEquals(upstreams, app.upstreams().stream().map(UpstreamRepositoryInfo::repositoryName).toList());

        PackageGroupDescription group = codeArtifact
                .describePackageGroup(r -> r.domain(domain).packageGroup("/npm/team/*")).packageGroup();
        assertEquals(stage, group.contactInfo());
        assertNull(group.description());
        List<String> allowed = codeArtifact.listAllowedRepositoriesForGroup(r -> r.domain(domain)
                .packageGroup("/npm/team/*").originRestrictionType(PUBLISH)).allowedRepositories();
        String publish = group.originConfiguration().restrictions().get(PUBLISH).modeAsString();
        String external = group.originConfiguration().restrictions()
                .get(PackageGroupOriginRestrictionType.EXTERNAL_UPSTREAM).modeAsString();
        PackageGroupDescription root = codeArtifact.describePackageGroup(r -> r.domain(domain).packageGroup("/*"))
                .packageGroup();
        assertEquals(stage, root.description());
        assertEquals("ALLOW", root.originConfiguration().restrictions().get(PUBLISH).modeAsString());

        if ("old".equals(stage)) {
            assertEquals(List.of("app"), allowed);
            assertEquals(List.of("ALLOW_SPECIFIC_REPOSITORIES", "INHERIT"), List.of(publish, external));
            assertTrue(codeArtifact.getDomainPermissionsPolicy(r -> r.domain(domain)).policy().document()
                    .contains("codeartifact:Describe*"));
            assertTrue(codeArtifact.getRepositoryPermissionsPolicy(r -> r.domain(domain).repository("app"))
                    .policy().document().contains("codeartifact:Describe*"));
        } else {
            assertEquals(List.of(), allowed);
            assertEquals(List.of("INHERIT", "BLOCK"), List.of(publish, external));
            assertThrows(ResourceNotFoundException.class,
                    () -> codeArtifact.getDomainPermissionsPolicy(r -> r.domain(domain)));
            assertThrows(ResourceNotFoundException.class,
                    () -> codeArtifact.getRepositoryPermissionsPolicy(r -> r.domain(domain).repository("app")));
        }
        for (String output : List.of("Domain", "App", "Group")) {
            assertEquals(Map.of("stage", stage, "kept", "1"), codeArtifact
                    .listTagsForResource(r -> r.resourceArn(output(stack, output))).tags().stream()
                    .filter(tag -> !tag.key().startsWith("aws:")).collect(Collectors.toMap(Tag::key, Tag::value)));
        }
    }
}
