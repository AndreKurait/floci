package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestChecks.Check;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.PassedRoleLookup;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.InstanceProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The roles each type's template gives it, as the generated table of passed roles reads them. */
class CfnRoleRequestsTest {

    private static final Path SCHEMAS = Path.of("src/test/resources/cloudformation/schema-surface.tsv");
    private static final Path PROPERTY_TYPES = Path.of("src/main/resources/aws/cfn-property-types.json");
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String ROLES = "arn:aws:iam::" + ACCOUNT + ":role/";
    private static final String PROFILE = "arn:aws:iam::" + ACCOUNT + ":instance-profile/profile";

    /**
     * Their provisioners call {@link ProvisionContext#passRoles}, as a role is not, or not only, a template value.
     * Elastic Beanstalk's and Lake Formation's ask themselves: AWS's Service Reference names no operation of these
     * services that passes a role. A fleet's asks for the CreateFleet request it sends, whose launch templates name one.
     * A web ACL's compares the roles with those the web ACL has.
     */
    private static final Set<String> ASKED_BY_THE_PROVISIONER = Set.of("AWS::ApiGateway::RestApi",
            "AWS::EC2::EC2Fleet", "AWS::EC2::Instance", "AWS::ElasticBeanstalk::Application", "AWS::ElasticBeanstalk::Environment",
            "AWS::LakeFormation::Resource", "AWS::Lambda::Function", "AWS::WAFv2::WebACL");

    private static final Map<String, String> ASKED_NOWHERE = Map.of(
            "AWS::Cognito::UserPoolRiskConfigurationAttachment",
            "NotifyConfiguration names the SES identity that sends, and no property names a role",
            "AWS::RUM::AppMonitor", "the metric destinations that take one are not set",
            "AWS::Config::ConformancePack", "no property of the type and no member of PutConformancePack names a role",
            "AWS::Athena::DataCatalog", "no property of the type and no member of CreateDataCatalog names a role",
            "AWS::Cognito::IdentityPool", "PushSync and CognitoStreams are ignored, as Floci has no Cognito Sync",
            "AWS::Cognito::UserPoolUser", "no property of the type and no member of AdminCreateUser names a role",
            "AWS::IAM::InstanceProfile", "CfnIam asks for it with iam:AddRoleToInstanceProfile",
            "AWS::Neptune::DBInstance", "no property of the type names a role");

