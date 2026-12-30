package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Account;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Grant;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.HandlerRequest;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Need;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Work;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CfnHandlerRequestsTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "111111111111";

    @Test
    void aHandlerHasTheCallItMakesAndThePropertiesNamingItsResource() {
        assertEquals(Optional.of(new HandlerRequest("s3:CreateBucket", Map.of("Bucket", "BucketName"),
                Map.of("BucketNamespace", "BucketNamespace"), List.of("BucketName"), List.of("BucketName"), null)),
                CfnHandlerRequests.of("AWS::S3::Bucket", Handler.CREATE));
        assertEquals(Optional.of(new HandlerRequest("sqs:DeleteQueue", Map.of("QueueUrl", "QueueUrl"), Map.of(),
                List.of(), List.of("QueueUrl"), "Sqs")),
                CfnHandlerRequests.of("AWS::SQS::Queue", Handler.DELETE));
    }

    @Test
    void aCreateHasTheMembersItsConditionKeysReadAndTheNameARequestMaySet() {
        assertEquals(Map.of("AlarmActions[]", "AlarmActions"),
                CfnHandlerRequests.of("AWS::CloudWatch::Alarm", Handler.CREATE).orElseThrow().conditions());
        assertEquals(Map.of("name", "StateMachineName"), CfnHandlerRequests
                .of("AWS::StepFunctions::StateMachine", Handler.CREATE).orElseThrow().members());
        assertEquals(List.of("LogStreamName"),
                CfnHandlerRequests.of("AWS::Logs::LogStream", Handler.CREATE).orElseThrow().generated());
    }

    @Test
    void aTypeWhoseHandlerAccountsForAWithheldCallHasItsClientAndStatus() {
        assertEquals(Optional.of(new Account("CloudWatchLogs", 400)),
                CfnHandlerRequests.account("AWS::Logs::LogStream"));
        assertEquals(Optional.empty(), CfnHandlerRequests.account("AWS::SQS::Queue"));
    }

    @Test
    void aHandlerThatMakesSeveralCallsOrIsNotPublishedHasNone() {
        assertEquals(Optional.empty(), CfnHandlerRequests.of("AWS::Kinesis::Stream", Handler.CREATE));
        assertEquals(Optional.empty(), CfnHandlerRequests.of("AWS::EC2::VPC", Handler.CREATE));
    }

    @ParameterizedTest
    @CsvSource({
            "AWS::S3::Bucket, CREATE, arn:aws:s3:::v",
            "AWS::S3::Bucket, DELETE, arn:aws:s3:::v",
            "AWS::SQS::Queue, CREATE, arn:aws:sqs:us-east-1:111111111111:v",
            "AWS::SNS::Topic, CREATE, arn:aws:sns:us-east-1:111111111111:v",
            "AWS::SSM::Parameter, CREATE, arn:aws:ssm:us-east-1:111111111111:parameter/v",
            "AWS::SSM::Parameter, DELETE, arn:aws:ssm:us-east-1:111111111111:parameter/v",
            "AWS::DynamoDB::Table, CREATE, arn:aws:dynamodb:us-east-1:111111111111:table/v",
            "AWS::DynamoDB::Table, DELETE, arn:aws:dynamodb:us-east-1:111111111111:table/v",
            "AWS::CloudWatch::Alarm, CREATE, arn:aws:cloudwatch:us-east-1:111111111111:alarm:v",
            "AWS::CloudWatch::Alarm, DELETE, arn:aws:cloudwatch:us-east-1:111111111111:alarm:v",
            "AWS::Logs::LogGroup, CREATE, arn:aws:logs:us-east-1:111111111111:log-group:v",
            "AWS::Logs::LogStream, CREATE, arn:aws:logs:us-east-1:111111111111:log-group:v:log-stream:v",
            "AWS::Logs::LogGroup, LIST, arn:aws:logs:us-east-1:111111111111:log-group::log-stream:",
            "AWS::Logs::LogStream, LIST, arn:aws:logs:us-east-1:111111111111:log-group:v",
            "AWS::Logs::Destination, CREATE, arn:aws:logs:us-east-1:111111111111:destination:v",
            "AWS::Scheduler::ScheduleGroup, CREATE, arn:aws:scheduler:us-east-1:111111111111:schedule-group/v",
            "AWS::StepFunctions::StateMachine, CREATE, arn:aws:states:us-east-1:111111111111:stateMachine:v",
            "AWS::AppConfig::Application, CREATE, *"})
    void aRequestIsCheckedOnTheResourceItsPropertiesName(String type, Handler handler, String resource) {
        assertEquals(List.of(resource), checkedResources(type, handler));
    }

    @Test
    void aRequestNamingAResourceInsideAnotherIsCheckedOnBoth() {
        String application = "arn:aws:appconfig:us-east-1:111111111111:application/v";

        assertEquals(List.of(application, application + "/environment/v"),
                checkedResources("AWS::AppConfig::Environment", Handler.DELETE));
    }

    /** The resources the handler's call is checked on, each member of the request being {@code v}. */
    private static List<String> checkedResources(String type, Handler handler) {
        HandlerRequest request = CfnHandlerRequests.of(type, handler).orElseThrow();
        ObjectNode body = JacksonConfig.jsonMapper().createObjectNode();
        for (String member : request.members().keySet()) {
            if (member.endsWith("[]")) {
                body.putArray(member.substring(0, member.length() - 2)).add("v");
            } else {
                body.put(member, "v");
            }
        }

        List<RequestChecks.Check> checks = RequestChecks.of(request.call(), body, "aws", REGION, ACCOUNT, null,
                new PassedRoleLookups(null, List.of()));
        for (RequestChecks.Check check : checks) {
            assertEquals(request.call(), check.action());
        }
        return checks.stream().map(RequestChecks.Check::resource).toList();
    }

    @Test
    void aWorkNeedsTheActionsAHandlerCannotDoWithout() {
        assertEquals(List.of(new Need("s3tables:DeleteTableBucket", "s3tables:DeleteTableBucket",
                Map.of("tableBucketARN", "TableBucketARN"), Map.of(), Map.of(), List.of(), null, Map.of(), Map.of(),
                false, false, null, null, false, List.of(), List.of(), Map.of())),
                CfnHandlerRequests.needs("AWS::S3Tables::TableBucket", Work.DELETE));
        assertEquals(List.of("wafv2:TagResource"),
                CfnHandlerRequests.needs("AWS::WAFv2::IPSet", Work.TAG).stream().map(Need::action).toList());
        assertEquals(List.of("wafv2:UntagResource"),
                CfnHandlerRequests.needs("AWS::WAFv2::IPSet", Work.UNTAG).stream().map(Need::action).toList());
        assertEquals(List.of(true),
                CfnHandlerRequests.needs("AWS::WAFv2::IPSet", Work.CREATE).stream().map(Need::requestTags).toList());
        assertEquals(new Need("apigateway:SetWebACL", null, Map.of(), Map.of(), Map.of(), List.of(), null, Map.of(),
                        Map.of(), false, false, "ResourceArn", null, false, List.of(), List.of(), Map.of()),
                CfnHandlerRequests.needs("AWS::WAFv2::WebACLAssociation", Work.DELETE).stream()
                        .filter(need -> need.action().startsWith("apigateway:")).findFirst().orElseThrow());
        assertEquals(List.of(Map.of("ResourceType", "PatchBaseline")),
                CfnHandlerRequests.needs("AWS::SSM::PatchBaseline", Work.TAG).stream().map(Need::fixed).toList());
        assertEquals(List.of(), CfnHandlerRequests.needs("AWS::S3Tables::Namespace", Work.UPDATE));
        assertEquals(List.of(), CfnHandlerRequests.needs("Custom::Thing", Work.CREATE));
    }

    @Test
    void aChangeOfAPropertyNeedsTheActionsThatWriteItOrAnyOfTheUpdateWhereAwsSaysNone() {
        assertEquals(List.of("lambda:UpdateFunctionCode"), writing("AWS::Lambda::Function", "Code", Grant.GIVE));
        assertEquals(List.of("lambda:UpdateFunctionConfiguration"),
                writing("AWS::Lambda::Function", "Role", Grant.TAKE));
        assertEquals(List.of("kms:EnableKey"), writing("AWS::KMS::Key", "Enabled", Grant.GIVE));
        assertEquals(List.of("kms:EnableKey", "kms:DisableKey"), writing("AWS::KMS::Key", "Enabled", Grant.TAKE));
        assertEquals(List.of("kms:DisableKey"), writing("AWS::KMS::Key", "Enabled", Grant.DROP));
        for (Grant grant : List.of(Grant.GIVE, Grant.TAKE)) {
            assertEquals(List.of("codebuild:UpdateProject"), writing("AWS::CodeBuild::Project", "Tags", grant));
        }
        String instances = "StackInstancesGroup";
        String stackSet = "AWS::CloudFormation::StackSet";
        assertEquals(List.of("cloudformation:CreateStackInstances", "cloudformation:UpdateStackInstances"),
                writing(stackSet, instances, Grant.GIVE));
        assertTrue(writing(stackSet, instances, Grant.DROP).contains("cloudformation:DeleteStackInstances"));
        List<String> any = CfnHandlerRequests.needs("AWS::GuardDuty::Member", Work.UPDATE).stream().map(Need::action)
                .toList();
        assertTrue(any.size() > 1);
        for (Grant grant : List.of(Grant.GIVE, Grant.TAKE, Grant.DROP)) {
            assertEquals(any, writing("AWS::GuardDuty::Member", "Status", grant));
        }
        assertEquals(List.of(), writing("Custom::Thing", "Name", Grant.GIVE));
        assertEquals(Map.of(), CfnHandlerRequests.creating("Custom::Thing"));
    }

    @Test
    void aPolicyThatTheUpdateItselfGivesIsWrittenBesideTheActionForIt() {
        String template = "AWS::ECR::RepositoryCreationTemplate";
        assertTrue(CfnHandlerRequests.writtenBeside(template, "RepositoryPolicy"));
        assertEquals(List.of("ecr:UpdateRepositoryCreationTemplate"),
                writing(template, "RepositoryPolicy", Grant.GIVE));
        assertTrue(CfnHandlerRequests.writtenBeside("AWS::ApiGateway::RestApi", "Policy"));
        assertEquals(List.of("apigateway:PATCH"), writing("AWS::ApiGateway::RestApi", "Policy", Grant.TAKE));
        // SetRepositoryPolicy is the request that gives a repository its policy.
        assertFalse(CfnHandlerRequests.writtenBeside("AWS::ECR::Repository", "RepositoryPolicyText"));
        assertFalse(CfnHandlerRequests.writtenBeside("AWS::DynamoDB::Table", "ResourcePolicy"));
        assertFalse(CfnHandlerRequests.writtenBeside("Custom::Thing", "Policy"));
    }

    /** A part that takes an action only when the resource is made is written with the rest of its property later. */
    @Test
    void onlyAPartWithAnActionOfItsOwnOnAnUpdateIsToldFromItsProperty() {
        assertEquals(Set.of(), CfnHandlerRequests.parts("AWS::CodeBuild::Project", "Triggers"));
        assertFalse(CfnHandlerRequests.grants("AWS::CodeBuild::Project", "Triggers/Webhook"));
        assertEquals(Set.of("StreamSpecification/ResourcePolicy"),
                CfnHandlerRequests.parts("AWS::DynamoDB::Table", "StreamSpecification"));
        assertTrue(CfnHandlerRequests.grants("AWS::DynamoDB::Table", "StreamSpecification/ResourcePolicy"));
    }

    private static List<String> writing(String resourceType, String property, Grant grant) {
        return CfnHandlerRequests.writing(resourceType, property, grant).stream().map(Need::action).toList();
    }

    @Test
    void anIdentifierGivesItsPropertiesTogetherWithWhatTheResourceIsKnownBy() {
        List<String> properties = CfnHandlerRequests.identifier("AWS::WAFv2::IPSet");

        assertEquals(Map.of("Name", "office", "Id", "a1", "Scope", "REGIONAL"),
                CfnHandlerRequests.identified(properties, "office|a1|REGIONAL", null));
        assertEquals(Map.of("LogGroupName", "a|b", "LogStreamName", "c"), CfnHandlerRequests.identified(
                List.of("LogGroupName", "LogStreamName"), "c", object().put("LogGroupName", "a|b")));
        assertEquals(Map.of(), CfnHandlerRequests.identified(properties, "office", null));
        assertEquals(Map.of("ClientId", "c1"), CfnHandlerRequests.identified(List.of("UserPoolId", "ClientId"), "c1",
                object().put("ClientId", "c1")));
    }

    @Test
    void anIdTheServiceAssignsIsNotTakenFromWhatTheResourceWasMadeWith() {
        assertEquals(Map.of("ApplicationId", "app", "EnvironmentId", "mine"), CfnHandlerRequests.identified(
                "AWS::AppConfig::Environment", "mine", object().put("ApplicationId", "app").put("EnvironmentId", "other")));
        assertEquals(Map.of("TopicArn", "arn:aws:sns:us-east-1:111111111111:mine"), CfnHandlerRequests.identified(
                "AWS::SNS::Topic", "arn:aws:sns:us-east-1:111111111111:mine",
                object().put("TopicArn", "arn:aws:sns:us-east-1:111111111111:other")));
    }

    /** AWS's schema has the name of a placement group as read-only, and a template gives it all the same. */
    @ParameterizedTest
    @CsvSource({"AWS::EC2::PlacementGroup, GroupName, true",
            "AWS::ElastiCache::ParameterGroup, CacheParameterGroupName, true",
            "AWS::Redshift::ClusterSubnetGroup, ClusterSubnetGroupName, true",
            "AWS::ElasticBeanstalk::ConfigurationTemplate, TemplateName, true",
            "AWS::EC2::SubnetNetworkAclAssociation, AssociationId, false", "AWS::MSK::ServerlessCluster, Arn, false",
            "AWS::EC2::EIP, AllocationId, false", "AWS::EC2::EIP, PublicIp, false"})
    void aNameTheResourceGetsFromItsTemplateIsReadFromIt(String type, String property, boolean read) {
        ObjectNode properties = object().put(property, "one").put("Tags", "kept");

        JsonNode settable = CfnHandlerRequests.settable(type, properties);

        assertEquals(read, settable.has(property));
        assertTrue(settable.has("Tags") && properties.has(property), "the template itself was changed");
    }

    @Test
    void aBodyHasAMemberInsideAStructureAndOneOfAListAndLeavesOutWhatHasNoValue() {
        ObjectNode values = object().put("ResourceArn", "arn:acl").put("Name", "thing");
        values.putArray("Groups").add("one").add("two");

        assertEquals(JacksonConfig.jsonMapper().readTree(
                "{\"LoggingConfiguration\": {\"ResourceArn\": \"arn:acl\"}, \"Names\": [\"thing\"],"
                        + "\"GroupIds\": [\"one\", \"two\"]}"),
                CfnHandlerRequests.body(Map.of("LoggingConfiguration.ResourceArn", "ResourceArn", "Names[]", "Name",
                        "GroupIds[]", "Groups", "Scope", "Scope"), values::get));
    }

    @Test
    void aBodyHasTheMembersOfAListsStructureInItsOnlyEntry() {
        ObjectNode values = object().put("RuleArn", "arn:rule").put("Priority", "4");

        assertEquals(JacksonConfig.jsonMapper().readTree(
                "{\"RulePriorities\": [{\"RuleArn\": \"arn:rule\", \"Priority\": \"4\"}]}"),
                CfnHandlerRequests.body(Map.of("RulePriorities[].RuleArn", "RuleArn", "RulePriorities[].Priority",
                        "Priority"), values::get));
    }

    @Test
    void aBodyHasTheMembersOfEachStructureOfAMapUnderItsKeyAndOfAListAtItsPlace() {
        JsonNode values = JacksonConfig.jsonMapper().readTree("""
                {"Actions": {"stop.all": {"ActionId": "stop"}, "none": {"Description": "d"}},
                 "Parts": [{"Kind": "k"}, {"Others": [{"Id": "one"}, {"Id": "two"}]}]}""");

        assertEquals(JacksonConfig.jsonMapper().readTree("""
                {"set": {"actions": {"stop.all": {"actionId": "stop"}, "none": {}}},
                 "parts": [{}, {"others": [{"id": "one"}, {"id": "two"}]}]}"""),
                CfnHandlerRequests.body(Map.of("set.actions{}.actionId", "Actions{}/ActionId",
                        "parts[].others[].id", "Parts[]/Others[]/Id", "gone[].id", "Gone[]/Id"),
                        CfnPropertyValues.given(values, UnaryOperator.identity())));
    }

    private static ObjectNode object() {
        return JacksonConfig.jsonMapper().createObjectNode();
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{}",
            "{\"types\": {\"AWS::Test::Thing\": {\"operations\": {}, \"identifier\": [\"Id\"]}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"identifier\": [\"Id\"], \"needs\": {\"create\": []}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"identifier\": [\"Id\"], \"needs\": {\"read\": "
                    + "[{\"action\": \"test:Get\"}]}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"identifier\": [\"Id\"], \"needs\": {\"create\": "
                    + "[{\"call\": \"test:Create\"}]}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"identifier\": [\"Id\"], \"needs\": {\"create\": "
                    + "[{\"action\": \"test:Create\", \"requestTags\": \"yes\"}]}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"identifier\": [\"Id\"], \"needs\": {\"update\": "
                    + "[{\"action\": \"test:Set\"}]}, \"writes\": {\"test:Put\": [\"Name\"]}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"identifier\": [\"Id\"], \"needs\": {\"update\": "
                    + "[{\"action\": \"test:Set\"}]}, \"beside\": [\"Policy\"]}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"operations\": {\"create\": {\"call\": \"test:Create\", "
                    + "\"members\": {}}}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"identifier\": [\"Id\"], \"operations\": {\"invoke\": "
                    + "{\"call\": \"test:Create\", \"members\": {}}}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"identifier\": [\"Id\"], \"operations\": {\"create\": "
                    + "{\"call\": \"Create\", \"members\": {}}}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"identifier\": [\"Id\"], \"operations\": {\"create\": "
                    + "{\"call\": \"test:Create\"}}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"identifier\": [\"Id\"], \"operations\": {\"create\": "
                    + "{\"call\": \"test:Create\", \"members\": {\"Name\": 1}}}}}}",
            "{\"types\": {\"AWS::Test::Thing\": {\"identifier\": [\"Id\"], \"needs\": {\"update\": "
                    + "[{\"action\": \"test:PutRule\"}]}, \"removed\": [\"Rule\"]}}}"})
    void aMalformedTableFailsToLoad(String table) {
        assertThrows(IllegalStateException.class, () -> CfnHandlerRequests.vendored(
                new ByteArrayInputStream(table.getBytes(StandardCharsets.UTF_8))));
    }
}
