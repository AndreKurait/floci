package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.servicecatalog.ServiceCatalogService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Portfolios, products, their constraints and what is associated with them, made by stacks. */
@QuarkusTest
class CloudFormationServiceCatalogIntegrationTest {

    private static final String ACCOUNT = "639485271608";
    private static final String REGION = Region.US_EAST_1.id();
    private static final String VERSION = "{\"Name\": \"%s\", \"Info\": {\"LoadTemplateFromURL\": \"https://t/%s\"}}";
    /** One with each of the types: the stack's name, a value that a change gives, the versions, one more resource. */
    private static final String CATALOG = """
            {"Resources": {
              "Shelf": {"Type": "AWS::ServiceCatalog::Portfolio", "Properties": {"DisplayName": "%1$s-%2$s",
                "ProviderName": "%2$s", "Tags": [{"Key": "step", "Value": "%2$s"}, {"Key": "%2$s", "Value": "1"}]}},
              "Item": {"Type": "AWS::ServiceCatalog::CloudFormationProduct", "Properties": {"Name": "%1$s-%2$s",
                "Owner": "%2$s", "ProvisioningArtifactParameters": [%3$s], "Tags": [{"Key": "%2$s", "Value": "1"}]}},
              "Offer": {"Type": "AWS::ServiceCatalog::PortfolioProductAssociation", "Properties": {
                "PortfolioId": {"Ref": "Shelf"}, "ProductId": {"Ref": "Item"}}},
              "Role": {"Type": "AWS::ServiceCatalog::LaunchRoleConstraint", "DependsOn": "Offer", "Properties": {
                "PortfolioId": {"Ref": "Shelf"}, "ProductId": {"Ref": "Item"}, "LocalRoleName": "%2$s"}},
              "Notice": {"Type": "AWS::ServiceCatalog::LaunchNotificationConstraint", "DependsOn": "Offer",
                "Properties": {"PortfolioId": {"Ref": "Shelf"}, "ProductId": {"Ref": "Item"},
                  "NotificationArns": ["arn:aws:sns:us-east-1:639485271608:%2$s"]}},
              "Rules": {"Type": "AWS::ServiceCatalog::LaunchTemplateConstraint", "DependsOn": "Offer", "Properties": {
                "PortfolioId": {"Ref": "Shelf"}, "ProductId": {"Ref": "Item"},
                "Rules": "{\\"%2$s\\": {\\"Assertions\\": []}}"}},
              "Tagging": {"Type": "AWS::ServiceCatalog::ResourceUpdateConstraint", "DependsOn": "Offer",
                "Properties": {"PortfolioId": {"Ref": "Shelf"}, "ProductId": {"Ref": "Item"}, "Description": "%2$s",
                  "TagUpdateOnProvisionedProduct": "ALLOWED"}},
              "Sets": {"Type": "AWS::ServiceCatalog::StackSetConstraint", "DependsOn": "Offer", "Properties": {
                "PortfolioId": {"Ref": "Shelf"}, "ProductId": {"Ref": "Item"}, "Description": "d",
                "AccountList": ["222222222222"], "RegionList": ["us-east-1"], "StackInstanceControl": "ALLOWED",
                "AdminRole": "arn:aws:iam::639485271608:role/%2$s", "ExecutionRole": "%2$s"}},
              "Share": {"Type": "AWS::ServiceCatalog::PortfolioShare", "Properties": {"PortfolioId": {"Ref": "Shelf"},
                "AccountId": "222222222222", "ShareTagOptions": %5$s}},
              "Reader": {"Type": "AWS::ServiceCatalog::PortfolioPrincipalAssociation", "Properties": {
                "PortfolioId": {"Ref": "Shelf"}, "PrincipalType": "IAM",
                "PrincipalARN": "arn:aws:iam::639485271608:role/%2$s"}},
              "Action": {"Type": "AWS::ServiceCatalog::ServiceAction", "Properties": {"Name": "%1$s",
                "DefinitionType": "SSM_AUTOMATION", "Definition": [{"Key": "Name", "Value": "AWS-StopEC2Instance"},
                  {"Key": "Version", "Value": "%2$s"}]}},
              "ActionUse": {"Type": "AWS::ServiceCatalog::ServiceActionAssociation", "Properties": {
                "ProductId": {"Ref": "Item"}, "ServiceActionId": {"Ref": "Action"}, "ProvisioningArtifactId":
                  {"Fn::Select": ["0", {"Fn::Split": [",", {"Fn::GetAtt": ["Item", "ProvisioningArtifactIds"]}]}]}}},
              "Option": {"Type": "AWS::ServiceCatalog::TagOption", "Properties": {"Key": "%1$s", "Value": "v",
                "Active": %5$s}},
              "OptionUse": {"Type": "AWS::ServiceCatalog::TagOptionAssociation", "Properties": {
                "TagOptionId": {"Ref": "Option"}, "ResourceId": {"Ref": "Item"}}}%4$s},
             "Outputs": {"Shelf": {"Value": {"Ref": "Shelf"}}, "Item": {"Value": {"Ref": "Item"}},
              "ShelfName": {"Value": {"Fn::GetAtt": ["Shelf", "PortfolioName"]}},
              "Names": {"Value": {"Fn::GetAtt": ["Item", "ProvisioningArtifactNames"]}},
              "Versions": {"Value": {"Fn::GetAtt": ["Item", "ProvisioningArtifactIds"]}},
              "Role": {"Value": {"Ref": "Role"}}, "Rules": {"Value": {"Ref": "Rules"}},
              "Notice": {"Value": {"Ref": "Notice"}}, "Tagging": {"Value": {"Ref": "Tagging"}},
              "Sets": {"Value": {"Ref": "Sets"}}, "Share": {"Value": {"Ref": "Share"}},
              "Reader": {"Value": {"Ref": "Reader"}}, "Action": {"Value": {"Ref": "Action"}},
              "Use": {"Value": {"Ref": "ActionUse"}}, "Option": {"Value": {"Ref": "Option"}},
              "OptionUse": {"Value": {"Ref": "OptionUse"}}}}""";

