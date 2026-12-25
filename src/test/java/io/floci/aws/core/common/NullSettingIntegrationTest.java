package io.floci.aws.core.common;

import io.floci.aws.testing.EnforcementFixtures;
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

import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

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
                        + "'serviceRegistries':[{'registryArn':'arn:aws:servicediscovery:us-east-1:ACCOUNT:service/s'}],"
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
                new Call("DELETE /profile/%2$s", null));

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
        for (Call call : update.create) {
            ValidatableResponse created = send(update.service, call, named)
                    .statusCode(anyOf(is(200), is(201)));
            for (String identifier : call.identifiers()) {
                named.add(created.extract().path(identifier));
            }
        }
        cleanup.register(() -> send(update.service, update.delete, named));
        List<Object> before = shown(update, named);

        send(update.service, update.update, named).statusCode(200);

        assertEquals(before, shown(update, named));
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
                .contentType("states".equals(service) ? "application/x-amz-json-1.0" : "application/x-amz-json-1.1")
                .when().post("/").then();
    }
}
