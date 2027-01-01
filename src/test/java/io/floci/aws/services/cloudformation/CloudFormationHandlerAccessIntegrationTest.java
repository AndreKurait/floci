package io.floci.aws.services.cloudformation;

import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.codebuild.CodeBuildRequests;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.Ec2Requests;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.elasticloadbalancing.ElasticLoadBalancingClient;
import software.amazon.awssdk.services.elasticloadbalancing.model.LoadBalancerDescription;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.AvailabilityZone;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetHealthStateEnum;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.GetFunctionUrlConfigResponse;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.floci.aws.core.common.AwsJson11Controller.CONTENT_TYPE_AWS_JSON_1_1;
import static io.floci.aws.testing.CfnStackWaits.refusalOf;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A stack without a role creates, changes and deletes only what the caller of the operation may. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationHandlerAccessIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String NO_GLOBAL_WEBHOOK = """
            ,{"Effect": "Deny", "Action": "codebuild:*", "Resource": "*",
              "Condition": {"StringEquals": {"codebuild:scopeConfiguration.scope": "GITHUB_GLOBAL"}}}""";
    private static final String NO_HTTP_LISTENER = """
            ,{"Effect": "Deny", "Action": "elasticloadbalancing:CreateLoadBalancerListeners", "Resource": "*",
              "Condition": {"ForAnyValue:StringEquals": {"elasticloadbalancing:ListenerProtocol": "HTTP"}}}""";
    private static final String TCP_LISTENER =
            "{\"Protocol\": \"TCP\", \"LoadBalancerPort\": \"81\", \"InstancePort\": \"8080\"}";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    @Inject
    CloudFormationService cloudFormation;

    @Inject
    AcmService acm;

    private final String stack = uniqueName("cfn-handler-");
    private final String user = uniqueName("deployer-");
    private CloudFormationClient deployer;
    private CloudFormationClient root;

    @BeforeEach
    void clients() {
        String key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        deployer = AwsTestClients.create(CloudFormationClient.builder(), key, Region.US_EAST_1);
        root = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
    }

    @AfterEach
    void deleteTheStack() {
        if (root.describeStacks().stacks().stream().anyMatch(found -> stack.equals(found.stackName()))) {
            CfnStackWaits.deleteStack(root, stack);
        }
        deployer.close();
        root.close();
    }

    @Test
    void aTableBucketIsCreatedChangedAndDeletedOnlyAsTheCallerMay() {
        String plain = tableBucket("");
        String encrypted = tableBucket(", \"EncryptionConfiguration\": {\"SSEAlgorithm\": \"AES256\"}");
        grant();
        CfnStackWaits.createStack(deployer, stack, plain, "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "s3tables:CreateTableBucket");
        CfnStackWaits.deleteStack(deployer, stack);

        grant("s3tables:CreateTableBucket");
        CfnStackWaits.createStack(deployer, stack, plain, "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, encrypted, "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "s3tables:PutTableBucketEncryption");

        grant("s3tables:PutTableBucketLogging");
        CfnStackWaits.updateStack(deployer, stack, encrypted, "UPDATE_ROLLBACK_COMPLETE");

        grant("s3tables:PutTableBucketEncryption");
        CfnStackWaits.updateStack(deployer, stack, encrypted, "UPDATE_COMPLETE");
        grant();
        CfnStackWaits.updateStack(deployer, stack, plain, "UPDATE_ROLLBACK_COMPLETE");
        deployer.deleteStack(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(deployer, stack, "DELETE_FAILED");
        assertReason("DELETE_FAILED", "s3tables:DeleteTableBucket");

        grant("s3tables:DeleteTableBucket");
        CfnStackWaits.deleteStack(deployer, stack);
    }

    /** What an update made and its caller may not delete stays behind, and the stack is back as it was. */
    @Test
    void anUpdateIsRolledBackThoughWhatItMadeMayNotBeDeleted() {
        String name = uniqueName("set-");
        grant("wafv2:CreateIPSet");
        CfnStackWaits.createStack(deployer, stack, ipSets(name, ""), "CREATE_COMPLETE");
        String before = physicalId();

        CfnStackWaits.updateStack(deployer, stack, ipSets(name + "-renamed", ipSet("Added", name + "-added")
                + CfnStackWaits.failingResourceAfter("Added")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(before, physicalId());
        assertEquals(2, reasons("DELETE_FAILED").filter(reason -> reason.contains("wafv2:DeleteIPSet")).count());
    }

    @Test
    void aReplacedResourceItsCallerMayNotDeleteStaysAndTheUpdateIsComplete() {
        String name = uniqueName("set-");
        grant("wafv2:CreateIPSet");
        CfnStackWaits.createStack(deployer, stack, ipSets(name, ""), "CREATE_COMPLETE");
        String before = physicalId();

        CfnStackWaits.updateStack(deployer, stack, ipSets(name + "-renamed", ""), "UPDATE_COMPLETE");

        assertTrue(physicalId().startsWith(name + "-renamed|"), this::physicalId);
        List<StackEvent> failed = events("DELETE_FAILED").toList();
        assertEquals(List.of(before), failed.stream().map(StackEvent::physicalResourceId).toList());
        assertTrue(failed.getFirst().resourceStatusReason().contains("wafv2:DeleteIPSet"), failed::toString);
    }

    /** An update deregisters the revision before it, with the right to that. */
    @Test
    void aJobDefinitionsRevisionItsCallerMayNotDeregisterStaysActiveAndTheUpdateIsComplete() {
        grant("batch:RegisterJobDefinition");
        CfnStackWaits.createStack(deployer, stack, jobDefinition("one"), "CREATE_COMPLETE");
        String before = physicalId("Job");

        CfnStackWaits.updateStack(deployer, stack, jobDefinition("two"), "UPDATE_COMPLETE");

        List<StackEvent> failed = events("DELETE_FAILED").toList();
        assertEquals(List.of(before), failed.stream().map(StackEvent::physicalResourceId).toList());
        assertReason("DELETE_FAILED", "batch:DeregisterJobDefinition");
        assertRevision(before, "ACTIVE");

        String second = physicalId("Job");
        grant("batch:RegisterJobDefinition", "batch:DeregisterJobDefinition");
        CfnStackWaits.updateStack(deployer, stack, jobDefinition("three"), "UPDATE_COMPLETE");

        assertRevision(second, "INACTIVE");
        assertRevision(physicalId("Job"), "ACTIVE");
    }

    private static String jobDefinition(String command) {
        return """
                {"Resources": {"Job": {"Type": "AWS::Batch::JobDefinition", "Properties": {"Type": "container",
                  "ContainerProperties": {"Image": "busybox", "Command": ["%s"], "ResourceRequirements": [
                    {"Type": "VCPU", "Value": "1"}, {"Type": "MEMORY", "Value": "128"}]}}}}}""".formatted(command);
    }

    private static void assertRevision(String arn, String status) {
        given().header("Authorization", auth(ACCOUNT, "batch")).contentType("application/json")
                .body("{\"jobDefinitions\": [\"" + arn + "\"]}").post("/v1/describejobdefinitions")
                .then().statusCode(200).body("jobDefinitions[0].status", equalTo(status));
    }

    /** CloudFormation makes no call for what an update leaves as it was, also not to undo it. */
    @Test
    void aSetDeletedOutsideTheStackIsMadeAgainOnlyByWhoMayCreateIt() {
        String name = uniqueName("set-");
        grant("wafv2:CreateIPSet");
        CfnStackWaits.createStack(deployer, stack, ipSets(name, ""), "CREATE_COMPLETE");
        String before = physicalId();
        String set = "\"Name\": \"%s\", \"Scope\": \"REGIONAL\", \"Id\": \"%s\"".formatted(name,
                before.split("\\|")[1]);
        waf("DeleteIPSet", "{%s, \"LockToken\": \"%s\"}".formatted(set,
                waf("GetIPSet", "{" + set + "}").getString("LockToken")));
        grant();

        CfnStackWaits.updateStack(deployer, stack, noted(ipSets(name, ""), 1), "UPDATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, noted(ipSets(name, CfnStackWaits.failingResourceAfter("Set")), 2),
                "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(before, physicalId());
        assertFalse(setNames().contains(name));

        String described = ipSets(name, "").replace("\"Scope\"", "\"Description\": \"d\", \"Scope\"");
        grant("wafv2:UpdateIPSet");
        CfnStackWaits.updateStack(deployer, stack, described, "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "wafv2:CreateIPSet");
        assertFalse(setNames().contains(name));

        grant("wafv2:UpdateIPSet", "wafv2:CreateIPSet");
        CfnStackWaits.updateStack(deployer, stack, described, "UPDATE_COMPLETE");
        assertTrue(setNames().contains(name));
    }

    /** A tag of the stack is one of the resource's, so it counts in a policy and takes the right to tag as well. */
    @Test
    void aTagPolicyHoldsForWhatAStackCreates() {
        String name = uniqueName("set-");
        String tagged = ipSets(name, "").replace("\"Scope\"",
                "\"Tags\": [{\"Key\": \"cost\", \"Value\": \"1\"}], \"Scope\"");
        String create = statement("Allow", "cloudformation:*", "*") + ","
                + statement("Allow", "wafv2:CreateIPSet", "*");
        String untagged = """
                ,{"Effect": "Deny", "Action": "wafv2:CreateIPSet", "Resource": "*",
                  "Condition": {"Null": {"aws:RequestTag/cost": "true"}}}""";
        grantStatements(create + untagged);

        CfnStackWaits.createStack(deployer, stack, ipSets(name, ""), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "wafv2:CreateIPSet");
        CfnStackWaits.deleteStack(root, stack);
        CfnStackWaits.createStack(deployer, stack, tagged, "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "wafv2:TagResource");
        CfnStackWaits.deleteStack(root, stack);
        assertFalse(setNames().contains(name));

        createWithStackTag(ipSets(name, ""), "cost", "1", "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "wafv2:TagResource");
        CfnStackWaits.deleteStack(root, stack);
        assertFalse(setNames().contains(name));

        grantStatements(create + untagged + "," + statement("Allow", "wafv2:TagResource", "*"));
        createWithStackTag(ipSets(name, ""), "zone", "1", "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "wafv2:CreateIPSet");
        CfnStackWaits.deleteStack(root, stack);
        createWithStackTag(ipSets(name, ""), "cost", "1", "CREATE_COMPLETE");
        CfnStackWaits.deleteStack(root, stack);
        CfnStackWaits.createStack(deployer, stack, tagged, "CREATE_COMPLETE");
    }

    /** The keys of the tags a resource gets are in the request that makes it, whatever others CloudFormation adds. */
    @Test
    void aTagPolicyHoldsForTheTagKeysOfWhatAStackCreates() {
        String queue = "{\"Resources\": {\"Queue\": {\"Type\": \"AWS::SQS::Queue\"}}}";
        grantStatements(statement("Allow", "cloudformation:*", "*") + "," + statement("Allow", "sqs:*", "*") + """
                ,{"Effect": "Deny", "Action": "sqs:CreateQueue", "Resource": "*",
                  "Condition": {"ForAnyValue:StringEquals": {"aws:TagKeys": "cost"}}}""");

        createWithStackTag(queue, "cost", "1", "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", refusalOf("sqs:CreateQueue"));
        CfnStackWaits.deleteStack(root, stack);
        createWithStackTag(queue, "zone", "1", "CREATE_COMPLETE");
    }

    /** Changing the tags of a stack writes those of its resources, which takes the rights to give and to take tags. */
    @Test
    void otherTagsOfTheStackAreGivenAndTakenOnlyAsTheCallerMay() {
        String sets = ipSets(uniqueName("set-"), "");
        grant("wafv2:CreateIPSet", "wafv2:TagResource");
        createWithStackTag(sets, "cost", "1", "CREATE_COMPLETE");

        grant();
        updateStackTag(sets, "cost", "2", "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "wafv2:TagResource");
        grant("wafv2:TagResource");
        updateStackTag(sets, "zone", "2", "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "wafv2:UntagResource");
        updateStackTag(sets, "cost", "2", "UPDATE_COMPLETE");
        grant("wafv2:TagResource", "wafv2:UntagResource");
        updateStackTag(sets, "zone", "2", "UPDATE_COMPLETE");
    }

    /** The tags of the stack that an update gives and takes are those of the requests that do. */
    @Test
    void aTagPolicyHoldsForWhatAnUpdateOfTheStacksTagsGivesAndTakes() {
        String queue = "{\"Resources\": {\"Queue\": {\"Type\": \"AWS::SQS::Queue\"}}}";
        String all = statement("Allow", "cloudformation:*", "*") + "," + statement("Allow", "sqs:*", "*");
        grantStatements(all);
        createWithStackTag(queue, "cost", "1", "CREATE_COMPLETE");

        grantStatements(all + """
                ,{"Effect": "Deny", "Action": "sqs:TagQueue", "Resource": "*",
                  "Condition": {"StringEquals": {"aws:RequestTag/cost": "2"}}},
                 {"Effect": "Deny", "Action": "sqs:UntagQueue", "Resource": "*",
                  "Condition": {"ForAnyValue:StringEquals": {"aws:TagKeys": "cost"}}}""");
        updateStackTag(queue, "cost", "2", "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", refusalOf("sqs:TagQueue"));
        updateStackTag(queue, "zone", "1", "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", refusalOf("sqs:UntagQueue"));
        updateStackTag(queue, "cost", "3", "UPDATE_COMPLETE");
    }

    /** The resources of a stack kept from before stacks gave their tags get them only when an update writes them. */
    @Test
    void anUpdateOfAnOlderStackTagsOnlyWhatItChanges() {
        String name = uniqueName("set-");
        String template = ipSets(name, ",\"Queue\": {\"Type\": \"AWS::SQS::Queue\"}");
        root.createStack(request -> request.stackName(stack).templateBody(template)
                .tags(tag -> tag.key("cost").value("1")));
        CfnStackWaits.awaitStatus(root, stack, "CREATE_COMPLETE");
        String queue = physicalId("Queue");
        String set = waf("ListIPSets", "{\"Scope\": \"REGIONAL\"}")
                .getString("IPSets.find { it.Name == '" + name + "' }.ARN");
        try (SqsClient sqs = AwsTestClients.create(SqsClient.builder(), "test", Region.US_EAST_1)) {
            cloudFormation.describeStacks(stack, "us-east-1", ACCOUNT).getFirst().getResources().values()
                    .forEach(resource -> assertNotNull(resource.getAttributes().remove(CfnStackTags.GIVEN_ATTR)));
            waf("UntagResource", "{\"ResourceARN\": \"" + set + "\", \"TagKeys\": [\"cost\"]}");
            sqs.untagQueue(request -> request.queueUrl(queue).tagKeys("cost"));

            String changed = template.replace("198.51.100.0/24", "203.0.113.0/24");
            grant("wafv2:UpdateIPSet");
            updateStackTag(changed, "cost", "1", "UPDATE_ROLLBACK_COMPLETE");
            assertReason("UPDATE_FAILED", "wafv2:TagResource");
            grant("wafv2:UpdateIPSet", "wafv2:TagResource");
            updateStackTag(changed, "cost", "1", "UPDATE_COMPLETE");
            assertEquals("1", costOf(set));
            assertEquals(Map.of(), sqs.listQueueTags(request -> request.queueUrl(queue)).tags());
            // The rollback of the refused update reports the set as well.
            assertEquals(List.of("Set"),
                    events("UPDATE_COMPLETE").map(StackEvent::logicalResourceId).distinct().toList());

            grant("wafv2:TagResource", "sqs:TagQueue");
            updateStackTag(changed, "cost", "2", "UPDATE_COMPLETE");
            assertEquals("2", costOf(set));
            assertEquals(Map.of("cost", "2"), sqs.listQueueTags(request -> request.queueUrl(queue)).tags());
        }
    }

    private static String costOf(String set) {
        return waf("ListTagsForResource", "{\"ResourceARN\": \"" + set + "\"}")
                .getString("TagInfoForResource.TagList.find { it.Key == 'cost' }.Value");
    }

    private void createWithStackTag(String template, String key, String value, String expectedStatus) {
        deployer.createStack(request -> request.stackName(stack).templateBody(template)
                .tags(tag -> tag.key(key).value(value)));
        CfnStackWaits.awaitStatus(deployer, stack, expectedStatus);
    }

    private void updateStackTag(String template, String key, String value, String expectedStatus) {
        deployer.updateStack(request -> request.stackName(stack).templateBody(template)
                .tags(tag -> tag.key(key).value(value)));
        CfnStackWaits.awaitStatus(deployer, stack, expectedStatus);
    }

    /** However the template lists its subnets, a load balancer is made only on those its caller may use. */
    @Test
    void aLoadBalancerIsMadeOnlyOnTheSubnetsAndGroupsItsCallerMayUse() {
        String open = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String second = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
        String closed = Ec2Service.defaultSubnetId("us-east-1", "c", ACCOUNT);
        String all = statement("Allow", "cloudformation:*", "*") + ","
                + statement("Allow", "elasticloadbalancing:*", "*");
        grantStatements(all + """
                ,{"Effect": "Deny", "Action": "elasticloadbalancing:CreateLoadBalancer", "Resource": "*",
                  "Condition": {"ForAnyValue:StringEquals": {"elasticloadbalancing:Subnet": "%s"}}}"""
                .formatted(closed));
        for (String refused : List.of(
                application("\"Subnets\": [\"%s\", \"%s\"]".formatted(open, closed)),
                application("\"Subnets\": {\"Fn::Split\": [\",\", \"%s,%s\"]}".formatted(open, closed)),
                application("\"Subnets\": [{\"Fn::Split\": [\",\", \"%s,%s\"]}]".formatted(open, closed)),
                application("\"SubnetMappings\": [{\"SubnetId\": \"%s\"}, {\"SubnetId\": \"%s\"}]".formatted(open,
                        closed)),
                classic("\"Subnets\": [\"%s\"]".formatted(closed)))) {
            CfnStackWaits.createStack(deployer, stack, refused, "ROLLBACK_COMPLETE");
            assertReason("CREATE_FAILED", "elasticloadbalancing:CreateLoadBalancer");
            CfnStackWaits.deleteStack(root, stack);
        }
        for (String made : List.of(application("\"Subnets\": [\"%s\", \"%s\"]".formatted(open, second)),
                classic("\"Subnets\": [\"%s\"]".formatted(open)))) {
            CfnStackWaits.createStack(deployer, stack, made, "CREATE_COMPLETE");
            CfnStackWaits.deleteStack(root, stack);
        }

        grantStatements(all + """
                ,{"Effect": "Deny", "Action": "elasticloadbalancing:CreateLoadBalancer", "Resource": "*",
                  "Condition": {"Null": {"elasticloadbalancing:SecurityGroup": "true"}}}""");
        CfnStackWaits.createStack(deployer, stack, classic("\"Subnets\": [\"%s\"], \"SecurityGroups\": [\"%s\"]"
                .formatted(open, Ec2Service.defaultSecurityGroupId("us-east-1", ACCOUNT))), "CREATE_COMPLETE");
    }

    /** An update moves a load balancer only to subnets its caller may use, and one that is refused leaves it alone. */
    @Test
    void aLoadBalancerIsMovedOnlyToTheSubnetsAndGroupsItsCallerMayUse() {
        String open = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String second = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
        String closed = Ec2Service.defaultSubnetId("us-east-1", "c", ACCOUNT);
        String group = Ec2Service.defaultSecurityGroupId("us-east-1", ACCOUNT);
        String closedGroup = securityGroup("closed");
        String otherGroup = securityGroup("other");
        grantStatements(statement("Allow", "cloudformation:*", "*") + ","
                + statement("Allow", "elasticloadbalancing:*", "*") + """
                ,{"Effect": "Deny", "Action": "elasticloadbalancing:*", "Resource": "*",
                  "Condition": {"ForAnyValue:StringEquals": {"elasticloadbalancing:Subnet": "%s"}}},
                 {"Effect": "Deny", "Action": "elasticloadbalancing:*", "Resource": "*",
                  "Condition": {"ForAnyValue:StringEquals": {"elasticloadbalancing:SecurityGroup": "%s"}}}"""
                .formatted(closed, closedGroup));
        String on = "\"Type\": \"network\", \"Subnets\": [\"%s\"]";
        String onBoth = "\"Type\": \"network\", \"Subnets\": [\"%s\", \"%s\"]";
        try (ElasticLoadBalancingV2Client balancers = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(),
                "test", Region.US_EAST_1)) {
            Supplier<Set<String>> subnets = () -> balancers.describeLoadBalancers(request -> request.names(stack))
                    .loadBalancers().getFirst().availabilityZones().stream().map(AvailabilityZone::subnetId)
                    .collect(Collectors.toSet());
            CfnStackWaits.createStack(deployer, stack, application(on.formatted(open)), "CREATE_COMPLETE");
            CfnStackWaits.updateStack(deployer, stack, application(onBoth.formatted(open, closed)),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertReason("UPDATE_FAILED", "elasticloadbalancing:SetSubnets");
            assertEquals(Set.of(open), subnets.get());
            CfnStackWaits.updateStack(deployer, stack, application(onBoth.formatted(open, second))
                    .replace("}}}}", "}}" + CfnStackWaits.failingResourceAfter("Set") + "}}"),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(Set.of(open), subnets.get());
            CfnStackWaits.updateStack(deployer, stack, application(onBoth.formatted(open, second)), "UPDATE_COMPLETE");
            assertEquals(Set.of(open, second), subnets.get());
            CfnStackWaits.deleteStack(root, stack);

            String grouped = "\"Subnets\": [\"%s\", \"%s\"], \"SecurityGroups\": [\"%s\"]";
            Supplier<List<String>> groups = () -> balancers.describeLoadBalancers(request -> request.names(stack))
                    .loadBalancers().getFirst().securityGroups();
            CfnStackWaits.createStack(deployer, stack, application(grouped.formatted(open, second, group)),
                    "CREATE_COMPLETE");
            CfnStackWaits.updateStack(deployer, stack, application(grouped.formatted(open, second, closedGroup)),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertReason("UPDATE_FAILED", "elasticloadbalancing:SetSecurityGroups");
            assertEquals(List.of(group), groups.get());
            CfnStackWaits.updateStack(deployer, stack, application(grouped.formatted(open, second, otherGroup)),
                    "UPDATE_COMPLETE");
            assertEquals(List.of(otherGroup), groups.get());
            CfnStackWaits.deleteStack(root, stack);
        }

        String network = "\"Subnets\": [\"%s\"], \"SecurityGroups\": [\"%s\"]";
        try (ElasticLoadBalancingClient balancers = AwsTestClients.create(ElasticLoadBalancingClient.builder(),
                "test", Region.US_EAST_1)) {
            Supplier<List<String>> held = () -> {
                LoadBalancerDescription found = balancers.describeLoadBalancers(request -> request
                        .loadBalancerNames(stack)).loadBalancerDescriptions().getFirst();
                return Stream.concat(found.subnets().stream(), found.securityGroups().stream()).toList();
            };
            CfnStackWaits.createStack(deployer, stack, classic(network.formatted(open, group)), "CREATE_COMPLETE");
            CfnStackWaits.updateStack(deployer, stack, classic(network.formatted(closed, group)),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertReason("UPDATE_FAILED", "elasticloadbalancing:AttachLoadBalancerToSubnets");
            CfnStackWaits.updateStack(deployer, stack, classic(network.formatted(open, closedGroup)),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertReason("UPDATE_FAILED", "elasticloadbalancing:ApplySecurityGroupsToLoadBalancer");
            assertEquals(List.of(open, group), held.get());
            CfnStackWaits.updateStack(deployer, stack, classic(network.formatted(second, group)), "UPDATE_COMPLETE");
            assertEquals(List.of(second, group), held.get());
        }
    }

    /** An update that leaves the groups alone does not ask about them, and a rollback asks for those it gives back. */
    @Test
    void aLoadBalancerGetsItsGroupsBackOnlyFromACallerWhoMayGiveThem() {
        String closedGroup = securityGroup("closed");
        String otherGroup = securityGroup("other");
        grantStatements(statement("Allow", "cloudformation:*", "*") + ","
                + statement("Allow", "elasticloadbalancing:*", "*") + """
                ,{"Effect": "Deny", "Action": "elasticloadbalancing:*", "Resource": "*",
                  "Condition": {"ForAnyValue:StringEquals": {"elasticloadbalancing:SecurityGroup": "%s"}}}"""
                .formatted(closedGroup));
        String of = "\"Type\": \"network\", \"Subnets\": [\"" + Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT)
                + "\"], \"SecurityGroups\": [\"%s\"]";
        CfnStackWaits.createStack(root, stack, application(of.formatted(closedGroup)), "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, application(of.formatted(closedGroup) + """
                , "LoadBalancerAttributes": [{"Key": "deletion_protection.enabled", "Value": "false"}]"""),
                "UPDATE_COMPLETE");

        CfnStackWaits.updateStack(deployer, stack, application(of.formatted(otherGroup))
                .replace("}}}}", "}}" + CfnStackWaits.failingResourceAfter("Set") + "}}"), "UPDATE_ROLLBACK_FAILED");

        try (ElasticLoadBalancingV2Client balancers = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(),
                "test", Region.US_EAST_1)) {
            assertEquals(List.of(otherGroup), balancers.describeLoadBalancers(request -> request.names(stack))
                    .loadBalancers().getFirst().securityGroups());
        }
    }

    @Test
    void aFunctionIsMadeInAndMovedToOnlyTheSubnetsItsCallerMayUse() {
        String role = EnforcementFixtures.createVpcLambdaRole(cleanup, endpoint.getPort(), ACCOUNT);
        String open = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String second = Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT);
        String closed = Ec2Service.defaultSubnetId("us-east-1", "c", ACCOUNT);
        grantStatements(statement("Allow", "cloudformation:*", "*") + "," + statement("Allow", "lambda:*", "*") + ","
                + statement("Allow", "iam:PassRole", "*") + """
                ,{"Effect": "Deny", "Action": "lambda:*", "Resource": "*",
                  "Condition": {"ForAnyValue:StringEquals": {"lambda:SubnetIds": "%s"}}}""".formatted(closed));

        CfnStackWaits.createStack(deployer, stack, function(role, closed, "first"), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "lambda:CreateFunction");
        CfnStackWaits.deleteStack(root, stack);
        CfnStackWaits.createStack(deployer, stack, function(role, open, "first"), "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, function(role, closed, "first"), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "lambda:UpdateFunctionConfiguration");
        try (LambdaClient functions = AwsTestClients.create(LambdaClient.builder(), "test", Region.US_EAST_1)) {
            assertEquals(List.of(open), functions.getFunctionConfiguration(request -> request.functionName(stack))
                    .vpcConfig().subnetIds());
            CfnStackWaits.updateStack(deployer, stack, function(role, second, "first"), "UPDATE_COMPLETE");
            assertEquals(List.of(second), functions.getFunctionConfiguration(request -> request.functionName(stack))
                    .vpcConfig().subnetIds());
        }
    }

    /**
     * A stack reads lambda:VpcIds of its function's VpcConfig as a direct request does: a deny on the VPC the subnets
     * are in refuses the function, so the stack rolls back with the create refused for that key.
     */
    @Test
    void aStackFunctionInANamedVpcIsRefusedAsADirectRequestIs() {
        String role = EnforcementFixtures.createVpcLambdaRole(cleanup, endpoint.getPort(), ACCOUNT);
        String subnet = Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT);
        String vpc = Ec2Service.defaultVpcId("us-east-1", ACCOUNT);
        grantStatements(statement("Allow", "cloudformation:*", "*") + "," + statement("Allow", "lambda:*", "*") + ","
                + statement("Allow", "iam:PassRole", "*") + """
                ,{"Effect": "Deny", "Action": "lambda:CreateFunction", "Resource": "*",
                  "Condition": {"StringEquals": {"lambda:VpcIds": "%s"}}}""".formatted(vpc));

        CfnStackWaits.createStack(deployer, stack, function(role, subnet, "first"), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "lambda:CreateFunction");
    }

    /**
     * A stack names a subnet of a VPC the caller's deny names: the create is refused on lambda:VpcIds of that subnet's
     * VPC, as a direct request is, and no other VPC's subnet is.
     */
    @Test
    void aStackSubnetOfAnotherVpcIsRefusedOnItsVpc() {
        String role = EnforcementFixtures.createVpcLambdaRole(cleanup, endpoint.getPort(), ACCOUNT);
        String vpc = Ec2Requests.createVpc(ACCOUNT, "10.98.0.0/16");
        String other = Ec2Requests.createSubnet(ACCOUNT, vpc, "10.98.1.0/24");
        grantStatements(statement("Allow", "cloudformation:*", "*") + "," + statement("Allow", "lambda:*", "*") + ","
                + statement("Allow", "iam:PassRole", "*") + """
                ,{"Effect": "Deny", "Action": "lambda:CreateFunction", "Resource": "*",
                  "Condition": {"StringEquals": {"lambda:VpcIds": "%s"}}}""".formatted(vpc));

        CfnStackWaits.createStack(deployer, stack, function(role, other, "first"), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "lambda:CreateFunction");
    }

    /** A function that stays in its subnets is changed without a word about them. */
    @Test
    void aFunctionInASubnetItsCallerMayNotUseIsStillChanged() {
        String role = EnforcementFixtures.createVpcLambdaRole(cleanup, endpoint.getPort(), ACCOUNT);
        String closed = Ec2Service.defaultSubnetId("us-east-1", "c", ACCOUNT);
        CfnStackWaits.createStack(root, stack, function(role, closed, "first"), "CREATE_COMPLETE");
        grantStatements(statement("Allow", "cloudformation:*", "*") + "," + statement("Allow", "lambda:*", "*") + ","
                + statement("Allow", "iam:PassRole", "*") + """
                ,{"Effect": "Deny", "Action": "lambda:*", "Resource": "*",
                  "Condition": {"ForAnyValue:StringEquals": {"lambda:SubnetIds": "%s"}}}""".formatted(closed));

        CfnStackWaits.updateStack(deployer, stack, function(role, closed, "second"), "UPDATE_COMPLETE");
    }

    /** An update is asked for with the values it changes, and not with those it leaves. */
    @Test
    void aFunctionUrlIsOpenedToAllOnlyByWhoMayDoThat() {
        String role = EnforcementFixtures.createLambdaRole(cleanup, endpoint.getPort(), ACCOUNT);
        CfnStackWaits.createStack(root, stack, functionUrl(role, "AWS_IAM", "BUFFERED"), "CREATE_COMPLETE");
        grantStatements(statement("Allow", "cloudformation:*", "*") + "," + statement("Allow", "lambda:*", "*") + """
                ,{"Effect": "Deny", "Action": "lambda:UpdateFunctionUrlConfig", "Resource": "*",
                  "Condition": {"StringEquals": {"lambda:FunctionUrlAuthType": "NONE"}}}""");

        CfnStackWaits.updateStack(deployer, stack, functionUrl(role, "NONE", "BUFFERED"), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "lambda:UpdateFunctionUrlConfig");
        assertEquals("AWS_IAM BUFFERED", urlConfig());

        CfnStackWaits.updateStack(root, stack, functionUrl(role, "NONE", "BUFFERED"), "UPDATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, functionUrl(role, "NONE", "RESPONSE_STREAM"), "UPDATE_COMPLETE");
        assertEquals("NONE RESPONSE_STREAM", urlConfig());
    }

    private String urlConfig() {
        try (LambdaClient functions = AwsTestClients.create(LambdaClient.builder(), "test", Region.US_EAST_1)) {
            GetFunctionUrlConfigResponse url = functions.getFunctionUrlConfig(request -> request.functionName(stack));
            return url.authTypeAsString() + " " + url.invokeModeAsString();
        }
    }

    private String functionUrl(String role, String authType, String invokeMode) {
        return """
                {"Resources": {"Set": {"Type": "AWS::Lambda::Function", "Properties": {"FunctionName": "%s",
                  "Runtime": "nodejs22.x", "Handler": "index.handler", "Role": "%s",
                  "Code": {"ZipFile": "exports.handler = async () => 1;"}}},
                  "Url": {"Type": "AWS::Lambda::Url", "Properties": {"TargetFunctionArn": {"Fn::GetAtt": ["Set", "Arn"]},
                  "AuthType": "%s", "InvokeMode": "%s"}}}}""".formatted(stack, role, authType, invokeMode);
    }

    private String function(String role, String subnet, String description) {
        return """
                {"Resources": {"Set": {"Type": "AWS::Lambda::Function", "Properties": {"FunctionName": "%s",
                  "Description": "%s", "Runtime": "nodejs22.x", "Handler": "index.handler",
                  "Role": "%s", "Code": {"ZipFile": "exports.handler = async () => 1;"},
                  "VpcConfig": {"SubnetIds": ["%s"], "SecurityGroupIds": ["%s"]}}}}}""".formatted(stack, description, role,
                subnet, Ec2Service.defaultSecurityGroupId("us-east-1", ACCOUNT));
    }

    private String securityGroup(String name) {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            String id = ec2.createSecurityGroup(request -> request.groupName(stack + "-" + name).description(name)
                    .vpcId(Ec2Service.defaultVpcId("us-east-1", ACCOUNT))).groupId();
            cleanup.register(() -> {
                try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
                    client.deleteSecurityGroup(request -> request.groupId(id));
                }
            });
            return id;
        }
    }

    /** A policy on what a request has inside its structures holds for what a stack creates. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::CertificateManager::Certificate | acm:RequestCertificate | acm:DomainNames | .internal | .example.com | "DomainName": "%1$s.example.com", "SubjectAlternativeNames": ["%1$sVALUE"], "ValidationMethod": "DNS"
            AWS::CertificateManager::Certificate | acm:RequestCertificate | acm:Export | ENABLED | DISABLED | "DomainName": "%s.example.com", "CertificateExport": "VALUE"
            AWS::CertificateManager::Certificate | acm:RequestCertificate | acm:ValidationMethod | EMAIL | DNS | "DomainName": "%s.example.com", "ValidationMethod": "VALUE"
            AWS::CodeBuild::Project | codebuild:CreateProject | codebuild:environment.privilegedMode | true | false | "Name": "%s", "ServiceRole": "arn:aws:iam::000000000000:role/build", "Artifacts": {"Type": "NO_ARTIFACTS"}, "Source": {"Type": "NO_SOURCE", "BuildSpec": "version: 0.2"}, "Environment": {"Type": "LINUX_CONTAINER", "ComputeType": "BUILD_GENERAL1_SMALL", "Image": "busybox", "PrivilegedMode": "VALUE"}
            AWS::CodeBuild::Project | codebuild:CreateWebhook | codebuild:scopeConfiguration.scope | GITHUB_GLOBAL | GITHUB_ORGANIZATION | "Name": "%s", "ServiceRole": "arn:aws:iam::000000000000:role/build", "Artifacts": {"Type": "NO_ARTIFACTS"}, "Source": {"Type": "GITHUB", "Location": "https://github.com/acme/app", "Auth": {"Type": "CODECONNECTIONS", "Resource": "arn:aws:codeconnections:us-east-1:000000000000:connection/build"}, "BuildSpec": "version: 0.2"}, "Environment": {"Type": "LINUX_CONTAINER", "ComputeType": "BUILD_GENERAL1_SMALL", "Image": "busybox"}, "Triggers": {"Webhook": true, "ScopeConfiguration": {"Name": "a", "Scope": "VALUE"}}
            AWS::CodeBuild::ReportGroup | codebuild:CreateReportGroup | codebuild:exportConfig.s3Destination.encryptionDisabled | true | false | "Name": "%s", "Type": "TEST", "ExportConfig": {"ExportConfigType": "S3", "S3Destination": {"Bucket": "reports", "EncryptionDisabled": "VALUE"}}
            AWS::ECS::Cluster | ecs:CreateCluster | ecs:capacity-provider | FARGATE_SPOT | FARGATE | "ClusterName": "%s", "CapacityProviders": ["FARGATE", "FARGATE_SPOT"], "DefaultCapacityProviderStrategy": [{"CapacityProvider": "VALUE"}]
            AWS::ECS::TaskDefinition | ecs:RegisterTaskDefinition | ecs:privileged | true | false | "Family": "%s", "ContainerDefinitions": [{"Name": "a", "Image": "busybox", "Memory": 64}, {"Name": "b", "Image": "busybox", "Memory": 64, "Privileged": "VALUE"}]
            AWS::ElasticLoadBalancing::LoadBalancer | elasticloadbalancing:CreateLoadBalancer | elasticloadbalancing:ListenerProtocol | HTTP | TCP | "LoadBalancerName": "%s", "AvailabilityZones": ["us-east-1a"], "Listeners": [{"Protocol": "TCP", "LoadBalancerPort": "81", "InstancePort": "8080"}, {"Protocol": "VALUE", "LoadBalancerPort": "82", "InstancePort": "8080"}]
            AWS::Events::Rule | events:PutRule | events:source | aws.iam | aws.ec2 | "Name": "%s", "EventPattern": {"source": ["VALUE"]}
            AWS::Events::Rule | events:PutTargets | events:TargetArn | :blocked | :open | "Name": "%s", "EventPattern": {"source": ["aws.ec2"]}, "Targets": [{"Id": "a", "Arn": "arn:aws:sqs:us-east-1:000000000000VALUE"}]
            AWS::S3Tables::TableBucket | s3tables:CreateTableBucket | s3tables:SSEAlgorithm | aws:kms | AES256 | "TableBucketName": "%s", "EncryptionConfiguration": {"SSEAlgorithm": "VALUE"}
            AWS::S3Vectors::VectorBucket | s3vectors:CreateVectorBucket | s3vectors:sseType | aws:kms | AES256 | "VectorBucketName": "%s", "EncryptionConfiguration": {"SseType": "VALUE"}
            """)
    void aResourceIsMadeOnlyWithTheSettingsItsCallerMayGiveIt(String type, String action, String key, String denied,
                                                              String allowed, String properties) {
        grantStatements(statement("Allow", "*", "*") + """
                ,{"Effect": "Deny", "Action": "%s", "Resource": "*",
                  "Condition": {"ForAnyValue:StringLike": {"%s": "*%s"}}}""".formatted(action, key, denied));
        String template = """
                {"Resources": {"Set": {"Type": "%s", "Properties": {%s}}}}"""
                .formatted(type, properties.formatted(stack));

        CfnStackWaits.createStack(deployer, stack, template.replace("VALUE", denied), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", action);
        CfnStackWaits.deleteStack(root, stack);
        CfnStackWaits.createStack(deployer, stack, template.replace("VALUE", allowed), "CREATE_COMPLETE");
    }

    /** A listener is one of the protocol and with the security policy it gets, also where the template names none. */
    @Test
    void aListenerIsMadeOnlyWithTheProtocolAndPolicyItsCallerMayGiveIt() {
        grantStatements(statement("Allow", "*", "*") + """
                ,{"Effect": "Deny", "Action": "elasticloadbalancing:*", "Resource": "*",
                  "Condition": {"ForAnyValue:StringEquals": {"elasticloadbalancing:ListenerProtocol": "HTTP"}}},
                 {"Effect": "Deny", "Action": "elasticloadbalancing:*", "Resource": "*",
                  "Condition": {"ForAnyValue:StringEquals": {
                    "elasticloadbalancing:SecurityPolicy": "ELBSecurityPolicy-2016-08"}}}""");
        String secure = "\"Protocol\": \"TLS\", \"Certificates\": [{\"CertificateArn\": "
                + "\"arn:aws:acm:us-east-1:000000000000:certificate/00000000-0000-0000-0000-000000000000\"}],";
        for (String refused : List.of("", "\"Protocol\": \"HTTP\",", secure)) {
            CfnStackWaits.createStack(deployer, stack, listener(refused), "ROLLBACK_COMPLETE");
            assertReason("CREATE_FAILED", "elasticloadbalancing:CreateListener");
            CfnStackWaits.deleteStack(root, stack);
        }
        CfnStackWaits.createStack(deployer, stack, listener(secure
                + "\"SslPolicy\": \"ELBSecurityPolicy-TLS13-1-2-2021-06\","), "ROLLBACK_COMPLETE");
        assertTrue(reasons("CREATE_FAILED").noneMatch(reason -> reason.contains("not authorized")),
                () -> reasons("CREATE_FAILED").toList().toString());
        CfnStackWaits.deleteStack(root, stack);

        CfnStackWaits.createStack(deployer, stack, listener("\"Protocol\": \"TCP\","), "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, listener(""), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "elasticloadbalancing:ModifyListener");
    }

    /** A template that named no protocol made an HTTP listener, so taking its update back makes one again. */
    @Test
    void aListenerGetsAnEarlierProtocolBackOnlyFromWhoMayGiveIt() {
        grantStatements(statement("Allow", "*", "*") + """
                ,{"Effect": "Deny", "Action": "elasticloadbalancing:ModifyListener", "Resource": "*",
                  "Condition": {"ForAnyValue:StringEquals": {"elasticloadbalancing:ListenerProtocol": "HTTP"}}}""");
        String http = listener("").replace("\"Type\": \"network\", \"Subnets\": [", "\"Subnets\": [\"%s\", "
                .formatted(Ec2Service.defaultSubnetId("us-east-1", "b", ACCOUNT)))
                .replace("\"Protocol\": \"TCP\"", "\"Protocol\": \"HTTP\"");
        String https = http.replace("\"Port\": 81,", """
                "Port": 81, "Protocol": "HTTPS", "Certificates": [{"CertificateArn": "%s"}],"""
                .formatted(certificate()));
        String withPolicy = https.replace("\"Port\": 81,",
                "\"Port\": 81, \"SslPolicy\": \"ELBSecurityPolicy-TLS13-1-2-2021-06\",");
        CfnStackWaits.createStack(root, stack, https, "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, thenFailing(withPolicy), "UPDATE_ROLLBACK_COMPLETE");
        CfnStackWaits.updateStack(root, stack, http, "UPDATE_COMPLETE");

        CfnStackWaits.updateStack(deployer, stack, thenFailing(withPolicy), "UPDATE_ROLLBACK_FAILED");
        assertReason("UPDATE_FAILED", "elasticloadbalancing:ModifyListener");
    }

    /** The Classic API makes a listener an update adds with a request of its own. */
    @Test
    void aClassicBalancerGetsOnlyListenersOfAProtocolItsCallerMayGiveIt() {
        grantStatements(statement("Allow", "*", "*") + NO_HTTP_LISTENER);
        String made = classic("\"AvailabilityZones\": [\"us-east-1a\"]").replace("\"HTTP\"", "\"TCP\"");
        String added = ", {\"Protocol\": \"%s\", \"LoadBalancerPort\": \"81\", \"InstancePort\": \"8080\"}]";
        CfnStackWaits.createStack(deployer, stack, made, "CREATE_COMPLETE");

        CfnStackWaits.updateStack(deployer, stack, made.replace("}],", "}" + added.formatted("HTTP") + ","),
                "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "elasticloadbalancing:CreateLoadBalancerListeners");
        CfnStackWaits.updateStack(deployer, stack, made.replace("}],", "}" + added.formatted("TCP") + ","),
                "UPDATE_COMPLETE");
    }

    /** A listener that stays is no part of the request that makes another beside it, on an update or its rollback. */
    @Test
    void aClassicBalancerKeepsAListenerItsCallerMayNotMakeBesideOthers() {
        grantStatements(statement("Allow", "*", "*") + NO_HTTP_LISTENER);
        String http = classic("\"AvailabilityZones\": [\"us-east-1a\"]");
        String both = http.replace("}],", "}, " + TCP_LISTENER + "],");
        CfnStackWaits.createStack(root, stack, http, "CREATE_COMPLETE");

        CfnStackWaits.updateStack(deployer, stack, both, "UPDATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, thenFailing(http), "UPDATE_ROLLBACK_COMPLETE");
        String tcp = http.replaceFirst("\\{\"Protocol\"[^}]*}", TCP_LISTENER);
        CfnStackWaits.updateStack(deployer, stack, thenFailing(tcp), "UPDATE_ROLLBACK_FAILED");
        assertReason("UPDATE_FAILED", "elasticloadbalancing:CreateLoadBalancerListeners");
    }

    /** "only if a launch template and the version number of the launch template are specified", by a stack too. */
    @Test
    void anAutoScalingGroupLaunchesFromANumberedVersionOfItsTemplate() {
        grantStatements(statement("Allow", "*", "*") + """
                ,{"Effect": "Deny", "Resource": "*",
                  "Action": ["autoscaling:CreateAutoScalingGroup", "autoscaling:UpdateAutoScalingGroup"],
                  "Condition": {"Bool": {"autoscaling:LaunchTemplateVersionSpecified": "false"}}}""");
        String numbered = "{\"Fn::GetAtt\": [\"Template\", \"LatestVersionNumber\"]}";
        CfnStackWaits.createStack(deployer, stack, scalingGroup("\"$Latest\"", 1), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "autoscaling:CreateAutoScalingGroup");
        CfnStackWaits.deleteStack(deployer, stack);

        CfnStackWaits.createStack(deployer, stack, scalingGroup(numbered, 1), "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, scalingGroup("\"$Default\"", 1), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "autoscaling:UpdateAutoScalingGroup");
        CfnStackWaits.updateStack(deployer, stack, scalingGroup(numbered, 2), "UPDATE_COMPLETE");
    }

    /** The scope is what CreateWebhook is given, also where the template named it before it turned the webhook on. */
    @ParameterizedTest
    @ValueSource(strings = {"", "GITHUB_GLOBAL"})
    void aProjectIsGivenItsFirstWebhookOnlyWithAScopeItsCallerMayGiveIt(String before) {
        grantStatements(statement("Allow", "*", "*") + NO_GLOBAL_WEBHOOK);
        CfnStackWaits.createStack(root, stack, project(before.isEmpty() ? "" : triggers(false, before)),
                "CREATE_COMPLETE");

        CfnStackWaits.updateStack(deployer, stack, project(triggers(true, "GITHUB_GLOBAL")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "codebuild:CreateWebhook");
        CfnStackWaits.updateStack(deployer, stack, project(triggers(true, "GITHUB_ORGANIZATION")), "UPDATE_COMPLETE");
    }

    /** The rollback of an update asks for the webhook it makes again. */
    @ParameterizedTest
    @CsvSource({"GITHUB_ORGANIZATION, UPDATE_ROLLBACK_COMPLETE", "GITHUB_GLOBAL, UPDATE_ROLLBACK_FAILED"})
    void aProjectGetsItsEarlierWebhookBackOnlyFromWhoMayCreateIt(String scope, String status) {
        grantStatements(statement("Allow", "*", "*") + NO_GLOBAL_WEBHOOK);
        CfnStackWaits.createStack(root, stack, project(triggers(true, scope)), "CREATE_COMPLETE");

        String without = project("");
        CfnStackWaits.updateStack(deployer, stack, without.substring(0, without.length() - 2)
                + CfnStackWaits.failingResourceAfter("Set") + "}}", status);

        if ("UPDATE_ROLLBACK_FAILED".equals(status)) {
            assertReason("UPDATE_FAILED", "codebuild:CreateWebhook");
        }
    }

    /** What the template leaves is not written again, so the update needs no right for it and others' changes stay. */
    @Test
    void aProjectKeepsAVisibilityAndAWebhookThatItsCallerMayNotWrite() {
        String more = triggers(true, "GITHUB_ORGANIZATION") + """
                , "Visibility": "PUBLIC_READ", "Description": "%s\"""";
        CfnStackWaits.createStack(root, stack, project(more.formatted("one")), "CREATE_COMPLETE");
        CodeBuildRequests codeBuild = CodeBuildRequests.of(ACCOUNT);
        codeBuild.call("UpdateProjectVisibility", """
                {"projectArn": "arn:aws:codebuild:us-east-1:%s:project/%s", "projectVisibility": "PRIVATE"}"""
                .formatted(ACCOUNT, stack)).statusCode(200);
        codeBuild.call("DeleteWebhook", "{\"projectName\": \"" + stack + "\"}").statusCode(200);
        grant("codebuild:UpdateProject", "iam:PassRole");

        CfnStackWaits.updateStack(deployer, stack, project(more.formatted("two")), "UPDATE_COMPLETE");

        JsonPath project = codeBuild.call("BatchGetProjects", "{\"names\": [\"" + stack + "\"]}").statusCode(200)
                .extract().jsonPath();
        assertEquals("two", project.getString("projects[0].description"));
        assertEquals("PRIVATE", project.getString("projects[0].projectVisibility"));
        assertNull(project.get("projects[0].webhook"));
        CfnStackWaits.updateStack(deployer, stack, project(more.formatted("two").replace("_ORGANIZATION", "_GLOBAL")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "Webhook");
    }

    /** Which of its three requests an update sends hangs on the webhook the project has, and that one is asked for. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            codebuild:DeleteWebhook | false | none
            codebuild:DeleteWebhook | false | off
            codebuild:CreateWebhook | true  | GITHUB_GLOBAL
            """)
    void aWebhookIsMadeOrTakenOffOnlyByWhoMay(String denied, boolean lost, String after) {
        CfnStackWaits.createStack(root, stack, project(triggers(true, "GITHUB_ORGANIZATION")), "CREATE_COMPLETE");
        CodeBuildRequests codeBuild = CodeBuildRequests.of(ACCOUNT);
        if (lost) {
            codeBuild.call("DeleteWebhook", "{\"projectName\": \"" + stack + "\"}").statusCode(200);
        }
        grantStatements(statement("Allow", "*", "*") + "," + statement("Deny", denied, "*"));

        CfnStackWaits.updateStack(deployer, stack, project(switch (after) {
            case "none" -> "";
            case "off" -> triggers(false, "GITHUB_ORGANIZATION");
            default -> triggers(true, after);
        }), "UPDATE_ROLLBACK_COMPLETE");

        assertReason("UPDATE_FAILED", denied);
        assertEquals(lost, codeBuild.call("BatchGetProjects", "{\"names\": [\"" + stack + "\"]}").statusCode(200)
                .extract().jsonPath().get("projects[0].webhook") == null);
    }

    /** The request for the webhook is the one that is sent: to turn it off takes no right to make or change one. */
    @Test
    void aWebhookIsTurnedOffByWhoMayDeleteOneAlone() {
        CfnStackWaits.createStack(root, stack, project(triggers(true, "GITHUB_ORGANIZATION")), "CREATE_COMPLETE");
        grant("codebuild:UpdateProject", "codebuild:DeleteWebhook", "iam:PassRole");

        CfnStackWaits.updateStack(deployer, stack, project(triggers(false, "GITHUB_ORGANIZATION")), "UPDATE_COMPLETE");

        assertNull(CodeBuildRequests.of(ACCOUNT).call("BatchGetProjects", "{\"names\": [\"" + stack + "\"]}")
                .statusCode(200).extract().jsonPath().get("projects[0].webhook"));
    }

    /** The rollback of a change changes the webhook back, which the right to make one does not allow. */
    @ParameterizedTest
    @CsvSource({"BUILD, UPDATE_ROLLBACK_COMPLETE", "BUILD_BATCH, UPDATE_ROLLBACK_FAILED"})
    void aProjectGetsItsEarlierWebhookSettingsBackOnlyFromWhoMayGiveThem(String before, String status) {
        String project = project(triggers(true, "GITHUB_ORGANIZATION").replace("\"Webhook\": true",
                "\"Webhook\": true, \"BuildType\": \"VALUE\", \"FilterGroups\": [[{\"Type\": \"EVENT\", \"Pattern\": \"EVENTS\"}]]"));
        grantStatements(statement("Allow", "*", "*") + """
                ,{"Effect": "Deny", "Action": "codebuild:UpdateWebhook", "Resource": "*",
                  "Condition": {"StringEquals": {"codebuild:buildType": "BUILD_BATCH"}}}""");
        CfnStackWaits.createStack(root, stack, project.replace("VALUE", before).replace("EVENTS", "PUSH"),
                "CREATE_COMPLETE");

        CfnStackWaits.updateStack(deployer, stack, project.substring(0, project.length() - 2)
                .replace("VALUE", "BUILD").replace("EVENTS", "PULL_REQUEST_MERGED")
                + CfnStackWaits.failingResourceAfter("Set") + "}}", status);

        if ("UPDATE_ROLLBACK_FAILED".equals(status)) {
            assertReason("UPDATE_FAILED", "codebuild:UpdateWebhook");
        }
    }

    /** The rollback takes the webhook off again that the update made. */
    @Test
    void aWebhookThatAnUpdateMadeStaysWhereItsCallerMayNotDeleteIt() {
        CfnStackWaits.createStack(root, stack, project(""), "CREATE_COMPLETE");
        grantStatements(statement("Allow", "*", "*") + "," + statement("Deny", "codebuild:DeleteWebhook", "*"));

        String with = project(triggers(true, "GITHUB_ORGANIZATION"));
        CfnStackWaits.updateStack(deployer, stack, with.substring(0, with.length() - 2)
                + CfnStackWaits.failingResourceAfter("Set") + "}}", "UPDATE_ROLLBACK_FAILED");

        assertReason("UPDATE_FAILED", "codebuild:DeleteWebhook");
    }

    /** The settings of an environment and its variables are written by an action each. */
    @Test
    void anEnvironmentIsChangedWithTheRightOfWhatTheTemplateChangesAlone() {
        String template = """
                {"Resources": {"App": {"Type": "AWS::AmplifyGen3::App", "Properties": {"AppName": "%1$s",
                  "ProductionEnvironment": {"EnvironmentRoleArn": "arn:aws:iam::000000000000:role/site"},
                  "PreviewEnvironment": {"EnvironmentRoleArn": "arn:aws:iam::000000000000:role/site"}}},
                 "Set": {"Type": "AWS::AmplifyGen3::Environment", "DependsOn": "App", "Properties": {
                  "AppName": "%1$s", "EnvironmentName": "qa",
                  "EnvironmentRoleArn": "arn:aws:iam::000000000000:role/site",
                  "GradualRolloutConfig": {"PresetConfig": {"Preset": "%2$s"}},
                  "EnvironmentVariables": [{"Key": "A", "Value": "%3$s", "Type": "PLAINTEXT"}]}}}}""";
        CfnStackWaits.createStack(root, stack, template.formatted(stack, "ALL_AT_ONCE", "1"), "CREATE_COMPLETE");
        String qa = "/apps/" + stack + "/environments/qa";
        gen3().body("""
                {"EnvironmentVariables": [{"Key": "A", "Value": "outside", "Type": "PLAINTEXT"},
                  {"Key": "B", "Value": "outside", "Type": "PLAINTEXT"}]}""")
                .put(qa + "/environment-variables").then().statusCode(200);

        grant("amplifygen3:UpdateEnvironment", "iam:PassRole");
        CfnStackWaits.updateStack(deployer, stack, template.formatted(stack, "CANARY_10_PERCENT_5_MINUTES", "1"),
                "UPDATE_COMPLETE");

        gen3().get(qa + "/environment-variables").then().statusCode(200)
                .body("EnvironmentVariables.Value", equalTo(List.of("outside", "outside")));
        gen3().get(qa).then().body("GradualRolloutConfig.PresetConfig.Preset", equalTo("CANARY_10_PERCENT_5_MINUTES"));

        gen3().body("{\"EnvironmentRolePermissionMode\": \"FULL\"}").patch(qa).then().statusCode(200);
        grant("amplifygen3:PutEnvironmentVariables", "iam:PassRole");
        CfnStackWaits.updateStack(deployer, stack, template.formatted(stack, "CANARY_10_PERCENT_5_MINUTES", "2"),
                "UPDATE_COMPLETE");

        gen3().get(qa + "/environment-variables").then().statusCode(200)
                .body("EnvironmentVariables.Value", equalTo(List.of("2", "outside")));
        gen3().get(qa).then().body("EnvironmentRolePermissionMode", equalTo("FULL"));
        CfnStackWaits.updateStack(deployer, stack, template.formatted(stack, "ALL_AT_ONCE", "2"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "amplifygen3:UpdateEnvironment");

        String without = template.formatted(stack, "CANARY_10_PERCENT_5_MINUTES", "2")
                .replaceFirst(",\\s*\"EnvironmentVariables\": \\[.*?]", "");
        CfnStackWaits.updateStack(deployer, stack, without, "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "amplifygen3:DeleteEnvironmentVariables");
    }

    /** CreateApp takes no more of an app's environments than role, network and backend: the rest needs its own right. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            amplifygen3:PutEnvironmentVariables | "EnvironmentVariables": [{"Key": "A", "Value": "1", "Type": "PLAINTEXT"}]
            amplifygen3:UpdateEnvironment | "GradualRolloutConfig": {"PresetConfig": {"Preset": "ALL_AT_ONCE"}}
            """)
    void anAppIsMadeWithSettingsOfItsEnvironmentsOnlyByWhoMayWriteThem(String action, String settings) {
        grantStatements(statement("Allow", "*", "*") + "," + statement("Deny", action, "*"));

        CfnStackWaits.createStack(deployer, stack, app(settings, ""), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", action);
        CfnStackWaits.deleteStack(root, stack);
        CfnStackWaits.createStack(deployer, stack, app("", ""), "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, app("", settings), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", action);
    }

    /** Each of an app's two environments is a resource of its own, which the right to change the app is not for. */
    @Test
    void anAppsEnvironmentIsChangedOnlyByWhoMayChangeThatOne() {
        String variable = """
                "EnvironmentVariables": [{"Key": "A", "Value": "%s", "Type": "PLAINTEXT"}]""";
        CfnStackWaits.createStack(root, stack, app(variable.formatted("1"), variable.formatted("1")),
                "CREATE_COMPLETE");
        grant("amplifygen3:UpdateApp", "amplifygen3:UpdateEnvironment", "iam:PassRole");
        CfnStackWaits.updateStack(deployer, stack, app(variable.formatted("2"), variable.formatted("1")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "amplifygen3:PutEnvironmentVariables");

        grantStatements(statement("Allow", List.of("cloudformation:*", "iam:PassRole"), "*") + ","
                + statement("Allow", "amplifygen3:PutEnvironmentVariables", "arn:aws:amplifygen3:us-east-1:" + ACCOUNT
                        + ":app/" + stack + "/environment/production"));
        CfnStackWaits.updateStack(deployer, stack, app(variable.formatted("2"), variable.formatted("1")),
                "UPDATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, app(variable.formatted("2"), variable.formatted("2")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "/environment/preview");
        CfnStackWaits.updateStack(deployer, stack, app("", variable.formatted("1")), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "amplifygen3:DeleteEnvironmentVariables");
    }

    /** Of an environment's variables an update deletes those it drops and puts those it changes, by a right each. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aVariableIsChangedOrDroppedOnlyByWhoMay(boolean ofTheApp) {
        UnaryOperator<String> template = variables -> ofTheApp ? app(variables, "") : environment(variables);
        CfnStackWaits.createStack(root, stack, template.apply(variables("A", "1", "B", "1")), "CREATE_COMPLETE");
        String held = "/apps/" + stack + "/environments/" + (ofTheApp ? "production" : "qa")
                + "/environment-variables";
        gen3().body("{" + variables("A", "outside", "C", "outside") + "}").put(held).then().statusCode(200);

        grant("amplifygen3:PutEnvironmentVariables", "iam:PassRole");
        CfnStackWaits.updateStack(deployer, stack, template.apply(variables("A", "1")), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "amplifygen3:DeleteEnvironmentVariables");
        gen3().get(held).then().statusCode(200).body("EnvironmentVariables.Key", equalTo(List.of("A", "B", "C")));

        grant("amplifygen3:DeleteEnvironmentVariables", "iam:PassRole");
        CfnStackWaits.updateStack(deployer, stack, template.apply(variables("A", "1")), "UPDATE_COMPLETE");
        gen3().get(held).then().statusCode(200).body("EnvironmentVariables.Key", equalTo(List.of("A", "C")))
                .body("EnvironmentVariables.Value", equalTo(List.of("outside", "outside")));
        CfnStackWaits.updateStack(deployer, stack, template.apply(variables("A", "2")), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "amplifygen3:PutEnvironmentVariables");
    }

    /** The rollback deletes the variables that the update added. One that was skipped leaves them to the stack. */
    @Test
    void aVariableThatAFailedUpdateAddedGoesOnlyByWhoMayDeleteIt() {
        String variables = "/apps/" + stack + "/environments/production/environment-variables";
        CfnStackWaits.createStack(root, stack, app(variables("A", "1"), ""), "CREATE_COMPLETE");
        grantStatements(statement("Allow", "*", "*") + ","
                + statement("Deny", "amplifygen3:DeleteEnvironmentVariables", "*"));
        String added = app(variables("A", "1", "B", "1"), "");
        CfnStackWaits.updateStack(deployer, stack, added.substring(0, added.length() - 2)
                + CfnStackWaits.failingResourceAfter("App") + "}}", "UPDATE_ROLLBACK_FAILED");
        assertReason("UPDATE_FAILED", "amplifygen3:DeleteEnvironmentVariables");
        gen3().get(variables).then().statusCode(200).body("EnvironmentVariables.Key", equalTo(List.of("A", "B")));

        deployer.continueUpdateRollback(request -> request.stackName(stack).resourcesToSkip("App"));
        CfnStackWaits.awaitStatus(root, stack, "UPDATE_ROLLBACK_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, app(variables("A", "2"), ""), "UPDATE_COMPLETE");
        gen3().get(variables).then().statusCode(200).body("EnvironmentVariables.Key", equalTo(List.of("A", "B")))
                .body("EnvironmentVariables.Value", equalTo(List.of("2", "1")));
    }

    /**
     * An update after a failed one first undoes that, which takes away the variables that one gave. One that was given
     * outside the stack stays, as after any other update.
     */
    @Test
    void theUpdateAfterAFailedOneTakesVariablesAwayOnlyByWhoMayDeleteThem() {
        String variables = "/apps/" + stack + "/environments/qa/environment-variables";
        CfnStackWaits.createStack(root, stack, environment(variables("A", "1")), "CREATE_COMPLETE");
        grantStatements(statement("Allow", "*", "*") + ","
                + statement("Deny", "amplifygen3:DeleteEnvironmentVariables", "*"));
        updateKeepingFailures(environment(variables("A", "1", "B", "1")
                + ", \"SourceConfig\": {\"GitSource\": {\"BranchMatchPatterns\": [\"main\"]}}"), "UPDATE_FAILED");
        assertReason("UPDATE_FAILED", "Connect the app to a repository");
        gen3().body("{" + variables("C", "outside") + "}").put(variables).then().statusCode(200);

        updateKeepingFailures(environment(variables("A", "2")), "UPDATE_FAILED");
        assertReason("UPDATE_FAILED", "amplifygen3:DeleteEnvironmentVariables");
        gen3().get(variables).then().statusCode(200).body("EnvironmentVariables.Value",
                equalTo(List.of("1", "outside")));

        grant("amplifygen3:*", "iam:PassRole");
        updateKeepingFailures(environment(variables("A", "2")), "UPDATE_COMPLETE");
        gen3().get(variables).then().statusCode(200).body("EnvironmentVariables.Value",
                equalTo(List.of("2", "outside")));
    }

    private void updateKeepingFailures(String template, String status) {
        deployer.updateStack(request -> request.stackName(stack).templateBody(template).disableRollback(true));
        CfnStackWaits.awaitStatus(root, stack, status);
    }

    private static String variables(String... keysAndValues) {
        return IntStream.range(0, keysAndValues.length / 2).mapToObj(at -> """
                {"Key": "%s", "Value": "%s", "Type": "PLAINTEXT"}"""
                .formatted(keysAndValues[2 * at], keysAndValues[2 * at + 1]))
                .collect(Collectors.joining(", ", "\"EnvironmentVariables\": [", "]"));
    }

    private String environment(String settings) {
        String app = app("", "");
        return app.substring(0, app.length() - 2) + """
                , "Set": {"Type": "AWS::AmplifyGen3::Environment", "DependsOn": "App", "Properties": {
                  "AppName": "%s", "EnvironmentName": "qa",
                  "EnvironmentRoleArn": "arn:aws:iam::000000000000:role/site", %s}}}}""".formatted(stack, settings);
    }

    private String app(String production, String preview) {
        String environment = "{\"EnvironmentRoleArn\": \"arn:aws:iam::000000000000:role/site\"%s}";
        return """
                {"Resources": {"App": {"Type": "AWS::AmplifyGen3::App", "Properties": {"AppName": "%s",
                  "ProductionEnvironment": %s, "PreviewEnvironment": %s}}}}""".formatted(stack,
                environment.formatted(production.isEmpty() ? "" : ", " + production),
                environment.formatted(preview.isEmpty() ? "" : ", " + preview));
    }

    /** No other request than the one for its visibility gives a project the role that reads for its viewers. */
    @Test
    void aProjectGetsARoleForItsViewersOnlyFromWhoMayChangeItsVisibility() {
        String role = ", \"ResourceAccessRole\": \"arn:aws:iam::000000000000:role/viewers\"";
        grantStatements(statement("Allow", "*", "*") + ","
                + statement("Deny", "codebuild:UpdateProjectVisibility", "*"));

        CfnStackWaits.createStack(deployer, stack, project(role), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "codebuild:UpdateProjectVisibility");
        CfnStackWaits.deleteStack(root, stack);
        CfnStackWaits.createStack(deployer, stack, project(", \"Visibility\": \"PRIVATE\""), "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, project(role), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "codebuild:UpdateProjectVisibility");
    }

    private static RequestSpecification gen3() {
        return given().config(RestAssured.config().encoderConfig(RestAssuredJsonUtils.awsEncoderConfig()))
                .contentType(ContentType.JSON).header("Authorization", auth(ACCOUNT, "amplifygen3"));
    }

    private String project(String triggers) {
        return """
                {"Resources": {"Set": {"Type": "AWS::CodeBuild::Project", "Properties": {"Name": "%s",
                 "ServiceRole": "arn:aws:iam::000000000000:role/build", "Artifacts": {"Type": "NO_ARTIFACTS"},
                 "Source": {"Type": "GITHUB", "Location": "https://github.com/acme/app", "BuildSpec": "version: 0.2",
                  "Auth": {"Type": "CODECONNECTIONS",
                   "Resource": "arn:aws:codeconnections:us-east-1:000000000000:connection/build"}},
                 "Environment": {"Type": "LINUX_CONTAINER", "ComputeType": "BUILD_GENERAL1_SMALL",
                  "Image": "busybox"}%s}}}}""".formatted(stack, triggers);
    }

    private static String triggers(boolean webhook, String scope) {
        return """
                , "Triggers": {"Webhook": %s, "ScopeConfiguration": {"Name": "a", "Scope": "%s"}}"""
                .formatted(webhook, scope);
    }

    /** A policy on the canned ACL of a PutBucketAcl holds for the AccessControl a stack gives a bucket. */
    @Test
    void aBucketTakesOnlyAnAclItsCallerMayPut() {
        grantStatements(statement("Allow", "*", "*") + """
                ,{"Effect": "Deny", "Action": "s3:PutBucketAcl", "Resource": "*",
                  "Condition": {"StringLike": {"s3:x-amz-acl": "public-*"}}}""");

        CfnStackWaits.createStack(deployer, stack, bucket("PublicRead"), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "s3:PutBucketAcl");
        CfnStackWaits.deleteStack(root, stack);
        CfnStackWaits.createStack(deployer, stack, bucket("AuthenticatedRead"), "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, bucket("PublicReadWrite"), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "s3:PutBucketAcl");
        CfnStackWaits.updateStack(deployer, stack, bucket("Private"), "UPDATE_COMPLETE");
    }

    /** The rollback of an update asks for the ACL it puts back. */
    @Test
    void aBucketGetsItsEarlierAclBackOnlyFromWhoMayPutIt() {
        grantStatements(statement("Allow", "*", "*"));
        CfnStackWaits.createStack(deployer, stack, bucket("AuthenticatedRead"), "CREATE_COMPLETE");
        grantStatements(statement("Allow", "*", "*") + """
                ,{"Effect": "Deny", "Action": "s3:PutBucketAcl", "Resource": "*",
                  "Condition": {"StringEquals": {"s3:x-amz-acl": "authenticated-read"}}}""");

        String closed = bucket("Private");
        CfnStackWaits.updateStack(deployer, stack, closed.substring(0, closed.length() - 2)
                + CfnStackWaits.failingResourceAfter("Bucket") + "}}", "UPDATE_ROLLBACK_FAILED");
    }

    /** A policy on the fields of an inventory holds for each that an update gives a bucket, and for none it leaves. */
    @Test
    void anInventoryGetsOnlyTheFieldsItsCallerMayInclude() {
        CfnStackWaits.createStack(root, stack, inventories("Size", "ETag"), "CREATE_COMPLETE");
        grantStatements(statement("Allow", "*", "*") + """
                ,{"Effect": "Deny", "Action": "s3:PutInventoryConfiguration", "Resource": "*",
                  "Condition": {"ForAnyValue:StringEquals": {"s3:InventoryAccessibleOptionalFields": "ETag"}}}""");

        CfnStackWaits.updateStack(deployer, stack, inventories("ETag", "ETag"), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "s3:PutInventoryConfiguration");
        CfnStackWaits.updateStack(deployer, stack, inventories("StorageClass", "ETag"), "UPDATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, inventories("StorageClass"), "UPDATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, inventories("StorageClass", "ETag"), "UPDATE_ROLLBACK_COMPLETE");
    }

    private String inventories(String... fields) {
        return """
                {"Resources": {"Bucket": {"Type": "AWS::S3::Bucket", "Properties": {
                  "BucketName": "%s", "InventoryConfigurations": [%s]}}}}""".formatted(stack,
                IntStream.range(0, fields.length).mapToObj(i -> """
                        {"Id": "i%d", "Enabled": true, "IncludedObjectVersions": "All", "ScheduleFrequency": "Weekly",
                         "OptionalFields": ["%s"], "Destination": {"BucketArn": "arn:aws:s3:::reports", "Format": "CSV"}}
                        """.formatted(i, fields[i])).collect(Collectors.joining(",")));
    }

    /** A policy on the days a vault keeps its backups holds for the lock a stack puts on one. */
    @Test
    void aVaultIsLockedOnlyForTheDaysItsCallerMayChoose() {
        grantStatements(statement("Allow", "*", "*") + """
                ,{"Effect": "Deny", "Action": "backup:PutBackupVaultLockConfiguration", "Resource": "*",
                  "Condition": {"NumericLessThan": {"backup:MinRetentionDays": "10"}}}""");

        CfnStackWaits.createStack(deployer, stack, vault(7), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "backup:PutBackupVaultLockConfiguration");
        CfnStackWaits.deleteStack(root, stack);
        CfnStackWaits.createStack(deployer, stack, vault(30), "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, vault(5), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "backup:PutBackupVaultLockConfiguration");
        CfnStackWaits.updateStack(deployer, stack, vault(20), "UPDATE_COMPLETE");
    }

    private String vault(int minRetentionDays) {
        return """
                {"Resources": {"Vault": {"Type": "AWS::Backup::BackupVault", "Properties": {
                  "BackupVaultName": "%s", "LockConfiguration": {"MinRetentionDays": %d}}}}}"""
                .formatted(stack, minRetentionDays);
    }

    /** A policy on the protocol of a Subscribe holds for the subscriptions a stack gives a topic. */
    @Test
    void aTopicTakesOnlySubscriptionsItsCallerMayMake() {
        grantStatements(statement("Allow", "*", "*") + """
                ,{"Effect": "Deny", "Action": "sns:Subscribe", "Resource": "*",
                  "Condition": {"StringEquals": {"sns:Protocol": "email-json"}}}""");

        CfnStackWaits.createStack(deployer, stack, topic("email", "email-json"), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", refusalOf("sns:Subscribe"));
        CfnStackWaits.deleteStack(root, stack);
        CfnStackWaits.createStack(deployer, stack, topic("email"), "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, topic("email", "email-json"), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", refusalOf("sns:Subscribe"));
        CfnStackWaits.updateStack(deployer, stack, topic("email", "email"), "UPDATE_COMPLETE");
    }

    private String topic(String... protocols) {
        String subscriptions = IntStream.range(0, protocols.length)
                .mapToObj(i -> "{\"Protocol\": \"%s\", \"Endpoint\": \"reader%d@example.com\"}".formatted(protocols[i], i))
                .collect(Collectors.joining(", "));
        return """
                {"Resources": {"Topic": {"Type": "AWS::SNS::Topic", "Properties": {
                  "TopicName": "%s", "Subscription": [%s]}}}}""".formatted(stack, subscriptions);
    }

    /** The template stays, and the parameter it reads names another target. */
    @Test
    void aTargetThatAParameterNamesIsChangedOnlyByWhoMayRegisterIt() {
        String parameter = "/" + stack + "/target";
        String template = """
                {"Resources": {"Group": {"Type": "AWS::ElasticLoadBalancingV2::TargetGroup", "Properties": {
                  "TargetType": "ip", "Protocol": "HTTP", "Port": 80, "VpcId": "%s",
                  "Targets": [{"Id": "{{resolve:ssm:%s}}"}]}}}}"""
                .formatted(Ec2Service.defaultVpcId("us-east-1", ACCOUNT), parameter);
        try (SsmClient ssm = AwsTestClients.create(SsmClient.builder(), "test", Region.US_EAST_1)) {
            ssm.putParameter(request -> request.name(parameter).type("String").value("172.31.0.10"));
            cleanup.register(() -> {
                try (SsmClient client = AwsTestClients.create(SsmClient.builder(), "test", Region.US_EAST_1)) {
                    client.deleteParameter(request -> request.name(parameter));
                }
            });
            CfnStackWaits.createStack(root, stack, template, "CREATE_COMPLETE");
            ssm.putParameter(request -> request.name(parameter).type("String").value("172.31.0.11").overwrite(true));
        }

        grant("ssm:GetParameters", "elasticloadbalancing:ModifyTargetGroup");
        CfnStackWaits.updateStack(deployer, stack, template, "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "elasticloadbalancing:RegisterTargets");
        grant("ssm:GetParameters", "elasticloadbalancing:RegisterTargets");
        CfnStackWaits.updateStack(deployer, stack, template, "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "elasticloadbalancing:DeregisterTargets");
        assertEquals(List.of("172.31.0.10"), targets());

        grant("ssm:GetParameters", "elasticloadbalancing:RegisterTargets", "elasticloadbalancing:DeregisterTargets");
        CfnStackWaits.updateStack(deployer, stack, template, "UPDATE_COMPLETE");
        assertEquals(List.of("172.31.0.11"), targets());
    }

    private List<String> targets() {
        try (ElasticLoadBalancingV2Client client = AwsTestClients.create(ElasticLoadBalancingV2Client.builder(),
                "test", Region.US_EAST_1)) {
            return client.describeTargetHealth(request -> request.targetGroupArn(physicalId("Group")))
                    .targetHealthDescriptions().stream()
                    .filter(health -> health.targetHealth().state() != TargetHealthStateEnum.DRAINING)
                    .map(health -> health.target().id()).toList();
        }
    }

    /** A policy on the networks of a hosted zone holds for each that a stack joins one to. */
    @Test
    void aZoneIsJoinedOnlyToTheNetworksItsCallerMayJoin() {
        String open = Ec2Service.defaultVpcId("us-east-1", ACCOUNT);
        String closed = network();
        grantStatements(statement("Allow", "*", "*") + """
                ,{"Effect": "Deny", "Action": ["route53:CreateHostedZone", "route53:AssociateVPCWithHostedZone"],
                  "Resource": "*", "Condition": {"ForAnyValue:StringLike": {"route53:VPCs": "VPCId=%s,*"}}}"""
                .formatted(closed));

        CfnStackWaits.createStack(deployer, stack, zone(closed), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "route53:CreateHostedZone");
        CfnStackWaits.deleteStack(root, stack);
        CfnStackWaits.createStack(deployer, stack, zone(open, closed), "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "route53:AssociateVPCWithHostedZone");
        CfnStackWaits.deleteStack(root, stack);
        CfnStackWaits.createStack(deployer, stack, zone(open), "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, zone(open, closed), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", "route53:AssociateVPCWithHostedZone");
    }

    private String zone(String... vpcs) {
        String networks = Stream.of(vpcs).map(vpc -> "{\"VPCId\": \"%s\", \"VPCRegion\": \"us-east-1\"}".formatted(vpc))
                .collect(Collectors.joining(", "));
        return """
                {"Resources": {"Zone": {"Type": "AWS::Route53::HostedZone", "Properties": {
                  "Name": "%s.example.com", "VPCs": [%s]}}}}""".formatted(stack, networks);
    }

    private String network() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            String id = ec2.createVpc(request -> request.cidrBlock("10.71.0.0/16")).vpc().vpcId();
            cleanup.register(() -> {
                try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
                    client.deleteVpc(request -> request.vpcId(id));
                }
            });
            return id;
        }
    }

    private String bucket(String accessControl) {
        return """
                {"Resources": {"Bucket": {"Type": "AWS::S3::Bucket", "Properties": {
                  "BucketName": "%s", "AccessControl": "%s",
                  "OwnershipControls": {"Rules": [{"ObjectOwnership": "ObjectWriter"}]},
                  "PublicAccessBlockConfiguration": {"BlockPublicAcls": false}}}}}""".formatted(stack, accessControl);
    }

    private String application(String more) {
        return """
                {"Resources": {"Set": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer", "Properties": {
                  "Name": "%s", %s}}}}""".formatted(stack, more);
    }

    private String listener(String more) {
        return """
                {"Resources": {"Balancer": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer", "Properties": {
                  "Name": "%1$s", "Type": "network", "Subnets": ["%2$s"]}},
                  "Group": {"Type": "AWS::ElasticLoadBalancingV2::TargetGroup", "Properties": {
                  "Name": "%1$s", "Protocol": "TCP", "Port": 8080, "VpcId": "%3$s"}},
                  "Set": {"Type": "AWS::ElasticLoadBalancingV2::Listener", "Properties": {
                  "LoadBalancerArn": {"Ref": "Balancer"}, "Port": 81, %4$s
                  "DefaultActions": [{"Type": "forward", "TargetGroupArn": {"Ref": "Group"}}]}}}}"""
                .formatted(stack, Ec2Service.defaultSubnetId("us-east-1", "a", ACCOUNT),
                        Ec2Service.defaultVpcId("us-east-1", ACCOUNT), more);
    }

    /** An ACM certificate, deleted after the test. */
    private String certificate() {
        String arn = acm.requestCertificate(stack + ".example.com", null, null, null, null, null, null, Map.of(),
                "us-east-1").getArn();
        cleanup.register(() -> acm.deleteCertificate(arn, "us-east-1"));
        return arn;
    }

    private String scalingGroup(String version, int maxSize) {
        return """
                {"Resources": {"Template": {"Type": "AWS::EC2::LaunchTemplate", "Properties": {
                  "LaunchTemplateName": "%1$s",
                  "LaunchTemplateData": {"ImageId": "ami-12345678", "InstanceType": "t3.micro"}}},
                  "Set": {"Type": "AWS::AutoScaling::AutoScalingGroup", "Properties": {"AutoScalingGroupName": "%1$s",
                  "MinSize": "0", "MaxSize": "%2$d", "AvailabilityZones": ["us-east-1a"],
                  "LaunchTemplate": {"LaunchTemplateId": {"Ref": "Template"}, "Version": %3$s}}}}}"""
                .formatted(stack, maxSize, version);
    }

    /** {@code template}, a stack that has a {@code Set}, with a resource whose create fails once that is updated. */
    private static String thenFailing(String template) {
        return template.substring(0, template.length() - 2) + CfnStackWaits.failingResourceAfter("Set") + "}}";
    }

    private String classic(String more) {
        return """
                {"Resources": {"Set": {"Type": "AWS::ElasticLoadBalancing::LoadBalancer", "Properties": {
                  "LoadBalancerName": "%s", "Listeners": [{"Protocol": "HTTP", "LoadBalancerPort": "80",
                  "InstancePort": "8080"}], %s}}}}""".formatted(stack, more);
    }

    private static String noted(String template, int note) {
        return template.replace("\"Type\": \"AWS::WAFv2::IPSet\"",
                "\"Metadata\": {\"note\": " + note + "}, \"Type\": \"AWS::WAFv2::IPSet\"");
    }

    private static List<String> setNames() {
        return waf("ListIPSets", "{\"Scope\": \"REGIONAL\"}").getList("IPSets.Name");
    }

    private static JsonPath waf(String action, String body) {
        return given().config(RestAssured.config().encoderConfig(RestAssuredJsonUtils.awsEncoderConfig()))
                .contentType(CONTENT_TYPE_AWS_JSON_1_1)
                .header("X-Amz-Target", "AWSWAF_20190729." + action).header("Authorization", auth(ACCOUNT, "wafv2"))
                .body(body).post("/").then().statusCode(200).extract().jsonPath();
    }

    private void grant(String... actions) {
        grantStatements(Stream.concat(Stream.of("cloudformation:*"), Stream.of(actions))
                .map(action -> statement("Allow", action, "*")).collect(Collectors.joining(",")));
    }

    private void grantStatements(String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), user, "p", policyOf(statements));
    }

    private String tableBucket(String more) {
        return """
                {"Resources": {"Bucket": {"Type": "AWS::S3Tables::TableBucket", "Properties": {
                  "TableBucketName": "%s"%s}}}}""".formatted(stack, more);
    }

    private static String ipSets(String name, String more) {
        return "{\"Resources\": {" + ipSet("Set", name).substring(1) + more + "}}";
    }

    private static String ipSet(String logicalId, String name) {
        return """
                ,"%s": {"Type": "AWS::WAFv2::IPSet", "Properties": {"Name": "%s", "Scope": "REGIONAL",
                  "IPAddressVersion": "IPV4", "Addresses": ["198.51.100.0/24"]}}""".formatted(logicalId, name);
    }

    private String physicalId() {
        return physicalId("Set");
    }

    private String physicalId(String logicalId) {
        return root.describeStackResource(request -> request.stackName(stack).logicalResourceId(logicalId))
                .stackResourceDetail().physicalResourceId();
    }

    private void assertReason(String status, String action) {
        List<String> reasons = reasons(status).toList();
        assertTrue(reasons.stream().anyMatch(reason -> reason.contains(action)), reasons::toString);
    }

    private Stream<String> reasons(String status) {
        return events(status).map(event -> String.valueOf(event.resourceStatusReason()));
    }

    private Stream<StackEvent> events(String status) {
        return root.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .filter(event -> status.equals(event.resourceStatusAsString()))
                .filter(event -> !stack.equals(event.logicalResourceId()));
    }
}
