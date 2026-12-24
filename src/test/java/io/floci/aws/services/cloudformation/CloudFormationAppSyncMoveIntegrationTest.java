package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appsync.AppSyncClient;
import software.amazon.awssdk.services.appsync.model.ApiKey;
import software.amazon.awssdk.services.appsync.model.DataSource;
import software.amazon.awssdk.services.appsync.model.FunctionConfiguration;
import software.amazon.awssdk.services.appsync.model.Resolver;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * An update that moves an AppSync data source, function, resolver or API key to another API, or renames the
 * data source or resolver, creates the new entity and leaves the old one to the update's cleanup: deleted once the
 * update commits, kept under {@code UpdateReplacePolicy: Retain}, and left standing when a later resource fails
 * the update and it rolls back (the new entity is deleted instead).
 */
@QuarkusTest
class CloudFormationAppSyncMoveIntegrationTest {

    private static final String FAILING_RESOLVER = """
            ,
              "Later": {
                "Type": "AWS::AppSync::Resolver",
                "DependsOn": ["MovedDs", "RenamedDs", "MovedFn", "MovedResolver", "RenamedResolver", "MovedKey"],
                "Properties": {
                  "ApiId": {"Fn::GetAtt": ["ApiA", "ApiId"]},
                  "TypeName": "Query", "FieldName": "later",
                  "DataSourceName": "shared",
                  "CodeS3Location": "s3://move-it/resolver.js"
                }
              }""";
    private static final String TEMPLATE = """
            {"Resources": {
              "ApiA": {"Type": "AWS::AppSync::GraphQLApi",
                "Properties": {"Name": "move-a-%1$s", "AuthenticationType": "API_KEY"}},
              "ApiB": {"Type": "AWS::AppSync::GraphQLApi",
                "Properties": {"Name": "move-b-%1$s", "AuthenticationType": "API_KEY"}},
              "SharedDsA": {"Type": "AWS::AppSync::DataSource",
                "Properties": {"ApiId": {"Fn::GetAtt": ["ApiA", "ApiId"]}, "Name": "shared", "Type": "NONE"}},
              "SharedDsB": {"Type": "AWS::AppSync::DataSource",
                "Properties": {"ApiId": {"Fn::GetAtt": ["ApiB", "ApiId"]}, "Name": "shared", "Type": "NONE"}},
              "MovedDs": {"Type": "AWS::AppSync::DataSource", %3$s
                "Properties": {"ApiId": {"Fn::GetAtt": ["%2$s", "ApiId"]}, "Name": "moved", "Type": "NONE"}},
              "RenamedDs": {"Type": "AWS::AppSync::DataSource", %3$s
                "Properties": {"ApiId": {"Fn::GetAtt": ["ApiA", "ApiId"]}, "Name": "%4$s", "Type": "NONE"}},
              "MovedFn": {"Type": "AWS::AppSync::FunctionConfiguration", %3$s
                "Properties": {"ApiId": {"Fn::GetAtt": ["%2$s", "ApiId"]}, "Name": "movedFn",
                  "DataSourceName": "shared", "FunctionVersion": "2018-05-29",
                  "RequestMappingTemplate": "{}", "ResponseMappingTemplate": "{}"},
                "DependsOn": ["SharedDsA", "SharedDsB"]},
              "MovedResolver": {"Type": "AWS::AppSync::Resolver", %3$s
                "Properties": {"ApiId": {"Fn::GetAtt": ["%2$s", "ApiId"]}, "TypeName": "Query", "FieldName": "moved",
                  "DataSourceName": "shared", "RequestMappingTemplate": "{}", "ResponseMappingTemplate": "{}"},
                "DependsOn": ["SharedDsA", "SharedDsB"]},
              "RenamedResolver": {"Type": "AWS::AppSync::Resolver", %3$s
                "Properties": {"ApiId": {"Fn::GetAtt": ["ApiA", "ApiId"]}, "TypeName": "Query", "FieldName": "%5$s",
                  "DataSourceName": "shared", "RequestMappingTemplate": "{}", "ResponseMappingTemplate": "{}"},
                "DependsOn": ["SharedDsA"]},
              "MovedKey": {"Type": "AWS::AppSync::ApiKey", %3$s
                "Properties": {"ApiId": {"Fn::GetAtt": ["%2$s", "ApiId"]}, "Description": "moved key"}}%6$s
            },
            "Outputs": {
              "ApiA": {"Value": {"Fn::GetAtt": ["ApiA", "ApiId"]}},
              "ApiB": {"Value": {"Fn::GetAtt": ["ApiB", "ApiId"]}}
            }}
            """;