    private static final String FAILS_LAST = """
            ,
              "Later": {"Type": "AWS::EC2::Instance", "DependsOn": ["Role", "Notice", "Rules", "Tagging", "Sets",
                "Share", "Reader", "ActionUse", "OptionUse"], "Properties": {"LaunchTemplate": {
                  "LaunchTemplateId": "lt-0123456789abcdef0", "Version": "1"}}}""";

    @Inject
    ServiceCatalogService catalog;

    private final String stack = "catalog-" + UUID.randomUUID().toString().substring(0, 8);

    @Test
    void aCatalogFollowsTheTemplate() {
        String versions = version("v1", "one") + "," + version("v2", "two");
        String changed = version("v1", "one") + "," + version("v3", "three");
        String shelf;
        String item;
        try (CloudFormationClient cfn = cfn()) {
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack,
                        CATALOG.formatted(stack, "one", versions, "", "true"), "CREATE_COMPLETE");
                shelf = output(created, "Shelf");
                item = output(created, "Item");
                assertEquals("v1,v2", output(created, "Names"));
                assertCatalog(created, "one", true);
                List<JsonNode> before = state(created);

                Stack undone = CfnStackWaits.updateStack(cfn, stack,
                        CATALOG.formatted(stack, "two", changed, FAILS_LAST, "false"), "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(before, state(undone));
                assertEquals(output(created, "Versions"), output(undone, "Versions"));
                assertCatalog(undone, "one", true);

                Stack updated = CfnStackWaits.updateStack(cfn, stack,
                        CATALOG.formatted(stack, "two", changed, "", "false"), "UPDATE_COMPLETE");
                assertEquals(shelf, output(updated, "Shelf"));
                assertEquals(item, output(updated, "Item"));
                assertEquals("v1,v3", output(updated, "Names"));
                assertEquals(output(created, "Versions").split(",")[0], output(updated, "Versions").split(",")[0]);
                assertCatalog(updated, "two", false);
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
        assertThrows(AwsException.class, () -> callIn(() -> catalog.describePortfolio(shelf)));
        assertThrows(AwsException.class, () -> callIn(() -> catalog.describeProduct(item)));
        assertTrue(callIn(catalog::listServiceActions).isEmpty());
        assertTrue(callIn(catalog::listTagOptions).isEmpty());
    }

    @Test
    void theVersionsOfAProductAreReplacedWhenTheTemplateSaysSo() {
        String item = """
                {"Resources": {"Item": {"Type": "AWS::ServiceCatalog::CloudFormationProduct", "Properties": {
                  "Name": "%s", "Owner": "o", "ProvisioningArtifactParameters": [%s]%s}}},
                 "Outputs": {"Versions": {"Value": {"Fn::GetAtt": ["Item", "ProvisioningArtifactIds"]}}}}""";
        try (CloudFormationClient cfn = cfn()) {
            try {
                String versions = version("v1", "one");
                String first = output(CfnStackWaits.createStack(cfn, stack, item.formatted(stack, versions, ""),
                        "CREATE_COMPLETE"), "Versions");
                String kept = output(CfnStackWaits.updateStack(cfn, stack, item.formatted(stack, versions,
                        ", \"Distributor\": \"d\""), "UPDATE_COMPLETE"), "Versions");
                assertEquals(first, kept);
                String moved = output(CfnStackWaits.updateStack(cfn, stack, item.formatted(stack,
                        version("v1", "elsewhere"), ""), "UPDATE_COMPLETE"), "Versions");
                assertNotEquals(first, moved);
                String replaced = output(CfnStackWaits.updateStack(cfn, stack, item.formatted(stack,
                        version("v1", "elsewhere"), ", \"ReplaceProvisioningArtifacts\": true"), "UPDATE_COMPLETE"),
                        "Versions");
                assertNotEquals(moved, replaced);
                assertEquals(1, replaced.split(",").length);
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void whatAnotherAlreadyAssociatedIsRefused() {
        String shelf = """
                {"Resources": {"Shelf": {"Type": "AWS::ServiceCatalog::Portfolio", "Properties": {
                  "DisplayName": "%s", "ProviderName": "p"}}}, "Outputs": {"Shelf": {"Value": {"Ref": "Shelf"}}}}""";
        String principal = "arn:aws:iam::" + ACCOUNT + ":role/reader";
        try (CloudFormationClient cfn = cfn()) {
            String id = output(CfnStackWaits.createStack(cfn, stack, shelf.formatted(stack), "CREATE_COMPLETE"),
                    "Shelf");
            RequestScopes.runAs(ACCOUNT, REGION, () -> catalog.associatePrincipal(id, principal, "IAM"));
            try {
                CfnStackWaits.createStack(cfn, stack + "-2", """
                        {"Resources": {"Reader": {"Type": "AWS::ServiceCatalog::PortfolioPrincipalAssociation",
                          "Properties": {"PortfolioId": "%s", "PrincipalARN": "%s", "PrincipalType": "IAM"}}}}"""
                        .formatted(id, principal), "ROLLBACK_COMPLETE");
                CfnStackWaits.deleteStack(cfn, stack + "-2");
                assertEquals(1, callIn(() -> catalog.listPrincipalsForPortfolio(id)).size());
            } finally {
                RequestScopes.runAs(ACCOUNT, REGION, () -> catalog.disassociatePrincipal(id, principal));
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    private void assertCatalog(Stack made, String step, boolean on) {
        String shelf = output(made, "Shelf");
        String item = output(made, "Item");
        assertEquals(stack + "-" + step, output(made, "ShelfName"));
        assertEquals(Map.of("step", step, step, "1"), tags(callIn(() -> catalog.describePortfolio(shelf))));
        assertEquals(Map.of(step, "1"), tags(callIn(() -> catalog.describeProduct(item))));
        assertEquals("{\"LocalRoleName\":\"" + step + "\"}", parameters(made, "Role"));
        assertEquals("{\"NotificationArns\":[\"arn:aws:sns:us-east-1:" + ACCOUNT + ":" + step + "\"]}",
                parameters(made, "Notice"));
        assertEquals("{\"Rules\":{\"" + step + "\":{\"Assertions\":[]}}}", parameters(made, "Rules"));
        assertEquals("{\"Version\":\"2.0\",\"Properties\":{\"TagUpdateOnProvisionedProduct\":\"ALLOWED\"}}",
                parameters(made, "Tagging"));
        assertEquals("{\"Version\":\"2.0\",\"Properties\":{\"AccountList\":[\"222222222222\"],"
                + "\"RegionList\":[\"us-east-1\"],\"AdminRole\":\"arn:aws:iam::" + ACCOUNT + ":role/" + step
                + "\",\"ExecutionRole\":\"" + step + "\"}}", parameters(made, "Sets"));
        assertEquals(shelf + "|222222222222", output(made, "Share"));
        assertEquals(on, callIn(() -> catalog.describePortfolioShares(shelf, "ACCOUNT")).get(0)
                .path("ShareTagOptions").booleanValue());
        String principal = "arn:aws:iam::" + ACCOUNT + ":role/" + step;
        assertEquals(shelf + "|" + principal, output(made, "Reader"));
        assertEquals(List.of(principal), callIn(() -> catalog.listPrincipalsForPortfolio(shelf)).stream()
                .map(held -> held.path("PrincipalARN").stringValue()).toList());
        assertEquals(step, callIn(catalog::listServiceActions).get(0).at("/Definition/Version").stringValue());
        assertEquals(item + "|" + output(made, "Versions").split(",")[0] + "|" + output(made, "Action"),
                output(made, "Use"));
        assertEquals(on, callIn(() -> catalog.describeTagOption(output(made, "Option"))).path("Active")
                .booleanValue());
        assertEquals(output(made, "Option") + "|" + item, output(made, "OptionUse"));
        assertEquals(1, callIn(() -> catalog.listResourcesForTagOption(output(made, "Option"), null)).size());
    }

    private String parameters(Stack made, String constraint) {
        return callIn(() -> catalog.describeConstraint(output(made, constraint))).path("Parameters").stringValue();
    }

    private List<JsonNode> state(Stack made) {
        return callIn(() -> List.of(catalog.describePortfolio(output(made, "Shelf")),
                catalog.describeProduct(output(made, "Item")), catalog.describeConstraint(output(made, "Role")),
                catalog.describeConstraint(output(made, "Tagging")), catalog.describeConstraint(output(made, "Sets")),
                catalog.listServiceActions().get(0), catalog.describeTagOption(output(made, "Option"))));
    }

    private static Map<String, String> tags(JsonNode held) {
        return held.path("Tags").valueStream().filter(tag -> !tag.path("Key").stringValue().startsWith("aws:"))
                .collect(Collectors.toMap(
                tag -> tag.path("Key").stringValue(), tag -> tag.path("Value").stringValue()));
    }

    private static String version(String name, String template) {
        return VERSION.formatted(name, template);
    }

    private static <T> T callIn(Supplier<T> read) {
        return RequestScopes.callAs(ACCOUNT, REGION, read::get);
    }

    private static CloudFormationClient cfn() {
        return AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
    }
}
