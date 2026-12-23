package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.CloudFormationSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Filter;
import software.amazon.awssdk.services.ec2.model.NetworkAcl;
import software.amazon.awssdk.services.ec2.model.RouteTable;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.RRType;
import software.amazon.awssdk.services.servicediscovery.ServiceDiscoveryClient;
import software.amazon.awssdk.services.servicediscovery.model.ServiceFilterName;
import software.amazon.awssdk.services.sns.SnsClient;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Resources created at the same time that all change one parent: the parent ends up with every one of them. */
@QuarkusTest
@TestProfile(CloudFormationSettingsProfile.class)
@Timeout(120)
class CloudFormationConcurrentCreateIntegrationTest {

    private static final int CHILDREN = 24;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-concurrent");

    @Test
    void networkOfOneVpc() {
        create("""
                'Vpc':{'Type':'AWS::EC2::VPC','Properties':{'CidrBlock':'10.0.0.0/16'}},
                'Gateway':{'Type':'AWS::EC2::InternetGateway'},
                'Attachment':{'Type':'AWS::EC2::VPCGatewayAttachment','Properties':{
                  'VpcId':{'Ref':'Vpc'},'InternetGatewayId':{'Ref':'Gateway'}}},
                'Table':{'Type':'AWS::EC2::RouteTable','Properties':{'VpcId':{'Ref':'Vpc'}}},
                'Acl':{'Type':'AWS::EC2::NetworkAcl','Properties':{'VpcId':{'Ref':'Vpc'}}},
                'Group':{'Type':'AWS::EC2::SecurityGroup','Properties':{
                  'GroupDescription':'one group','VpcId':{'Ref':'Vpc'}}}""",
                each("Subnet", "EC2::Subnet", "'VpcId':{'Ref':'Vpc'},'CidrBlock':'10.0.#.0/24'"),
                each("Association", "EC2::SubnetRouteTableAssociation",
                        "'RouteTableId':{'Ref':'Table'},'SubnetId':{'Ref':'Subnet#'}"),
                each("Route", "EC2::Route", "'RouteTableId':{'Ref':'Table'},'DestinationCidrBlock':'172.16.#.0/24',"
                        + "'GatewayId':{'Ref':'Gateway'}", "Attachment"),
                each("Entry", "EC2::NetworkAclEntry", "'NetworkAclId':{'Ref':'Acl'},'RuleNumber':1#,'Protocol':-1,"
                        + "'RuleAction':'allow','CidrBlock':'10.0.#.0/24'"),
                each("AclAssociation", "EC2::SubnetNetworkAclAssociation",
                        "'NetworkAclId':{'Ref':'Acl'},'SubnetId':{'Ref':'Subnet#'}"),
                each("Endpoint", "EC2::VPCEndpoint", "'VpcId':{'Ref':'Vpc'},'SubnetIds':[{'Ref':'Subnet#'}],"
                        + "'ServiceName':'com.amazonaws.us-east-1.sqs','VpcEndpointType':'Interface'"),
                each("Ingress", "EC2::SecurityGroupIngress", "'GroupId':{'Fn::GetAtt':['Group','GroupId']},"
                        + "'IpProtocol':'tcp','FromPort':80#,'ToPort':80#,'CidrIp':'10.0.0.0/8'"),
                each("Egress", "EC2::SecurityGroupEgress", "'GroupId':{'Fn::GetAtt':['Group','GroupId']},"
                        + "'IpProtocol':'tcp','FromPort':80#,'ToPort':80#,'CidrIp':'10.0.0.0/8'"),
                each("Address", "EC2::EIP", "'Domain':'vpc'", "Attachment"),
                each("Nat", "EC2::NatGateway", "'AllocationId':{'Fn::GetAtt':['Address#','AllocationId']},"
                        + "'SubnetId':{'Ref':'Subnet#'}"));

        Ec2Client ec2 = stack.client(Ec2Client.builder());
        RouteTable table = ec2.describeRouteTables(request -> request.routeTableIds(id("Table"))).routeTables().getFirst();
        assertEquals(CHILDREN, table.associations().size());
        assertEquals(CHILDREN, table.routes().stream().filter(route -> id("Gateway").equals(route.gatewayId())).count());
        assertEquals(CHILDREN, ec2.describeVpcEndpoints(request -> request.filters(
                Filter.builder().name("vpc-id").values(id("Vpc")).build())).vpcEndpoints().size());
        NetworkAcl acl = ec2.describeNetworkAcls(request -> request.networkAclIds(id("Acl"))).networkAcls().getFirst();
        assertEquals(CHILDREN, acl.associations().size());
        assertEquals(CHILDREN, acl.entries().stream().filter(entry -> !entry.egress() && entry.ruleNumber() < 32767).count());
        assertEquals(2 * CHILDREN, ec2.describeSecurityGroupRules(request -> request.filters(
                Filter.builder().name("group-id").values(id("Group")).build())).securityGroupRules().stream()
                .filter(rule -> "tcp".equals(rule.ipProtocol())).count());
        assertEquals(CHILDREN, ec2.describeNatGateways(request -> request.filter(
                Filter.builder().name("vpc-id").values(id("Vpc")).build())).natGateways().stream()
                .flatMap(nat -> nat.natGatewayAddresses().stream()).map(address -> address.allocationId()).distinct().count());
    }

