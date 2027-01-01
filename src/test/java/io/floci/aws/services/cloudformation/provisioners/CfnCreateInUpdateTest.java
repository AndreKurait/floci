package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.InlineMocks;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.mockito.Mockito;
import org.mockito.invocation.Invocation;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;

/**
 * An update that makes a resource anew, because it is gone or because the provisioner finds that it has to replace it,
 * needs the right to create it ({@link ProvisionContext#requireCreate}): one without it is refused before the
 * provisioner writes anything. The change of the template alone does not show such an update.
 */
class CfnCreateInUpdateTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/r";
    private static final Pattern READ = Pattern.compile("(get|find|describe|read|require|has)[A-Z].*");
    private static final Pattern WRITE = Pattern.compile("(create|update|put|delete|remove|start|stop|run|add|register|"
            + "request|import|publish|set|modify|tag|untag|attach|associate|terminate|cancel|enable|disable|restore|"
            + "replace|mint|complete)([A-Z].*)?|handle|create|update|delete");

    /**
     * An update of {@code type} whose template did not change.
     *
     * @param prior      the physical ID the stack holds
     * @param notFound   the error the service answers with when it is asked for what is gone
     * @param attributes what an earlier deploy recorded
     */
    private record Update(Class<? extends CfnResourceProvisioner> owner, String type, String prior, String notFound,
                          Map<String, String> attributes, String properties) {
    }

    private static Update update(Class<? extends CfnResourceProvisioner> owner, String type, String prior,
                                 String notFound, String properties) {
        return new Update(owner, type, prior, notFound, Map.of(), properties);
    }

    private static List<Update> updates() {
        return List.of(
                update(AcmCfnProvisioner.class, "AWS::CertificateManager::Certificate",
                        "arn:aws:acm:us-east-1:000000000000:certificate/c", "ResourceNotFoundException",
                        "{'DomainName':'example.com','ValidationMethod':'DNS'}"),
                update(ApiGatewayRestApiCfnProvisioner.class, "AWS::ApiGateway::Deployment", "deployment",
                        "NotFoundException", "{'RestApiId':'api','Description':'d'}"),
                update(ApiGatewayV2DomainCfnProvisioner.class, "AWS::ApiGatewayV2::DomainName", "api.example.com",
                        "NotFoundException", "{'DomainName':'api.example.com'}"),
                update(AppConfigCfnProvisioner.class, "AWS::AppConfig::Environment", "env", null,
                        "{'ApplicationId':'app','Name':'e'}"),
                update(AppConfigCfnProvisioner.class, "AWS::AppConfig::DeploymentStrategy", "strategy", null,
                        "{'Name':'s','DeploymentDurationInMinutes':1,'GrowthFactor':10,'ReplicateTo':'NONE'}"),
                update(AppConfigDeploymentCfnProvisioner.class, "AWS::AppConfig::Deployment", "app|env|1", null,
                        "{'ApplicationId':'app','EnvironmentId':'env','ConfigurationProfileId':'p',"
                                + "'ConfigurationVersion':'1','DeploymentStrategyId':'s'}"),
                update(AppConfigHostedVersionCfnProvisioner.class, "AWS::AppConfig::HostedConfigurationVersion",
                        "app|p|1", null, "{'ApplicationId':'app','ConfigurationProfileId':'p','Content':'c',"
                                + "'ContentType':'text/plain'}"),
                update(AutoScalingGroupCfnProvisioner.class, "AWS::AutoScaling::LaunchConfiguration", "old",
                        "ValidationError", "{'LaunchConfigurationName':'new','ImageId':'ami-1',"
                                + "'InstanceType':'t3.micro'}"),
                update(AutoScalingGroupCfnProvisioner.class, "AWS::AutoScaling::AutoScalingGroup", "group",
                        "ValidationError", "{'AutoScalingGroupName':'group','MinSize':'0','MaxSize':'1',"
                                + "'LaunchConfigurationName':'lc','AvailabilityZones':['us-east-1a']}"),
                update(BatchCfnProvisioner.class, "AWS::Batch::ComputeEnvironment",
                        "arn:aws:batch:us-east-1:000000000000:compute-environment/old", null,
                        "{'ComputeEnvironmentName':'new','Type':'MANAGED'}"),
                update(BatchCfnProvisioner.class, "AWS::Batch::JobQueue",
                        "arn:aws:batch:us-east-1:000000000000:job-queue/old", null,
                        "{'JobQueueName':'new','Priority':1,'ComputeEnvironmentOrder':"
                                + "[{'Order':1,'ComputeEnvironment':'ce'}]}"),
                update(BatchCfnProvisioner.class, "AWS::Batch::JobDefinition",
                        "arn:aws:batch:us-east-1:000000000000:job-definition/job:1", null,
                        "{'JobDefinitionName':'job','Type':'container','ContainerProperties':{'Image':'i'}}"),
                update(BedrockCfnProvisioner.class, "AWS::Bedrock::ApplicationInferenceProfile", "profile", null,
                        "{'InferenceProfileName':'p','ModelSource':{'CopyFrom':"
                                + "'arn:aws:bedrock:us-east-1::foundation-model/m'}}"),
                update(BedrockAgentCoreCfnProvisioner.class, "AWS::BedrockAgentCore::Runtime", "runtime",
                        "ResourceNotFoundException", "{'AgentRuntimeName':'r','RoleArn':'" + ROLE
                                + "','AgentRuntimeArtifact':{'ContainerConfiguration':{'ContainerUri':'i'}}}"),
                update(BedrockAgentCoreCfnProvisioner.class, "AWS::BedrockAgentCore::RuntimeEndpoint", "endpoint",
                        "ResourceNotFoundException", "{'AgentRuntimeId':'r','Name':'e'}"),
                update(BedrockAgentCoreCfnProvisioner.class, "AWS::BedrockAgentCore::Memory",
                        "arn:aws:bedrock-agentcore:us-east-1:000000000000:memory/m", "ResourceNotFoundException",
                        "{'Name':'m','EventExpiryDuration':30}"),
                update(CloudFrontCfnProvisioner.class, "AWS::CloudFront::ConnectionGroup", "cg",
                        CloudFrontCfnProvisioner.ENTITY_NOT_FOUND, "{'Name':'cg'}"),
                update(CloudFrontCfnProvisioner.class, "AWS::CloudFront::DistributionTenant", "dt",
                        CloudFrontCfnProvisioner.ENTITY_NOT_FOUND,
                        "{'DistributionId':'E1','Name':'dt','Domains':['a.example.com']}"),
                update(CloudFrontCfnProvisioner.class, "AWS::CloudFront::ResponseHeadersPolicy", "p",
                        CloudFrontCfnProvisioner.NO_SUCH_RESPONSE_HEADERS_POLICY,
                        "{'ResponseHeadersPolicyConfig':{'Name':'p'}}"),
                update(CloudFrontCfnProvisioner.class, "AWS::CloudFront::CachePolicy", "p",
                        CloudFrontCfnProvisioner.NO_SUCH_CACHE_POLICY, "{'CachePolicyConfig':{'Name':'p'}}"),
                update(CloudFrontCfnProvisioner.class, "AWS::CloudFront::OriginRequestPolicy", "p",
                        CloudFrontCfnProvisioner.NO_SUCH_ORIGIN_REQUEST_POLICY,
                        "{'OriginRequestPolicyConfig':{'Name':'p'}}"),
                update(CloudFrontCfnProvisioner.class, "AWS::CloudFront::OriginAccessControl", "oac",
                        CloudFrontCfnProvisioner.NO_SUCH_ORIGIN_ACCESS_CONTROL,
                        "{'OriginAccessControlConfig':{'Name':'oac'}}"),
                update(CloudFrontCfnProvisioner.class, "AWS::CloudFront::PublicKey", "k",
                        CloudFrontCfnProvisioner.NO_SUCH_PUBLIC_KEY, "{'PublicKeyConfig':{'Name':'k'}}"),
                update(CloudFrontCfnProvisioner.class, "AWS::CloudFront::KeyGroup", "g",
                        CloudFrontCfnProvisioner.NO_SUCH_KEY_GROUP, "{'KeyGroupConfig':{'Name':'g'}}"),
                update(CloudFrontCfnProvisioner.class, "AWS::CloudFront::Function",
                        "arn:aws:cloudfront::000000000000:function/old", CloudFrontCfnProvisioner.NO_SUCH_FUNCTION,
                        "{'Name':'new','FunctionCode':'c','FunctionConfig':{'Runtime':'cloudfront-js-2.0',"
                                + "'Comment':''}}"),
                update(CloudMapCfnProvisioner.class, "AWS::ServiceDiscovery::HttpNamespace", "ns-1", null,
                        "{'Name':'n'}"),
                update(CloudMapCfnProvisioner.class, "AWS::ServiceDiscovery::Service", "srv-1", null,
                        "{'Name':'s','NamespaceId':'ns-1'}"),
                update(CloudWatchCfnProvisioner.class, "AWS::CloudWatch::Alarm", "alarm", null,
                        "{'AlarmName':'alarm','Namespace':'n','MetricName':'m','Statistic':'Sum','Threshold':1,"
                                + "'EvaluationPeriods':1,'ComparisonOperator':'GreaterThanThreshold'}"),
                update(CloudWatchCompositeAlarmCfnProvisioner.class, "AWS::CloudWatch::CompositeAlarm", "alarm", null,
                        "{'AlarmName':'alarm','AlarmRule':'FALSE'}"),
                update(CloudWatchDashboardCfnProvisioner.class, "AWS::CloudWatch::Dashboard", "dashboard",
                        "ResourceNotFound", "{'DashboardName':'dashboard','DashboardBody':'{}'}"),
                update(CloudWatchInsightRuleCfnProvisioner.class, "AWS::CloudWatch::InsightRule",
                        "arn:aws:service:us-east-1:000000000000:thing", null,
                        "{'RuleName':'rule','RuleState':'ENABLED','RuleBody':'{}'}"),
                update(CloudWatchResourceMetricsConfigurationCfnProvisioner.class,
                        "AWS::CloudWatch::ResourceMetricsConfiguration",
                        "arn:aws:ec2:us-east-1:000000000000:instance/i-1", null,
                        "{'ResourceArn':'arn:aws:ec2:us-east-1:000000000000:instance/i-2','MetricSelections':"
                                + "[{'IncludeMetrics':['m']}]}"),
                update(CodeDeployCfnProvisioner.class, "AWS::CodeDeploy::Application", "app",
                        "ApplicationDoesNotExistException", "{'ApplicationName':'app','ComputePlatform':'Server'}"),
                update(CodeDeployCfnProvisioner.class, "AWS::CodeDeploy::DeploymentConfig", "old", null,
                        "{'DeploymentConfigName':'new'}"),
                update(CodeDeployDeploymentGroupCfnProvisioner.class, "AWS::CodeDeploy::DeploymentGroup", "old", null,
                        "{'ApplicationName':'app','DeploymentGroupName':'new','ServiceRoleArn':'" + ROLE + "'}"),
                update(CodePipelineCfnProvisioner.class, "AWS::CodePipeline::Pipeline", "old", null,
                        "{'Name':'new','RoleArn':'" + ROLE + "','Stages':[]}"),
                update(CodePipelineCfnProvisioner.class, "AWS::CodePipeline::CustomActionType", "Build|Custom|p|1",
                        null, "{'Category':'Build','Provider':'p','Version':'2'}"),
                update(CodePipelineCfnProvisioner.class, "AWS::CodePipeline::Webhook", "old", null,
                        "{'Name':'new','TargetPipeline':'p','TargetAction':'a'}"),
                update(EcsCfnProvisioner.class, "AWS::ECS::Cluster", "cluster", null, "{'ClusterName':'cluster'}"),
                update(EcsCfnProvisioner.class, "AWS::ECS::TaskDefinition",
                        "arn:aws:ecs:us-east-1:000000000000:task-definition/f:1", null,
                        "{'Family':'f','ContainerDefinitions':[{'Name':'c','Image':'i'}]}"),
                update(EcsCfnProvisioner.class, "AWS::ECS::Service",
                        "arn:aws:ecs:us-east-1:000000000000:service/c/old", null,
                        "{'Cluster':'c','ServiceName':'new','TaskDefinition':'t'}"),
                update(EcsCapacityCfnProvisioner.class, "AWS::ECS::CapacityProvider", "cp", null,
                        "{'Name':'cp','AutoScalingGroupProvider':{'AutoScalingGroupArn':'a'}}"),
                update(ElbClassicCfnProvisioner.class, "AWS::ElasticLoadBalancing::LoadBalancer", "lb", null,
                        "{'LoadBalancerName':'lb','AvailabilityZones':['us-east-1a'],'Listeners':"
                                + "[{'LoadBalancerPort':'80','InstancePort':'80','Protocol':'http'}]}"),
                update(ElbV2CfnProvisioner.class, "AWS::ElasticLoadBalancingV2::LoadBalancer",
                        "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/lb/1", null,
                        "{'Name':'lb','Subnets':['subnet-1','subnet-2']}"),
                update(ElbV2CfnProvisioner.class, "AWS::ElasticLoadBalancingV2::TargetGroup",
                        "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/tg/1", null,
                        "{'Name':'tg','Protocol':'HTTP','Port':80,'VpcId':'vpc-1'}"),
                update(ElbV2CfnProvisioner.class, "AWS::ElasticLoadBalancingV2::ListenerRule",
                        "arn:aws:elasticloadbalancing:us-east-1:000000000000:listener-rule/app/lb/1/2/3", "RuleNotFound",
                        "{'ListenerArn':'l','Priority':1,'Conditions':[],'Actions':[]}"),
                update(EmrCfnProvisioner.class, "AWS::EMR::Cluster", "j-1", null,
                        "{'Name':'c','JobFlowRole':'r','ServiceRole':'s','Instances':{'MasterInstanceGroup':"
                                + "{'InstanceCount':1,'InstanceType':'m5.xlarge'},'CoreInstanceGroup':"
                                + "{'InstanceCount':1,'InstanceType':'m5.xlarge'}}}"),
                update(EventsV2CfnProvisioner.class, "AWS::EventsV2::EventBus",
                        "arn:aws:events:us-east-1:000000000000:event-bus-v2/b", null, "{'Name':'b'}"),
                update(EventsV2CfnProvisioner.class, "AWS::EventsV2::Subscriber",
                        "arn:aws:events:us-east-1:000000000000:subscriber/b/s", null, "{'Name':'s'}"),
                update(FirehoseCfnProvisioner.class, "AWS::KinesisFirehose::DeliveryStream", "old", null,
                        "{'DeliveryStreamName':'new'}"),
                update(GlueCatalogCfnProvisioner.class, "AWS::Glue::UserDefinedFunction",
                        "arn:aws:glue:us-east-1:000000000000:userDefinedFunction/db/old", null,
                        "{'DatabaseName':'db','FunctionName':'new'}"),
                update(GlueDefinitionCfnProvisioner.class, "AWS::Glue::Workflow", "old", null, "{'Name':'new'}"),
                update(GlueDefinitionCfnProvisioner.class, "AWS::Glue::CustomEntityType", "entity", null,
                        "{'Name':'entity','RegexString':'a'}"),
                update(GlueTableCfnProvisioner.class, "AWS::Glue::Partition", "000000000000|db|t|[\"old\"]", null,
                        "{'CatalogId':'000000000000','DatabaseName':'db','TableName':'t','PartitionInput':"
                                + "{'Values':['new']}}"),
                update(GuardDutyMalwareProtectionPlanCfnProvisioner.class, "AWS::GuardDuty::MalwareProtectionPlan",
                        "plan", "ResourceNotFoundException", "{'Role':'" + ROLE
                                + "','ProtectedResource':{'S3Bucket':{'BucketName':'b'}}}"),
                update(MwaaCfnProvisioner.class, "AWS::MWAA::Environment", "old", null,
                        "{'Name':'new','DagS3Path':'dags','SourceBucketArn':'arn:aws:s3:::b','ExecutionRoleArn':'" + ROLE
                                + "','NetworkConfiguration':{'SubnetIds':['subnet-1','subnet-2'],"
                                + "'SecurityGroupIds':['sg-1']}}"),
                update(PipesCfnProvisioner.class, "AWS::Pipes::Pipe", "pipe", "NotFoundException",
                        "{'Name':'pipe','Source':'s','Target':'t','RoleArn':'" + ROLE + "'}"),
                update(Route53CfnProvisioner.class, "AWS::Route53::HealthCheck", "hc", "NoSuchHealthCheck",
                        "{'HealthCheckConfig':{'Type':'HTTP','FullyQualifiedDomainName':'example.com'}}"),
                update(Route53CfnProvisioner.class, "AWS::Route53::HostedZone", "Z1", "NoSuchHostedZone",
                        "{'Name':'example.com.'}"),
                update(SchedulerScheduleCfnProvisioner.class, "AWS::Scheduler::Schedule", "s", null,
                        "{'Name':'s','GroupName':'moved','ScheduleExpression':'rate(1 day)','FlexibleTimeWindow':"
                                + "{'Mode':'OFF'},'Target':{'Arn':'a','RoleArn':'" + ROLE + "'}}"),
                update(SchedulerScheduleGroupCfnProvisioner.class, "AWS::Scheduler::ScheduleGroup", "old", null,
                        "{'Name':'new'}"),
                update(ServiceCatalogCfnProvisioner.class, "AWS::ServiceCatalog::PortfolioShare",
                        "port-1|222222222222", null, "{'PortfolioId':'port-1','AccountId':'222222222222',"
                                + "'ShareTagOptions':true}"),
                update(SesCfnProvisioner.class, "AWS::SES::EmailIdentity", "old.example.com", null,
                        "{'EmailIdentity':'example.com'}"),
                update(SesCfnProvisioner.class, "AWS::SES::ConfigurationSet", "old", null, "{'Name':'new'}"),
                new Update(SesEventDestinationCfnProvisioner.class, "AWS::SES::ConfigurationSetEventDestination",
                        "old", null, Map.of("__FlociSesEventDestinationConfigurationSet", "set"),
                        "{'ConfigurationSetName':'set','EventDestination':{'Name':'new','Enabled':true,"
                                + "'MatchingEventTypes':['send'],'SnsDestination':{'TopicARN':"
                                + "'arn:aws:sns:us-east-1:000000000000:t'}}}"),
                new Update(SesReceiptRuleCfnProvisioner.class, "AWS::SES::ReceiptRule", "old", null,
                        Map.of("__FlociSesReceiptRuleSet", "set"),
                        "{'RuleSetName':'set','Rule':{'Name':'new'}}"),
                update(SesReceiptRuleSetCfnProvisioner.class, "AWS::SES::ReceiptRuleSet", "old", null,
                        "{'RuleSetName':'new'}"),
                update(SesTemplateCfnProvisioner.class, "AWS::SES::Template", "old", null,
                        "{'Template':{'TemplateName':'new','SubjectPart':'s'}}"),
                update(SignerCfnProvisioner.class, "AWS::Signer::SigningProfile",
                        "arn:aws:signer:us-east-1:000000000000:/signing-profiles/p", null,
                        "{'PlatformId':'AWSLambda-SHA384-ECDSA'}"),
                update(StepFunctionsCfnProvisioner.class, "AWS::StepFunctions::StateMachine",
                        "arn:aws:states:us-east-1:000000000000:stateMachine:m", "StateMachineDoesNotExist",
                        "{'StateMachineName':'m','RoleArn':'" + ROLE + "','DefinitionString':'{}'}"),
                update(StepFunctionsActivityCfnProvisioner.class, "AWS::StepFunctions::Activity",
                        "arn:aws:states:us-east-1:000000000000:activity:a", "ActivityDoesNotExist", "{'Name':'a'}"),
                update(StepFunctionsAliasCfnProvisioner.class, "AWS::StepFunctions::StateMachineAlias",
                        "arn:aws:states:us-east-1:000000000000:stateMachine:m:a", "ResourceNotFound",
                        "{'Name':'a','RoutingConfiguration':[{'StateMachineVersionArn':"
                                + "'arn:aws:states:us-east-1:000000000000:stateMachine:m:1','Weight':100}]}"),
                // The stub a stack from before the type had a provisioner holds.
                new Update(StepFunctionsVersionCfnProvisioner.class, "AWS::StepFunctions::StateMachineVersion",
                        "Thing-1a2b3c4d", null, Map.of("Arn", "arn:aws:stub:::Thing"),
                        "{'StateMachineArn':'arn:aws:states:us-east-1:000000000000:stateMachine:m'}"),
                update(TransferCfnProvisioner.class, "AWS::Transfer::User",
                        "arn:aws:transfer:us-east-1:000000000000:user/s-1/old", null,
                        "{'ServerId':'s-1','UserName':'new','Role':'" + ROLE + "'}"),
                update(XrayCfnProvisioner.class, "AWS::XRay::SamplingRule",
                        "arn:aws:xray:us-east-1:000000000000:sampling-rule/old", null,
                        "{'SamplingRule':{'RuleName':'new','ResourceARN':'*','Priority':1,'FixedRate':0.1,"
                                + "'ReservoirSize':1,'ServiceName':'*','ServiceType':'*','Host':'*','HTTPMethod':'*',"
                                + "'URLPath':'*'}}"));
    }

    @TestFactory
    Stream<DynamicTest> anUpdateThatMakesAResourceNeedsTheRightToCreateIt() {
        return updates().stream().map(update -> DynamicTest.dynamicTest(update.type(),
                () -> refusesIt(update, work -> work.requireCreate(any(), any(), any()))));
    }

    /** Glue has no request that changes one, so an update deletes it and makes it again under its name. */
    @Test
    void anUpdateOfACustomEntityTypeNeedsTheRightToDeleteItToo() throws Exception {
        Update entity = updates().stream().filter(update -> update.type().endsWith("CustomEntityType")).findFirst()
                .orElseThrow();
        refusesIt(entity, work -> work.requireDelete(any(), any()));
    }

    /** @param right what the caller of the update may not do */
    private static void refusesIt(Update update, Consumer<CfnHandlerWork> right) throws Exception {
        List<Object> services = new ArrayList<>();
        CfnResourceProvisioner provisioner = provisioner(update, services);
        StackResource resource = ProvisionContexts.resource(update.type(), "Thing");
        resource.setPhysicalId(update.prior());
        resource.getAttributes().putAll(update.attributes());
        JsonNode properties = ProvisionContexts.props(update.properties().replace('\'', '"'));
        CfnHandlerWork work = InlineMocks.inlineMock(CfnHandlerWork.class);
        right.accept(doThrow(new AwsException("AccessDenied", "not allowed", 403)).when(work));
        CloudFormationTemplateEngine engine = CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, "stack", MAPPER,
                null);
        ProvisionContext ctx = new ProvisionContext(engine, REGION, ACCOUNT, "stack", update.prior(), event -> { },
                properties, null, null, engine, null, null, null, work);

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource, properties, ctx));

        assertEquals("AccessDenied", refused.getErrorCode(), refused.getMessage());
        assertEquals(List.of(), services.stream()
                .flatMap(service -> Mockito.mockingDetails(service).getInvocations().stream())
                .map(Invocation::getMethod).map(method -> method.getName())
                .filter(name -> WRITE.matcher(name).matches()).toList());
    }

    /** The provisioner over services that hold nothing. */
    private static CfnResourceProvisioner provisioner(Update update, List<Object> services) throws Exception {
        Constructor<?> constructor = Arrays.stream(update.owner().getDeclaredConstructors())
                .filter(candidate -> candidate.getParameterCount() > 0)
                .min(Comparator.comparingInt(Constructor::getParameterCount)).orElseThrow();
        constructor.setAccessible(true);
        List<Object> arguments = new ArrayList<>();
        for (Class<?> parameter : constructor.getParameterTypes()) {
            if (parameter == ObjectMapper.class) {
                arguments.add(MAPPER);
                continue;
            }
            Object service = mock(parameter, invocation -> {
                Class<?> answer = invocation.getMethod().getReturnType();
                if (update.notFound() != null && !answer.isPrimitive() && answer != Optional.class
                        && READ.matcher(invocation.getMethod().getName()).matches()) {
                    throw new AwsException(update.notFound(), "gone", 404);
                }
                if ("arn".equals(invocation.getMethod().getName())) {
                    return "arn:aws:service:us-east-1:000000000000:thing";
                }
                return Mockito.RETURNS_DEFAULTS.answer(invocation);
            });
            services.add(service);
            arguments.add(service);
        }
        return (CfnResourceProvisioner) constructor.newInstance(arguments.toArray());
    }
}
