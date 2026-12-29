package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PassedRoleNames;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;

import static java.util.Map.entry;

/**
 * The roles a template gives each type of resource, as the create request of its service that takes them, which names
 * every role an update's does. The dispatcher has the generated table of passed roles read them before the provisioner
 * runs ({@link CfnPassedRoles}).
 *
 * <p>The types whose role a template need not name are asked for by their provisioner instead
 * ({@link ProvisionContext#passRoles}): a function's default role, the profile of an instance's launch template, and
 * the roles in an API's OpenAPI document. {@code CfnRoleRequestsTest} fails for a type AWS's schema needs
 * {@code iam:PassRole} for that is in neither place.
 *
 * <p>A request here that also passes network connectors is asked for those with its roles: AWS's schemas of a MicroVM
 * image and a web function revision name {@code lambda:PassNetworkConnector} beside {@code iam:PassRole}.
 */
final class CfnRoleRequests {

    /** Properties holding a list of ARNs, which a list function or a comma-joined value can give as well. */
    private static final Set<String> ROLE_LISTS = Set.of("EgressNetworkConnectors", "IamRoles", "RoleArns");

    /** The members of a structure that name a role, or the instance profile or launch template that holds one. */
    private static final Pattern ROLE_MEMBER = Pattern.compile(
            "role|credentials|instanceprofile|^launchtemplate(id|name)$|^version$", Pattern.CASE_INSENSITIVE);

    /**
     * How a type's roles are read: the only properties that are resolved for it, since resolving one can be a request
     * of its own (a secret's value), and the requests made of them.
     */
    private record Roles(List<String> properties, Function<ObjectNode, List<RoleRequest>> requests) {
    }