    /**
     * A resource of each type with every kind of role it is given ("@name" for an ARN), and the roles it passes, each
     * with the service it goes to. "profile" is an instance profile that holds the role "launched".
     */
    private static final String SAMPLES = """
            AWS::APS::Scraper | {"RoleConfiguration":{"SourceRoleArn":"@a","TargetRoleArn":"@b"}} | a>aps
            AWS::Amplify::App | {"IAMServiceRole":"@a","ComputeRoleArn":"@b"} | a>amplify b>amplify
            AWS::Amplify::Branch | {"ComputeRoleArn":"@a"} | a>amplify
            AWS::Amplify::Domain | {"AutoSubDomainIAMRole":"@a"} | a>amplify
            AWS::AmplifyGen3::App | {"ProductionEnvironment":{"EnvironmentRoleArn":"@a"},"PreviewEnvironment":{"EnvironmentRoleArn":"@b"}} | a>amplifygen3 b>amplifygen3
            AWS::AmplifyGen3::Environment | {"EnvironmentRoleArn":"@a"} | a>amplifygen3
            AWS::AmplifyGen3::NetworkConnector | {"NetworkConnectorRoleArn":"@a"} | a>amplifygen3
            AWS::ApiGateway::Account | {"CloudWatchRoleArn":"@a"} | a>apigateway
            AWS::ApiGateway::Authorizer | {"AuthorizerCredentials":"@a"} | a>apigateway
            AWS::ApiGateway::Method | {"Integration":{"Type":"AWS","Credentials":"@a"}} | a>apigateway
            AWS::ApiGatewayV2::Authorizer | {"AuthorizerCredentialsArn":"@a"} | a>apigateway
            AWS::ApiGatewayV2::Integration | {"CredentialsArn":"@a"} | a>apigateway
            AWS::AppConfig::ConfigurationProfile | {"RetrievalRoleArn":"@a"} | a>appconfig
            AWS::AppConfig::Environment | {"Monitors":[{"AlarmRoleArn":"@a"}]} | a>appconfig
            AWS::AppSync::DataSource | {"ServiceRoleArn":"@a"} | a>appsync
            AWS::AppSync::GraphQLApi | {"LogConfig":{"CloudWatchLogsRoleArn":"@a"},"MergedApiExecutionRoleArn":"@b"} | a>appsync b>appsync
            AWS::ApplicationAutoScaling::ScalableTarget | {"RoleARN":"@a"} | a>application-autoscaling
            AWS::Athena::WorkGroup | {"WorkGroupConfiguration":{"ExecutionRole":"@a"}} | a>athena
            AWS::AutoScaling::AutoScalingGroup | {"LaunchTemplate":{"LaunchTemplateId":"lt-1","Version":"1"},"LifecycleHookSpecificationList":[{"RoleARN":"@a"}],"ServiceLinkedRoleARN":"@b"} | a>autoscaling b>autoscaling launched>ec2
            AWS::AutoScaling::LaunchConfiguration | {"IamInstanceProfile":"profile"} | launched>ec2
            AWS::AutoScaling::LifecycleHook | {"RoleARN":"@a"} | a>autoscaling
            AWS::Backup::BackupPlan | {"BackupPlan":{"ScanSettings":[{"ScannerRoleArn":"@a"}]}} | a>malware-protection.guardduty
            AWS::Backup::BackupSelection | {"BackupSelection":{"IamRoleArn":"@a"}} | a>backup
            AWS::Backup::RestoreTestingSelection | {"IamRoleArn":"@a"} | a>restore-testing.backup
            AWS::Batch::ComputeEnvironment | {"ServiceRole":"@a","ComputeResources":{"InstanceRole":"%1$s","SpotIamFleetRole":"@b"}} | a>batch b>spotfleet launched>ec2
            AWS::Batch::JobDefinition | {"ContainerProperties":{"JobRoleArn":"@a","ExecutionRoleArn":"@b"},"EcsProperties":{"TaskProperties":[{"TaskRoleArn":"@c"}]},"NodeProperties":{"NodeRangeProperties":[{"Container":{"JobRoleArn":"@d"}}]}} | a>ecs-tasks b>ecs-tasks c>ecs-tasks d>ecs-tasks
            AWS::BedrockAgentCore::BrowserCustom | {"ExecutionRoleArn":"@a"} | a>bedrock-agentcore
            AWS::BedrockAgentCore::CodeInterpreterCustom | {"ExecutionRoleArn":"@a"} | a>bedrock-agentcore
            AWS::BedrockAgentCore::Gateway | {"RoleArn":"@a"} | a>bedrock-agentcore
            AWS::BedrockAgentCore::Harness | {"ExecutionRoleArn":"@a"} | a>bedrock-agentcore
            AWS::BedrockAgentCore::Memory | {"MemoryExecutionRoleArn":"@a"} | a>bedrock-agentcore
            AWS::BedrockAgentCore::Runtime | {"RoleArn":"@a"} | a>bedrock-agentcore
            AWS::Budgets::BudgetsAction | {"ExecutionRoleArn":"@a"} | a>budgets
            AWS::CloudFormation::StackSet | {"AdministrationRoleARN":"@a"} | a>cloudformation
            AWS::CloudFront::RealtimeLogConfig | {"EndPoints":[{"StreamType":"Kinesis","KinesisStreamConfig":{"RoleArn":"@a","StreamArn":"arn:aws:kinesis:us-east-1:000000000000:stream/logs"}}]} | a>cloudfront
            AWS::CloudTrail::Trail | {"CloudWatchLogsRoleArn":"@a"} | a>cloudtrail
            AWS::CloudWatch::MetricStream | {"RoleArn":"@a"} | a>streams.metrics.cloudwatch
            AWS::CodeBuild::Project | {"ServiceRole":"@a","BuildBatchConfig":{"ServiceRole":"@b"},"ResourceAccessRole":"@c"} | \
            a>codebuild b>codebuild c>codebuild
            AWS::CodeDeploy::DeploymentGroup | {"ServiceRoleArn":"@a"} | a>codedeploy
            AWS::CodePipeline::Pipeline | {"RoleArn":"@a","Stages":[{"OnSuccess":{"Conditions":[{"Rules":[{"RoleArn":"@b"}]}]}}]} | a>codepipeline b>codepipeline
            AWS::Cognito::IdentityPoolRoleAttachment | {"Roles":{"authenticated":"@a","unauthenticated":"@b"},"RoleMappings":{"graph.facebook.com":{"Type":"Rules","RulesConfiguration":{"Rules":[{"Claim":"sub","RoleARN":"@c"}]}}}} | \
            a>cognito-identity b>cognito-identity c>cognito-identity
            AWS::Cognito::UserPool | {"SmsConfiguration":{"SnsCallerArn":"@a"}} | a
            AWS::Cognito::UserPoolClient | {"AnalyticsConfiguration":{"RoleArn":"@a"}} | a
            AWS::Cognito::UserPoolGroup | {"RoleArn":"@a"} | a
            AWS::Config::ConfigurationAggregator | {"OrganizationAggregationSource":{"RoleArn":"@a"}} | a>config
            AWS::Config::ConfigurationRecorder | {"RoleARN":"@a"} | a>config
            AWS::Config::RemediationConfiguration | {"TargetId":"AWS-RestartEC2Instance","Parameters":{"AutomationAssumeRole":{"StaticValue":{"Values":["@a"]}}}} | a>ssm
            AWS::DLM::LifecyclePolicy | {"ExecutionRoleArn":"@a"} | a>dlm
            AWS::DMS::Endpoint | {"MySqlSettings":{"SecretsManagerAccessRoleArn":"@a"},"S3Settings":{"ServiceAccessRoleArn":"@b"}} | a>dms b>dms
            AWS::DataSync::LocationAzureBlob | {"CustomSecretConfig":{"SecretAccessRoleArn":"@a"},"FederatedIdentity":{"AwsIamRole":"@b"}} | a>datasync b>datasync
            AWS::DataSync::LocationEFS | {"FileSystemAccessRoleArn":"@a"} | a>datasync
            AWS::DataSync::LocationFSxONTAP | {"Protocol":{"SMB":{"CustomSecretConfig":{"SecretAccessRoleArn":"@a"}}}} | a>datasync
            AWS::DataSync::LocationFSxWindows | {"CustomSecretConfig":{"SecretAccessRoleArn":"@a"}} | a>datasync
            AWS::DataSync::LocationHDFS | {"CustomSecretConfig":{"SecretAccessRoleArn":"@a"}} | a>datasync
            AWS::DataSync::LocationObjectStorage | {"CustomSecretConfig":{"SecretAccessRoleArn":"@a"},"FederatedIdentity":{"AwsIamRole":"@b"}} | a>datasync b>datasync
            AWS::DataSync::LocationS3 | {"S3Config":{"BucketAccessRoleArn":"@a"}} | a>datasync
            AWS::DataSync::LocationSMB | {"CustomSecretConfig":{"SecretAccessRoleArn":"@a"}} | a>datasync
            AWS::DataSync::Task | {"ManifestConfig":{"Source":{"S3":{"BucketAccessRoleArn":"@a"}}},"TaskReportConfig":{"Destination":{"S3":{"BucketAccessRoleArn":"@b"}}}} | a>datasync b>datasync
            AWS::EC2::FlowLog | {"DeliverLogsPermissionArn":"@a"} | a>vpc-flow-logs
            AWS::EC2::LaunchTemplate | {"LaunchTemplateData":{"IamInstanceProfile":{"Arn":"%1$s"}}} | launched>ec2
            AWS::ECR::PullThroughCacheRule | {"CustomRoleArn":"@a","UpstreamRoleArn":"@b"} | a>ecr b>ecr
            AWS::ECR::RepositoryCreationTemplate | {"CustomRoleArn":"@a"} | a>ecr
            AWS::ECS::CapacityProvider | {"ManagedInstancesProvider":{"InfrastructureRoleArn":"@a","InstanceLaunchTemplate":{"Ec2InstanceProfileArn":"%1$s"}}} | \
            a>ecs launched>ecs
            AWS::ECS::Service | {"TaskDefinition":"web:1","Role":"@a","LoadBalancers":[{"AdvancedConfiguration":{"RoleArn":"@b"}}],"VolumeConfigurations":[{"ManagedEBSVolume":{"RoleArn":"@c"}}]} | a>ecs b>ecs c>ecs task>ecs-tasks
            AWS::ECS::TaskDefinition | {"TaskRoleArn":"@a","ExecutionRoleArn":"@b"} | a>ecs-tasks b>ecs-tasks
            AWS::ECS::TaskSet | {"TaskDefinition":"web:1"} | task>ecs-tasks
            AWS::EFS::FileSystem | {"ReplicationConfiguration":{"Destinations":[{"RoleArn":"@a"}]}} | a>elasticfilesystem
            AWS::EKS::Addon | {"ServiceAccountRoleArn":"@a","PodIdentityAssociations":[{"RoleArn":"@b"}]} | \
            a>eks b>eks
            AWS::EKS::Cluster | {"RoleArn":"@a","ComputeConfig":{"NodeRoleArn":"@b"}} | a>eks b>ec2
            AWS::EKS::FargateProfile | {"PodExecutionRoleArn":"@a"} | a>eks
            AWS::EKS::Nodegroup | {"NodeRole":"@a"} | a>eks
            AWS::EKS::PodIdentityAssociation | {"RoleArn":"@a"} | a>pods.eks
            AWS::EMR::Cluster | {"ServiceRole":"@a","JobFlowRole":"profile","AutoScalingRole":"@b"} | a>elasticmapreduce b>application-autoscaling launched>ec2
            AWS::EMR::Studio | {"ServiceRole":"@a","UserRole":"@b"} | a b
            AWS::Events::Rule | {"RoleArn":"@a","Targets":[{"Id":"1","RoleArn":"@b"}]} | a>events b>events
            AWS::EventsV2::Subscriber | {"InvokeConfiguration":{"RoleArn":"@a"}} | a>events
            AWS::FIS::ExperimentTemplate | {"RoleArn":"@a"} | a>fis
            AWS::Glue::Connection | {"ConnectionInput":{"ConnectionProperties":{"ROLE_ARN":"@a"}}} | a>glue
            AWS::Glue::Crawler | {"Role":"@a"} | a>glue
            AWS::Glue::DataCatalogEncryptionSettings | {"DataCatalogEncryptionSettings":{"EncryptionAtRest":{"CatalogEncryptionServiceRole":"@a"}}} | a>glue
            AWS::Glue::Job | {"Role":"@a"} | a>glue
            AWS::Glue::Table | {"TableInput":{"ViewDefinition":{"Definer":"@a"}}} | a>glue
            AWS::Glue::TableOptimizer | {"TableOptimizerConfiguration":{"RoleArn":"@a"}} | a>glue
            AWS::GuardDuty::MalwareProtectionPlan | {"Role":"@a"} | a>malware-protection-plan.guardduty
            AWS::IoT::Command | {"RoleArn":"@a"} | a>iot
            AWS::IoT::JobTemplate | {"PresignedUrlConfig":{"RoleArn":"@a"}} | a>iot
            AWS::IoT::Logging | {"RoleArn":"@a"} | a>iot
            AWS::IoT::TopicRule | {"TopicRulePayload":{"Actions":[{"S3":{"RoleArn":"@a"}},{"DynamoDBv2":{"RoleArn":"@b"}}],"ErrorAction":{"Sqs":{"RoleArn":"@c"}}}} | a>iot b>iot c>iot
            AWS::KinesisFirehose::DeliveryStream | {"ExtendedS3DestinationConfiguration":{"RoleARN":"@a"},"KinesisStreamSourceConfiguration":{"RoleARN":"@b"}} | a>firehose b>firehose
            AWS::Lambda::MicrovmImage | {"BuildRoleArn":"@a"} | \
            a>lambda arn:aws:lambda:us-east-1:aws:network-connector:aws-network-connector:INTERNET_EGRESS
            AWS::Lambda::NetworkConnector | {"OperatorRole":"@a"} | a>lambda
            AWS::Lambda::WebFunctionRevision | {"ServiceConfig":{"ExecutionRoleArn":"@a"}} | a>lambda
            AWS::Logs::AccountPolicy | {"PolicyType":"SUBSCRIPTION_FILTER_POLICY","PolicyDocument":{"RoleArn":"@a"}} | a>logs
            AWS::Logs::Destination | {"RoleArn":"@a"} | a>logs
            AWS::Logs::SubscriptionFilter | {"RoleArn":"@a"} | a>logs
            AWS::MWAA::Environment | {"ExecutionRoleArn":"@a"} | a>airflow
            AWS::Neptune::DBCluster | {"AssociatedRoles":[{"RoleArn":"@a"}]} | a>rds
            AWS::OpenSearchService::Domain | {"CognitoOptions":{"RoleArn":"@a"}} | a>es
            AWS::Pipes::Pipe | {"RoleArn":"@a"} | a>pipes
            AWS::RDS::DBCluster | {"MonitoringRoleArn":"@a","DomainIAMRoleName":"b","AssociatedRoles":[{"RoleArn":"@c"}]} | a>rds b>rds c>rds
            AWS::RDS::DBInstance | {"MonitoringRoleArn":"@a","DomainIAMRoleName":"b","AssociatedRoles":[{"RoleArn":"@c"},{"RoleArn":"@d"}]} | a>rds b>rds c>rds d>rds
            AWS::RDS::DBProxy | {"RoleArn":"@a"} | a>rds
            AWS::RDS::OptionGroup | {"OptionConfigurations":[{"OptionName":"SQLSERVER_BACKUP_RESTORE","OptionSettings":[{"Name":"IAM_ROLE_ARN","Value":"@a"}]},{"OptionName":"SQLSERVER_AUDIT","OptionSettings":[{"Name":"S3_BUCKET_ARN","Value":"@c"},{"Name":"IAM_ROLE_ARN","Value":"@b"}]}]} | a>rds b>rds
            AWS::Redshift::Cluster | {"IamRoles":["@a","@b"]} | a>redshift b>redshift
            AWS::Redshift::ScheduledAction | {"IamRole":"@a"} | a>redshift
            AWS::RedshiftServerless::Namespace | {"DefaultIamRoleArn":"@a","IamRoles":["@a","@b"]} | a>redshift-serverless b>redshift-serverless
            AWS::RolesAnywhere::Profile | {"RoleArns":["@a","@b"]} | a>rolesanywhere b>rolesanywhere
            AWS::S3::Bucket | {"ReplicationConfiguration":{"Role":"@a"},"MetadataConfiguration":{"AnnotationTableConfiguration":{"ConfigurationState":"ENABLED","Role":"@b"}}} | a>s3 b>metadata.s3
            AWS::S3Tables::TableBucket | {"ReplicationConfiguration":{"Role":"@a","Rules":[]}} | a>replication.s3tables
            AWS::SES::ConfigurationSetEventDestination | {"EventDestination":{"KinesisFirehoseDestination":{"IAMRoleARN":"@a"}}} | a>ses
            AWS::SES::ReceiptRule | {"Rule":{"Actions":[{"S3Action":{"IamRoleArn":"@a"}},{"ConnectAction":{"IAMRoleARN":"@b"}}]}} | a>ses b>ses
            AWS::SNS::Subscription | {"SubscriptionRoleArn":"@a"} | a>sns
            AWS::SNS::Topic | {"DeliveryStatusLogging":[{"Protocol":"http/s","SuccessFeedbackRoleArn":"@a"},{"Protocol":"sqs","FailureFeedbackRoleArn":"@b"}]} | a>sns b>sns
            AWS::SSM::Association | {"AssociationDispatchAssumeRole":"@a"} | a>ssm
            AWS::SSM::Document | {"DocumentType":"Automation","Content":{"schemaVersion":"0.3","assumeRole":"@a"}} | a>ssm
            AWS::SageMaker::Domain | {"DefaultUserSettings":{"ExecutionRole":"@a"},"DefaultSpaceSettings":{"ExecutionRole":"@b"},"DomainSettings":{"RStudioServerProDomainSettings":{"DomainExecutionRoleArn":"@c"}}} | a>sagemaker b>sagemaker c>sagemaker
            AWS::SageMaker::EndpointConfig | {"ExecutionRoleArn":"@a"} | a>sagemaker
            AWS::SageMaker::Model | {"ExecutionRoleArn":"@a"} | a>sagemaker
            AWS::SageMaker::NotebookInstance | {"RoleArn":"@a"} | a>sagemaker
            AWS::SageMaker::UserProfile | {"UserSettings":{"ExecutionRole":"@a"}} | a>sagemaker
            AWS::Scheduler::Schedule | {"Target":{"RoleArn":"@a"}} | a>scheduler
            AWS::SecretsManager::RotationSchedule | {"ExternalSecretRotationRoleArn":"@a"} | a>secretsmanager
            AWS::ServiceCatalog::LaunchRoleConstraint | {"RoleArn":"@a"} | a>servicecatalog
            AWS::ServiceCatalog::ServiceAction | {"Definition":[{"Key":"Name","Value":"AWS-RestartEC2Instance"},{"Key":"AssumeRole","Value":"@a"}]} | a>servicecatalog
            AWS::StepFunctions::StateMachine | {"RoleArn":"@a"} | a>states
            AWS::Transfer::Server | {"LoggingRole":"@a","IdentityProviderDetails":{"InvocationRole":"@b"},"WorkflowDetails":{"OnUpload":[{"ExecutionRole":"@c"}]}} | a>transfer b>transfer c>transfer
            AWS::Transfer::User | {"Role":"@a"} | a>transfer
            """.formatted(PROFILE);

