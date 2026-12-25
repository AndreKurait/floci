package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.codepipeline.CodePipelineService;
import io.floci.aws.services.lambdamicrovms.LambdaMicrovmsService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.GetStageResponse;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.config.ConfigClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.dynamodb.model.AttributeValue;
import software.amazon.awssdk.services.dynamodb.model.TableDescription;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Subnet;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.LoadBalancer;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.TargetTypeEnum;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.iot.IotClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.Subscription;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A resource that is to be made under a name something outside its stack has fails, by a create and by a
 * rename, and neither that failure nor the delete of the stack changes or deletes what was there.
 */
@QuarkusTest
class CloudFormationTakenNameIntegrationTest {

    @Inject
    LambdaMicrovmsService microvms;

    @Inject
    CodePipelineService pipelines;

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-taken-name");

    @Test
    void aTopicIsLeftAlone() {
        String name = stack.name();
        SnsClient sns = stack.client(SnsClient.builder());
        String arn = sns.createTopic(r -> r.name(name).attributes(Map.of("DisplayName", "outside"))).topicArn();
        try {
            sns.subscribe(r -> r.topicArn(arn).protocol("sqs")
                    .endpoint("arn:aws:sqs:us-east-1:000000000000:outside-queue"));

            assertLeftAlone("AWS::SNS::Topic", "TopicName", """
                    "DisplayName": "mine", "MaximumMessageSize": 4096, "Tags": [{"Key": "team", "Value": "a"}],
                    "Subscription": [{"Protocol": "sqs", "Endpoint": "arn:aws:sqs:us-east-1:000000000000:mine"}]
                    """, "Topic creation failed because the topic already exists",
                    () -> List.of(sns.getTopicAttributes(r -> r.topicArn(arn)).attributes(),
                            sns.listTagsForResource(r -> r.resourceArn(arn)).tags(),
                            sns.listSubscriptionsByTopic(r -> r.topicArn(arn)).subscriptions().stream()
                                    .map(Subscription::endpoint).toList()));
        } finally {
            sns.deleteTopic(r -> r.topicArn(arn));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS::DynamoDB::Table", "AWS::DynamoDB::GlobalTable"})
    void aTableIsLeftAlone(String type) {
        String name = stack.name();
        DynamoDbClient dynamoDb = stack.client(DynamoDbClient.builder());
        dynamoDb.createTable(r -> r.tableName(name).billingMode("PAY_PER_REQUEST")
                .attributeDefinitions(a -> a.attributeName("id").attributeType("S"))
                .keySchema(k -> k.attributeName("id").keyType("HASH"))
                .tags(t -> t.key("team").value("outside")));
        try {
            dynamoDb.putItem(r -> r.tableName(name).item(Map.of("id", AttributeValue.fromS("one"))));
            String tags = "[{\"Key\": \"team\", \"Value\": \"mine\"}]";

            assertLeftAlone(type, "TableName", """
                    "BillingMode": "PAY_PER_REQUEST", "KeySchema": [{"AttributeName": "id", "KeyType": "HASH"}],
                    "AttributeDefinitions": [{"AttributeName": "id", "AttributeType": "S"}],
                    "StreamSpecification": {"StreamViewType": "NEW_IMAGE"}, %s
                    """.formatted(type.endsWith("GlobalTable")
                            ? "\"Replicas\": [{\"Region\": \"us-east-1\", \"Tags\": " + tags + "}]"
                            : "\"Tags\": " + tags),
                    "Resource of type '" + type + "' with identifier '" + name + "' already exists.",
                    () -> {
                        TableDescription table = dynamoDb.describeTable(r -> r.tableName(name)).table();
                        return List.of(table.tableId(), String.valueOf(table.latestStreamArn()),
                                dynamoDb.listTagsOfResource(r -> r.resourceArn(table.tableArn())).tags(),
                                dynamoDb.scan(r -> r.tableName(name)).items());
                    });
        } finally {
            dynamoDb.deleteTable(r -> r.tableName(name));
        }
    }

    @Test
    void aBucketIsLeftAlone() {
        String name = stack.name();
        S3Client s3 = stack.client(S3Client.builder().forcePathStyle(true));
        s3.createBucket(r -> r.bucket(name));
        try {
            s3.putBucketTagging(r -> r.bucket(name).tagging(t -> t.tagSet(tag -> tag.key("team").value("outside"))));

            assertLeftAlone("AWS::S3::Bucket", "BucketName", """
                    "Tags": [{"Key": "team", "Value": "mine"}], "VersioningConfiguration": {"Status": "Enabled"}
                    """, name + " already exists",
                    () -> List.of(s3.getBucketTagging(r -> r.bucket(name)).tagSet(),
                            String.valueOf(s3.getBucketVersioning(r -> r.bucket(name)).statusAsString())));
        } finally {
            s3.deleteBucket(r -> r.bucket(name));
        }
    }

    @Test
    void aClusterIsLeftAlone() {
        String name = stack.name();
        EcsClient ecs = stack.client(EcsClient.builder());
        ecs.createCluster(r -> r.clusterName(name).tags(tag -> tag.key("team").value("outside")));
        try {
            assertLeftAlone("AWS::ECS::Cluster", "ClusterName", """
                    "Tags": [{"Key": "team", "Value": "mine"}], "CapacityProviders": ["FARGATE"],
                    "ClusterSettings": [{"Name": "containerInsights", "Value": "enabled"}]
                    """, "Resource of type 'AWS::ECS::Cluster' with identifier '" + name + "' already exists.",
                    () -> ecs.describeClusters(r -> r.clusters(name).includeWithStrings("TAGS", "SETTINGS"))
                            .clusters());
        } finally {
            ecs.deleteCluster(r -> r.cluster(name));
        }
    }

    /** Elastic Load Balancing itself hands the load balancer back to a create that asks for the settings it has. */
    @ParameterizedTest
    @ValueSource(strings = {"internet-facing", "internal"})
    void aLoadBalancerIsLeftAloneWhateverItsSettings(String scheme) {
        String name = stack.name();
        ElasticLoadBalancingV2Client elb = stack.client(ElasticLoadBalancingV2Client.builder());
        List<String> subnets = stack.client(Ec2Client.builder()).describeSubnets(r -> r
                .filters(filter -> filter.name("default-for-az").values("true"))).subnets().stream()
                .map(Subnet::subnetId).limit(2).toList();
        String arn = elb.createLoadBalancer(r -> r.name(name).subnets(subnets)
                .tags(tag -> tag.key("team").value("outside"))).loadBalancers().getFirst().loadBalancerArn();
        try {
            assertLeftAlone("AWS::ElasticLoadBalancingV2::LoadBalancer", "Name", """
                    "Scheme": "%s", "Subnets": ["%s"], "Tags": [{"Key": "team", "Value": "outside"}]
                    """.formatted(scheme, String.join("\", \"", subnets)),
                    "name '" + name + "' ",
                    () -> List.of(elb.describeLoadBalancers(r -> r.names(name)).loadBalancers().stream()
                                    .map(LoadBalancer::loadBalancerArn).toList(),
                            elb.describeTags(r -> r.resourceArns(arn)).tagDescriptions()));
        } finally {
            elb.deleteLoadBalancer(r -> r.loadBalancerArn(arn));
        }
    }

    @Test
    void aTargetGroupIsLeftAlone() {
        String name = stack.name();
        ElasticLoadBalancingV2Client elb = stack.client(ElasticLoadBalancingV2Client.builder());
        String arn = elb.createTargetGroup(r -> r.name(name).targetType(TargetTypeEnum.LAMBDA))
                .targetGroups().getFirst().targetGroupArn();
        try {
            assertLeftAlone("AWS::ElasticLoadBalancingV2::TargetGroup", "Name", """
                    "TargetType": "lambda", "Tags": [{"Key": "team", "Value": "mine"}]
                    """, "name '" + name + "' ",
                    () -> List.of(elb.describeTargetGroups(r -> r.names(name)).targetGroups(),
                            elb.describeTags(r -> r.resourceArns(arn)).tagDescriptions()));
        } finally {
            elb.deleteTargetGroup(r -> r.targetGroupArn(arn));
        }
    }

    @Test
    void aMicrovmImageIsLeftAlone() {
        String name = stack.name();
        microvms.createImage("us-east-1", "000000000000", name, "arn:aws:lambda:us-east-1:aws:microvm-image:al2023-1",
                "arn:aws:iam::000000000000:role/outside", "s3://outside/code.zip", "outside");
        try {
            assertLeftAlone("AWS::Lambda::MicrovmImage", "Name", """
                    "BaseImageArn": "arn:aws:lambda:us-east-1:aws:microvm-image:al2023-1", "Description": "mine",
                    "BuildRoleArn": "arn:aws:iam::000000000000:role/mine", "CodeArtifact": {"Uri": "s3://mine/code.zip"}
                    """, "A MicroVM image with the name '" + name + "' already exists in this account",
                    () -> {
                        LambdaMicrovmsService.MicrovmImage image = microvms.getImage("us-east-1", name);
                        return List.of(image.description, image.buildRoleArn, image.codeArtifactUri,
                                image.versions.size());
                    });
        } finally {
            microvms.deleteImage("us-east-1", name);
        }
    }

    @Test
    void aConfigRuleIsLeftAlone() {
        String name = stack.name();
        ConfigClient config = stack.client(ConfigClient.builder());
        config.putConfigRule(r -> r.configRule(rule -> rule.configRuleName(name).description("outside")
                .source(source -> source.owner("AWS").sourceIdentifier("S3_BUCKET_VERSIONING_ENABLED"))));
        try {
            assertLeftAlone("AWS::Config::ConfigRule", "ConfigRuleName", """
                    "Description": "mine", "Source": {"Owner": "AWS", "SourceIdentifier": "S3_BUCKET_LOGGING_ENABLED"}
                    """, "Resource of type 'AWS::Config::ConfigRule' with identifier '" + name + "' already exists.",
                    () -> config.describeConfigRules(r -> r.configRuleNames(name)).configRules());
        } finally {
            config.deleteConfigRule(r -> r.configRuleName(name));
        }
    }

    @Test
    void aPipelineWebhookIsLeftAlone() {
        String name = stack.name();
        pipeline("PutWebhook", """
                {"webhook": {"name": "%s", "targetPipeline": "outside", "targetAction": "Source",
                  "filters": [{"jsonPath": "$.ref"}], "authentication": "UNAUTHENTICATED",
                  "authenticationConfiguration": {}}}
                """.formatted(name));
        try {
            assertLeftAlone("AWS::CodePipeline::Webhook", "Name", """
                    "Authentication": "UNAUTHENTICATED", "AuthenticationConfiguration": {}, "TargetPipeline": "mine",
                    "TargetAction": "Source", "TargetPipelineVersion": 1, "Filters": [{"JsonPath": "$.after"}]
                    """, "Resource of type 'AWS::CodePipeline::Webhook' with identifier '" + name + "' already exists.",
                    () -> pipeline("ListWebhooks", "{}").path("webhooks").valueStream()
                            .filter(webhook -> name.equals(webhook.path("definition").path("name").asString()))
                            .findFirst().orElseThrow());
        } finally {
            pipeline("DeleteWebhook", "{\"name\": \"" + name + "\"}");
        }
    }

    private JsonNode pipeline(String operation, String request) {
        return pipelines.handle(operation, JacksonConfig.jsonMapper().readTree(request), "us-east-1", "000000000000");
    }

    /** SQS itself hands the queue back to a create that asks for the attributes it has. */
    @ParameterizedTest
    @ValueSource(ints = {30, 45})
    void aQueueIsLeftAloneWhateverItsAttributes(int visibilityTimeout) {
        String name = stack.name();
        SqsClient sqs = stack.client(SqsClient.builder());
        String url = sqs.createQueue(r -> r.queueName(name).tags(Map.of("team", "outside"))
                .attributes(Map.of(QueueAttributeName.VISIBILITY_TIMEOUT, "30"))).queueUrl();
        try {
            assertLeftAlone("AWS::SQS::Queue", "QueueName", """
                    "VisibilityTimeout": %d, "Tags": [{"Key": "team", "Value": "mine"}]
                    """.formatted(visibilityTimeout), "Queue creation failed because the queue already exists",
                    () -> List.of(sqs.listQueueTags(r -> r.queueUrl(url)).tags(),
                            sqs.getQueueAttributes(r -> r.queueUrl(url).attributeNames(QueueAttributeName.ALL))
                                    .attributes()));
        } finally {
            sqs.deleteQueue(r -> r.queueUrl(url));
        }
    }

    @Test
    void aRuleIsLeftAlone() {
        String name = stack.name();
        EventBridgeClient events = stack.client(EventBridgeClient.builder());
        events.putRule(r -> r.name(name).scheduleExpression("rate(7 days)").description("outside"));
        try {
            events.putTargets(r -> r.rule(name).targets(t -> t.id("outside")
                    .arn("arn:aws:sqs:us-east-1:000000000000:outside-queue")));

            assertLeftAlone("AWS::Events::Rule", "Name", """
                    "ScheduleExpression": "rate(1 day)", "State": "DISABLED",
                    "Targets": [{"Id": "mine", "Arn": "arn:aws:sqs:us-east-1:000000000000:mine"}]
                    """, "Resource of type 'AWS::Events::Rule' with identifier '" + name + "' already exists.",
                    () -> List.of(events.describeRule(r -> r.name(name)).toString(),
                            events.listTargetsByRule(r -> r.rule(name)).targets()));
        } finally {
            events.removeTargets(r -> r.rule(name).ids("outside"));
            events.deleteRule(r -> r.name(name));
        }
    }

    @Test
    void aStatementIsLeftAlone() {
        String name = stack.name();
        String bus = name + "-bus";
        EventBridgeClient events = stack.client(EventBridgeClient.builder());
        events.createEventBus(r -> r.name(bus));
        try {
            events.putPermission(r -> r.eventBusName(bus).statementId(name).action("events:PutEvents")
                    .principal("111122223333"));

            assertLeftAlone("AWS::Events::EventBusPolicy", "StatementId", """
                    "EventBusName": "%s", "Action": "events:PutEvents", "Principal": "444455556666"
                    """.formatted(bus),
                    "Resource of type 'AWS::Events::EventBusPolicy' with identifier '" + bus + "|" + name
                            + "' already exists.",
                    () -> statement(events.describeEventBus(r -> r.name(bus)).policy(), name));
        } finally {
            events.deleteEventBus(r -> r.name(bus));
        }
    }

    private static String statement(String policy, String sid) {
        for (JsonNode statement : JacksonConfig.jsonMapper().readTree(policy).path("Statement")) {
            if (sid.equals(statement.path("Sid").asString())) {
                return statement.toString();
            }
        }
        throw new AssertionError("No statement " + sid + " in " + policy);
    }

    /** IoT itself hands the thing back to a create that asks for the attributes it has. */
    @ParameterizedTest
    @ValueSource(strings = {"outside", "mine"})
    void aThingIsLeftAloneWhateverItsAttributes(String owner) {
        String name = stack.name();
        IotClient iot = stack.client(IotClient.builder());
        iot.createThing(r -> r.thingName(name).attributePayload(a -> a.attributes(Map.of("owner", "outside"))));
        try {
            assertLeftAlone("AWS::IoT::Thing", "ThingName", """
                    "AttributePayload": {"Attributes": {"owner": "%s"}}
                    """.formatted(owner), "Resource of type 'AWS::IoT::Thing' with identifier '" + name
                            + "' already exists.", () -> iot.describeThing(r -> r.thingName(name)).toString());
        } finally {
            iot.deleteThing(r -> r.thingName(name));
        }
    }

    @Test
    void aStageOfARestApiIsLeftAlone() {
        String name = stack.name();
        ApiGatewayClient api = stack.client(ApiGatewayClient.builder());
        String id = restApiWithStage(api, name);
        try {
            String deployment = api.createDeployment(r -> r.restApiId(id)).id();

            assertLeftAlone("AWS::ApiGateway::Stage", "StageName", """
                    "RestApiId": "%s", "DeploymentId": "%s", "Variables": {"owner": "mine"}, "TracingEnabled": true
                    """.formatted(id, deployment), "Resource of type 'AWS::ApiGateway::Stage' with identifier "
                            + "'RestApiId: " + id + " StageName: " + name + "' already exists.",
                    () -> api.getStage(r -> r.restApiId(id).stageName(name)).toString());
        } finally {
            api.deleteRestApi(r -> r.restApiId(id));
        }
    }

    /** CreateDeployment moves a stage that exists, so a Deployment is not refused as a Stage is. */
    @Test
    void aStageADeploymentNamesIsMovedAndKeepsItsSettings() {
        String name = stack.name();
        ApiGatewayClient api = stack.client(ApiGatewayClient.builder());
        String id = restApiWithStage(api, name);
        try {
            String deployment = output(CfnStackWaits.createStack(stack.client(CloudFormationClient.builder()),
                    name + "-create", template("AWS::ApiGateway::Deployment", "StageName", name,
                            "\"RestApiId\": \"" + id + "\""), "CREATE_COMPLETE"), "Ref");

            GetStageResponse stage = api.getStage(r -> r.restApiId(id).stageName(name));
            assertEquals(deployment, stage.deploymentId());
            assertEquals(Map.of("owner", "outside"), stage.variables());
        } finally {
            api.deleteStage(r -> r.restApiId(id).stageName(name));
            CfnStackWaits.deleteStack(name + "-create");
            api.deleteRestApi(r -> r.restApiId(id));
        }
    }

    private static String restApiWithStage(ApiGatewayClient api, String stage) {
        String id = api.createRestApi(r -> r.name(stage)).id();
        String root = api.getResources(r -> r.restApiId(id)).items().getFirst().id();
        api.putMethod(r -> r.restApiId(id).resourceId(root).httpMethod("GET").authorizationType("NONE"));
        api.putIntegration(r -> r.restApiId(id).resourceId(root).httpMethod("GET").type("MOCK"));
        String deployment = api.createDeployment(r -> r.restApiId(id)).id();
        api.createStage(r -> r.restApiId(id).stageName(stage).deploymentId(deployment)
                .variables(Map.of("owner", "outside")));
        return id;
    }

    @Test
    void aStageOfAnHttpApiIsLeftAlone() {
        String name = stack.name();
        ApiGatewayV2Client api = stack.client(ApiGatewayV2Client.builder());
        String id = api.createApi(r -> r.name(name).protocolType("HTTP")).apiId();
        try {
            api.createStage(r -> r.apiId(id).stageName(name).stageVariables(Map.of("owner", "outside")));

            assertLeftAlone("AWS::ApiGatewayV2::Stage", "StageName", """
                    "ApiId": "%s", "AutoDeploy": true, "StageVariables": {"owner": "mine"}
                    """.formatted(id), "Stage already exists",
                    () -> api.getStage(r -> r.apiId(id).stageName(name)).toString());
        } finally {
            api.deleteApi(r -> r.apiId(id));
        }
    }

    /**
     * @param nameProperty the property of {@code type} that takes the name
     * @param properties   the other properties of the resource
     * @param reason       what the failed resource's reason has to say
     * @param outside      reads what has the name {@code stack.name()}, and throws when it is gone
     */
    private void assertLeftAlone(String type, String nameProperty, String properties, String reason,
                                 Supplier<Object> outside) {
        CloudFormationClient cloudFormation = stack.client(CloudFormationClient.builder());
        String taken = stack.name();
        String created = taken + "-create";
        String renamed = taken + "-rename";
        Object before = outside.get();
        try {
            CfnStackWaits.createStackUnvalidated(cloudFormation, created,
                    template(type, nameProperty, taken, properties), "ROLLBACK_COMPLETE");
            assertReason(created, reason);
            CfnStackWaits.deleteStack(created);
            assertEquals(before, outside.get(), "after the create");

            Stack own = CfnStackWaits.createStack(cloudFormation, renamed,
                    template(type, nameProperty, taken + "-own", properties), "CREATE_COMPLETE");
            Stack kept = CfnStackWaits.updateStack(cloudFormation, renamed,
                    template(type, nameProperty, taken, properties), "UPDATE_ROLLBACK_COMPLETE");
            assertReason(renamed, reason);
            assertEquals(output(own, "Ref"), output(kept, "Ref"));
            assertEquals(before, outside.get(), "after the rename");
        } finally {
            CfnStackWaits.deleteStack(created);
            CfnStackWaits.deleteStack(renamed);
        }
        assertEquals(before, outside.get(), "after the delete of the stack");
    }

    private static void assertReason(String stackName, String expected) {
        String reason = CfnStackWaits.failedResourceReason(stackName);
        assertTrue(reason.contains(expected), reason);
    }

    private static String template(String type, String nameProperty, String name, String properties) {
        return """
                {"Resources": {"Named": {"Type": "%s", "Properties": {"%s": "%s"%s}}},
                 "Outputs": {"Ref": {"Value": {"Ref": "Named"}}}}
                """.formatted(type, nameProperty, name, properties.isBlank() ? "" : ", " + properties);
    }
}