    private static final Map<String, Roles> BY_TYPE = Map.ofEntries(
            entry("AWS::APS::Scraper", lower("aps:CreateScraper", "RoleConfiguration")),
            entry("AWS::Amplify::App",
                    new Roles(List.of("IAMServiceRole", "ComputeRoleArn"), CfnRoleRequests::amplifyApp)),
            entry("AWS::Amplify::Branch", lower("amplify:CreateBranch", "ComputeRoleArn")),
            entry("AWS::Amplify::Domain", lower("amplify:CreateDomainAssociation", "AutoSubDomainIAMRole")),
            entry("AWS::AmplifyGen3::App",
                    new Roles(List.of("ProductionEnvironment", "PreviewEnvironment"), CfnRoleRequests::amplifyGen3App)),
            entry("AWS::AmplifyGen3::Environment", same("amplifygen3:CreateEnvironment", "EnvironmentRoleArn")),
            entry("AWS::AmplifyGen3::NetworkConnector",
                    same("amplifygen3:CreateNetworkConnector", "NetworkConnectorRoleArn")),
            entry("AWS::ApiGateway::Account", new Roles(List.of("CloudWatchRoleArn"), CfnRoleRequests::account)),
            entry("AWS::ApiGateway::Authorizer", lower("apigateway:CreateAuthorizer", "AuthorizerCredentials")),
            entry("AWS::ApiGateway::Method", lowerIn("Integration", "apigateway:PutIntegration")),
            entry("AWS::ApiGatewayV2::Authorizer", lower("apigateway:CreateAuthorizer", "AuthorizerCredentialsArn")),
            entry("AWS::ApiGatewayV2::Integration", lower("apigateway:CreateIntegration", "CredentialsArn")),
            entry("AWS::AppConfig::ConfigurationProfile",
                    same("appconfig:CreateConfigurationProfile", "RetrievalRoleArn")),
            entry("AWS::AppConfig::Environment", same("appconfig:CreateEnvironment", "Monitors")),
            entry("AWS::AppSync::DataSource", lower("appsync:CreateDataSource", "ServiceRoleArn")),
            entry("AWS::AppSync::GraphQLApi",
                    lower("appsync:CreateGraphqlApi", "LogConfig", "MergedApiExecutionRoleArn")),
            entry("AWS::ApplicationAutoScaling::ScalableTarget",
                    same("application-autoscaling:RegisterScalableTarget", "RoleARN")),
            entry("AWS::Athena::WorkGroup",
                    new Roles(List.of("WorkGroupConfiguration", "WorkGroupConfigurationUpdates"),
                            CfnRoleRequests::workGroup)),
            entry("AWS::AutoScaling::AutoScalingGroup", same("autoscaling:CreateAutoScalingGroup", "LaunchTemplate",
                    "MixedInstancesPolicy", "LifecycleHookSpecificationList", "ServiceLinkedRoleARN")),
            entry("AWS::AutoScaling::LaunchConfiguration",
                    same("autoscaling:CreateLaunchConfiguration", "IamInstanceProfile", "InstanceId")),
            entry("AWS::AutoScaling::LifecycleHook", same("autoscaling:PutLifecycleHook", "RoleARN")),
            entry("AWS::Backup::BackupPlan", same("backup:CreateBackupPlan", "BackupPlan")),
            entry("AWS::Backup::BackupSelection", same("backup:CreateBackupSelection", "BackupSelection")),
            entry("AWS::Backup::RestoreTestingSelection", new Roles(List.of("IamRoleArn"), CfnRoleRequests::restoreTesting)),
            entry("AWS::Batch::ComputeEnvironment",
                    lower("batch:CreateComputeEnvironment", "ServiceRole", "ComputeResources")),
            entry("AWS::Batch::JobDefinition",
                    lower("batch:RegisterJobDefinition", "ContainerProperties", "EcsProperties", "NodeProperties")),
            entry("AWS::BedrockAgentCore::BrowserCustom", lower("bedrock-agentcore:CreateBrowser", "ExecutionRoleArn")),
            entry("AWS::BedrockAgentCore::CodeInterpreterCustom",
                    lower("bedrock-agentcore:CreateCodeInterpreter", "ExecutionRoleArn")),
            entry("AWS::BedrockAgentCore::Gateway", lower("bedrock-agentcore:CreateGateway", "RoleArn")),
            entry("AWS::BedrockAgentCore::Harness", lower("bedrock-agentcore:CreateHarness", "ExecutionRoleArn")),
            entry("AWS::BedrockAgentCore::Memory", lower("bedrock-agentcore:CreateMemory", "MemoryExecutionRoleArn")),
            entry("AWS::BedrockAgentCore::Runtime", lower("bedrock-agentcore:CreateAgentRuntime", "RoleArn")),
            entry("AWS::Budgets::BudgetsAction", same("budgets:CreateBudgetAction", "ExecutionRoleArn")),
            entry("AWS::CloudFormation::StackSet",
                    same("cloudformation:CreateStackSet", "AdministrationRoleARN", "PermissionModel")),
            entry("AWS::CloudFront::RealtimeLogConfig", new Roles(List.of("EndPoints"), CfnRoleRequests::realtimeLogs)),
            entry("AWS::CloudTrail::Trail", same("cloudtrail:CreateTrail", "CloudWatchLogsRoleArn")),
            entry("AWS::CloudWatch::MetricStream", same("cloudwatch:PutMetricStream", "RoleArn")),
            entry("AWS::CodeBuild::Project",
                    new Roles(List.of("ServiceRole", "BuildBatchConfig", "ResourceAccessRole"),
                            CfnRoleRequests::project)),
            entry("AWS::CodeDeploy::DeploymentGroup", lower("codedeploy:CreateDeploymentGroup", "ServiceRoleArn")),
            entry("AWS::CodePipeline::Pipeline", new Roles(List.of("RoleArn", "Stages"), CfnRoleRequests::pipeline)),
            entry("AWS::Cognito::IdentityPoolRoleAttachment",
                    same("cognito-identity:SetIdentityPoolRoles", "Roles", "RoleMappings")),
            entry("AWS::Cognito::UserPool", same("cognito-idp:CreateUserPool", "SmsConfiguration")),
            entry("AWS::Cognito::UserPoolClient", same("cognito-idp:CreateUserPoolClient", "AnalyticsConfiguration")),
            entry("AWS::Cognito::UserPoolGroup", same("cognito-idp:CreateGroup", "RoleArn")),
            entry("AWS::Config::ConfigurationAggregator",
                    same("config:PutConfigurationAggregator", "OrganizationAggregationSource")),
            entry("AWS::Config::ConfigurationRecorder", new Roles(List.of("RoleARN"), CfnRoleRequests::recorder)),
            entry("AWS::Config::RemediationConfiguration",
                    new Roles(List.of("TargetId", "TargetVersion", "Parameters"), CfnRoleRequests::remediation)),
            entry("AWS::DLM::LifecyclePolicy", same("dlm:CreateLifecyclePolicy", "ExecutionRoleArn")),
            entry("AWS::DMS::Endpoint", new Roles(List.of("DocDbSettings", "DynamoDbSettings", "ElasticsearchSettings",
                    "GcpMySQLSettings", "IbmDb2Settings", "KinesisSettings", "MicrosoftSqlServerSettings",
                    "MongoDbSettings", "MySqlSettings", "NeptuneSettings", "OracleSettings", "PostgreSqlSettings",
                    "RedshiftSettings", "S3Settings", "SybaseSettings"), CfnRoleRequests::dmsEndpoint)),
            entry("AWS::DataSync::LocationAzureBlob",
                    same("datasync:CreateLocationAzureBlob", "CustomSecretConfig", "FederatedIdentity")),
            entry("AWS::DataSync::LocationEFS", same("datasync:CreateLocationEfs", "FileSystemAccessRoleArn")),
            entry("AWS::DataSync::LocationFSxONTAP", same("datasync:CreateLocationFsxOntap", "Protocol")),
            entry("AWS::DataSync::LocationFSxWindows", same("datasync:CreateLocationFsxWindows", "CustomSecretConfig")),
            entry("AWS::DataSync::LocationHDFS", same("datasync:CreateLocationHdfs", "CustomSecretConfig")),
            entry("AWS::DataSync::LocationObjectStorage",
                    same("datasync:CreateLocationObjectStorage", "CustomSecretConfig", "FederatedIdentity")),
            entry("AWS::DataSync::LocationS3", same("datasync:CreateLocationS3", "S3Config")),
            entry("AWS::DataSync::LocationSMB", same("datasync:CreateLocationSmb", "CustomSecretConfig")),
            entry("AWS::DataSync::Task", same("datasync:CreateTask", "ManifestConfig", "TaskReportConfig")),
            entry("AWS::EC2::FlowLog", same("ec2:CreateFlowLogs", "DeliverLogsPermissionArn")),
            entry("AWS::EC2::LaunchTemplate", same("ec2:CreateLaunchTemplate", "LaunchTemplateData")),
            entry("AWS::ECR::PullThroughCacheRule",
                    lower("ecr:CreatePullThroughCacheRule", "CustomRoleArn", "UpstreamRoleArn")),
            entry("AWS::ECR::RepositoryCreationTemplate",
                    lower("ecr:CreateRepositoryCreationTemplate", "CustomRoleArn")),
            entry("AWS::ECS::CapacityProvider", lower("ecs:CreateCapacityProvider", "ManagedInstancesProvider")),
            entry("AWS::ECS::Service", lower("ecs:CreateService", "TaskDefinition", "Role", "LoadBalancers",
                    "DeploymentConfiguration", "ServiceConnectConfiguration", "VolumeConfigurations",
                    "VpcLatticeConfigurations")),
            entry("AWS::ECS::TaskDefinition", lower("ecs:RegisterTaskDefinition", "TaskRoleArn", "ExecutionRoleArn")),
            entry("AWS::ECS::TaskSet", lower("ecs:CreateTaskSet", "TaskDefinition")),
            entry("AWS::EFS::FileSystem",
                    sameIn("ReplicationConfiguration", "elasticfilesystem:CreateReplicationConfiguration")),
            entry("AWS::EKS::Addon",
                    lower("eks:CreateAddon", "ServiceAccountRoleArn", "PodIdentityAssociations")),
            entry("AWS::EKS::Cluster", lower("eks:CreateCluster", "RoleArn", "ComputeConfig")),
            entry("AWS::EKS::FargateProfile", lower("eks:CreateFargateProfile", "PodExecutionRoleArn")),
            entry("AWS::EKS::Nodegroup", lower("eks:CreateNodegroup", "NodeRole")),
            entry("AWS::EKS::PodIdentityAssociation", lower("eks:CreatePodIdentityAssociation", "RoleArn")),
            entry("AWS::EMR::Cluster",
                    same("elasticmapreduce:RunJobFlow", "ServiceRole", "JobFlowRole", "AutoScalingRole")),
            entry("AWS::EMR::Studio", same("elasticmapreduce:CreateStudio", "ServiceRole", "UserRole")),
            entry("AWS::Events::Rule", new Roles(List.of("RoleArn", "Targets"), CfnRoleRequests::rule)),
            entry("AWS::EventsV2::Subscriber", same("events:CreateSubscriber", "InvokeConfiguration")),
            entry("AWS::FIS::ExperimentTemplate", lower("fis:CreateExperimentTemplate", "RoleArn")),
            entry("AWS::Glue::Connection", same("glue:CreateConnection", "ConnectionInput")),
            entry("AWS::Glue::Crawler", same("glue:CreateCrawler", "Role")),
            entry("AWS::Glue::DataCatalogEncryptionSettings", same("glue:PutDataCatalogEncryptionSettings", "DataCatalogEncryptionSettings")),
            entry("AWS::Glue::Job", same("glue:CreateJob", "Role")),
            entry("AWS::Glue::Table", same("glue:CreateTable", "TableInput")),
            entry("AWS::Glue::TableOptimizer", new Roles(List.of("TableOptimizerConfiguration"),
                    CfnRoleRequests::tableOptimizer)),
            entry("AWS::GuardDuty::MalwareProtectionPlan", same("guardduty:CreateMalwareProtectionPlan", "Role")),
            entry("AWS::IoT::Command", lower("iot:CreateCommand", "RoleArn")),
            entry("AWS::IoT::JobTemplate", lower("iot:CreateJobTemplate", "PresignedUrlConfig")),
            entry("AWS::IoT::Logging", lower("iot:SetV2LoggingOptions", "RoleArn")),
            entry("AWS::IoT::TopicRule", lowerIn("TopicRulePayload", "iot:CreateTopicRule")),
            entry("AWS::KinesisFirehose::DeliveryStream", same("firehose:CreateDeliveryStream",
                    "S3DestinationConfiguration", "ExtendedS3DestinationConfiguration",
                    "AmazonOpenSearchServerlessDestinationConfiguration",
                    "AmazonopensearchserviceDestinationConfiguration", "ElasticsearchDestinationConfiguration",
                    "HttpEndpointDestinationConfiguration", "IcebergDestinationConfiguration",
                    "RedshiftDestinationConfiguration", "SnowflakeDestinationConfiguration",
                    "SplunkDestinationConfiguration", "DatabaseSourceConfiguration",
                    "KinesisStreamSourceConfiguration", "MSKSourceConfiguration")),
            entry("AWS::Lambda::MicrovmImage",
                    lower("lambda:CreateMicrovmImage", "BuildRoleArn", "EgressNetworkConnectors")),
            entry("AWS::Lambda::NetworkConnector", same("lambda:CreateNetworkConnector", "OperatorRole")),
            entry("AWS::Lambda::WebFunctionRevision", lower("lambda:CreateWebFunctionRevision", "ServiceConfig")),
            entry("AWS::Logs::AccountPolicy",
                    new Roles(List.of("PolicyDocument", "PolicyType"), CfnRoleRequests::accountPolicy)),
            entry("AWS::Logs::Destination", lower("logs:PutDestination", "RoleArn")),
            entry("AWS::Logs::SubscriptionFilter", lower("logs:PutSubscriptionFilter", "RoleArn")),
            entry("AWS::MWAA::Environment", same("airflow:CreateEnvironment", "ExecutionRoleArn")),
            entry("AWS::Neptune::DBCluster", same("rds:CreateDBCluster", "AssociatedRoles")),
            entry("AWS::OpenSearchService::Domain", same("es:CreateDomain", "CognitoOptions")),
            entry("AWS::Pipes::Pipe", same("pipes:CreatePipe", "RoleArn")),
            entry("AWS::RDS::DBCluster", same("rds:CreateDBCluster", "MonitoringRoleArn",
                    "DomainIAMRoleName", "AssociatedRoles")),
            entry("AWS::RDS::DBInstance", new Roles(List.of("MonitoringRoleArn", "DomainIAMRoleName",
                    "AssociatedRoles"), CfnRoleRequests::dbInstance)),
            entry("AWS::RDS::DBProxy", same("rds:CreateDBProxy", "RoleArn")),
            entry("AWS::RDS::OptionGroup",
                    new Roles(List.of("OptionConfigurations"), CfnRoleRequests::optionGroup)),
            entry("AWS::Redshift::Cluster", same("redshift:CreateCluster", "IamRoles")),
            entry("AWS::Redshift::ScheduledAction", same("redshift:CreateScheduledAction", "IamRole")),
            entry("AWS::RedshiftServerless::Namespace",
                    lower("redshift-serverless:CreateNamespace", "DefaultIamRoleArn", "IamRoles")),
            entry("AWS::RolesAnywhere::Profile", lower("rolesanywhere:CreateProfile", "RoleArns")),
            entry("AWS::S3::Bucket",
                    new Roles(List.of("ReplicationConfiguration", "MetadataConfiguration"), CfnRoleRequests::bucket)),
            entry("AWS::S3Tables::TableBucket",
                    new Roles(List.of("ReplicationConfiguration"), CfnRoleRequests::tableBucket)),
            entry("AWS::SES::ConfigurationSetEventDestination",
                    same("ses:CreateConfigurationSetEventDestination", "EventDestination")),
            entry("AWS::SES::ReceiptRule", same("ses:CreateReceiptRule", "Rule")),
            entry("AWS::SNS::Subscription",
                    new Roles(List.of("SubscriptionRoleArn"), attributes -> attributes("sns:Subscribe", attributes))),
            entry("AWS::SNS::Topic", new Roles(List.of("DeliveryStatusLogging"), CfnRoleRequests::topic)),
            entry("AWS::SSM::Association", same("ssm:CreateAssociation", "AssociationDispatchAssumeRole")),
            entry("AWS::SSM::Document",
                    new Roles(List.of("Content", "DocumentType", "DocumentFormat"), CfnRoleRequests::document)),
            entry("AWS::SageMaker::Domain", same("sagemaker:CreateDomain", "DefaultUserSettings",
                    "DefaultSpaceSettings", "DomainSettings")),
            entry("AWS::SageMaker::EndpointConfig", same("sagemaker:CreateEndpointConfig", "ExecutionRoleArn")),
            entry("AWS::SageMaker::Model", same("sagemaker:CreateModel", "ExecutionRoleArn")),
            entry("AWS::SageMaker::NotebookInstance", same("sagemaker:CreateNotebookInstance", "RoleArn")),
            entry("AWS::SageMaker::UserProfile", same("sagemaker:CreateUserProfile", "UserSettings")),
            entry("AWS::Scheduler::Schedule", same("scheduler:CreateSchedule", "Target")),
            entry("AWS::SecretsManager::RotationSchedule",
                    same("secretsmanager:RotateSecret", "ExternalSecretRotationRoleArn")),
            entry("AWS::ServiceCatalog::LaunchRoleConstraint", new Roles(List.of("RoleArn", "LocalRoleName"),
                    CfnRoleRequests::launchRole)),
            entry("AWS::ServiceCatalog::ServiceAction",
                    new Roles(List.of("Definition"), CfnRoleRequests::serviceAction)),
            entry("AWS::StepFunctions::StateMachine", lower("states:CreateStateMachine", "RoleArn")),
            entry("AWS::Transfer::Server",
                    same("transfer:CreateServer", "LoggingRole", "IdentityProviderDetails", "WorkflowDetails")),
            entry("AWS::Transfer::User", same("transfer:CreateUser", "Role")));