    private record Sample(String type, String properties, String roles) {
        @Override
        public String toString() {
            return type;
        }
    }

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private IamService iam;
    private List<PassedRoleLookup> lookups;
    private CfnResourceAccess access;

    @BeforeEach
    void holdTheRoles() {
        iam = mock(IamService.class);
        for (String name : List.of("a", "b", "c", "d", "launched")) {
            when(iam.findRole(ACCOUNT, name)).thenReturn(Optional.of(new IamRole("AROA", name, "/", ROLES + name, "{}")));
        }
        InstanceProfile profile = new InstanceProfile("AIPA", "profile", "/", PROFILE);
        profile.getRoleNames().add("launched");
        when(iam.findInstanceProfile(ACCOUNT, "profile")).thenReturn(Optional.of(profile));
        lookups = List.of(new PassedRoleLookup() {
            @Override
            public List<String> taskDefinitionRoles(String kind, String reference, String region) {
                return List.of(ROLES + "task");
            }

            @Override
            public Optional<String> launchTemplateInstanceProfile(String templateId, String templateName,
                                                                  String version, String region) {
                return Optional.of("profile");
            }
        });
        access = CfnResourceAccesses.enforcing("{}", iam, lookups);
    }

    @Test
    void everyTypeAwsNeedsTheRolePassedForIsAskedForSomewhere() throws IOException {
        Set<String> missing = Files.readAllLines(SCHEMAS).stream().filter(row -> row.endsWith("\tiam:PassRole"))
                .map(row -> row.substring(0, row.indexOf('\t'))).collect(Collectors.toCollection(TreeSet::new));
        assertTrue(missing.size() > 50, () -> "the schemas name the permission for only " + missing);
        missing.removeAll(CfnRoleRequests.types());
        missing.removeAll(ASKED_BY_THE_PROVISIONER);
        missing.removeAll(ASKED_NOWHERE.keySet());

        assertEquals(Set.of(), missing, "A stack could give these a role its deployer may not pass: add them to "
                + "CfnRoleRequests, or call ProvisionContext.passRoles in their provisioner");
    }

