package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.GetAuthorizerResponse;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingGroup;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.SecurityGroup;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.GetHostedZoneResponse;
import software.amazon.awssdk.services.route53.model.Tag;
import software.amazon.awssdk.services.route53.model.TagResourceType;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetBucketWebsiteResponse;
import software.amazon.awssdk.services.sns.SnsClient;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * What an update changes in a template reaches the service. Each case was a stack that ended in
 * UPDATE_COMPLETE while the service kept the old value.
 */
@QuarkusTest
class CloudFormationInPlaceUpdateIntegrationTest {

    private static final Map<String, String> NEW_TAGS = Map.of("kept", "1", "changed", "new", "added", "y");

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-in-place");

    @Test
    void aHostedZoneGetsTheNewCommentNetworksAndTags() {
        String template = """
                'One':{'Type':'AWS::EC2::VPC','Properties':{'CidrBlock':'10.0.0.0/16'}},
                'Two':{'Type':'AWS::EC2::VPC','Properties':{'CidrBlock':'10.1.0.0/16'}},
                'Zone':{'Type':'AWS::Route53::HostedZone','Properties':{'Name':'in-place.example.',%s}}""";
        create(template.formatted("'HostedZoneConfig':{'Comment':'one'},'HostedZoneTags':" + oldTags()
                + ",'VPCs':[{'VPCId':{'Ref':'One'},'VPCRegion':'us-east-1'}]"));
        String zone = id("Zone");
        update(template.formatted("'HostedZoneConfig':{'Comment':'two'},'HostedZoneTags':" + newTags()
                + ",'VPCs':[{'VPCId':{'Ref':'Two'},'VPCRegion':'us-east-1'}]"));

        assertEquals(zone, id("Zone"));
        Route53Client route53 = stack.client(Route53Client.builder());
        GetHostedZoneResponse updated = route53.getHostedZone(request -> request.id(zone));
        assertEquals("two", updated.hostedZone().config().comment());
        assertEquals(List.of(id("Two")), updated.vpCs().stream().map(vpc -> vpc.vpcId()).toList());
        assertEquals(NEW_TAGS, route53.listTagsForResource(request -> request.resourceId(zone)
                .resourceType(TagResourceType.HOSTEDZONE)).resourceTagSet().tags().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value)));
    }

    @Test
    void aLoadBalancerItsTargetGroupAndARuleGetTheNewTagsAndPriority() {
        String template = network() + """
                ,'Balancer':{'Type':'AWS::ElasticLoadBalancingV2::LoadBalancer','Properties':{'Scheme':'internal',
                  'Subnets':[{'Ref':'First'},{'Ref':'Second'}],'Tags':%1$s}},
                'Targets':{'Type':'AWS::ElasticLoadBalancingV2::TargetGroup','Properties':{'VpcId':{'Ref':'Vpc'},'Port':80,
                  'Protocol':'HTTP','Tags':%1$s}},
                'Listener':{'Type':'AWS::ElasticLoadBalancingV2::Listener','Properties':{'LoadBalancerArn':{'Ref':'Balancer'},
                  'Port':80,'Protocol':'HTTP','DefaultActions':[{'Type':'forward','TargetGroupArn':{'Ref':'Targets'}}]}},
                'Rule':{'Type':'AWS::ElasticLoadBalancingV2::ListenerRule','Properties':{'ListenerArn':{'Ref':'Listener'},
                  'Priority':%2$d,'Conditions':[{'Field':'path-pattern','Values':['/a']}],
                  'Actions':[{'Type':'forward','TargetGroupArn':{'Ref':'Targets'}}]}}""";
        create(template.formatted(oldTags(), 5));
        List<String> ids = List.of(id("Balancer"), id("Targets"), id("Rule"));
        update(template.formatted(newTags(), 6));

        assertEquals(ids, List.of(id("Balancer"), id("Targets"), id("Rule")));
        ElasticLoadBalancingV2Client balancers = stack.client(ElasticLoadBalancingV2Client.builder());
        balancers.describeTags(request -> request.resourceArns(ids.subList(0, 2))).tagDescriptions().forEach(described ->
                assertEquals(NEW_TAGS, described.tags().stream().collect(Collectors.toMap(tag -> tag.key(), tag -> tag.value())),
                        described.resourceArn()));
        assertEquals("6", balancers.describeRules(request -> request.ruleArns(ids.get(2))).rules().getFirst().priority());
    }

    @Test
    void anAutoScalingGroupGetsTheNewTagsAndTargetGroups() {
        String template = network() + """
                ,'One':{'Type':'AWS::ElasticLoadBalancingV2::TargetGroup','Properties':{'VpcId':{'Ref':'Vpc'},'Port':80,
                  'Protocol':'HTTP'}},
                'Two':{'Type':'AWS::ElasticLoadBalancingV2::TargetGroup','Properties':{'VpcId':{'Ref':'Vpc'},'Port':80,
                  'Protocol':'HTTP'}},
                'Template':{'Type':'AWS::EC2::LaunchTemplate','Properties':{'LaunchTemplateData':{
                  'ImageId':'ami-0abcdef1234567890','InstanceType':'t3.micro'}}},
                'Group':{'Type':'AWS::AutoScaling::AutoScalingGroup','Properties':{'MinSize':'0','MaxSize':'1',
                  'VPCZoneIdentifier':[{'Ref':'First'}],'LaunchTemplate':{'LaunchTemplateId':{'Ref':'Template'},'Version':'1'},
                  'TargetGroupARNs':[{'Ref':'%s'}],'Tags':%s}}""";
        create(template.formatted("One", oldTags().replace("}", ",'PropagateAtLaunch':true}")));
        String group = id("Group");
        AutoScalingClient groups = stack.client(AutoScalingClient.builder());
        // Attached and tagged outside the stack, so an update leaves both.
        groups.createOrUpdateTags(request -> request.tags(tag -> tag.resourceId(group).resourceType("auto-scaling-group")
                .key("outside").value("o").propagateAtLaunch(false)));
        update(template.formatted("Two", newTags().replace("}", ",'PropagateAtLaunch':false}")));

        AutoScalingGroup updated = groups.describeAutoScalingGroups(request -> request.autoScalingGroupNames(group))
                .autoScalingGroups().getFirst();
        assertEquals(List.of(id("Two")), updated.targetGroupARNs());
        assertEquals(Map.of("kept", "1", "changed", "new", "added", "y", "outside", "o"), updated.tags().stream()
                .collect(Collectors.toMap(tag -> tag.key(), tag -> tag.value())));
        assertTrue(updated.tags().stream().noneMatch(tag -> tag.propagateAtLaunch()), updated.tags().toString());
    }

    @Test
    void aServiceGetsTheNewLoadBalancers() {
        String template = network() + """
                ,'Balancer':{'Type':'AWS::ElasticLoadBalancingV2::LoadBalancer','Properties':{'Scheme':'internal',
                  'Subnets':[{'Ref':'First'},{'Ref':'Second'}]}},
                'Targets':{'Type':'AWS::ElasticLoadBalancingV2::TargetGroup','Properties':{'VpcId':{'Ref':'Vpc'},'Port':80,
                  'Protocol':'HTTP','TargetType':'ip'}},
                'Listener':{'Type':'AWS::ElasticLoadBalancingV2::Listener','Properties':{'LoadBalancerArn':{'Ref':'Balancer'},
                  'Port':80,'Protocol':'HTTP','DefaultActions':[{'Type':'forward','TargetGroupArn':{'Ref':'Targets'}}]}},
                'Cluster':{'Type':'AWS::ECS::Cluster'},
                'Task':{'Type':'AWS::ECS::TaskDefinition','Properties':{'RequiresCompatibilities':['FARGATE'],
                  'NetworkMode':'awsvpc','Cpu':'256','Memory':'512','ContainerDefinitions':[{'Name':'c','Image':'busybox',
                  'PortMappings':[{'ContainerPort':80}]}]}},
                'Service':{'Type':'AWS::ECS::Service','DependsOn':'Listener','Properties':{'Cluster':{'Ref':'Cluster'},
                  'TaskDefinition':{'Ref':'Task'},'DesiredCount':0,'LaunchType':'FARGATE','NetworkConfiguration':{
                  'AwsvpcConfiguration':{'Subnets':[{'Ref':'First'}]}}%s}}""";
        create(template.formatted(""));
        String service = id("Service");
        update(template.formatted(",'LoadBalancers':[{'ContainerName':'c','ContainerPort':80,"
                + "'TargetGroupArn':{'Ref':'Targets'}}]"));

        assertEquals(service, id("Service"));
        assertEquals(List.of(id("Targets")), stack.client(EcsClient.builder()).describeServices(request -> request
                .cluster(id("Cluster")).services(service)).services().getFirst().loadBalancers().stream()
                .map(balancer -> balancer.targetGroupArn()).toList());
    }

    @Test
    void aSecurityGroupLosesTheDefaultEgressRuleAndGetsTheNewDescription() {
        String template = network() + """
                ,'Group':{'Type':'AWS::EC2::SecurityGroup','Properties':{'VpcId':{'Ref':'Vpc'},'GroupDescription':'g',
                  'SecurityGroupIngress':[{'IpProtocol':'tcp','FromPort':80,'ToPort':80,'CidrIp':'10.0.0.0/8',
                  'Description':'%s'}]%s}}""";
        create(template.formatted("old", ""));
        String group = id("Group");
        update(template.formatted("new", ",'SecurityGroupEgress':[{'IpProtocol':'udp','FromPort':53,'ToPort':53,"
                + "'CidrIp':'10.0.0.2/32'}]"));

        assertEquals(group, id("Group"));
        SecurityGroup updated = stack.client(Ec2Client.builder()).describeSecurityGroups(request -> request.groupIds(group))
                .securityGroups().getFirst();
        assertEquals(List.of("udp"), updated.ipPermissionsEgress().stream().map(rule -> rule.ipProtocol()).toList());
        assertEquals("new", updated.ipPermissions().getFirst().ipRanges().getFirst().description());
    }

    @Test
    void aTopicThatLeavesATopicPolicyOrLosesItGetsTheDefaultPolicyBack() {
        String topics = "'One':{'Type':'AWS::SNS::Topic'},'Two':{'Type':'AWS::SNS::Topic'}";
        String policy = """
                ,'Policy':{'Type':'AWS::SNS::TopicPolicy','Properties':{'Topics':[{'Ref':'%s'}],'PolicyDocument':{
                  'Version':'2012-10-17','Statement':[{'Sid':'granted','Effect':'Allow','Principal':{'AWS':'222222222222'},
                  'Action':'sns:Publish','Resource':'*'}]}}}""";
        create(topics + policy.formatted("One"));
        assertTrue(topicPolicy("One").contains("granted"), topicPolicy("One"));
        update(topics + policy.formatted("Two"));
        assertTrue(topicPolicy("One").contains("__default_statement_ID"), topicPolicy("One"));
        assertTrue(topicPolicy("Two").contains("granted"), topicPolicy("Two"));
        update(topics);
        assertTrue(topicPolicy("Two").contains("__default_statement_ID"), topicPolicy("Two"));
    }

    private String topicPolicy(String topic) {
        return stack.client(SnsClient.builder()).getTopicAttributes(request -> request.topicArn(id(topic))).attributes()
                .get("Policy");
    }

    @Test
    void aFunctionUrlGetsItsFirstCorsSettings() {
        String template = """
                'Role':{'Type':'AWS::IAM::Role','Properties':{'AssumeRolePolicyDocument':{'Version':'2012-10-17','Statement':[
                  {'Effect':'Allow','Principal':{'Service':'lambda.amazonaws.com'},'Action':'sts:AssumeRole'}]}}},
                'Function':{'Type':'AWS::Lambda::Function','Properties':{'Runtime':'python3.12','Handler':'index.handler',
                  'Role':{'Fn::GetAtt':['Role','Arn']},'Code':{'ZipFile':'def handler(event, context): return 1'}}},
                'Url':{'Type':'AWS::Lambda::Url','Properties':{'TargetFunctionArn':{'Ref':'Function'},'AuthType':'NONE'%s}}""";
        create(template.formatted(""));
        update(template.formatted(",'Cors':{'AllowOrigins':['*']}"));

        assertEquals(List.of("*"), stack.client(LambdaClient.builder()).getFunctionUrlConfig(request -> request
                .functionName(id("Function"))).cors().allowOrigins());
    }

    @Test
    void aBucketsWebsiteTakesItsDocumentsByName() {
        String template = "'Site':{'Type':'AWS::S3::Bucket','Properties':{'WebsiteConfiguration':{'IndexDocument':'%s',"
                + "'ErrorDocument':'error.html'}}}";
        create(template.formatted("index.html"));
        update(template.formatted("home.html"));

        GetBucketWebsiteResponse website = stack.client(S3Client.builder()
                .forcePathStyle(true)).getBucketWebsite(request -> request.bucket(id("Site")));
        assertEquals("home.html", website.indexDocument().suffix());
        assertEquals("error.html", website.errorDocument().key());
    }

    @Test
    void aStreamGetsTheNewShardCount() {
        String template = "'Stream':{'Type':'AWS::Kinesis::Stream','Properties':{'ShardCount':%d}}";
        create(template.formatted(1));
        String stream = id("Stream");
        update(template.formatted(2));

        assertEquals(stream, id("Stream"));
        assertEquals(2, stack.client(KinesisClient.builder()).describeStreamSummary(request -> request.streamName(stream))
                .streamDescriptionSummary().openShardCount());
    }

    @Test
    void anAuthorizerGetsAndLosesItsCredentials() {
        String template = """
                'Role':{'Type':'AWS::IAM::Role','Properties':{'AssumeRolePolicyDocument':{'Version':'2012-10-17','Statement':[
                  {'Effect':'Allow','Principal':{'Service':'apigateway.amazonaws.com'},'Action':'sts:AssumeRole'}]}}},
                'Api':{'Type':'AWS::ApiGateway::RestApi','Properties':{'Name':'in-place'}},
                'Authorizer':{'Type':'AWS::ApiGateway::Authorizer','Properties':{'RestApiId':{'Ref':'Api'},'Name':'a',
                  'Type':'TOKEN','IdentitySource':'method.request.header.a','AuthorizerUri':
                  'arn:aws:apigateway:us-east-1:lambda:path/2015-03-31/functions/arn:aws:lambda:us-east-1:000000000000:function:f/invocations'%s}}""";
        create(template.formatted(""));
        update(template.formatted(",'AuthorizerCredentials':{'Fn::GetAtt':['Role','Arn']}"));
        assertEquals("arn:aws:iam::000000000000:role/" + id("Role"), authorizer().authorizerCredentials());
        update(template.formatted(""));
        assertNull(authorizer().authorizerCredentials());
    }

    private GetAuthorizerResponse authorizer() {
        return stack.client(ApiGatewayClient.builder()).getAuthorizer(request -> request.restApiId(id("Api"))
                .authorizerId(id("Authorizer")));
    }

    @Test
    void aRestApiLosesThePolicyTheTemplateDropsAndAFailedUpdateKeepsIt() {
        String api = "'Api':{'Type':'AWS::ApiGateway::RestApi','Properties':{'Name':'in-place'%s}}";
        create(api.formatted("""
                ,'Policy':{'Version':'2012-10-17','Statement':[{'Effect':'Allow','Principal':'*',
                  'Action':'execute-api:Invoke','Resource':'execute-api:/*'}]}"""));
        String declared = resourcePolicy();
        assertTrue(declared.contains("execute-api:Invoke"), declared);

        String dropped = api.formatted("");
        stack.update(template(dropped + CfnStackWaits.failingResourceAfter("Api")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(declared, resourcePolicy());

        update(dropped);
        assertNull(resourcePolicy());
    }

    private String resourcePolicy() {
        return stack.client(ApiGatewayClient.builder()).getRestApi(request -> request.restApiId(id("Api"))).policy();
    }

    /** A network with two subnets, for resources that need two zones. */
    private static String network() {
        return """
                'Vpc':{'Type':'AWS::EC2::VPC','Properties':{'CidrBlock':'10.0.0.0/16'}},
                'First':{'Type':'AWS::EC2::Subnet','Properties':{'VpcId':{'Ref':'Vpc'},'CidrBlock':'10.0.1.0/24',
                  'AvailabilityZone':'us-east-1a'}},
                'Second':{'Type':'AWS::EC2::Subnet','Properties':{'VpcId':{'Ref':'Vpc'},'CidrBlock':'10.0.2.0/24',
                  'AvailabilityZone':'us-east-1b'}}""";
    }

    private static String oldTags() {
        return "[{'Key':'kept','Value':'1'},{'Key':'changed','Value':'old'},{'Key':'dropped','Value':'x'}]";
    }

    private static String newTags() {
        return "[{'Key':'kept','Value':'1'},{'Key':'changed','Value':'new'},{'Key':'added','Value':'y'}]";
    }

    private void create(String resources) {
        stack.create(template(resources));
    }

    private void update(String resources) {
        stack.update(template(resources), "UPDATE_COMPLETE");
    }

    private static String template(String resources) {
        return ("{'Resources':{" + resources + "}}").replace('\'', '"');
    }

    private String id(String logicalId) {
        return stack.client(CloudFormationClient.builder()).describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId(logicalId)).stackResourceDetail().physicalResourceId();
    }
}