    private CfnRoleRequests() {
    }

    /** The types whose roles are read here. */
    static Set<String> types() {
        return BY_TYPE.keySet();
    }

    /**
     * The requests that give a resource of {@code resourceType} the roles {@code props} name.
     *
     * @throws AwsException {@code AccessDenied} when a resolved value still holds a dynamic reference. CloudFormation
     *         resolves none a value brings with it, but a provisioner that resolves a member of its own again would, to
     *         a role nothing here has seen. Also when a property, or a member on the way to a role, is spelled in
     *         another case, or one role is given as a list: some provisioners read either, and the role they get would
     *         not be the one asked for.
     */
    static List<RoleRequest> of(String resourceType, JsonNode props, CloudFormationTemplateEngine engine) {
        Roles roles = BY_TYPE.get(resourceType);
        if (roles == null || props == null) {
            return List.of();
        }
        refuseOtherSpellings(roles.properties(), props);
        ObjectNode resolved = JsonNodeFactory.instance.objectNode();
        for (String property : roles.properties()) {
            if (props.hasNonNull(property)) {
                JsonNode value = value(property, props.get(property), engine);
                if (value != null && !value.isMissingNode()) {
                    refuseReferences(property, value);
                    refuseUnclearRoles(property, value, true);
                    resolved.set(property, value);
                }
            }
        }
        List<RoleRequest> requests = roles.requests().apply(resolved);
        for (RoleRequest request : requests) {
            PassedRoleNames.misspelled(request.operation(), request.body()).ifPresent(name -> {
                throw unclear("The type has no property " + name);
            });
        }
        return requests;
    }