    @Test
    void policiesOfOneRoleAndPermissionsAndAliasesOfOneFunction() {
        create("""
                'Role':{'Type':'AWS::IAM::Role','Properties':{'AssumeRolePolicyDocument':{'Version':'2012-10-17','Statement':[
                  {'Effect':'Allow','Principal':{'Service':'lambda.amazonaws.com'},'Action':'sts:AssumeRole'}]}}},
                'Function':{'Type':'AWS::Lambda::Function','Properties':{'Runtime':'python3.12','Handler':'index.handler',
                  'Role':{'Fn::GetAtt':['Role','Arn']},'Code':{'ZipFile':'def handler(event, context): return 1'}}},
                'Version':{'Type':'AWS::Lambda::Version','Properties':{'FunctionName':{'Ref':'Function'}}}""",
                each("Policy", "IAM::Policy", "'PolicyName':'p#','Roles':[{'Ref':'Role'}],'PolicyDocument':{"
                        + "'Version':'2012-10-17','Statement':[{'Effect':'Allow','Action':'s3:GetObject','Resource':'*'}]}"),
                each("Profile", "IAM::InstanceProfile", "'Roles':[{'Ref':'Role'}]"),
                each("Permission", "Lambda::Permission", "'FunctionName':{'Ref':'Function'},"
                        + "'Action':'lambda:InvokeFunction','Principal':'sns.amazonaws.com',"
                        + "'SourceArn':'arn:aws:sns:us-east-1:000000000000:t#'"),
                each("Alias", "Lambda::Alias", "'FunctionName':{'Ref':'Function'},'Name':'a#',"
                        + "'FunctionVersion':{'Fn::GetAtt':['Version','Version']}"));

        IamClient iam = stack.client(IamClient.builder());
        assertEquals(CHILDREN, iam.listRolePolicies(request -> request.roleName(id("Role"))).policyNames().size());
        assertEquals(CHILDREN, iam.listInstanceProfilesForRole(request -> request.roleName(id("Role")))
                .instanceProfiles().size());
        LambdaClient lambda = stack.client(LambdaClient.builder());
        assertEquals(CHILDREN, statements(lambda.getPolicy(request -> request.functionName(id("Function"))).policy()));
        assertEquals(CHILDREN, lambda.listAliases(request -> request.functionName(id("Function"))).aliases().size());
    }