    /** Each check of a resource replaces what the one before remembered. */
    @Test
    void noTypeIsAskedForTwice() {
        assertTrue(ASKED_BY_THE_PROVISIONER.stream().noneMatch(CfnRoleRequests.types()::contains));
    }

    @Test
    void everyTypeHasASample() {
        assertEquals(new TreeSet<>(CfnRoleRequests.types()),
                samples().map(Sample::type).collect(Collectors.toCollection(TreeSet::new)));
    }

    @ParameterizedTest
    @MethodSource("samples")
    void theRolesOfATypeAreRead(Sample sample) {
        assertEquals(sample.roles(), passed(sample.type(), sample.properties(), UnaryOperator.identity()));
    }

    @Test
    void everyRoleOfAReplicationEndpointIsAskedFor() throws IOException {
        JsonNode shapes = mapper.readTree(Files.readString(PROPERTY_TYPES)).path("shapes");
        ObjectNode properties = mapper.createObjectNode();
        Set<String> roles = new TreeSet<>();
        shapes.path("AWS::DMS::Endpoint").path("members").properties().forEach(settings ->
                shapes.path(settings.getValue().asString()).path("members").propertyNames().stream()
                        .filter(member -> member.endsWith("RoleArn")).forEach(member -> {
                            String role = settings.getKey() + "-" + member;
                            properties.withObject("/" + settings.getKey()).put(member, "@" + role);
                            roles.add(role + ">dms");
                        }));

        assertTrue(roles.contains("SybaseSettings-SecretsManagerAccessRoleArn>dms"), roles::toString);
        assertEquals(roles, Set.of(
                passed("AWS::DMS::Endpoint", properties.toString(), UnaryOperator.identity()).split(" ")));
    }