    private static JsonNode value(String property, JsonNode declared, CloudFormationTemplateEngine engine) {
        if (!ROLE_LISTS.contains(property)) {
            return engine.resolveNodeOmittingNoValue(declared);
        }
        ArrayNode roles = JsonNodeFactory.instance.arrayNode();
        engine.resolveStringList(engine.omitNoValue(declared)).forEach(roles::add);
        return roles;
    }

    private static void refuseOtherSpellings(List<String> properties, JsonNode props) {
        for (String name : props.propertyNames()) {
            if (!properties.contains(name) && properties.stream().anyMatch(name::equalsIgnoreCase)) {
                throw unclear("The type has no property " + name);
            }
        }
    }

    /** Refuses a list of texts where one role is expected, and two members whose names differ in case alone. */
    private static void refuseUnclearRoles(String name, JsonNode value, boolean oneText) {
        if (value.isArray()) {
            for (JsonNode element : value) {
                if (element.isValueNode() && !element.isNull() && oneText && !ROLE_LISTS.contains(name)) {
                    throw unclear("The value of " + name + " is a list");
                }
                refuseUnclearRoles(name, element, oneText);
            }
            return;
        }
        Set<String> names = new HashSet<>();
        value.properties().forEach(member -> {
            if (!names.add(member.getKey().toLowerCase(Locale.ROOT))) {
                throw unclear("The value of " + name + " has the member " + member.getKey() + " twice");
            }
            refuseUnclearRoles(member.getKey(), member.getValue(), ROLE_MEMBER.matcher(member.getKey()).find());
        });
    }

