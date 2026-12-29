package io.floci.aws.services.cloudformation;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.ServiceCatalogRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.amp.AmpClient;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.config.ConfigClient;
import software.amazon.awssdk.services.config.model.ConfigRule;
import software.amazon.awssdk.services.config.model.Owner;
import software.amazon.awssdk.services.ec2.Ec2Client;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A stack changes and deletes a resource only as a caller may who is allowed it on the ARN of that resource. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationExactResourceAccessIntegrationTest extends CloudFormationEnforcementFixture {

    /** The action that changes a resource, the one that deletes it and the output that has its ARN. */
    private record Held(String change, String delete, String output) {
    }

    @Test
    void aMigrationIsChangedAndDeletedOnlyByWhoMayDoItToItsParts() {
        assertEachIsAsked(migration("one"), migration("two"), List.of(
                new Held("dms:ModifyReplicationSubnetGroup", "dms:DeleteReplicationSubnetGroup", "Group"),
                new Held("dms:ModifyReplicationInstance", "dms:DeleteReplicationInstance", "Instance"),
                new Held("dms:ModifyEndpoint", "dms:DeleteEndpoint", "Source"),
                new Held("dms:ModifyReplicationTask", "dms:DeleteReplicationTask", "Task"),
                new Held("dms:ModifyReplicationConfig", "dms:DeleteReplicationConfig", "Config")),
                statement("Allow", "dms:DeleteEndpoint", "arn:aws:dms:us-east-1:" + account + ":endpoint:*"));
    }

    @Test
    void aWorkspaceIsChangedAndDeletedOnlyByWhoMayDoItToItsParts() {
        assertEachIsAsked(workspace("one", "QueryMetrics"), workspace("two", "RemoteWrite"), List.of(
                new Held("aps:UpdateWorkspaceAlias", "aps:DeleteWorkspace", "Workspace"),
                new Held("aps:PutResourcePolicy", "aps:DeleteResourcePolicy", "Workspace")));
    }

    @Test
    void aPortfolioAndAProductAreChangedAndDeletedOnlyByWhoMayDoItToThem() {
        String catalog = "servicecatalog:";
        assertEachIsAsked(shelf("one", false), shelf("two", true), List.of(
                new Held(catalog + "UpdatePortfolio", catalog + "DeletePortfolio", "Portfolio"),
                new Held(catalog + "UpdatePortfolioShare", catalog + "DeletePortfolioShare", "Portfolio"),
                new Held(catalog + "UpdateProduct", catalog + "DeleteProduct", "Product"),
                new Held(catalog + "CreateProvisioningArtifact", catalog + "DeleteProduct", "Product"),
                new Held(catalog + "DeleteProvisioningArtifact", catalog + "DeleteProduct", "Product")));
    }

    @Test
    void aVideoStreamKeepsItsDataForLessTimeOnlyByWhoMayUpdateTheRetention() {
        deploy("CreateStack", root, videoStream(24), "CREATE_COMPLETE");
        String stream = "arn:aws:kinesisvideo:us-east-1:" + account + ":stream/" + suffix + "/*";
        String update = statement("Allow", "kinesisvideo:UpdateStream", stream);
        deploy("UpdateStack", caller(STACKS_ONLY, update), videoStream(2), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: kinesisvideo:UpdateDataRetention"));
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "kinesisvideo:UpdateDataRetention", stream)),
                videoStream(2), "UPDATE_COMPLETE");
    }

    /** AWS checks the request that makes the resource under the name the stack generates for it, the end of it too. */
    @ParameterizedTest
    @CsvSource({"SQS::Queue, sqs, CreateQueue, DeleteQueue, FifoQueue",
        "SNS::Topic, sns, CreateTopic, DeleteTopic, FifoTopic"})
    void whatHasNoNameIsMadeOnlyByWhoMayMakeItUnderTheNameItGets(String type, String service, String create,
                                                                 String delete, String fifo) {
        String made = "arn:aws:" + service + ":us-east-1:" + account + ":" + stack + "-Resource-";
        String action = service + ":" + create;
        String deletes = statement("Allow", service + ":" + delete, made + "*");
        String unnamed = resource("AWS::" + type, "");
        String first = resource("AWS::" + type, "\"" + fifo + "\": true");
        assertMadeOnlyOn(action, made, first);

        Map<String, String> ordered = caller(STACKS_ONLY, deletes, statement("Allow", action, made + "*.fifo"));
        deploy("CreateStack", ordered, first, "CREATE_COMPLETE");
        deploy("UpdateStack", ordered, unnamed, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action + " on resource: " + made));
        deploy("UpdateStack", caller(STACKS_ONLY, deletes, statement("Allow", action, made + "*")), unnamed,
                "UPDATE_COMPLETE");
    }

    /** Elastic Load Balancing's generated names are shorter than others and are asked for the same way. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aBalancerOrGroupWithoutANameIsMadeAndReplacedOnlyUnderTheNameItGets(boolean balancer) {
        String kind = balancer ? "LoadBalancer" : "TargetGroup";
        String properties = balancer
                ? "\"Type\": \"network\", \"Subnets\": [\"" + subnet("a") + "\"], \"Scheme\": \"%s\""
                : "\"Protocol\": \"TCP\", \"VpcId\": \"" + Ec2Service.defaultVpcId("us-east-1", account)
                        + "\", \"Port\": %s";
        String first = resource("AWS::ElasticLoadBalancingV2::" + kind,
                properties.formatted(balancer ? "internal" : "80"));
        String second = resource("AWS::ElasticLoadBalancingV2::" + kind,
                properties.formatted(balancer ? "internet-facing" : "8080"));
        String action = "elasticloadbalancing:Create" + kind;
        String made = "arn:aws:elasticloadbalancing:us-east-1:" + account + ":"
                + (balancer ? "loadbalancer/net/" : "targetgroup/") + stack;
        String own = statement("Allow", action, made + "*");
        String others = statement("Allow", action, made + "-other*");
        assertCreateRefused(caller(STACKS_ONLY, others), first, action, made);
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, own), first, "CREATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, others), second, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action + " on resource: " + made));
        deploy("UpdateStack", caller(STACKS_ONLY, own,
                statement("Allow", "elasticloadbalancing:Delete" + kind, made + "*")), second, "UPDATE_COMPLETE");
    }

    private String videoStream(int retention) {
        return resource("AWS::KinesisVideo::Stream",
                "\"Name\": \"" + suffix + "\", \"DataRetentionInHours\": " + retention);
    }

    @Test
    void whatIsMadeInAWorkspaceNeedsTheRightOnThatWorkspace() {
        try (AmpClient workspaces = AwsTestClients.create(AmpClient.builder(), account, Region.US_EAST_1, baseUri)) {
            String arn = workspaces.createWorkspace(request -> request.alias("one")).arn();
            String id = arn.substring(arn.lastIndexOf('/') + 1);
            String prefix = "arn:aws:aps:us-east-1:" + account + ":";
            assertMadeOnlyOn("aps:PutResourcePolicy", arn, resource("AWS::APS::ResourcePolicy",
                    "\"WorkspaceArn\":\"" + arn + "\"," + policy("QueryMetrics")));
            assertMadeOnlyOn("aps:CreateRuleGroupsNamespace", prefix + "rulegroupsnamespace/" + id + "/rules",
                    resource("AWS::APS::RuleGroupsNamespace", "\"Workspace\":\"" + arn
                            + "\",\"Name\":\"rules\",\"Data\":\"groups: []\""));
            assertMadeOnlyOn("aps:CreateAnomalyDetector", arn, resource("AWS::APS::AnomalyDetector",
                    "\"Workspace\":\"" + arn + "\",\"Alias\":\"latency\",\"Configuration\":{\"RandomCutForest\":"
                            + "{\"Query\":\"up\"}}"));
        }
    }

    @Test
    void thePolicyOfAClusterNeedsTheRightOnThatCluster() {
        String arn = given().header("Authorization", auth(account, "kafka")).contentType("application/json").body("""
                {"clusterName": "%s", "serverless": {"vpcConfigs": [{"subnetIds": ["subnet-aaa", "subnet-bbb"]}],
                  "clientAuthentication": {"sasl": {"iam": {"enabled": true}}}}}""".formatted(suffix))
                .post("/api/v2/clusters").then().statusCode(200).extract().jsonPath().getString("clusterArn");
        assertMadeOnlyOn("kafka:PutClusterPolicy", arn, resource("AWS::MSK::ClusterPolicy", """
                "ClusterArn": "%s", "Policy": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                  "Principal": {"AWS": "111122223333"}, "Action": "kafka:DescribeCluster", "Resource": "*"}]}"""
                .formatted(arn)));
    }

    @Test
    void whatAStackNamesByAnotherThingsIdNeedsTheRightOnTheResourceThatIsIn() {
        assertMadeAndDeletedOnlyOn("athena:CreateNamedQuery", "athena:DeleteNamedQuery",
                "arn:aws:athena:us-east-1:" + account + ":workgroup/primary", resource("AWS::Athena::NamedQuery",
                        "\"Database\": \"d\", \"QueryString\": \"SELECT 1\", \"WorkGroup\": \"primary\""));
        String portfolio = catalog("CreatePortfolio", "{\"DisplayName\": \"p\", \"ProviderName\": \"p\"}",
                "PortfolioDetail.Id");
        String option = catalog("CreateTagOption", "{\"Key\": \"team\", \"Value\": \"blue\"}", "TagOptionDetail.Id");
        assertMadeAndDeletedOnlyOn("servicecatalog:AssociateTagOptionWithResource",
                "servicecatalog:DisassociateTagOptionFromResource",
                "arn:aws:catalog:us-east-1:" + account + ":portfolio/" + portfolio,
                resource("AWS::ServiceCatalog::TagOptionAssociation",
                        "\"TagOptionId\": \"" + option + "\", \"ResourceId\": \"" + portfolio + "\""));
    }

    @Test
    void aMountTargetIsDeletedOnlyByWhoMayDoItToItsFileSystem() {
        deploy("CreateStack", root, """
                {"Resources": {
                  "Files": {"Type": "AWS::EFS::FileSystem"},
                  "Mount": {"Type": "AWS::EFS::MountTarget", "Properties": {"FileSystemId": {"Ref": "Files"},
                    "SubnetId": "%s", "SecurityGroups": []}}},
                 "Outputs": {"Files": {"Value": {"Fn::GetAtt": ["Files", "Arn"]}}}}""".formatted(subnet("a")),
                "CREATE_COMPLETE");
        String files = outputs().get("Files");
        String delete = "elasticfilesystem:DeleteMountTarget";
        assertDeleteRefused(delete, files, statement("Allow", "elasticfilesystem:*", files + "-other"));
        deleteStack(caller(STACKS_ONLY, statement("Allow", delete, files),
                statement("Allow", "elasticfilesystem:DeleteFileSystem", files)));
    }

    /** A request names an instance group by its own id, and is checked on the cluster that the group is in. */
    @Test
    void anInstanceGroupIsResizedAndDeletedOnlyByWhoMayDoItToItsCluster() {
        String modify = "elasticmapreduce:ModifyInstanceGroups";
        deploy("CreateStack", root, instanceGroup(1, ""), "CREATE_COMPLETE");
        String cluster = outputs().get("Cluster");
        String other = statement("Allow", modify, cluster + "-other");
        deploy("UpdateStack", caller(STACKS_ONLY, other), instanceGroup(2, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + modify + " on resource: " + cluster));
        String own = statement("Allow", modify, cluster);
        deploy("UpdateStack", caller(STACKS_ONLY, own), instanceGroup(2, ""), "UPDATE_COMPLETE");
        String terminate = statement("Allow", "elasticmapreduce:TerminateJobFlows", cluster);
        assertDeleteRefused(modify, cluster, other + "," + terminate);
        deleteStack(caller(STACKS_ONLY, own, terminate));
    }

    /** A cluster is tagged by its id, and has no attribute with its ARN. */
    @Test
    void aClusterIsTaggedAndUntaggedOnlyByWhoMayDoItToThatCluster() {
        deploy("CreateStack", root, taggedCluster("{\"Key\": \"stage\", \"Value\": \"one\"}"), "CREATE_COMPLETE");
        assertTagged(taggedCluster("{\"Key\": \"stage\", \"Value\": \"two\"}"), "elasticmapreduce:AddTags");
        assertTagged(taggedCluster(""), "elasticmapreduce:RemoveTags");
    }

    private void assertTagged(String template, String action) {
        String cluster = outputs().get("Cluster");
        String roles = allow("iam:PassRole");
        deploy("UpdateStack", caller(STACKS_ONLY, roles, allow(action), statement("Deny", action, cluster)), template,
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action + " on resource: " + cluster));
        deploy("UpdateStack", caller(STACKS_ONLY, roles, statement("Allow", action, cluster)), template,
                "UPDATE_COMPLETE");
    }

    private String taggedCluster(String tag) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::EMR::Cluster", "Properties": {"Name": "tagged", "Tags": [%s],
                    "ReleaseLabel": "emr-7.5.0", "JobFlowRole": "EMR_EC2_DefaultRole", "ServiceRole": "EMR_DefaultRole",
                    "Instances": {"KeepJobFlowAliveWhenNoSteps": true,
                      "MasterInstanceGroup": {"InstanceCount": 1, "InstanceType": "m5.xlarge"},
                      "CoreInstanceGroup": {"InstanceCount": 1, "InstanceType": "m5.xlarge"}}}}},
                 "Outputs": {"Cluster": {"Value":
                   {"Fn::Sub": "arn:aws:elasticmapreduce:us-east-1:%s:cluster/${Cluster}"}}}}""".formatted(tag, account);
    }

    /** Systems Manager and Route 53 are told of what kind it is what they tag, beside its id. */
    @Test
    void whatIsTaggedByItsKindAndIdIsTaggedOnlyByWhoMayTagThat() {
        assertTaggedOnlyOn("ssm:AddTagsToResource", "ssm:us-east-1:" + account + ":patchbaseline/",
                "AWS::SSM::PatchBaseline", "Tags", "\"Name\": \"" + suffix + "\"");
        String change = "route53:ChangeTagsForResource";
        assertTaggedOnlyOn(change, "route53:::healthcheck/", "AWS::Route53::HealthCheck", "HealthCheckTags", """
                "HealthCheckConfig": {"Type": "HTTP", "FullyQualifiedDomainName": "example.com", "Port": 80}""");
        assertTaggedOnlyOn(change, "route53:::hostedzone/", "AWS::Route53::HostedZone", "HostedZoneTags",
                "\"Name\": \"" + suffix + ".example.com\"");
    }

    private void assertTaggedOnlyOn(String action, String ids, String type, String tags, String properties) {
        String template = """
                {"Resources": {"Resource": {"Type": "%s", "Properties": {%s, "%s": [{"Key": "k", "Value": "%%s"}]}}},
                 "Outputs": {"Id": {"Value": {"Ref": "Resource"}}}}""".formatted(type, properties, tags);
        deploy("CreateStack", root, template.formatted("one"), "CREATE_COMPLETE");
        String arn = "arn:aws:" + ids + outputs().get("Id");
        deploy("UpdateStack", caller(STACKS_ONLY, allow(action), statement("Deny", action, arn)),
                template.formatted("two"), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action + " on resource: " + arn));
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", action, arn)), template.formatted("two"),
                "UPDATE_COMPLETE");
        deleteStack(root);
    }

    /** The nodes an association's targets name are checked as the document it runs on them is. */
    @Test
    void anAssociationIsMadeAndChangedOnlyByWhoMayRunItsDocumentOnItsTargets() {
        String node = "arn:aws:ec2:us-east-1:" + account + ":instance/";
        String first = "i-0123456789abcdef0";
        String second = "i-0123456789abcdef1";
        String create = "ssm:CreateAssociation";
        String others = allow("ssm:*") + "," + statement("Deny", create, node + first);
        assertCreateRefused(caller(STACKS_ONLY, others), association(first), create, node + first);
        deleteStack(root);

        String update = "ssm:UpdateAssociation";
        String own = statement("Allow", "ssm:*", "arn:aws:ssm:us-east-1:*:*");
        deploy("CreateStack", caller(STACKS_ONLY, own, statement("Allow", create, node + first)), association(first),
                "CREATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, own, statement("Allow", update, node + first)), association(second),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + update + " on resource: " + node + second));
        deploy("UpdateStack", caller(STACKS_ONLY, own, statement("Allow", update, node + second)), association(second),
                "UPDATE_COMPLETE");
        deleteStack(root);
    }

    /** A stack gives a cluster an API server configuration, when it makes it or later, only as its caller may. */
    @Test
    void aClusterGetsAnApiServerConfigurationOnlyFromWhoMayGiveOne() {
        Map<String, String> maker = caller(STACKS_ONLY, allow("eks:*", "iam:PassRole"), """
                {"Effect": "Deny", "Action": ["eks:CreateCluster", "eks:UpdateClusterConfig"], "Resource": "*",
                 "Condition": {"Bool": {"eks:kubeApiServerConfig": "true"}}}""");
        String configured = cluster(", \"KubeApiServerConfig\": {\"EventTtl\": \"20m\"}");
        assertCreateRefused(maker, configured, "eks:CreateCluster", ":cluster/" + suffix);
        deleteStack(root);

        deploy("CreateStack", maker, cluster(""), "CREATE_COMPLETE");
        deploy("UpdateStack", maker, configured, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: eks:UpdateClusterConfig"));
        deploy("UpdateStack", root, configured, "UPDATE_COMPLETE");
        deleteStack(root);
    }

    private String cluster(String more) {
        return resource("AWS::EKS::Cluster", "\"Name\": \"" + suffix + "\", \"Version\": \"1.33\", \"RoleArn\": "
                + "\"arn:aws:iam::" + account + ":role/eks\"" + more);
    }

    /** An instance's tags are keys of Systems Manager's for the association, and one it does not have is absent. */
    @Test
    void anAssociationIsMadeOnlyOnAnInstanceWithTheTagItsMakerIsAllowed() {
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri)) {
            String instance = ec2.runInstances(request -> request.imageId("ami-0abcdef1234567890")
                    .instanceType("t3.micro").minCount(1).maxCount(1)).instances().getFirst().instanceId();
            try {
                String node = "arn:aws:ec2:us-east-1:" + account + ":instance/";
                String create = "ssm:CreateAssociation";
                Map<String, String> maker = caller(STACKS_ONLY,
                        statement("Allow", "ssm:*", "arn:aws:ssm:us-east-1:*:*"), """
                        {"Effect": "Allow", "Action": "%s", "Resource": "%s*",
                         "Condition": {"StringEquals": {"ssm:resourceTag/team": "blue"}}}""".formatted(create, node));
                assertCreateRefused(maker, association(instance), create, node + instance);
                deleteStack(root);

                ec2.createTags(request -> request.resources(instance).tags(tag -> tag.key("team").value("blue")));
                deploy("CreateStack", maker, association(instance), "CREATE_COMPLETE");
                deleteStack(root);
            } finally {
                ec2.terminateInstances(request -> request.instanceIds(instance));
            }
        }
    }

    private static String association(String instance) {
        return resource("AWS::SSM::Association", "\"Name\":\"AWS-UpdateSSMAgent\",\"Targets\":["
                + "{\"Key\":\"InstanceIds\",\"Values\":[\"" + instance + "\"]}]");
    }

    /** The policy of a queue is taken off it when the queue leaves the list, and with the resource. */
    @Test
    void aQueueLosesItsPolicyOnlyByWhoMaySetItsAttributes() {
        String set = "sqs:SetQueueAttributes";
        String queues = "arn:aws:sqs:us-east-1:" + account + ":" + suffix;
        String first = queues + "-first";
        String second = queues + "-second";
        deploy("CreateStack", root, queuePolicy("{\"Ref\": \"First\"}, {\"Ref\": \"Second\"}"), "CREATE_COMPLETE");

        String alone = queuePolicy("{\"Ref\": \"First\"}");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", set, first)), alone, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + set + " on resource: " + second));
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", set, first), statement("Allow", set, second)),
                alone, "UPDATE_COMPLETE");

        String delete = allow("sqs:DeleteQueue");
        assertDeleteRefused(set, first, delete + "," + statement("Allow", set, second));
        deleteStack(caller(STACKS_ONLY, delete, statement("Allow", set, first)));
    }

    private String queuePolicy(String queues) {
        return """
                {"Resources": {
                  "First": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%1$s-first"}},
                  "Second": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%1$s-second"}},
                  "Policy": {"Type": "AWS::SQS::QueuePolicy", "Properties": {"Queues": [%2$s], "PolicyDocument": {
                    "Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"AWS": "%3$s"},
                      "Action": "sqs:SendMessage", "Resource": "*"}]}}}}}""".formatted(suffix, queues, account);
    }

    /** PutConfigRule names no ARN: the rule that has the name is the one the permission is asked for. */
    @Test
    void aConfigRuleIsPutOnlyByWhoMayPutTheRuleThatHasTheName() {
        String put = "config:PutConfigRule";
        try (ConfigClient config = AwsTestClients.create(ConfigClient.builder(), account, Region.US_EAST_1, baseUri)) {
            config.putConfigRule(request -> request.configRule(rule -> rule.configRuleName(suffix).description("mine")
                    .source(source -> source.owner(Owner.AWS).sourceIdentifier("S3_BUCKET_VERSIONING_ENABLED"))));
            String mine = rule(config).configRuleArn();

            assertCreateRefused(caller(STACKS_ONLY, allow(put) + "," + statement("Deny", put, mine)),
                    configRule("one"), put, mine);
            assertEquals("mine", rule(config).description());
            deleteStack(root);
            deploy("CreateStack", caller(STACKS_ONLY, statement("Allow", put, mine)), configRule("one"),
                    "ROLLBACK_COMPLETE");
            assertThat("the name is taken", stackEvents(), not(containsString("is not authorized to perform")));
            assertEquals("mine", rule(config).description());
            deleteStack(root);
            assertEquals(mine, rule(config).configRuleArn());
            config.deleteConfigRule(request -> request.configRuleName(suffix));
            deploy("CreateStack", root, configRule("one"), "CREATE_COMPLETE");
            String arn = rule(config).configRuleArn();

            deploy("UpdateStack", caller(STACKS_ONLY, allow(put) + "," + statement("Deny", put, arn)),
                    configRule("two"), "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("is not authorized to perform: " + put + " on resource: " + arn));
            assertEquals("one", rule(config).description());
            deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", put, arn)), configRule("two"),
                    "UPDATE_COMPLETE");
            assertEquals("two", rule(config).description());
        }
    }

    private ConfigRule rule(ConfigClient config) {
        return config.describeConfigRules(request -> request.configRuleNames(suffix)).configRules().getFirst();
    }

    private String configRule(String description) {
        return resource("AWS::Config::ConfigRule", "\"ConfigRuleName\":\"" + suffix + "\",\"Description\":\""
                + description + "\",\"Source\":{\"Owner\":\"AWS\",\"SourceIdentifier\":"
                + "\"S3_BUCKET_VERSIONING_ENABLED\"}");
    }

    /** A group's scaling policy is put and removed with the id of its cluster, which the group calls a job flow. */
    @Test
    void anInstanceGroupGetsAndLosesItsScalingPolicyOnlyByWhoMayDoThatToItsCluster() {
        String scaling = """
                , "AutoScalingPolicy": {"Constraints": {"MinCapacity": 1, "MaxCapacity": 2}, "Rules": [{"Name": "out",
                  "Action": {"SimpleScalingPolicyConfiguration": {"ScalingAdjustment": 1}},
                  "Trigger": {"CloudWatchAlarmDefinition": {"ComparisonOperator": "LESS_THAN", "Period": 300,
                    "MetricName": "YARNMemoryAvailablePercentage", "Threshold": 15}}}]}""";
        deploy("CreateStack", root, instanceGroup(1, ""), "CREATE_COMPLETE");
        String cluster = outputs().get("Cluster");
        for (String action : List.of("PutAutoScalingPolicy", "RemoveAutoScalingPolicy")) {
            String change = "elasticmapreduce:" + action;
            String template = instanceGroup(1, action.startsWith("Put") ? scaling : "");
            deploy("UpdateStack", caller(STACKS_ONLY, allow(change), statement("Deny", change, cluster)),
                    template, "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("is not authorized to perform: " + change + " on resource: " + cluster));
            deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", change, cluster)), template,
                    "UPDATE_COMPLETE");
        }
        deleteStack(root);
    }

    private String instanceGroup(int count, String more) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::EMR::Cluster", "Properties": {"Name": "groups",
                    "ReleaseLabel": "emr-7.5.0", "JobFlowRole": "EMR_EC2_DefaultRole", "ServiceRole": "EMR_DefaultRole",
                    "AutoScalingRole": "EMR_AutoScaling_DefaultRole", "Instances": {"KeepJobFlowAliveWhenNoSteps": true,
                      "MasterInstanceGroup": {"InstanceCount": 1, "InstanceType": "m5.xlarge"},
                      "CoreInstanceGroup": {"InstanceCount": 1, "InstanceType": "m5.xlarge"}}}},
                  "Group": {"Type": "AWS::EMR::InstanceGroupConfig", "Properties": {"JobFlowId": {"Ref": "Cluster"},
                    "InstanceRole": "TASK", "InstanceType": "m5.xlarge", "InstanceCount": %d%s}}},
                 "Outputs": {"Cluster": {"Value":
                   {"Fn::Sub": "arn:aws:elasticmapreduce:us-east-1:%s:cluster/${Cluster}"}}}}"""
                .formatted(count, more, account);
    }

    private String catalog(String action, String body, String id) {
        return ServiceCatalogRequests.call(action, account, "us-east-1", body).statusCode(200).extract().path(id);
    }

    private void assertMadeAndDeletedOnlyOn(String create, String delete, String arn, String template) {
        assertMadeOnlyOn(create, arn, template);
        deploy("CreateStack", caller(STACKS_ONLY, statement("Allow", create, arn)), template, "CREATE_COMPLETE");
        assertDeleteRefused(delete, arn, statement("Allow", delete, arn + "-other"));
        deleteStack(caller(STACKS_ONLY, statement("Allow", delete, arn)));
    }

    private void assertDeleteRefused(String action, String arn, String statement) {
        cfn("DeleteStack", caller(STACKS_ONLY, statement)).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString("is not authorized to perform: " + action + " on resource: " + arn));
    }

    private void assertMadeOnlyOn(String action, String arn, String template) {
        assertCreateRefused(caller(STACKS_ONLY, statement("Allow", action, arn + "-other")), template, action, arn);
        deleteStack(root);
    }

    private void assertEachIsAsked(String before, String after, List<Held> resources, String... more) {
        deploy("CreateStack", root, before, "CREATE_COMPLETE");
        Map<String, String> arns = outputs();
        String others = String.join(",", more);
        for (Held refused : resources) {
            String arn = arns.get(refused.output());
            String rest = resources.stream().filter(resource -> resource != refused)
                    .map(resource -> statement("Allow", resource.change(), arns.get(resource.output())))
                    .collect(Collectors.joining(","));
            deploy("UpdateStack", caller(STACKS_ONLY, rest, statement("Allow", refused.change(), arn + "-other")),
                    after, "UPDATE_ROLLBACK_COMPLETE");
            assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                    containsString("is not authorized to perform: " + refused.change() + " on resource: " + arn));
        }
        deploy("UpdateStack", caller(STACKS_ONLY, resources.stream()
                .map(resource -> statement("Allow", resource.change(), arns.get(resource.output())))
                .collect(Collectors.joining(","))), after, "UPDATE_COMPLETE");
        String deletes = resources.stream()
                .map(resource -> statement("Allow", resource.delete(), arns.get(resource.output())))
                .collect(Collectors.joining(","));
        deleteStack(others.isEmpty() ? caller(STACKS_ONLY, deletes) : caller(STACKS_ONLY, deletes, others));
    }

    private Map<String, String> outputs() {
        try (CloudFormationClient stacks = AwsTestClients.create(CloudFormationClient.builder(), account,
                Region.US_EAST_1, baseUri)) {
            return stacks.describeStacks(request -> request.stackName(stack)).stacks().getFirst().outputs().stream()
                    .collect(Collectors.toMap(Output::outputKey, Output::outputValue));
        }
    }

    private String migration(String step) {
        String mappings = """
                {\\"rules\\": [{\\"rule-type\\": \\"selection\\", \\"rule-id\\": \\"1\\", \\"rule-name\\": \\"1\\",\
                 \\"rule-action\\": \\"include\\", \\"object-locator\\":\
                 {\\"schema-name\\": \\"app\\", \\"table-name\\": \\"%s\\"}}]}""".formatted(step);
        return """
                {"Resources": {
                  "Group": {"Type": "AWS::DMS::ReplicationSubnetGroup", "Properties": {
                    "ReplicationSubnetGroupIdentifier": "group-%1$s", "ReplicationSubnetGroupDescription": "%2$s",
                    "SubnetIds": ["%3$s", "%4$s"]}},
                  "Instance": {"Type": "AWS::DMS::ReplicationInstance", "Properties": {
                    "ReplicationInstanceClass": "dms.t3.micro", "AllocatedStorage": %5$d,
                    "ReplicationSubnetGroupIdentifier": {"Ref": "Group"}}},
                  "Source": {"Type": "AWS::DMS::Endpoint", "Properties": {"EndpointType": "source",
                    "EngineName": "mysql", "ServerName": "%2$s.example.com"}},
                  "Target": {"Type": "AWS::DMS::Endpoint", "Properties": {"EndpointType": "target",
                    "EngineName": "kafka", "KafkaSettings": {"Broker": "b:9092"}}},
                  "Task": {"Type": "AWS::DMS::ReplicationTask", "Properties": {"MigrationType": "full-load",
                    "ReplicationInstanceArn": {"Ref": "Instance"}, "SourceEndpointArn": {"Ref": "Source"},
                    "TargetEndpointArn": {"Ref": "Target"}, "TableMappings": "%6$s"}},
                  "Config": {"Type": "AWS::DMS::ReplicationConfig", "Properties": {
                    "ReplicationConfigIdentifier": "config-%1$s", "ReplicationType": "full-load",
                    "SourceEndpointArn": {"Ref": "Source"}, "TargetEndpointArn": {"Ref": "Target"},
                    "ComputeConfig": {"MaxCapacityUnits": 2}, "TableMappings": "%6$s"}}},
                 "Outputs": {
                  "Group": {"Value": {"Fn::Sub": "arn:aws:dms:us-east-1:%7$s:subgrp:${Group}"}},
                  "Instance": {"Value": {"Ref": "Instance"}}, "Source": {"Value": {"Ref": "Source"}},
                  "Task": {"Value": {"Ref": "Task"}}, "Config": {"Value": {"Ref": "Config"}}}}"""
                .formatted(suffix, step, subnet("a"), subnet("b"), "one".equals(step) ? 50 : 60, mappings, account);
    }

    private String subnet(String zone) {
        return Ec2Service.defaultSubnetId("us-east-1", zone, account);
    }

    private static String workspace(String alias, String action) {
        return """
                {"Resources": {
                  "Workspace": {"Type": "AWS::APS::Workspace", "Properties": {"Alias": "%s"}},
                  "Policy": {"Type": "AWS::APS::ResourcePolicy", "Properties": {
                    "WorkspaceArn": {"Ref": "Workspace"}, %s}}},
                 "Outputs": {"Workspace": {"Value": {"Ref": "Workspace"}}}}""".formatted(alias, policy(action));
    }

    private static String shelf(String step, boolean sharesTagOptions) {
        return """
                {"Resources": {
                  "Portfolio": {"Type": "AWS::ServiceCatalog::Portfolio", "Properties": {
                    "DisplayName": "p", "ProviderName": "%1$s"}},
                  "Share": {"Type": "AWS::ServiceCatalog::PortfolioShare", "Properties": {
                    "PortfolioId": {"Ref": "Portfolio"}, "AccountId": "222222222222", "ShareTagOptions": %2$s}},
                  "Product": {"Type": "AWS::ServiceCatalog::CloudFormationProduct", "Properties": {
                    "Name": "p", "Owner": "%1$s", "ProvisioningArtifactParameters": [
                      {"Name": "%1$s", "Info": {"LoadTemplateFromURL": "https://t/%1$s"}}]}}},
                 "Outputs": {
                  "Portfolio": {"Value": {"Fn::Sub":
                    "arn:aws:catalog:us-east-1:${AWS::AccountId}:portfolio/${Portfolio}"}},
                  "Product": {"Value": {"Fn::Sub":
                    "arn:aws:catalog:us-east-1:${AWS::AccountId}:product/${Product}"}}}}"""
                .formatted(step, sharesTagOptions);
    }

    private static String policy(String action) {
        return """
                "PolicyDocument": "{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[{\\"Effect\\":\\"Allow\\",\
                \\"Principal\\":{\\"AWS\\":\\"111122223333\\"},\\"Action\\":\\"aps:%s\\",\
                \\"Resource\\":\\"*\\"}]}\"""".formatted(action);
    }
}