    @Test
    void aStackSetWithoutAnAdministrationRoleGetsTheDefaultOneUnlessAwsManagesItsRoles() {
        assertEquals("AWSCloudFormationStackSetAdministrationRole>cloudformation",
                passed("AWS::CloudFormation::StackSet", "{}", UnaryOperator.identity()));
        assertEquals("", passed("AWS::CloudFormation::StackSet", "{\"PermissionModel\":\"SERVICE_MANAGED\"}",
                UnaryOperator.identity()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[\"%s\"]", "{\"Fn::Split\":[\",\",\"%s\"]}"})
    void anImageThatNamesAConnectorPassesThatOneAlone(String list) {
        String connector = "arn:aws:lambda:us-east-1:000000000000:network-connector:nc-0123456789abcdef0";
        assertEquals("a>lambda " + connector, passed("AWS::Lambda::MicrovmImage",
                "{\"BuildRoleArn\":\"@a\",\"EgressNetworkConnectors\":" + list.formatted(connector) + "}",
                UnaryOperator.identity()));
    }

    // Catches: a stack giving a web function another's way into a VPC with nobody asked for it.
    @Test
    void theConnectorOfAWebFunctionRevisionIsPassedWithItsRole() {
        String connector = "arn:aws:lambda:us-east-1:000000000000:network-connector:nc-0123456789abcdef0:1";
        assertEquals("a>lambda " + connector, passed("AWS::Lambda::WebFunctionRevision",
                "{\"ServiceConfig\":{\"ExecutionRoleArn\":\"@a\",\"EgressNetworkConnectorArn\":\"" + connector + "\"}}",
                UnaryOperator.identity()));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"Fn::Split\":[\"|\",\"@a|@b\"]}", "\"@a,@b\"", "[\"@a\",{\"Fn::Sub\":\"@b\"}]"})
    void aListOfRolesIsReadHoweverTheTemplateGivesIt(String roles) {
        assertEquals("a>redshift b>redshift",
                passed("AWS::Redshift::Cluster", "{\"IamRoles\":" + roles + "}", UnaryOperator.identity()));
    }

    @Test
    void aRunbookGivenAsTextIsReadInTheFormatItIsIn() {
        assertEquals("a>ssm", passed("AWS::SSM::Document", """
                {"DocumentType":"Automation","DocumentFormat":"YAML","Content":"assumeRole: '@a'\\n"}""",
                UnaryOperator.identity()));
    }

    @Test
    void anAccountPolicyGivenAsTextIsReadWhenItsTypeTakesARole() {
        String policy = "{\"PolicyType\":\"%s\",\"PolicyDocument\":\"{\\\"RoleArn\\\":\\\"@a\\\"}\"}";
        assertEquals("a>logs", passed("AWS::Logs::AccountPolicy", policy.formatted("SUBSCRIPTION_FILTER_POLICY"),
                UnaryOperator.identity()));
        assertEquals("", passed("AWS::Logs::AccountPolicy", policy.formatted("DATA_PROTECTION_POLICY"),
                UnaryOperator.identity()));
    }

    /** A provisioner that resolves the member again would give the resource the role behind it. */
    @ParameterizedTest
    @ValueSource(strings = {"\"{{resolve:ssm:/role}}\"", "\"{{resolve:ssm:/role}}\",\"Uri\":\"arn\""})
    void aRoleWhoseValueIsAnotherReferenceIsRefused(String credentials) {
        AwsException refused = assertThrows(AwsException.class, () -> passed("AWS::ApiGateway::Method",
                "{\"Integration\":{\"Credentials\":" + credentials + "}}", value -> "{{resolve:ssm:/hidden}}"));

        assertEquals("AccessDenied", refused.getErrorCode());
    }

    /** Some provisioners read either spelling, or a list as its text, so the role they get would not be the one asked for. */
    @ParameterizedTest
    @ValueSource(strings = {
            "AWS::CodeBuild::Project | {\"serviceRole\":\"@a\"}",
            "AWS::CodeBuild::Project | {\"ServiceRole\":\"@a\",\"serviceRole\":\"@b\"}",
            "AWS::CodeBuild::Project | {\"BuildBatchConfig\":{\"ServiceRole\":\"@a\",\"serviceRole\":\"@b\"}}",
            "AWS::CodeBuild::Project | {\"resourceAccessRole\":\"@a\"}",
            "AWS::CodeBuild::Project | {\"ResourceAccessRole\":[\"@a\"]}",
            "AWS::ECS::CapacityProvider | {\"ManagedInstancesProvider\":{\"InstanceLaunchTemplate\":{\"Ec2InstanceProfileArn\":[\"@a\"]}}}",
            "AWS::ECS::TaskDefinition | {\"taskRoleArn\":\"@a\"}",
            "AWS::S3::Bucket | {\"metadataConfiguration\":{\"AnnotationTableConfiguration\":{\"Role\":\"@a\"}}}",
            "AWS::S3::Bucket | {\"MetadataConfiguration\":{\"AnnotationTableConfiguration\":{\"role\":\"@a\"}}}",
            "AWS::S3::Bucket | {\"MetadataConfiguration\":{\"AnnotationTableConfiguration\":{\"Role\":\"@a\",\"role\":\"@b\"}}}",
            "AWS::S3::Bucket | {\"MetadataConfiguration\":{\"AnnotationTableConfiguration\":{\"Role\":[\"@a\"]}}}",
            "AWS::StepFunctions::StateMachine | {\"RoleArn\":{\"Fn::Split\":[\"|\",\"@a\"]}}",
            "AWS::StepFunctions::StateMachine | {\"RoleArn\":[\"@a\"]}",
            "AWS::Scheduler::Schedule | {\"Target\":{\"RoleArn\":{\"Fn::Split\":[\"|\",\"@a\"]}}}",
            "AWS::Scheduler::Schedule | {\"Target\":{\"roleArn\":\"@a\"}}",
            "AWS::Scheduler::Schedule | {\"Target\":{\"RoleARN\":\"@a\"}}",
            "AWS::SES::ReceiptRule | {\"Rule\":{\"Actions\":[{\"S3Action\":{\"IAMRoleARN\":\"@a\"}}]}}",
            "AWS::EC2::LaunchTemplate | {\"LaunchTemplateData\":{\"iamInstanceProfile\":{\"Arn\":\"@a\"}}}",
            "AWS::EC2::LaunchTemplate | {\"LaunchTemplateData\":{\"IamInstanceProfile\":{\"arn\":\"@a\"}}}",
            "AWS::AutoScaling::AutoScalingGroup | {\"LaunchTemplate\":{\"LaunchTemplateId\":[\"lt-1\"],\"Version\":\"1\"}}",
            "AWS::AutoScaling::AutoScalingGroup | {\"LaunchTemplate\":{\"LaunchTemplateName\":[\"lt\"],\"Version\":\"1\"}}",
            "AWS::AutoScaling::AutoScalingGroup | {\"LaunchTemplate\":{\"LaunchTemplateId\":\"lt-1\",\"Version\":[1]}}",
            "AWS::AutoScaling::AutoScalingGroup | {\"MixedInstancesPolicy\":{\"LaunchTemplate\":{\"LaunchTemplateSpecification\":{\"LaunchTemplateId\":[\"lt-1\"]}}}}"})
    void aRoleGivenInAnotherSpellingOrAsAListIsRefused(String resource) {
        String[] row = resource.split(" \\| ");

        AwsException refused = assertThrows(AwsException.class, () -> passed(row[0], row[1], UnaryOperator.identity()));

        assertEquals("AccessDenied", refused.getErrorCode());
    }

    /**
     * The role of the builds of a project, the role in the instance profile of ECS managed instances and the roles of a
     * bucket's replication and metadata annotation table are passed to the service as the other roles of their types
     * are: the deployer who may pass the others and not this one is refused, and the one who may pass it too is not.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "AWS::CodeBuild::Project | {\"ServiceRole\":\"@a\",\"ResourceAccessRole\":\"@c\"} | a | c",
            "AWS::ECS::CapacityProvider | {\"ManagedInstancesProvider\":{\"InfrastructureRoleArn\":\"@a\","
                    + "\"InstanceLaunchTemplate\":{\"Ec2InstanceProfileArn\":\"#profile\"}}} | a | launched",
            "AWS::S3::Bucket | {\"ReplicationConfiguration\":{\"Role\":\"@a\"},\"MetadataConfiguration\":"
                    + "{\"AnnotationTableConfiguration\":{\"Role\":\"@c\"}}} | a | c",
            "AWS::S3::Bucket | {\"ReplicationConfiguration\":{\"Role\":\"@a\"},\"MetadataConfiguration\":"
                    + "{\"AnnotationTableConfiguration\":{\"Role\":\"@c\"}}} | c | a"})
    void aRoleOfAFieldIsPassedOnlyByWhoMayPassIt(String type, String properties, String others, String role) {
        List<RoleRequest> requests = requests(type, properties);

        AwsException refused = assertThrows(AwsException.class, () -> require(requests, others));
        assertEquals("AccessDenied", refused.getErrorCode());
        require(requests, others + "," + role);
    }

    /** What a request passes that the deployer may not pass is refused whichever of the requests it is in. */
    @Test
    void aFieldTheDeployerMayNotPassIsRefusedWhateverHeMayPassOfTheOthers() {
        List<RoleRequest> requests = requests("AWS::CodeBuild::Project",
                "{\"ServiceRole\":\"@a\",\"BuildBatchConfig\":{\"ServiceRole\":\"@b\"},\"ResourceAccessRole\":\"@c\"}");

        assertThrows(AwsException.class, () -> require(requests, "a,b"));
        require(requests, "a,b,c");
    }

    /** A bucket's metadata configuration names a role only in its annotation table, which AWS says the caller passes. */
    @Test
    void aBucketPassesTheRoleOfItsAnnotationTableToTheMetadataServiceAndNoOtherOfItsMetadata() {
        assertEquals("a>metadata.s3", passed("AWS::S3::Bucket", """
                {"MetadataConfiguration":{"JournalTableConfiguration":{"RecordExpiration":{"Expiration":"DISABLED"}},
                "AnnotationTableConfiguration":{"ConfigurationState":"ENABLED","Role":"@a"}}}""",
                UnaryOperator.identity()));
        assertEquals("", passed("AWS::S3::Bucket", """
                {"MetadataConfiguration":{"JournalTableConfiguration":{"RecordExpiration":{"Expiration":"DISABLED"}},
                "AnnotationTableConfiguration":{"ConfigurationState":"DISABLED"}}}""", UnaryOperator.identity()));
    }

    @Test
    void theKeysOfAMapACustomerNamesAreNoSpellingOfARole() {
        assertEquals("a>events", passed("AWS::Events::Rule", """
                {"Targets":[{"Id":"1","Arn":"x","RoleArn":"@a","InputTransformer":{"InputTemplate":"<roleArn>",
                "InputPathsMap":{"roleArn":"$.detail.role","targets":"$.detail.targets"}}}]}""",
                UnaryOperator.identity()));
    }

    @Test
    void onlyTheResolvedPropertiesAreTheOnesThatNameRoles() {
        assertEquals("a>rds", passed("AWS::RDS::DBProxy", """
                {"RoleArn":"@a","Auth":[{"SecretArn":"{{resolve:secretsmanager:db}}"}]}""", value -> {
            throw new AssertionError("resolved " + value);
        }));
    }

    static Stream<Sample> samples() {
        return SAMPLES.lines().map(line -> line.split(" \\| ")).map(row -> new Sample(row[0], row[1], row[2]));
    }

    private String passed(String type, String properties, UnaryOperator<String> references) {
        CloudFormationTemplateEngine engine = CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, "stack", mapper,
                references);
        return CfnRoleRequests.of(type, mapper.readTree(properties.replace("@", ROLES)), engine).stream()
                .flatMap(request -> access.passedRoles(request.operation(), request.body(), REGION).stream())
                .map(CfnRoleRequestsTest::shown).sorted().collect(Collectors.joining(" "));
    }