    private final String suffix = Long.toString(System.nanoTime(), 36);
    private final String stackName = "cfn-appsync-move-" + suffix;
    private final List<String> stacks = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            for (String stack : stacks) {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    private String template(String api, String policy, String dataSourceName, String field, String extra) {
        return TEMPLATE.formatted(suffix, api, policy, dataSourceName, field, extra);
    }

    @Test
    void aMovedAndRenamedEntityLeavesOnlyItsNewHomeOnceTheUpdateCommits() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             AppSyncClient appSync = AwsTestClients.create(AppSyncClient.builder(), "test", Region.US_EAST_1)) {
            stacks.add(stackName);
            Stack created = CfnStackWaits.createStack(cfn, stackName, template("ApiA", "", "before", "fieldBefore", ""),
                    "CREATE_COMPLETE");
            String apiA = CfnStackWaits.output(created, "ApiA");
            String apiB = CfnStackWaits.output(created, "ApiB");
            assertEquals(Set.of("shared", "moved", "before"), dataSources(appSync, apiA));
            assertEquals(Set.of("movedFn"), functions(appSync, apiA));
            assertEquals(Set.of("moved", "fieldBefore"), resolvers(appSync, apiA));
            assertEquals(1, keyIds(appSync, apiA).size());
            assertEquals(Set.of(), keyIds(appSync, apiB));

            CfnStackWaits.updateStack(cfn, stackName, template("ApiB", "", "after", "fieldAfter", ""),
                    "UPDATE_COMPLETE");

            // Catches: the replaced data source, function or resolver staying behind in the API it left.
            assertEquals(Set.of("shared", "after"), dataSources(appSync, apiA));
            assertEquals(Set.of(), functions(appSync, apiA));
            assertEquals(Set.of("fieldAfter"), resolvers(appSync, apiA));
            assertEquals(Set.of("shared", "moved"), dataSources(appSync, apiB));
            assertEquals(Set.of("movedFn"), functions(appSync, apiB));
            assertEquals(Set.of("moved"), resolvers(appSync, apiB));
            // Catches: the old API key still opening the API it left, a credential nothing owns any more.
            assertEquals(Set.of(), keyIds(appSync, apiA));
            assertEquals(1, keyIds(appSync, apiB).size());
        }
    }

    @Test
    void aRolledBackMoveDeletesTheNewEntitiesAndKeepsTheOldOnes() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             AppSyncClient appSync = AwsTestClients.create(AppSyncClient.builder(), "test", Region.US_EAST_1)) {
            stacks.add(stackName);
            Stack created = CfnStackWaits.createStack(cfn, stackName, template("ApiA", "", "before", "fieldBefore", ""),
                    "CREATE_COMPLETE");
            String apiA = CfnStackWaits.output(created, "ApiA");
            String apiB = CfnStackWaits.output(created, "ApiB");
            String functionBefore = functionIds(appSync, apiA).iterator().next();
            Set<String> keysBefore = keyIds(appSync, apiA);
            assertEquals(1, keysBefore.size());

            CfnStackWaits.updateStack(cfn, stackName,
                    template("ApiB", "", "after", "fieldAfter", FAILING_RESOLVER), "UPDATE_ROLLBACK_COMPLETE");

            // Catches: an entity the failed update created staying behind, or the old one being deleted and the
            // stack ending on an entity that no longer exists.
            assertEquals(Set.of("shared", "moved", "before"), dataSources(appSync, apiA));
            assertEquals(Set.of(functionBefore), functionIds(appSync, apiA));
            assertEquals(Set.of("moved", "fieldBefore"), resolvers(appSync, apiA));
            assertEquals(Set.of("shared"), dataSources(appSync, apiB));
            assertEquals(Set.of(), functions(appSync, apiB));
            assertEquals(Set.of(), resolvers(appSync, apiB));
            // Catches: the rolled-back key being deleted with the update's, which left the API with no key
            // for the clients that hold it, or the new API keeping the key the failed update minted.
            assertEquals(keysBefore, keyIds(appSync, apiA));
            assertEquals(Set.of(), keyIds(appSync, apiB));
        }
    }

    @Test
    void aMovedAndRenamedEntityUnderRetainKeepsItsOldHome() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             AppSyncClient appSync = AwsTestClients.create(AppSyncClient.builder(), "test", Region.US_EAST_1)) {
            stacks.add(stackName);
            String retain = "\"UpdateReplacePolicy\": \"Retain\",";
            Stack created = CfnStackWaits.createStack(cfn, stackName,
                    template("ApiA", retain, "before", "fieldBefore", ""), "CREATE_COMPLETE");
            String apiA = CfnStackWaits.output(created, "ApiA");
            String apiB = CfnStackWaits.output(created, "ApiB");

            CfnStackWaits.updateStack(cfn, stackName, template("ApiB", retain, "after", "fieldAfter", ""),
                    "UPDATE_COMPLETE");

            // Catches: Retain being ignored for an entity an update moved, which deleted it anyway.
            assertEquals(Set.of("shared", "moved", "before", "after"), dataSources(appSync, apiA));
            assertEquals(Set.of("movedFn"), functions(appSync, apiA));
            assertEquals(Set.of("moved", "fieldBefore", "fieldAfter"), resolvers(appSync, apiA));
            assertEquals(Set.of("shared", "moved"), dataSources(appSync, apiB));
            assertEquals(Set.of("movedFn"), functions(appSync, apiB));
            assertEquals(Set.of("moved"), resolvers(appSync, apiB));
            assertEquals(1, keyIds(appSync, apiA).size());
            assertEquals(1, keyIds(appSync, apiB).size());
        }
    }

    private static Set<String> keyIds(AppSyncClient appSync, String apiId) {
        Set<String> ids = new TreeSet<>();
        for (ApiKey key : appSync.listApiKeys(request -> request.apiId(apiId)).apiKeys()) {
            ids.add(key.id());
        }
        return ids;
    }

    private static Set<String> dataSources(AppSyncClient appSync, String apiId) {
        Set<String> names = new TreeSet<>();
        for (DataSource dataSource : appSync.listDataSources(request -> request.apiId(apiId)).dataSources()) {
            names.add(dataSource.name());
        }
        return names;
    }

    private static Set<String> functions(AppSyncClient appSync, String apiId) {
        Set<String> names = new TreeSet<>();
        for (FunctionConfiguration function : appSync.listFunctions(request -> request.apiId(apiId)).functions()) {
            names.add(function.name());
        }
        return names;
    }

    private static Set<String> functionIds(AppSyncClient appSync, String apiId) {
        Set<String> ids = new TreeSet<>();
        for (FunctionConfiguration function : appSync.listFunctions(request -> request.apiId(apiId)).functions()) {
            ids.add(function.functionId());
        }
        return ids;
    }

    private static Set<String> resolvers(AppSyncClient appSync, String apiId) {
        Set<String> fields = new TreeSet<>();
        for (Resolver resolver : appSync.listResolvers(request -> request.apiId(apiId).typeName("Query")).resolvers()) {
            fields.add(resolver.fieldName());
        }
        return fields;
    }
}