    @Test
    void partsOfOneRestApi() {
        create("""
                'Plan':{'Type':'AWS::ApiGateway::UsagePlan','Properties':{'UsagePlanName':'concurrent'}},
                'Api':{'Type':'AWS::ApiGateway::RestApi','Properties':{'Name':'concurrent'}},
                'Deployment':{'Type':'AWS::ApiGateway::Deployment','DependsOn':'Method0','Properties':{
                  'RestApiId':{'Ref':'Api'}}}""",
                each("Key", "ApiGateway::ApiKey", "'Name':'concurrent#','Enabled':true"),
                each("PlanKey", "ApiGateway::UsagePlanKey",
                        "'KeyId':{'Ref':'Key#'},'KeyType':'API_KEY','UsagePlanId':{'Ref':'Plan'}"),
                each("Resource", "ApiGateway::Resource", "'RestApiId':{'Ref':'Api'},"
                        + "'ParentId':{'Fn::GetAtt':['Api','RootResourceId']},'PathPart':'p#'"),
                each("Method", "ApiGateway::Method", "'RestApiId':{'Ref':'Api'},'ResourceId':{'Ref':'Resource#'},"
                        + "'HttpMethod':'GET','AuthorizationType':'NONE','Integration':{'Type':'MOCK'}"),
                each("Model", "ApiGateway::Model", "'RestApiId':{'Ref':'Api'},'Name':'child#',"
                        + "'ContentType':'application/json','Schema':{'type':'object'}"),
                each("Validator", "ApiGateway::RequestValidator", "'RestApiId':{'Ref':'Api'},'Name':'v#'"),
                each("Stage", "ApiGateway::Stage", "'RestApiId':{'Ref':'Api'},'DeploymentId':{'Ref':'Deployment'},"
                        + "'StageName':'s#'"));

        ApiGatewayClient apis = stack.client(ApiGatewayClient.builder());
        assertEquals(CHILDREN, apis.getResources(request -> request.restApiId(id("Api")).limit(500)).items().stream()
                .filter(resource -> resource.hasResourceMethods() && resource.resourceMethods().containsKey("GET")).count());
        assertEquals(CHILDREN, apis.getModels(request -> request.restApiId(id("Api")).limit(500)).items().stream()
                .filter(model -> model.name().startsWith("child")).count());
        assertEquals(CHILDREN, apis.getRequestValidators(request -> request.restApiId(id("Api")).limit(500)).items().size());
        assertEquals(CHILDREN, apis.getStages(request -> request.restApiId(id("Api"))).item().size());
        assertEquals(CHILDREN, apis.getUsagePlanKeys(request -> request.usagePlanId(id("Plan")).limit(500)).items().size());
    }

    @Test
    void partsOfOneHttpApi() {
        create("'Api':{'Type':'AWS::ApiGatewayV2::Api','Properties':{'Name':'concurrent','ProtocolType':'HTTP'}}",
                each("Integration", "ApiGatewayV2::Integration", "'ApiId':{'Ref':'Api'},'IntegrationType':'HTTP_PROXY',"
                        + "'IntegrationMethod':'GET','IntegrationUri':'https://example.com/#','PayloadFormatVersion':'1.0'"),
                each("Route", "ApiGatewayV2::Route", "'ApiId':{'Ref':'Api'},'RouteKey':'GET /p#',"
                        + "'Target':{'Fn::Sub':'integrations/${Integration#}'}"),
                each("Stage", "ApiGatewayV2::Stage", "'ApiId':{'Ref':'Api'},'StageName':'s#'"));

        ApiGatewayV2Client apis = stack.client(ApiGatewayV2Client.builder());
        assertEquals(CHILDREN, apis.getIntegrations(request -> request.apiId(id("Api")).maxResults("500")).items().size());
        assertEquals(CHILDREN, apis.getRoutes(request -> request.apiId(id("Api")).maxResults("500")).items().size());
        assertEquals(CHILDREN, apis.getStages(request -> request.apiId(id("Api")).maxResults("500")).items().size());
    }