    private static AwsException unclear(String reason) {
        return new AwsException("AccessDenied", reason + ", so the role it gives is not known.", 403);
    }

    private static void refuseReferences(String property, JsonNode value) {
        if (value.isString() && CfnDynamicReferences.holdsDynamicReference(value.stringValue())) {
            throw new AwsException("AccessDenied", "The value of " + property
                    + " is itself a dynamic reference, so the role it gives is not known.", 403);
        }
        value.forEach(member -> refuseReferences(property, member));
    }

    /** A request with the properties as its members. */
    private static Roles same(String operation, String... properties) {
        return new Roles(List.of(properties), body -> List.of(new RoleRequest(operation, body)));
    }

    /** A request with the properties as its members, their names in lower camel case. */
    private static Roles lower(String operation, String... properties) {
        return new Roles(List.of(properties), body -> List.of(new RoleRequest(operation, lowerCamel(body))));
    }

    /** A request with the members of the structure {@code property}. */
    private static Roles sameIn(String property, String operation) {
        return new Roles(List.of(property), body -> List.of(new RoleRequest(operation, body.path(property))));
    }

    private static Roles lowerIn(String property, String operation) {
        return new Roles(List.of(property),
                body -> List.of(new RoleRequest(operation, lowerCamel(body.path(property)))));
    }

