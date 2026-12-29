package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.DynamoDbEnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.refusalOf;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** An update needs an action that writes the property it changes: the right to change another one is not enough. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationUpdateActionIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String PASS = allow("iam:PassRole");

    @Test
    void aFunctionGetsOtherCodeOnlyFromWhoMayChangeItsCode() {
        String role = EnforcementFixtures.createLambdaRole(cleanup, port(), account);
        deploy("CreateStack", root, function(role, "one", 128, ""), "CREATE_COMPLETE");

        assertUpdateRefused(function(role, "two", 128, ""), "lambda:UpdateFunctionCode",
                allow("lambda:PutFunctionConcurrency", "lambda:UpdateFunctionConfiguration", "lambda:TagResource"));
        assertUpdateRefused(function(role, "one", 256, ""), "lambda:UpdateFunctionConfiguration",
                allow("lambda:PutFunctionConcurrency", "lambda:UpdateFunctionCode"));
        assertUpdateRefused(function(role, "two", 256, ""), "lambda:UpdateFunctionCode",
                allow("lambda:UpdateFunctionConfiguration"));

        // What allowed the change allows taking it back, and nothing else is asked for.
        String code = allow("lambda:UpdateFunctionCode");
        deploy("UpdateStack", caller(STACKS_ONLY, PASS, code),
                function(role, "two", 128, CfnStackWaits.failingResourceAfter("Function")),
                "UPDATE_ROLLBACK_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, PASS, code), function(role, "two", 128, ""), "UPDATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, PASS, allow("lambda:UpdateFunctionConfiguration")),
                function(role, "two", 256, ""), "UPDATE_COMPLETE");
        deleteStack(root);
    }

    @Test
    void aStackSetGetsAnotherTemplateOnlyFromWhoMayUpdateIt() {
        deploy("CreateStack", root, stackSet("SQS::Queue"), "CREATE_COMPLETE");

        assertUpdateRefused(stackSet("SNS::Topic"), "cloudformation:UpdateStackSet",
                "{\"Effect\": \"Deny\", \"Action\": \"cloudformation:UpdateStackSet\", \"Resource\": \"*\"}");

        deploy("UpdateStack", caller(STACKS_ONLY, PASS), stackSet("SNS::Topic"), "UPDATE_COMPLETE");
        deleteStack(root);
    }

    /** The request that gives a stack set other tags writes its template, its roles and its settings, too. */
    @Test
    void aStackSetGetsOtherTagsOnlyFromWhoMayUpdateIt() {
        String update = "cloudformation:UpdateStackSet";
        String notRed = """
                {"Effect": "Deny", "Action": "%s", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:RequestTag/team": "red"}}}""".formatted(update);
        deploy("CreateStack", root, stackSet("SQS::Queue"), "CREATE_COMPLETE");

        assertUpdateRefused(stackSet("SQS::Queue", team("blue")), update, statement("Deny", update, "*"));
        assertUpdateRefused(stackSet("SQS::Queue", team("red")), update, notRed);

        deploy("UpdateStack", caller(STACKS_ONLY, PASS, notRed), stackSet("SQS::Queue", team("blue")),
                "UPDATE_COMPLETE");
        deleteStack(root);
    }

    /** A policy on the tags of a request holds for those that an update gives or takes, and so does its rollback. */
    @Test
    void aQueueGetsAndLosesOnlyTheTagsItsCallerMayGiveAndTake() {
        String notRed = """
                {"Effect": "Deny", "Action": "sqs:TagQueue", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:RequestTag/team": "red"}}}""";
        String keepsTeam = """
                {"Effect": "Deny", "Action": "sqs:UntagQueue", "Resource": "*",
                 "Condition": {"ForAnyValue:StringEquals": {"aws:TagKeys": "team"}}}""";
        String all = allow("sqs:TagQueue", "sqs:UntagQueue");
        deploy("CreateStack", root, taggedQueue("blue"), "CREATE_COMPLETE");

        assertUpdateRefused(taggedQueue("red"), "sqs:TagQueue", all + "," + notRed);
        assertUpdateRefused(resource("AWS::SQS::Queue", ""), "sqs:UntagQueue", all + "," + keepsTeam);
        deploy("UpdateStack", caller(STACKS_ONLY, all, notRed, keepsTeam), taggedQueue("green"), "UPDATE_COMPLETE");

        deploy("UpdateStack", root, taggedQueue("red"), "UPDATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, all, notRed), taggedQueue("blue"), "sqs:TagQueue");
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    private static String taggedQueue(String team) {
        return resource("AWS::SQS::Queue", team(team).substring(2));
    }

    private static String team(String value) {
        return ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"" + value + "\"}]";
    }

    /** The handlers of these types send the whole update for a change of the tags alone, too. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::Amplify::App | amplify:UpdateApp | "Name": "one"
            AWS::Amplify::Branch | amplify:UpdateBranch | "BranchName": "main"
            AWS::AmplifyUIBuilder::Component | amplifyuibuilder:UpdateComponent | "EnvironmentName": "staging", "Name": "One", "ComponentType": "Text", "Properties": {}, "Variants": [], "Overrides": {}, "BindingProperties": {}
            AWS::AmplifyUIBuilder::Form | amplifyuibuilder:UpdateForm | "EnvironmentName": "staging", "Name": "One", "DataType": {"DataSourceType": "DataStore", "DataTypeName": "Post"}, "FormActionType": "create", "SchemaVersion": "1.0", "Fields": {}, "Style": {}, "SectionalElements": {}
            AWS::AmplifyUIBuilder::Theme | amplifyuibuilder:UpdateTheme | "EnvironmentName": "staging", "Name": "One", "Values": []
            """)
    void anAmplifyResourceGetsOtherTagsOnlyFromWhoMayUpdateIt(String type, String update, String properties) {
        String service = update.substring(0, update.indexOf(':'));
        String tag = service + ":TagResource";
        String tags = "amplify".equals(service) ? team("red") : ", \"Tags\": {\"team\": \"red\"}";
        deploy("CreateStack", root, amplify(type, properties), "CREATE_COMPLETE");

        assertUpdateRefused(amplify(type, properties + tags), update, allow(tag));

        deploy("UpdateStack", caller(STACKS_ONLY, allow(tag, update)), amplify(type, properties + tags),
                "UPDATE_COMPLETE");
        deleteStack(root);
    }

    private static String amplify(String type, String properties) {
        return "AWS::Amplify::App".equals(type) ? resource(type, properties) : """
                {"Resources": {"App": {"Type": "AWS::Amplify::App", "Properties": {"Name": "one"}},
                  "Resource": {"Type": "%s", "Properties": {"AppId": {"Fn::GetAtt": ["App", "AppId"]}, %s}}}}"""
                .formatted(type, properties);
    }

    @Test
    void theInstancesOfAStackSetChangeWithoutAnUpdateOfTheStackSet() {
        EnforcementFixtures.createRole(cleanup, port(), account, "/", "AWSCloudFormationStackSetExecutionRole",
                policyOf(statement("Allow", "*", "*")));
        deploy("CreateStack", root, stackSet("SQS::Queue", inRegions("\"us-east-1\"")), "CREATE_COMPLETE");
        String owner = auth(account, "cloudformation");
        EnforcementFixtures.query(port(), owner, "UpdateStackSet", "StackSetName", "set-" + suffix,
                "UsePreviousTemplate", "true", "Description", "outside").statusCode(200);

        deploy("UpdateStack", caller(STACKS_ONLY, PASS, statement("Deny", "cloudformation:UpdateStackSet", "*")),
                stackSet("SQS::Queue", inRegions("\"us-east-1\", \"eu-west-1\"")), "UPDATE_COMPLETE");

        EnforcementFixtures.query(port(), owner, "ListStackInstances", "StackSetName", "set-" + suffix)
                .statusCode(200).body(containsString("<Region>eu-west-1</Region>"));
        EnforcementFixtures.query(port(), owner, "DescribeStackSet", "StackSetName", "set-" + suffix)
                .statusCode(200).body(containsString("<Description>outside</Description>"));
        deleteStack(root);
    }

    private String inRegions(String regions) {
        return ", \"StackInstancesGroup\": [{\"DeploymentTargets\": {\"Accounts\": [\"" + account
                + "\"]}, \"Regions\": [" + regions + "]}]";
    }

    /** A project has no action for its tags alone: the update of the project writes them. */
    @Test
    void aProjectGetsItsTagsOnlyFromWhoMayUpdateIt() {
        String tagged = project(", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]");
        String[] others = {"codebuild:CreateWebhook", "codebuild:DeleteWebhook", "codebuild:UpdateWebhook",
            "codebuild:UpdateProjectVisibility"};
        deploy("CreateStack", root, project(""), "CREATE_COMPLETE");

        assertUpdateRefused(tagged, "codebuild:UpdateProject on", allow(others));
        String update = allow("codebuild:UpdateProject");
        deploy("UpdateStack", caller(STACKS_ONLY, PASS, update), tagged, "UPDATE_COMPLETE");
        assertUpdateRefused(project(""), "codebuild:UpdateProject on", allow(others));
        deploy("UpdateStack", caller(STACKS_ONLY, PASS, update), project(""), "UPDATE_COMPLETE");
        deleteStack(root);
    }

    private String project(String more) {
        return """
                {"Resources": {"Project": {"Type": "AWS::CodeBuild::Project", "Properties": {
                  "Name": "p-%s", "ServiceRole": "arn:aws:iam::%s:role/build", "Artifacts": {"Type": "NO_ARTIFACTS"},
                  "Source": {"Type": "NO_SOURCE", "BuildSpec": "version: 0.2"},
                  "Environment": {"Type": "LINUX_CONTAINER", "ComputeType": "BUILD_GENERAL1_SMALL",
                    "Image": "busybox"}%s}}}}""".formatted(suffix, account, more);
    }

    /** The policy of a table's stream says who reads its changes, whoever may set up the stream. */
    @Test
    void aStreamGetsAPolicyOnlyFromWhoMayGiveItOne() {
        String shared = """
                , "ResourcePolicy": {"PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                  "Principal": {"AWS": "arn:aws:iam::%s:root"}, "Action": "dynamodb:GetRecords", "Resource": "*"}]}}"""
                .formatted(account);
        deploy("CreateStack", root, table("", ""), "CREATE_COMPLETE");

        assertUpdateRefused(table(shared, ""), "dynamodb:PutResourcePolicy",
                allow("dynamodb:UpdateTable", "dynamodb:DeleteResourcePolicy"));

        Map<String, String> sharer = caller(STACKS_ONLY, allow("dynamodb:PutResourcePolicy"));
        Map<String, String> remover = caller(STACKS_ONLY, allow("dynamodb:DeleteResourcePolicy"));
        assertUndoRefused(sharer, "Table", table(shared, ""), "dynamodb:DeleteResourcePolicy");
        continueRollback(remover, "UPDATE_ROLLBACK_COMPLETE");
        deploy("UpdateStack", sharer, table(shared, ""), "UPDATE_COMPLETE");
        assertUpdateRefused(table("", ""), "dynamodb:DeleteResourcePolicy",
                allow("dynamodb:UpdateTable", "dynamodb:PutResourcePolicy"));
        deploy("UpdateStack", remover, table("", ""), "UPDATE_COMPLETE");
        deleteStack(root);
    }

    /** The request that updates the resource gives its policy, so who may only say who uses it may not make that. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::ECR::RepositoryCreationTemplate | ecr:UpdateRepositoryCreationTemplate | ecr:SetRepositoryPolicy | "AppliedFor": ["REPLICATION"], "Prefix" | "RepositoryPolicy": "{\\"Version\\": \\"2012-10-17\\", \\"Statement\\": [{\\"Effect\\": \\"Allow\\", \\"Principal\\": \\"*\\", \\"Action\\": \\"ecr:BatchGetImage\\"}]}"
            AWS::ApiGateway::RestApi | apigateway:PATCH | apigateway:UpdateRestApiPolicy | "Name" | "Policy": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": "*", "Action": "execute-api:Invoke", "Resource": "*"}]}
            """)
    void aPolicyThatTheUpdateItselfGivesNeedsItsActionBesideThatOfTheUpdate(String type, String update, String give,
                                                                             String name, String policy) {
        String without = resource(type, name + ": \"" + stack + "\"");
        String with = resource(type, name + ": \"" + stack + "\", " + policy);
        deploy("CreateStack", root, without, "CREATE_COMPLETE");

        assertUpdateRefused(with, update, allow(give));
        assertUpdateRefused(with, give, allow(update));

        Map<String, String> permitted = caller(STACKS_ONLY, allow(update, give));
        deploy("UpdateStack", permitted, failingAfter("Resource", with), "UPDATE_ROLLBACK_COMPLETE");
        deploy("UpdateStack", permitted, with, "UPDATE_COMPLETE");
        assertUpdateRefused(without, update, allow(give));
        deleteStack(root);
    }

    /** A direct request that names an index is checked on the index alone, whatever is allowed on its table. */
    @ParameterizedTest
    @ValueSource(strings = {"Table", "GlobalTable"})
    void anIndexGetsContributorInsightsOnlyFromWhoMaySetThemOnTheIndex(String type) {
        String insights = "dynamodb:UpdateContributorInsights";
        String index = "arn:aws:dynamodb:us-east-1:" + account + ":table/orders-" + suffix + "/index/byId";
        String tables = allow("dynamodb:CreateTable", "dynamodb:UpdateTable", "dynamodb:DeleteTable") + ","
                + statement("Allow", insights, index.replace("/index/byId", ""));
        assertCreateRefused(caller(STACKS_ONLY, tables), indexed(type, true), insights, index);
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, tables), indexed(type, false), "CREATE_COMPLETE");
        assertUpdateRefused(indexed(type, true), insights, tables);
        // The first request that enables them has DynamoDB create their service-linked role as the caller.
        String role = "arn:aws:iam::" + account + ":role/aws-service-role/"
                + DynamoDbEnforcementFixtures.CONTRIBUTOR_INSIGHTS + "/"
                + DynamoDbEnforcementFixtures.CONTRIBUTOR_INSIGHTS_ROLE;
        assertUpdateRefused(indexed(type, true), "iam:CreateServiceLinkedRole",
                tables + "," + statement("Allow", insights, index));
        Map<String, String> permitted = caller(STACKS_ONLY, tables, statement("Allow", insights, index),
                statement("Allow", "iam:CreateServiceLinkedRole", role));
        deploy("UpdateStack", permitted, indexed(type, true), "UPDATE_COMPLETE");
        deleteStack(root);
    }

    private String indexed(String type, boolean insights) {
        String key = "\"KeySchema\": [{\"AttributeName\": \"id\", \"KeyType\": \"HASH\"}]";
        return resource("AWS::DynamoDB::" + type, """
                "TableName": "orders-%s", "BillingMode": "PAY_PER_REQUEST", %s,
                "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}],
                "GlobalSecondaryIndexes": [{"IndexName": "byId", %s, "Projection": {"ProjectionType": "ALL"}%s}]%s"""
                .formatted(suffix, key, key, "Table".equals(type) ? specification(insights) : "",
                        "Table".equals(type) ? "" : """
                        , "Replicas": [{"Region": "us-east-1", "GlobalSecondaryIndexes": [{"IndexName": "byId"%s}]}]"""
                                .formatted(specification(insights))));
    }

    private static String specification(boolean insights) {
        return ", \"ContributorInsightsSpecification\": {\"Enabled\": " + insights + "}";
    }

    private static String table(String policy, String more) {
        return """
                {"Resources": {"Table": {"Type": "AWS::DynamoDB::Table", "Properties": {
                  "BillingMode": "PAY_PER_REQUEST", "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}],
                  "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}],
                  "StreamSpecification": {"StreamViewType": "KEYS_ONLY"%s}}}%s}}""".formatted(policy, more);
    }

    private void assertUpdateRefused(String template, String action, String statement) {
        deploy("UpdateStack", caller(STACKS_ONLY, PASS, statement), template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString(refusalOf(action)));
    }

    private String function(String role, String code, int memory, String more) {
        return """
                {"Resources": {"Function": {"Type": "AWS::Lambda::Function", "Properties": {
                  "Runtime": "python3.13", "Handler": "index.handler", "Role": "%s", "MemorySize": %d,
                  "Code": {"ZipFile": "def handler(event, context): return '%s'"}}}%s}}"""
                .formatted(role, memory, code, more);
    }

    private String stackSet(String type) {
        return stackSet(type, "");
    }

    private String stackSet(String type, String more) {
        return """
                {"Resources": {"Set": {"Type": "AWS::CloudFormation::StackSet", "Properties": {
                  "StackSetName": "set-%s", "PermissionModel": "SELF_MANAGED",
                  "TemplateBody": "{\\"Resources\\": {\\"Made\\": {\\"Type\\": \\"AWS::%s\\"}}}"%s}}}}"""
                .formatted(suffix, type, more);
    }
}