    @Test
    void rulesOfOneListener() {
        create("""
                'Vpc':{'Type':'AWS::EC2::VPC','Properties':{'CidrBlock':'10.0.0.0/16'}},
                'First':{'Type':'AWS::EC2::Subnet','Properties':{'VpcId':{'Ref':'Vpc'},'CidrBlock':'10.0.1.0/24',
                  'AvailabilityZone':'us-east-1a'}},
                'Second':{'Type':'AWS::EC2::Subnet','Properties':{'VpcId':{'Ref':'Vpc'},'CidrBlock':'10.0.2.0/24',
                  'AvailabilityZone':'us-east-1b'}},
                'Balancer':{'Type':'AWS::ElasticLoadBalancingV2::LoadBalancer','Properties':{'Scheme':'internal',
                  'Subnets':[{'Ref':'First'},{'Ref':'Second'}]}},
                'Listener':{'Type':'AWS::ElasticLoadBalancingV2::Listener','Properties':{'Port':80,'Protocol':'HTTP',
                  'LoadBalancerArn':{'Ref':'Balancer'},
                  'DefaultActions':[{'Type':'fixed-response','FixedResponseConfig':{'StatusCode':'404'}}]}},
                'Default':{'Type':'AWS::CertificateManager::Certificate','Properties':{'DomainName':'concurrent.example'}},
                'Secure':{'Type':'AWS::ElasticLoadBalancingV2::Listener','Properties':{'Port':443,'Protocol':'HTTPS',
                  'LoadBalancerArn':{'Ref':'Balancer'},'Certificates':[{'CertificateArn':{'Ref':'Default'}}],
                  'DefaultActions':[{'Type':'fixed-response','FixedResponseConfig':{'StatusCode':'404'}}]}}""",
                each("Certificate", "CertificateManager::Certificate", "'DomainName':'c#.concurrent.example'"),
                each("Further", "ElasticLoadBalancingV2::ListenerCertificate",
                        "'ListenerArn':{'Ref':'Secure'},'Certificates':[{'CertificateArn':{'Ref':'Certificate#'}}]"),
                each("Target", "ElasticLoadBalancingV2::TargetGroup",
                        "'VpcId':{'Ref':'Vpc'},'Port':80,'Protocol':'HTTP'"),
                each("Rule", "ElasticLoadBalancingV2::ListenerRule", "'ListenerArn':{'Ref':'Listener'},'Priority':1#,"
                        + "'Conditions':[{'Field':'path-pattern','Values':['/p#']}],"
                        + "'Actions':[{'Type':'forward','TargetGroupArn':{'Ref':'Target#'}}]"));

        ElasticLoadBalancingV2Client balancers = stack.client(ElasticLoadBalancingV2Client.builder());
        assertEquals(CHILDREN, balancers.describeRules(request -> request.listenerArn(id("Listener"))).rules().stream()
                .filter(rule -> !rule.isDefault()).count());
        assertEquals(CHILDREN, balancers.describeTargetGroups(request -> request.loadBalancerArn(id("Balancer")))
                .targetGroups().size());
        assertEquals(CHILDREN, balancers.describeListenerCertificates(request -> request.listenerArn(id("Secure")))
                .certificates().stream().filter(certificate -> !certificate.isDefault()).count());
    }

