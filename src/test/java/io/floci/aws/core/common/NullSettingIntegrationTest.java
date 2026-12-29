package io.floci.aws.core.common;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An update that gives a list or a structure as null leaves it as it is, as one without the member does: AWS takes a
 * setting away for an empty value ("You can remove existing loadBalancers by passing an empty list", "specify a
 * non-null empty list of Auto Scaling group names to detach"), and its protocols have a server drop a null.
 */
@QuarkusTest
class NullSettingIntegrationTest {

    private static final String ACCOUNT = "739182645501";
    /** The one account whose instance of Identity Center is there from the start. */
    private static final String IDENTITY_CENTER_ACCOUNT = "000000000000";
    private static final ObjectMapper MAPPER = JsonMapper.shared();

    /**
     * A request: {@code X-Amz-Target} or method and path, its body, and where its answer has the identifiers that the
     * requests after it name, as {@code %2$s} and so on; {@code %1$s} is a name of the test's own.
     */
    record Call(String operation, String body, String... identifiers) {
    }

    enum Update {
        ECS_SERVICE("ecs", List.of(
                new Call("AmazonEC2ContainerServiceV20141113.CreateCluster", "{'clusterName':'%1$s'}"),
                new Call("AmazonEC2ContainerServiceV20141113.RegisterTaskDefinition", "{'family':'%1$s',"
                        + "'containerDefinitions':[{'name':'web','image':'nginx','memory':128,"
                        + "'portMappings':[{'containerPort':80}]}]}"),
                new Call("AmazonEC2ContainerServiceV20141113.CreateService", "{'cluster':'%1$s','serviceName':'%1$s',"
                        + "'taskDefinition':'%1$s','desiredCount':0,'placementConstraints':[{'type':'distinctInstance'}],"
                        + "'serviceRegistries':[{'registryArn':'arn:aws:servicediscovery:us-east-1:ACCOUNT:service/s',"
                        + "'containerName':'web','containerPort':80}],"
                        + "'loadBalancers':[{'loadBalancerName':'%1$s','containerName':'web','containerPort':80}]}")),
                new Call("AmazonEC2ContainerServiceV20141113.UpdateService", "{'cluster':'%1$s','service':'%1$s',"
                        + "'loadBalancers':null,'serviceRegistries':null,'placementConstraints':null}"),
                new Call("AmazonEC2ContainerServiceV20141113.DescribeServices",
                        "{'cluster':'%1$s','services':['%1$s']}"),
                List.of("services[0].loadBalancers.loadBalancerName", "services[0].serviceRegistries.registryArn",
                        "services[0].placementConstraints.type"),
                new Call("AmazonEC2ContainerServiceV20141113.DeleteService",
                        "{'cluster':'%1$s','service':'%1$s','force':true}")),
        DEPLOYMENT_GROUP("codedeploy", List.of(
                new Call("CodeDeploy_20141006.CreateApplication", "{'applicationName':'%1$s'}"),
                new Call("CodeDeploy_20141006.CreateDeploymentGroup", "{'applicationName':'%1$s',"
                        + "'deploymentGroupName':'g','serviceRoleArn':'arn:aws:iam::ACCOUNT:role/deploy',"
                        + "'ec2TagFilters':[{'Key':'tier','Value':'web','Type':'KEY_AND_VALUE'}],"
                        + "'alarmConfiguration':{'enabled':true,'alarms':[{'name':'errors'}]}}")),
                new Call("CodeDeploy_20141006.UpdateDeploymentGroup", "{'applicationName':'%1$s',"
                        + "'currentDeploymentGroupName':'g','ec2TagFilters':null,'alarmConfiguration':null}"),
                new Call("CodeDeploy_20141006.GetDeploymentGroup",
                        "{'applicationName':'%1$s','deploymentGroupName':'g'}"),
                List.of("deploymentGroupInfo.ec2TagFilters.Key", "deploymentGroupInfo.alarmConfiguration.alarms.name"),
                new Call("CodeDeploy_20141006.DeleteApplication", "{'applicationName':'%1$s'}")),
        STATE_MACHINE("states", List.of(new Call("AWSStepFunctions.CreateStateMachine", "{'name':'%1$s','definition':"
                        + "'{\\'StartAt\\':\\'P\\',\\'States\\':{\\'P\\':{\\'Type\\':\\'Pass\\',\\'End\\':true}}}',"
                        + "'roleArn':'arn:aws:iam::ACCOUNT:role/first','tracingConfiguration':{'enabled':true}}",
                        "stateMachineArn")),
                new Call("AWSStepFunctions.UpdateStateMachine", "{'stateMachineArn':'%2$s','roleArn':"
                        + "'arn:aws:iam::ACCOUNT:role/second','tracingConfiguration':null,"
                        + "'loggingConfiguration':null,'encryptionConfiguration':null}"),
                new Call("AWSStepFunctions.DescribeStateMachine", "{'stateMachineArn':'%2$s'}"),
                List.of("tracingConfiguration.enabled"),
                new Call("AWSStepFunctions.DeleteStateMachine", "{'stateMachineArn':'%2$s'}")),
        STATE_MACHINE_ALIAS("states", List.of(new Call("AWSStepFunctions.CreateStateMachine", "{'name':'%1$s',"
                        + "'definition':'{\\'StartAt\\':\\'P\\',\\'States\\':{\\'P\\':{\\'Type\\':\\'Pass\\',"
                        + "\\'End\\':true}}}','roleArn':'arn:aws:iam::ACCOUNT:role/first','publish':true}",
                        "stateMachineArn", "stateMachineVersionArn"),
                new Call("AWSStepFunctions.CreateStateMachineAlias", "{'name':'live','description':'kept',"
                        + "'routingConfiguration':[{'stateMachineVersionArn':'%3$s','weight':100}]}",
                        "stateMachineAliasArn")),
                new Call("AWSStepFunctions.UpdateStateMachineAlias", "{'stateMachineAliasArn':'%4$s','description':null,"
                        + "'routingConfiguration':[{'stateMachineVersionArn':'%3$s','weight':100}]}"),
                new Call("AWSStepFunctions.DescribeStateMachineAlias", "{'stateMachineAliasArn':'%4$s'}"),
                List.of("description"),
                new Call("AWSStepFunctions.DeleteStateMachine", "{'stateMachineArn':'%2$s'}")),
        PERMISSION_SET("sso", List.of(
                new Call("SWBExternalService.ListInstances", "{}", "Instances[0].InstanceArn"),
                new Call("SWBExternalService.CreatePermissionSet", "{'InstanceArn':'%2$s','Name':'%1$s',"
                        + "'Description':'kept','SessionDuration':'PT2H','RelayState':'https://example.com/start'}",
                        "PermissionSet.PermissionSetArn")),
                new Call("SWBExternalService.UpdatePermissionSet", "{'InstanceArn':'%2$s','PermissionSetArn':'%3$s',"
                        + "'Description':null,'SessionDuration':null,'RelayState':null}"),
                new Call("SWBExternalService.DescribePermissionSet",
                        "{'InstanceArn':'%2$s','PermissionSetArn':'%3$s'}"),
                List.of("PermissionSet.Description", "PermissionSet.SessionDuration", "PermissionSet.RelayState"),
                new Call("SWBExternalService.DeletePermissionSet",
                        "{'InstanceArn':'%2$s','PermissionSetArn':'%3$s'}")),
        CATALOG("glue", List.of(new Call("AWSGlue.CreateCatalog", "{'Name':'%1$s','CatalogInput':{"
                        + "'Description':'kept','Parameters':{'tier':'gold'}}}")),
                new Call("AWSGlue.UpdateCatalog", "{'CatalogId':'%1$s','CatalogInput':{'Description':null,"
                        + "'Parameters':null,'CatalogProperties':null,'CreateTableDefaultPermissions':null}}"),
                new Call("AWSGlue.GetCatalog", "{'CatalogId':'%1$s'}"),
                List.of("Catalog.Description", "Catalog.Parameters.tier"),
                new Call("AWSGlue.DeleteCatalog", "{'CatalogId':'%1$s'}")),
        SAMPLING_RULE("xray", List.of(new Call("POST /CreateSamplingRule", "{'SamplingRule':{'RuleName':'%1$s',"
                        + "'ResourceARN':'*','Priority':100,'FixedRate':0.1,'ReservoirSize':1,'ServiceName':'*',"
                        + "'ServiceType':'*','Host':'*','HTTPMethod':'*','URLPath':'*','Version':1,"
                        + "'Attributes':{'tier':'gold'}}}")),
                new Call("POST /UpdateSamplingRule", "{'SamplingRuleUpdate':{'RuleName':'%1$s','Attributes':null}}"),
                new Call("POST /GetSamplingRules", "{}"),
                List.of("SamplingRuleRecords.find { it.SamplingRule.RuleName == '%1$s' }.SamplingRule.Attributes.tier"),
                new Call("POST /DeleteSamplingRule", "{'RuleName':'%1$s'}")),
        REPOSITORY("codeartifact", List.of(new Call("POST /v1/domain?domain=%1$s", "{}"),
                new Call("POST /v1/repository?domain=%1$s&repository=base", "{}"),
                new Call("POST /v1/repository?domain=%1$s&repository=consumer",
                        "{'upstreams':[{'repositoryName':'base'}]}")),
                new Call("PUT /v1/repository?domain=%1$s&repository=consumer", "{'upstreams':null}"),
                new Call("GET /v1/repository?domain=%1$s&repository=consumer", null),
                List.of("repository.upstreams.repositoryName"),
                new Call("DELETE /v1/repository?domain=%1$s&repository=consumer", null)),
        EXPERIMENT_TEMPLATE("fis", List.of(new Call("POST /experimentTemplates", "{'clientToken':'%1$s',"
                        + "'description':'kept','roleArn':'arn:aws:iam::ACCOUNT:role/fis','targets':{},"
                        + "'stopConditions':[{'source':'none'}],'actions':{'wait':{'actionId':'aws:fis:wait',"
                        + "'parameters':{'duration':'PT1M'}}},'logConfiguration':{'logSchemaVersion':2,"
                        + "'cloudWatchLogsConfiguration':{'logGroupArn':"
                        + "'arn:aws:logs:us-east-1:ACCOUNT:log-group:fis:*'}}}", "experimentTemplate.id")),
                new Call("PATCH /experimentTemplates/%2$s", "{'description':'kept','logConfiguration':null}"),
                new Call("GET /experimentTemplates/%2$s", null),
                List.of("experimentTemplate.logConfiguration.cloudWatchLogsConfiguration.logGroupArn"),
                new Call("DELETE /experimentTemplates/%2$s", null)),
        PUBLISHING_DESTINATION("guardduty", List.of(new Call("POST /detector", "{'enable':true}", "detectorId"),
                new Call("POST /detector/%2$s/publishingDestination", "{'destinationType':'S3','destinationProperties':{"
                        + "'destinationArn':'arn:aws:s3:::findings','kmsKeyArn':'arn:aws:kms:us-east-1:ACCOUNT:key/k'}}",
                        "destinationId")),
                new Call("POST /detector/%2$s/publishingDestination/%3$s", "{'destinationProperties':{"
                        + "'destinationArn':null,'kmsKeyArn':null}}"),
                new Call("GET /detector/%2$s/publishingDestination/%3$s", null),
                List.of("destinationProperties.destinationArn", "destinationProperties.kmsKeyArn"),
                new Call("DELETE /detector/%2$s", null)),
        MALWARE_PROTECTION_PLAN("guardduty", List.of(new Call("POST /malware-protection-plan", "{"
                        + "'role':'arn:aws:iam::ACCOUNT:role/scan','actions':{'tagging':{'status':'ENABLED'}},"
                        + "'protectedResource':{'s3Bucket':{'bucketName':'%1$s','objectPrefixes':['in/']}}}",
                        "malwareProtectionPlanId")),
                new Call("PATCH /malware-protection-plan/%2$s", "{'role':null,'actions':null,"
                        + "'protectedResource':{'s3Bucket':{'objectPrefixes':null}}}"),
                new Call("GET /malware-protection-plan/%2$s", null),
                List.of("role", "actions.tagging.status", "protectedResource.s3Bucket.objectPrefixes"),
                new Call("DELETE /malware-protection-plan/%2$s", null)),
        PROFILE("rolesanywhere", List.of(new Call("POST /profiles", "{'name':'%1$s',"
                        + "'roleArns':['arn:aws:iam::ACCOUNT:role/workload'],'sessionPolicy':"
                        + "'{\\'Version\\':\\'2012-10-17\\',\\'Statement\\':[]}'}", "profile.profileId")),
                new Call("PATCH /profile/%2$s", "{'sessionPolicy':null}"),
                new Call("GET /profile/%2$s", null),
                List.of("profile.sessionPolicy"),
                new Call("DELETE /profile/%2$s", null)),
        FUNCTION("lambda", List.of(new Call("POST /2015-03-31/functions", "{'FunctionName':'%1$s','Runtime':'nodejs22.x',"
                        + "'Handler':'index.handler','Role':'arn:aws:iam::ACCOUNT:role/function','Description':'kept',"
                        + "'Timeout':9,'MemorySize':256,'Environment':{'Variables':{'STAGE':'test'}},'Code':{'ZipFile':'"
                        + LambdaCodeFixtures.nodeJsZipBase64("exports.handler = async () => ({});") + "'}}")),
                new Call("PUT /2015-03-31/functions/%1$s/configuration", "{'Runtime':null,'Handler':null,'Role':null,"
                        + "'Description':null,'Timeout':null,'MemorySize':null,'Environment':null,"
                        + "'Layers':null,'KMSKeyArn':null}"),
                new Call("GET /2015-03-31/functions/%1$s/configuration", null),
                List.of("Runtime", "Handler", "Role", "Description", "Timeout", "MemorySize", "Environment.Variables"),
                new Call("DELETE /2015-03-31/functions/%1$s", null)),
        GRAPHQL_API("appsync", List.of(new Call("POST /v1/apis", "{'name':'%1$s','authenticationType':'API_KEY',"
                        + "'xrayEnabled':true,'ownerContact':'team','queryDepthLimit':5,'introspectionConfig':'DISABLED',"
                        + "'tags':{'stage':'test'}}", "graphqlApi.apiId")),
                new Call("POST /v1/apis/%2$s", "{'name':null,'authenticationType':null,'xrayEnabled':null,"
                        + "'ownerContact':null,'queryDepthLimit':null,'introspectionConfig':null,'tags':null}"),
                new Call("GET /v1/apis/%2$s", null),
                List.of("graphqlApi.name", "graphqlApi.authenticationType", "graphqlApi.xrayEnabled",
                        "graphqlApi.ownerContact", "graphqlApi.queryDepthLimit", "graphqlApi.introspectionConfig",
                        "graphqlApi.tags"),
                new Call("DELETE /v1/apis/%2$s", null)),
        APPLICATION("appconfig", List.of(
                new Call("POST /applications", "{'Name':'%1$s','Description':'kept'}", "Id")),
                new Call("PATCH /applications/%2$s", "{'Name':null,'Description':null}"),
                new Call("GET /applications/%2$s", null),
                List.of("Name", "Description"),
                new Call("DELETE /applications/%2$s", null)),
        CONFIGURATION_PROFILE("appconfig", List.of(
                new Call("POST /applications", "{'Name':'%1$s'}", "Id"),
                new Call("POST /applications/%2$s/configurationprofiles", "{'Name':'%1$s','LocationUri':'hosted',"
                        + "'Description':'kept','Validators':[{'Type':'JSON_SCHEMA','Content':'{}'}]}", "Id")),
                new Call("PATCH /applications/%2$s/configurationprofiles/%3$s",
                        "{'Name':null,'Description':null,'Validators':null}"),
                new Call("GET /applications/%2$s/configurationprofiles/%3$s", null),
                List.of("Name", "Description", "Validators"),
                new Call("DELETE /applications/%2$s/configurationprofiles/%3$s", null)),
        USER_POOL("cognito-idp", List.of(new Call("AWSCognitoIdentityProviderService.CreateUserPool",
                "{'PoolName':'%1$s','Policies':{'PasswordPolicy':{'MinimumLength':12}},"
                        + "'DeletionProtection':'INACTIVE','AutoVerifiedAttributes':['email'],"
                        + "'EmailVerificationMessage':'{####}','AdminCreateUserConfig':{'AllowAdminCreateUserOnly':true},"
                        + "'UserPoolTags':{'stage':'test'}}", "UserPool.Id")),
                new Call("AWSCognitoIdentityProviderService.UpdateUserPool", "{'UserPoolId':'%2$s','Policies':null,"
                        + "'DeletionProtection':null,'AutoVerifiedAttributes':null,'EmailVerificationMessage':null,"
                        + "'AdminCreateUserConfig':null,'MfaConfiguration':null,'UserPoolTags':null}"),
                new Call("AWSCognitoIdentityProviderService.DescribeUserPool", "{'UserPoolId':'%2$s'}"),
                List.of("UserPool.Policies.PasswordPolicy.MinimumLength", "UserPool.DeletionProtection",
                        "UserPool.AutoVerifiedAttributes", "UserPool.EmailVerificationMessage",
                        "UserPool.AdminCreateUserConfig", "UserPool.MfaConfiguration", "UserPool.UserPoolTags"),
                new Call("AWSCognitoIdentityProviderService.DeleteUserPool", "{'UserPoolId':'%2$s'}")),
        HTTP_API("apigateway", List.of(new Call("POST /v2/apis", "{'name':'%1$s','protocolType':'HTTP',"
                        + "'tags':{'stage':'test'},'corsConfiguration':{'allowOrigins':['https://example.com']}}",
                        "apiId")),
                new Call("PATCH /v2/apis/%2$s", "{'name':null,'tags':null,'corsConfiguration':null}"),
                new Call("GET /v2/apis/%2$s", null), List.of("name", "tags", "corsConfiguration.allowOrigins"),
                new Call("DELETE /v2/apis/%2$s", null)),
        API_MAPPING("apigateway", List.of(
                new Call("POST /v2/domainnames", "{'domainName':'%1$s.example.com','domainNameConfigurations':[{"
                        + "'certificateArn':'arn:aws:acm:us-east-1:ACCOUNT:certificate/c'}]}"),
                new Call("POST /v2/apis", "{'name':'%1$s','protocolType':'HTTP'}", "apiId"),
                new Call("POST /v2/apis/%2$s/stages", "{'stageName':'live'}"),
                new Call("POST /v2/domainnames/%1$s.example.com/apimappings",
                        "{'apiId':'%2$s','stage':'live','apiMappingKey':'orders'}", "apiMappingId")),
                new Call("PATCH /v2/domainnames/%1$s.example.com/apimappings/%3$s",
                        "{'apiId':'%2$s','stage':null,'apiMappingKey':null}"),
                new Call("GET /v2/domainnames/%1$s.example.com/apimappings/%3$s", null),
                List.of("stage", "apiMappingKey"), new Call("DELETE /v2/domainnames/%1$s.example.com", null));

        private final String service;
        private final List<Call> create;
        private final Call update;
        private final Call show;
        private final List<String> shown;
        private final Call delete;

        Update(String service, List<Call> create, Call update, Call show, List<String> shown, Call delete) {
            this.service = service;
            this.create = create;
            this.update = update;
            this.show = show;
            this.shown = shown;
            this.delete = delete;
        }
    }

    /** A request with a list, a structure or a number as null, and what to read of its answer or of what it made. */
    enum Request {
        METRIC_FILTER("logs", List.of(new Call("Logs_20140328.CreateLogGroup", "{'logGroupName':'%1$s'}")),
                new Call("Logs_20140328.PutMetricFilter", "{'logGroupName':'%1$s','filterName':'f','filterPattern':'',"
                        + "'applyOnTransformedLogs':null,'emitSystemFieldDimensions':null,'metricTransformations':[{"
                        + "'metricName':'m','metricNamespace':'n','metricValue':'1','defaultValue':null,"
                        + "'dimensions':null}]}"),
                new Call("Logs_20140328.DescribeMetricFilters", "{'logGroupName':'%1$s'}"),
                "metricFilters.metricTransformations", new Call("Logs_20140328.DeleteLogGroup",
                        "{'logGroupName':'%1$s'}")),
        LOG_QUERY("logs", List.of(new Call("Logs_20140328.CreateLogGroup", "{'logGroupName':'%1$s'}")),
                new Call("Logs_20140328.StartQuery", "{'logGroupName':'%1$s','logGroupNames':null,"
                        + "'logGroupIdentifiers':null,'startTime':1,'endTime':2,'queryString':'fields @message'}"),
                null, "queryId.size()", new Call("Logs_20140328.DeleteLogGroup", "{'logGroupName':'%1$s'}")),
        EXPORT_TASKS("logs", List.of(), new Call("Logs_20140328.DescribeExportTasks", "{'limit':null}"), null,
                "exportTasks", null),
        INSIGHT_RULE_REPORT("monitoring", List.of(new Call("GraniteServiceVersion20100801.PutInsightRule",
                "{'RuleName':'%1$s','RuleDefinition':'{\\'Schema\\':{\\'Name\\':\\'CloudWatchLogRule\\',"
                        + "\\'Version\\':1},\\'LogGroupNames\\':[\\'g\\'],\\'LogFormat\\':\\'JSON\\',"
                        + "\\'Contribution\\':{\\'Keys\\':[\\'$.ip\\'],\\'Filters\\':[]},"
                        + "\\'AggregateOn\\':\\'Count\\'}'}")),
                new Call("GraniteServiceVersion20100801.GetInsightRuleReport", "{'RuleName':'%1$s','StartTime':'"
                        + Instant.now().minusSeconds(3600) + "','EndTime':'" + Instant.now()
                        + "','Period':60,'Metrics':null}"), null, "AggregateValue",
                new Call("GraniteServiceVersion20100801.DeleteInsightRules", "{'RuleNames':['%1$s']}")),
        COMPOSITE_ALARM("monitoring", List.of(), new Call("GraniteServiceVersion20100801.PutCompositeAlarm",
                "{'AlarmName':'%1$s','AlarmRule':'TRUE','ActionsSuppressor':null,'ActionsSuppressorWaitPeriod':null,"
                        + "'ActionsSuppressorExtensionPeriod':null}"),
                new Call("GraniteServiceVersion20100801.DescribeAlarms", "{'AlarmNames':['%1$s'],"
                        + "'AlarmTypes':['CompositeAlarm']}"), "CompositeAlarms.AlarmName",
                new Call("GraniteServiceVersion20100801.DeleteAlarms", "{'AlarmNames':['%1$s']}")),
        TAGGED_RESOURCES("tagging", List.of(), new Call("ResourceGroupsTaggingAPI_20170126.GetResources",
                "{'ResourceARNList':null}"), null, "ResourceTagMappingList", null),
        SECRET_VALUES("secretsmanager", List.of(new Call("secretsmanager.CreateSecret",
                "{'Name':'%1$s','SecretString':'value'}")),
                new Call("secretsmanager.BatchGetSecretValue",
                        "{'SecretIdList':null,'Filters':[{'Key':'name','Values':['%1$s']}]}"), null,
                "SecretValues.Name", new Call("secretsmanager.DeleteSecret",
                        "{'SecretId':'%1$s','ForceDeleteWithoutRecovery':true}")),
        REPLICATION("ecr", List.of(), new Call("AmazonEC2ContainerRegistry_V20150921.PutReplicationConfiguration",
                "{'replicationConfiguration':{'rules':[{'repositoryFilters':null,"
                        + "'destinations':[{'region':'eu-west-1','registryId':'ACCOUNT'}]}]}}"), null,
                "replicationConfiguration", new Call("AmazonEC2ContainerRegistry_V20150921.PutReplicationConfiguration",
                        "{'replicationConfiguration':{'rules':[]}}")),
        BUILD("codebuild", List.of(new Call("CodeBuild_20161006.CreateProject", "{'name':'%1$s',"
                        + "'source':{'type':'NO_SOURCE','buildspec':'version: 0.2'},'artifacts':{'type':'NO_ARTIFACTS'},"
                        + "'serviceRole':'arn:aws:iam::ACCOUNT:role/build','environment':{'type':'LINUX_CONTAINER',"
                        + "'image':'aws/codebuild/standard:7.0','computeType':'BUILD_GENERAL1_SMALL',"
                        + "'environmentVariables':[{'name':'STAGE','value':'test','type':'PLAINTEXT'}]}}")),
                new Call("CodeBuild_20161006.StartBuild", "{'projectName':'%1$s','environmentVariablesOverride':null}"),
                null, "build.environment", new Call("CodeBuild_20161006.DeleteProject", "{'name':'%1$s'}")),
        DELIVERY_STREAM("firehose", List.of(), new Call("Firehose_20150804.CreateDeliveryStream",
                "{'DeliveryStreamName':'%1$s','Tags':null,'S3DestinationConfiguration':null,"
                        + "'ExtendedS3DestinationConfiguration':{'RoleARN':'arn:aws:iam::ACCOUNT:role/firehose',"
                        + "'BucketARN':'arn:aws:s3:::records','Prefix':'in/'}}"),
                new Call("Firehose_20150804.DescribeDeliveryStream", "{'DeliveryStreamName':'%1$s'}"),
                "DeliveryStreamDescription.Destinations.ExtendedS3DestinationDescription.Prefix",
                new Call("Firehose_20150804.DeleteDeliveryStream", "{'DeliveryStreamName':'%1$s'}")),
        POLICY_STORE("verifiedpermissions", List.of(new Call("VerifiedPermissions.CreatePolicyStore",
                "{'validationSettings':{'mode':'OFF'}}", "policyStoreId")),
                new Call("VerifiedPermissions.UpdatePolicyStore", "{'policyStoreId':'%2$s',"
                        + "'validationSettings':{'mode':'OFF'},'deletionProtection':null}"),
                new Call("VerifiedPermissions.GetPolicyStore", "{'policyStoreId':'%2$s'}"), "deletionProtection",
                new Call("VerifiedPermissions.DeletePolicyStore", "{'policyStoreId':'%2$s'}")),
        RESOLVER_RULE("route53resolver", List.of(), new Call("Route53Resolver.CreateResolverRule",
                "{'CreatorRequestId':'%1$s','RuleType':'SYSTEM','DomainName':'internal.example.',"
                        + "'DelegationRecord':null}", "ResolverRule.Id"),
                new Call("Route53Resolver.GetResolverRule", "{'ResolverRuleId':'%2$s'}"), "ResolverRule.size()",
                new Call("Route53Resolver.DeleteResolverRule", "{'ResolverRuleId':'%2$s'}")),
        ENTITLEMENTS("aws-marketplace", List.of(), new Call("AWSMPEntitlementService.GetEntitlements",
                "{'ProductCode':'product','MaxResults':null}"), null, "Entitlements", null),
        RESOURCE_GROUP("resource-groups", List.of(new Call("POST /groups", "{'Name':'%1$s','ResourceQuery':{"
                        + "'Type':'TAG_FILTERS_1_0','Query':'{\\'ResourceTypeFilters\\':[\\'AWS::AllSupported\\'],"
                        + "\\'TagFilters\\':[{\\'Key\\':\\'none\\',\\'Values\\':[\\'%1$s\\']}]}'}}")),
                new Call("POST /list-group-resources", "{'Group':null,'GroupName':'%1$s','MaxResults':null}"), null,
                "Resources", new Call("POST /delete-group", "{'Group':'%1$s'}")),
        DOCUMENTATION_PART("apigateway", List.of(new Call("POST /restapis", "{'name':'%1$s'}", "id")),
                new Call("POST /restapis/%2$s/documentation/parts", "{'location':{'type':'API','path':null,"
                        + "'method':null,'statusCode':null,'name':null},'properties':'{}'}", "id"),
                new Call("GET /restapis/%2$s/documentation/parts/%3$s", null), "location",
                new Call("DELETE /restapis/%2$s", null));

        private final String service;
        private final List<Call> create;
        private final Call request;
        private final Call show;
        private final String shown;
        private final Call delete;

        Request(String service, List<Call> create, Call request, Call show, String shown, Call delete) {
            this.service = service;
            this.create = create;
            this.request = request;
            this.show = show;
            this.shown = shown;
            this.delete = delete;
        }
    }

    /** A document that a request holds or is, and the null in it. */
    enum Document {
        HOSTED_CONFIGURATION("appconfig", List.of(
                new Call("POST /applications", "{'Name':'%1$s'}", "Id"),
                new Call("POST /applications/%2$s/configurationprofiles", "{'Name':'%1$s','LocationUri':'hosted'}",
                        "Id"),
                new Call("POST /applications/%2$s/configurationprofiles/%3$s/hostedconfigurationversions",
                        "{'limit':null}")),
                new Call("GET /applications/%2$s/configurationprofiles/%3$s/hostedconfigurationversions/1", null),
                "{'limit':null}",
                new Call("DELETE /applications/%2$s/configurationprofiles/%3$s/hostedconfigurationversions/1", null)),
        LOGIN_BRANDING("cognito-idp", List.of(
                new Call("AWSCognitoIdentityProviderService.CreateUserPool", "{'PoolName':'%1$s'}", "UserPool.Id"),
                new Call("AWSCognitoIdentityProviderService.CreateUserPoolClient",
                        "{'UserPoolId':'%2$s','ClientName':'%1$s'}", "UserPoolClient.ClientId"),
                new Call("AWSCognitoIdentityProviderService.CreateManagedLoginBranding", "{'UserPoolId':'%2$s',"
                        + "'ClientId':'%3$s','Settings':{'components':{'favicon':null}}}")),
                new Call("AWSCognitoIdentityProviderService.DescribeManagedLoginBrandingByClient",
                        "{'UserPoolId':'%2$s','ClientId':'%3$s'}"), "'components':{'favicon':null}",
                new Call("AWSCognitoIdentityProviderService.DeleteUserPool", "{'UserPoolId':'%2$s'}")),
        MODEL_SCHEMA("apigateway", List.of(new Call("POST /restapis", "{'name':'%1$s'}", "id"),
                new Call("POST /restapis/%2$s/models", "{'name':'Pet','contentType':'application/json',"
                        + "'schema':'{\\'type\\':\\'object\\',\\'default\\':null}'}")),
                new Call("GET /restapis/%2$s/models/Pet", null), "'default':null",
                new Call("DELETE /restapis/%2$s", null)),
        OPENAPI("apigateway", List.of(new Call("POST /restapis?mode=import", "{'openapi':'3.0.1','info':{"
                        + "'title':'%1$s','version':'1'},'paths':{},'components':{'schemas':{'Pet':{'type':'object',"
                        + "'nullable':true,'default':null}}}}", "id")),
                new Call("GET /restapis/%2$s/models/Pet", null), "'default':null",
                new Call("DELETE /restapis/%2$s", null));

        private final String service;
        private final List<Call> create;
        private final Call show;
        private final String kept;
        private final Call delete;

        Document(String service, List<Call> create, Call show, String kept, Call delete) {
            this.service = service;
            this.create = create;
            this.show = show;
            this.kept = kept;
            this.delete = delete;
        }
    }

    private static final Set<String> JSON_1_0 = Set.of("states", "monitoring", "verifiedpermissions");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @EnumSource
    void aNullSettingOfAnUpdateLeavesItAsItIs(Update update) {
        List<String> named = new ArrayList<>(List.of(EnforcementFixtures.uniqueName("kept")));
        update.create.forEach(call -> create(update.service, call, named));
        cleanup.register(() -> send(update.service, update.delete, named));
        List<Object> before = shown(update, named);

        send(update.service, update.update, named).statusCode(200);

        assertEquals(before, shown(update, named));
    }

    @ParameterizedTest
    @EnumSource
    void aRequestWithANullIsAnsweredAsOneWithoutTheMember(Request request) {
        Call without = new Call(request.request.operation(), JsonNodes.dropNulls(MAPPER.readTree(
                request.request.body().replace('\'', '"'))).toString(), request.request.identifiers());

        assertEquals(answer(request, without), answer(request, request.request));
    }

    /** What {@code request} shows for {@code call}, with NAME for the name of its own it has each time. */
    private String answer(Request request, Call call) {
        List<String> named = new ArrayList<>(List.of(EnforcementFixtures.uniqueName("none")));
        request.create.forEach(made -> create(request.service, made, named));
        ValidatableResponse answer = create(request.service, call, named);
        if (request.delete != null) {
            cleanup.register(() -> send(request.service, request.delete, named));
        }
        if (request.show != null) {
            answer = send(request.service, request.show, named).statusCode(200);
        }
        return String.valueOf(answer.extract().<Object>path(request.shown)).replace(named.getFirst(), "NAME");
    }

    /** The nulls of a document are values of its own, which its reader sees. */
    @ParameterizedTest
    @EnumSource
    void aNullInADocumentStays(Document document) {
        List<String> named = new ArrayList<>(List.of(EnforcementFixtures.uniqueName("document")));
        document.create.forEach(made -> create(document.service, made, named));
        cleanup.register(() -> send(document.service, document.delete, named));

        String shown = send(document.service, document.show, named).statusCode(200).extract().asString();

        assertTrue(shown.replaceAll("[\\\\\\s]", "").contains(document.kept.replace('\'', '"')), shown);
    }

    /** UpdateUserPoolClient gives a setting that it is not given its default, so a null gives it that too. */
    @Test
    void aNullSettingOfAUserPoolClientIsItsDefault() {
        List<String> named = new ArrayList<>(List.of(EnforcementFixtures.uniqueName("client")));
        named.add(send("cognito-idp", new Call("AWSCognitoIdentityProviderService.CreateUserPool",
                "{'PoolName':'%1$s'}"), named).statusCode(200).extract().path("UserPool.Id"));
        cleanup.register(() -> send("cognito-idp", new Call("AWSCognitoIdentityProviderService.DeleteUserPool",
                "{'UserPoolId':'%2$s'}"), named));
        named.add(send("cognito-idp", new Call("AWSCognitoIdentityProviderService.CreateUserPoolClient",
                "{'UserPoolId':'%2$s','ClientName':'%1$s','ExplicitAuthFlows':['ALLOW_ADMIN_USER_PASSWORD_AUTH',"
                        + "'ALLOW_REFRESH_TOKEN_AUTH'],'ReadAttributes':['email'],'WriteAttributes':['email']}"), named)
                .statusCode(200).extract().path("UserPoolClient.ClientId"));
        String update = "{'UserPoolId':'%2$s','ClientId':'%3$s'";
        Object defaults = send("cognito-idp", new Call("AWSCognitoIdentityProviderService.UpdateUserPoolClient",
                update + "}"), named).statusCode(200).extract().path("UserPoolClient.findAll { it.key != 'LastModifiedDate' }");

        send("cognito-idp", new Call("AWSCognitoIdentityProviderService.UpdateUserPoolClient", update
                + ",'AllowedOAuthFlows':null,'AllowedOAuthScopes':null,'CallbackURLs':null,'ExplicitAuthFlows':null,"
                + "'LogoutURLs':null,'ReadAttributes':null,'SupportedIdentityProviders':null,'WriteAttributes':null}"),
                named).statusCode(200).body("UserPoolClient.findAll { it.key != 'LastModifiedDate' }", equalTo(defaults));
    }

    /** The answer to {@code call}, whose identifiers are added to {@code named}. */
    private static ValidatableResponse create(String service, Call call, List<String> named) {
        ValidatableResponse created = send(service, call, named)
                .statusCode(anyOf(is(200), is(201)));
        for (String identifier : call.identifiers()) {
            named.add(created.extract().path(identifier));
        }
        return created;
    }

    private static List<Object> shown(Update update, List<String> named) {
        ValidatableResponse answer = send(update.service, update.show, named).statusCode(200);
        List<Object> values = new ArrayList<>();
        for (String path : update.shown) {
            Object value = answer.extract().path(path.formatted(named.toArray()));
            assertNotNull(value, path);
            values.add(value);
        }
        return values;
    }

    /** The answer to {@code call}, whose body has its quotation marks as apostrophes. */
    private static ValidatableResponse send(String service, Call call, List<String> named) {
        RequestSpecification request = given().header("Authorization",
                auth("sso".equals(service) ? IDENTITY_CENTER_ACCOUNT : ACCOUNT, service));
        if (call.body() != null) {
            request.body(call.body().formatted(named.toArray()).replace('\'', '"').replace("ACCOUNT", ACCOUNT));
        }
        String[] operation = call.operation().formatted(named.toArray()).split(" ");
        if (operation.length == 2) {
            return request.contentType("application/json").when().request(operation[0], operation[1]).then();
        }
        return request.header("X-Amz-Target", operation[0])
                .contentType(JSON_1_0.contains(service) ? "application/x-amz-json-1.0" : "application/x-amz-json-1.1")
                .when().post("/").then();
    }
}