    private List<RoleRequest> requests(String type, String properties) {
        CloudFormationTemplateEngine engine = CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, "stack", mapper,
                UnaryOperator.identity());
        return CfnRoleRequests.of(type, mapper.readTree(properties.replace("@", ROLES).replace("#profile", PROFILE)),
                engine);
    }

    /** Asks for the roles of {@code requests} as a deployer who may pass the roles named in {@code mayPass} alone. */
    private void require(List<RoleRequest> requests, String mayPass) {
        String resources = Stream.of(mayPass.split(",")).map(name -> "\"" + ROLES + name + "\"")
                .collect(Collectors.joining(","));
        CfnResourceAccess deployer = CfnResourceAccesses.enforcing(
                "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"iam:PassRole\",\"Resource\":[" + resources + "]}]}",
                iam, lookups);
        for (RoleRequest request : requests) {
            deployer.requirePassedRoles(request.operation(), request.body(), REGION,
                    deployer.passedRoles(request.operation(), request.body(), REGION));
        }
    }

    private static String shown(Check check) {
        List<String> service = check.context().get("iam:PassedToService");
        return check.resource().substring(check.resource().lastIndexOf('/') + 1)
                + (service == null ? "" : ">" + service.getFirst().replace(".amazonaws.com", ""));
    }
}