    @Test
    void childrenOfOtherParents() {
        create("""
                'Logs':{'Type':'AWS::Logs::LogGroup'},
                'Topic':{'Type':'AWS::SNS::Topic'},
                'Zone':{'Type':'AWS::Route53::HostedZone','Properties':{'Name':'concurrent.example.'}},
                'Bus':{'Type':'AWS::Events::EventBus','Properties':{'Name':'concurrent'}},
                'Key':{'Type':'AWS::KMS::Key','Properties':{'KeyPolicy':{'Version':'2012-10-17','Statement':[
                  {'Effect':'Allow','Principal':{'AWS':'*'},'Action':'kms:*','Resource':'*'}]}}},
                'Namespace':{'Type':'AWS::ServiceDiscovery::HttpNamespace','Properties':{'Name':'concurrent'}}""",
                each("Stream", "Logs::LogStream", "'LogGroupName':{'Ref':'Logs'},'LogStreamName':'s#'"),
                each("Filter", "Logs::MetricFilter", "'LogGroupName':{'Ref':'Logs'},'FilterPattern':'',"
                        + "'MetricTransformations':[{'MetricName':'m#','MetricNamespace':'n','MetricValue':'1'}]"),
                each("Queue", "SQS::Queue", ""),
                each("Subscription", "SNS::Subscription", "'TopicArn':{'Ref':'Topic'},'Protocol':'sqs',"
                        + "'Endpoint':{'Fn::GetAtt':['Queue#','Arn']}"),
                each("Record", "Route53::RecordSet", "'HostedZoneId':{'Ref':'Zone'},'Name':'r#.concurrent.example.',"
                        + "'Type':'A','TTL':'60','ResourceRecords':['192.0.2.1']"),
                each("Rule", "Events::Rule", "'EventBusName':{'Ref':'Bus'},'EventPattern':{'source':['s#']}"),
                each("Alias", "KMS::Alias", "'AliasName':'alias/concurrent-#','TargetKeyId':{'Ref':'Key'}"),
                each("Service", "ServiceDiscovery::Service", "'NamespaceId':{'Ref':'Namespace'},'Name':'s#'"),
                each("Statement", "Events::EventBusPolicy", "'EventBusName':{'Ref':'Bus'},'StatementId':'s#','Statement':{"
                        + "'Effect':'Allow','Principal':{'AWS':'arn:aws:iam::222222222222:root'},"
                        + "'Action':'events:PutEvents','Resource':{'Fn::GetAtt':['Bus','Arn']}}"),
                each("Grant", "Events::EventBusPolicy", "'EventBusName':{'Ref':'Bus'},'StatementId':'g#',"
                        + "'Action':'events:PutEvents','Principal':'222222222222'"));

        CloudWatchLogsClient logs = stack.client(CloudWatchLogsClient.builder());
        assertEquals(CHILDREN, logs.describeLogStreams(request -> request.logGroupName(id("Logs"))).logStreams().size());
        assertEquals(CHILDREN, logs.describeMetricFilters(request -> request.logGroupName(id("Logs"))).metricFilters().size());
        assertEquals(CHILDREN, stack.client(SnsClient.builder())
                .listSubscriptionsByTopic(request -> request.topicArn(id("Topic"))).subscriptions().size());
        assertEquals(CHILDREN, stack.client(Route53Client.builder())
                .listResourceRecordSets(request -> request.hostedZoneId(id("Zone"))).resourceRecordSets().stream()
                .filter(record -> record.type() == RRType.A).count());
        EventBridgeClient events = stack.client(EventBridgeClient.builder());
        assertEquals(CHILDREN, events.listRules(request -> request.eventBusName(id("Bus"))).rules().size());
        assertEquals(2 * CHILDREN, statements(events.describeEventBus(request -> request.name(id("Bus"))).policy()));
        assertEquals(CHILDREN, stack.client(KmsClient.builder())
                .listAliases(request -> request.keyId(id("Key"))).aliases().size());
        assertEquals(CHILDREN, stack.client(ServiceDiscoveryClient.builder()).listServices(request -> request.filters(
                filter -> filter.name(ServiceFilterName.NAMESPACE_ID).values(id("Namespace")))).services().size());
    }