    private static JsonNode lowerCamel(JsonNode node) {
        return ApiShapeConverter.convert(node, ApiShapeConverter.OMIT_NULL_PROPERTIES);
    }

    /** The API writes the name of the service role's member another way. */
    private static List<RoleRequest> amplifyApp(ObjectNode props) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.set("iamServiceRoleArn", props.path("IAMServiceRole"));
        body.set("computeRoleArn", props.path("ComputeRoleArn"));
        return List.of(new RoleRequest("amplify:CreateApp", body));
    }

    /** The app is created with the role of each environment it always has. */
    private static List<RoleRequest> amplifyGen3App(ObjectNode props) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        ArrayNode environments = body.putArray("DefaultEnvironmentsConfiguration");
        props.forEach(environment -> environments.addObject().putObject("EnvironmentPermissionsConfig")
                .set("ExecutionRoleArn", environment.path("EnvironmentRoleArn")));
        return List.of(new RoleRequest("amplifygen3:CreateApp", body));
    }

    private static List<RoleRequest> tableBucket(ObjectNode props) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.set("configuration", lowerCamel(props.path("ReplicationConfiguration")));
        return List.of(new RoleRequest("s3tables:PutTableBucketReplication", body));
    }

    private static List<RoleRequest> tableOptimizer(ObjectNode props) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.set("TableOptimizerConfiguration", lowerCamel(props.path("TableOptimizerConfiguration")));
        return List.of(new RoleRequest("glue:CreateTableOptimizer", body));
    }

    private static List<RoleRequest> account(ObjectNode props) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.putArray("patchOperations").addObject().put("op", "replace").put("path", "/cloudwatchRoleArn")
                .set("value", props.path("CloudWatchRoleArn"));
        return List.of(new RoleRequest("apigateway:UpdateAccount", body));
    }

    private static List<RoleRequest> workGroup(ObjectNode props) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.set("Configuration", props.path("WorkGroupConfiguration"));
        body.set("ConfigurationUpdates", props.path("WorkGroupConfigurationUpdates"));
        return List.of(new RoleRequest("athena:CreateWorkGroup", body), new RoleRequest("athena:UpdateWorkGroup", body));
    }

    /** The request has the selection's role in a structure the template does not have. */
    private static List<RoleRequest> restoreTesting(ObjectNode props) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.set("RestoreTestingSelection", props);
        return List.of(new RoleRequest("backup:CreateRestoreTestingSelection", body));
    }

    /** The API writes the name of the role's member another way. */
    private static List<RoleRequest> realtimeLogs(ObjectNode props) {
        ObjectNode body = props.deepCopy();
        body.path("EndPoints").forEach(endPoint -> {
            if (endPoint.path("KinesisStreamConfig") instanceof ObjectNode stream && stream.has("RoleArn")) {
                stream.set("RoleARN", stream.remove("RoleArn"));
            }
        });
        return List.of(new RoleRequest("cloudfront:CreateRealtimeLogConfig", body));
    }

    private static List<RoleRequest> dmsEndpoint(ObjectNode props) {
        return List.of(new RoleRequest("dms:CreateEndpoint", DmsCfnProvisioner.apiSettings(props.deepCopy())));
    }

    private static List<RoleRequest> recorder(ObjectNode props) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.set("ConfigurationRecorder", lowerCamel(props));
        return List.of(new RoleRequest("config:PutConfigurationRecorder", body));
    }

    private static List<RoleRequest> remediation(ObjectNode props) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.putArray("RemediationConfigurations").add(props);
        return List.of(new RoleRequest("config:PutRemediationConfigurations", body));
    }

    private static List<RoleRequest> pipeline(ObjectNode props) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.set("pipeline", lowerCamel(props));
        return List.of(new RoleRequest("codepipeline:CreatePipeline", body));
    }

    /** The role of the builds is given once the project exists, by the request that sets who can see them. */
    private static List<RoleRequest> project(ObjectNode props) {
        ObjectNode created = props.deepCopy();
        created.remove("ResourceAccessRole");
        List<RoleRequest> requests = new ArrayList<>();
        requests.add(new RoleRequest("codebuild:CreateProject", lowerCamel(created)));
        if (props.has("ResourceAccessRole")) {
            ObjectNode visibility = JsonNodeFactory.instance.objectNode();
            visibility.set("resourceAccessRole", props.get("ResourceAccessRole"));
            requests.add(new RoleRequest("codebuild:UpdateProjectVisibility", visibility));
        }
        return requests;
    }

    /** The role of the replication, and the role of the annotation table in the metadata configuration. */
    private static List<RoleRequest> bucket(ObjectNode props) {
        List<RoleRequest> requests = new ArrayList<>();
        requests.add(new RoleRequest("s3:PutBucketReplication", props.path("ReplicationConfiguration")));
        if (props.has("MetadataConfiguration")) {
            requests.add(new RoleRequest("s3:CreateBucketMetadataConfiguration", props.get("MetadataConfiguration")));
        }
        return requests;
    }

    private static List<RoleRequest> rule(ObjectNode props) {
        return List.of(new RoleRequest("events:PutRule", props), new RoleRequest("events:PutTargets", props));
    }

    /** The roles CreateDBInstance has no member for are added once the instance exists, each by a request. */
    private static List<RoleRequest> dbInstance(ObjectNode props) {
        List<RoleRequest> requests = new ArrayList<>();
        requests.add(new RoleRequest("rds:CreateDBInstance", props));
        props.path("AssociatedRoles").forEach(role -> requests.add(new RoleRequest("rds:AddRoleToDBInstance", role)));
        return requests;
    }

    /** The options, whose settings name the roles, are added once the group exists. */
    private static List<RoleRequest> optionGroup(ObjectNode props) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.set("OptionsToInclude", props.path("OptionConfigurations"));
        return List.of(new RoleRequest("rds:ModifyOptionGroup", body));
    }

    private static List<RoleRequest> topic(ObjectNode props) {
        ObjectNode attributes = JsonNodeFactory.instance.objectNode();
        props.path("DeliveryStatusLogging").forEach(logging -> {
            // The provisioner refuses a protocol SNS has no attributes for.
            String prefix = SnsCfnProvisioner.FEEDBACK_PREFIXES.get(JsonNodes.asText(logging.path("Protocol")));
            logging.properties().forEach(member -> attributes.set(prefix + member.getKey(), member.getValue()));
        });
        return attributes("sns:CreateTopic", attributes);
    }

    private static List<RoleRequest> attributes(String operation, ObjectNode attributes) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.set("Attributes", attributes);
        return List.of(new RoleRequest(operation, body));
    }

    /** The role is a member of the document, whose text the request takes; the template can give it as an object. */
    private static List<RoleRequest> accountPolicy(ObjectNode props) {
        JsonNode document = props.path("PolicyDocument");
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.set("policyType", props.get("PolicyType"));
        body.put("policyDocument", document.isString() ? document.stringValue() : document.toString());
        return List.of(new RoleRequest("logs:PutAccountPolicy", body));
    }

    private static List<RoleRequest> launchRole(ObjectNode props) {
        return List.of(new RoleRequest("servicecatalog:CreateConstraint", JsonNodeFactory.instance.objectNode()
                .put("Type", "LAUNCH").put("Parameters", props.toString())));
    }

    /** The template has the definition, whose AssumeRole names the role, as a list. */
    private static List<RoleRequest> serviceAction(ObjectNode props) {
        ObjectNode body = JsonNodeFactory.instance.objectNode();
        body.set("Definition", ServiceCatalogCfnProvisioner.definition(props));
        return List.of(new RoleRequest("servicecatalog:CreateServiceAction", body));
    }

    /** The template can give the content as an object, where the request takes its text. */
    private static List<RoleRequest> document(ObjectNode props) {
        JsonNode content = props.path("Content");
        return List.of(new RoleRequest("ssm:CreateDocument",
                content.isObject() ? props.put("Content", content.toString()) : props));
    }
}