    @Test
    void numbersThatOneParentGivesOut() {
        create("""
                'Application':{'Type':'AWS::AppConfig::Application','Properties':{'Name':'concurrent'}},
                'Profile':{'Type':'AWS::AppConfig::ConfigurationProfile','Properties':{'Name':'one','LocationUri':'hosted',
                  'ApplicationId':{'Ref':'Application'}}},
                'Cluster':{'Type':'AWS::ECS::Cluster'},
                'Template':{'Type':'AWS::EC2::LaunchTemplate','Properties':{'LaunchTemplateData':{
                  'ImageId':'ami-0abcdef1234567890','InstanceType':'t3.micro'}}},
                'Group':{'Type':'AWS::AutoScaling::AutoScalingGroup','Properties':{'MinSize':'0','MaxSize':'1',
                  'AvailabilityZones':['us-east-1a'],
                  'LaunchTemplate':{'LaunchTemplateId':{'Ref':'Template'},'Version':'1'}}}""",
                each("Environment", "AppConfig::Environment", "'ApplicationId':{'Ref':'Application'},'Name':'e#'"),
                each("Content", "AppConfig::HostedConfigurationVersion", "'ApplicationId':{'Ref':'Application'},"
                        + "'ConfigurationProfileId':{'Ref':'Profile'},'Content':'c#','ContentType':'text/plain'"),
                each("Hook", "AutoScaling::LifecycleHook", "'AutoScalingGroupName':{'Ref':'Group'},"
                        + "'LifecycleHookName':'h#','LifecycleTransition':'autoscaling:EC2_INSTANCE_TERMINATING'"),
                each("Policy", "AutoScaling::ScalingPolicy", "'AutoScalingGroupName':{'Ref':'Group'},"
                        + "'AdjustmentType':'ChangeInCapacity','ScalingAdjustment':1"),
                each("Service", "ECS::Service",
                        "'Cluster':{'Ref':'Cluster'},'TaskDefinition':{'Ref':'Definition#'},'DesiredCount':0"),
                each("Definition", "ECS::TaskDefinition", "'Family':'concurrent','ContainerDefinitions':[{'Name':'c',"
                        + "'Image':'busybox','Memory':128,'Command':['c#']}]"));

        AppConfigClient configurations = stack.client(AppConfigClient.builder());
        assertEquals(CHILDREN, configurations.listEnvironments(request -> request.applicationId(id("Application"))
                .maxResults(50)).items().size());
        assertEquals(CHILDREN, configurations.listHostedConfigurationVersions(request -> request
                .applicationId(id("Application")).configurationProfileId(id("Profile")).maxResults(50)).items().stream()
                .map(version -> version.versionNumber()).distinct().count());
        AutoScalingClient groups = stack.client(AutoScalingClient.builder());
        assertEquals(CHILDREN, groups.describeLifecycleHooks(request -> request.autoScalingGroupName(id("Group")))
                .lifecycleHooks().size());
        assertEquals(CHILDREN, groups.describePolicies(request -> request.autoScalingGroupName(id("Group")))
                .scalingPolicies().size());
        EcsClient ecs = stack.client(EcsClient.builder());
        assertEquals(CHILDREN, ecs.listTaskDefinitions(request -> request.familyPrefix("concurrent"))
                .taskDefinitionArns().size());
        assertEquals(CHILDREN, ecs.listServices(request -> request.cluster(id("Cluster")).maxResults(100))
                .serviceArns().size());
    }

    private static int statements(String policy) {
        return JacksonConfig.jsonMapper().readTree(policy).path("Statement").size();
    }

    private void create(String parents, String... children) {
        stack.create(("{'Resources':{" + parents + "," + String.join(",", children) + "}}").replace('\'', '"'));

        List<StackEvent> events = stack.client(CloudFormationClient.builder())
                .describeStackEventsPaginator(request -> request.stackName(stack.name())).stackEvents().stream().toList();
        Set<String> creating = new HashSet<>();
        int together = 0;
        for (StackEvent event : events.reversed()) {
            if ("CREATE_IN_PROGRESS".equals(event.resourceStatusAsString())) {
                creating.add(event.logicalResourceId());
            } else {
                creating.remove(event.logicalResourceId());
            }
            together = Math.max(together, creating.size() - 1);
        }
        assertTrue(together > 2, "resources created at the same time: " + together);
    }

    /** {@link #CHILDREN} resources of one type, each {@code #} in their properties their number. */
    private static String each(String name, String type, String properties, String... dependsOn) {
        String after = List.of(dependsOn).stream().map(id -> "'" + id + "'").collect(Collectors.joining(",", "[", "]"));
        return IntStream.range(0, CHILDREN)
                .mapToObj(i -> "'" + name + i + "':{'Type':'AWS::" + type + "','DependsOn':" + after + ",'Properties':{"
                        + properties.replace("#", String.valueOf(i)) + "}}")
                .collect(Collectors.joining(","));
    }

    private String id(String logicalId) {
        return stack.client(CloudFormationClient.builder()).describeStackResource(request -> request
                .stackName(stack.name()).logicalResourceId(logicalId)).stackResourceDetail().physicalResourceId();
    }
}
