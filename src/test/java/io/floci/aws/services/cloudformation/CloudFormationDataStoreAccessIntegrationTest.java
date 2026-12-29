package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.acmpca.AcmPcaClient;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.MetricFilter;
import software.amazon.awssdk.services.cloudwatchlogs.model.SubscriptionFilter;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.iot.IotClient;
import software.amazon.awssdk.services.iot.model.DomainConfigurationStatus;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.sns.SnsClient;

import java.net.URI;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A stack makes, changes and deletes its resources only as the caller of its operation may. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationDataStoreAccessIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    /** The role the rows give their resources, which Lambda and CloudFormation may assume. */
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/store-access";
    /** What a stack needs for what the rows are not about: its own requests and the roles it passes. */
    private static final List<String> STACKS = Stream.concat(Stream.of("iam:PassRole"), Stream.of("CreateStack",
            "UpdateStack", "DeleteStack", "DescribeStacks", "DescribeStackEvents").map("cloudformation:"::concat))
            .toList();

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    private final String stack = uniqueName("cfn-store-");
    private final String user = uniqueName("deployer-");
    private CloudFormationClient deployer;
    private CloudFormationClient root;

    /** One property of the type before and after an update, and the actions each operation needs. */
    enum Store {
        TOPIC("AWS::SNS::Topic", "\"DisplayName\": \"a\"", "\"DisplayName\": \"b\"",
                "sns:CreateTopic", "sns:SetTopicAttributes", "sns:DeleteTopic", id -> {
                    try (SnsClient sns = AwsTestClients.create(SnsClient.builder(), "test", Region.US_EAST_1)) {
                        sns.deleteTopic(request -> request.topicArn(id));
                    }
                }),
        LOG_GROUP("AWS::Logs::LogGroup", "", "\"RetentionInDays\": 3",
                "logs:CreateLogGroup", "logs:PutRetentionPolicy", "logs:DeleteLogGroup", id -> {
                    try (CloudWatchLogsClient logs = AwsTestClients.create(CloudWatchLogsClient.builder(), "test",
                            Region.US_EAST_1)) {
                        logs.deleteLogGroup(request -> request.logGroupName(id));
                    }
                }),
        STREAM("AWS::Kinesis::Stream", "\"ShardCount\": 1", "\"ShardCount\": 1, \"RetentionPeriodHours\": 48",
                "kinesis:CreateStream", "kinesis:IncreaseStreamRetentionPeriod", "kinesis:DeleteStream", id -> {
                    try (KinesisClient kinesis = AwsTestClients.create(KinesisClient.builder(), "test",
                            Region.US_EAST_1)) {
                        kinesis.deleteStream(request -> request.streamName(id));
                    }
                }),
        SECRET("AWS::SecretsManager::Secret", "\"SecretString\": \"a\"",
                "\"SecretString\": \"a\", \"Description\": \"b\"", "secretsmanager:CreateSecret",
                "secretsmanager:UpdateSecret", "secretsmanager:DeleteSecret", id -> {
                    try (SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(), "test",
                            Region.US_EAST_1)) {
                        secrets.deleteSecret(request -> request.secretId(id).forceDeleteWithoutRecovery(true));
                    }
                }),
        NETWORK("AWS::EC2::VPC", "\"CidrBlock\": \"10.71.0.0/16\"",
                "\"CidrBlock\": \"10.71.0.0/16\", \"EnableDnsHostnames\": true", "ec2:CreateVpc",
                "ec2:ModifyVpcAttribute", "ec2:DeleteVpc", id -> {
                    try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
                        ec2.deleteVpc(request -> request.vpcId(id));
                    }
                }),
        SECURITY_GROUP("AWS::EC2::SecurityGroup", "\"GroupDescription\": \"a\"", """
                "GroupDescription": "a", "SecurityGroupIngress": [
                    {"IpProtocol": "tcp", "FromPort": 443, "ToPort": 443, "CidrIp": "0.0.0.0/0"}]""",
                "ec2:CreateSecurityGroup", "ec2:AuthorizeSecurityGroupIngress", "ec2:DeleteSecurityGroup", id -> {
                    try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
                        ec2.deleteSecurityGroup(request -> request.groupId(id));
                    }
                }),
        INBOUND_RULE("AWS::EC2::SecurityGroupIngress", rule("a"), rule("b"), "ec2:AuthorizeSecurityGroupIngress",
                "ec2:UpdateSecurityGroupRuleDescriptionsIngress", "ec2:RevokeSecurityGroupIngress", id -> {
                    try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
                        String group = ec2.describeSecurityGroupRules(request -> request.securityGroupRuleIds(id))
                                .securityGroupRules().getFirst().groupId();
                        ec2.revokeSecurityGroupIngress(request -> request.groupId(group).securityGroupRuleIds(id));
                    }
                }),
        EVENT_BUS("AWS::Events::EventBus", "\"Name\": \"store-access\"",
                "\"Name\": \"store-access\", \"LogConfig\": {\"Level\": \"INFO\"}", "events:CreateEventBus",
                "events:UpdateEventBus", "events:DeleteEventBus", id -> {
                    try (EventBridgeClient events = AwsTestClients.create(EventBridgeClient.builder(), "test",
                            Region.US_EAST_1)) {
                        events.deleteEventBus(request -> request.name(id));
                    }
                }),
        DEVICE_ENDPOINT("AWS::IoT::DomainConfiguration", "",
                "\"DomainConfigurationStatus\": \"DISABLED\"", "iot:CreateDomainConfiguration",
                "iot:UpdateDomainConfiguration", "iot:DeleteDomainConfiguration", id -> {
                    try (IotClient iot = AwsTestClients.create(IotClient.builder(), "test", Region.US_EAST_1)) {
                        iot.updateDomainConfiguration(request -> request.domainConfigurationName(id)
                                .domainConfigurationStatus(DomainConfigurationStatus.DISABLED));
                        iot.deleteDomainConfiguration(request -> request.domainConfigurationName(id));
                    }
                }),
        REST_API("AWS::ApiGateway::RestApi", "\"Name\": \"store-access\"",
                "\"Name\": \"store-access\", \"Description\": \"b\"", "apigateway:POST", "apigateway:PATCH",
                "apigateway:DELETE", id -> {
                    try (ApiGatewayClient apis = AwsTestClients.create(ApiGatewayClient.builder(), "test",
                            Region.US_EAST_1)) {
                        apis.deleteRestApi(request -> request.restApiId(id));
                    }
                }),
        HTTP_API("AWS::ApiGatewayV2::Api", "\"Name\": \"store-access\", \"ProtocolType\": \"HTTP\"",
                "\"Name\": \"store-access\", \"ProtocolType\": \"HTTP\", \"Description\": \"b\"",
                "apigateway:POST", "apigateway:PATCH", "apigateway:DELETE", null),
        GRAPHQL_API("AWS::AppSync::GraphQLApi", "\"Name\": \"storeaccess\", \"AuthenticationType\": \"API_KEY\"",
                "\"Name\": \"storeaccess\", \"AuthenticationType\": \"AWS_IAM\"", "appsync:CreateGraphqlApi",
                "appsync:UpdateGraphqlApi", "appsync:DeleteGraphqlApi", null),
        FUNCTION("AWS::Lambda::Function", function("a"), function("b"), "lambda:CreateFunction",
                "lambda:UpdateFunctionConfiguration", "lambda:DeleteFunction", id -> {
                    try (LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), "test",
                            Region.US_EAST_1)) {
                        lambda.deleteFunction(request -> request.functionName(id));
                    }
                }),
        CLUSTER("AWS::EKS::Cluster", cluster(""), cluster("""
                , "Logging": {"ClusterLogging": {"EnabledTypes": [{"Type": "api"}]}}"""), "eks:CreateCluster",
                "eks:UpdateClusterConfig", "eks:DeleteCluster", id -> {
                    try (EksClient eks = AwsTestClients.create(EksClient.builder(), "test", Region.US_EAST_1)) {
                        eks.deleteCluster(request -> request.name(id));
                    }
                }),
        AUTHORITY("AWS::ACMPCA::CertificateAuthority", authority(""), authority("""
                , "RevocationConfiguration": {"CrlConfiguration": {"Enabled": false}}"""),
                "acm-pca:CreateCertificateAuthority", "acm-pca:UpdateCertificateAuthority",
                "acm-pca:DeleteCertificateAuthority", id -> {
                    try (AcmPcaClient authorities = AwsTestClients.create(AcmPcaClient.builder(), "test",
                            Region.US_EAST_1)) {
                        authorities.deleteCertificateAuthority(request -> request.certificateAuthorityArn(id));
                    }
                }),
        PACKAGES("AWS::CodeArtifact::Domain", "\"DomainName\": \"store-access\"", """
                "DomainName": "store-access", "PermissionsPolicyDocument": {"Version": "2012-10-17", "Statement": [
                    {"Effect": "Allow", "Principal": "*", "Action": "codeartifact:ReadFromRepository", "Resource": "*"}
                ]}""", "codeartifact:CreateDomain", "codeartifact:PutDomainPermissionsPolicy",
                "codeartifact:DeleteDomain", null),
        CATALOG("AWS::Glue::Database", database("a"), database("b"), "glue:CreateDatabase", "glue:UpdateDatabase",
                "glue:DeleteDatabase", null),
        ZONE("AWS::Route53::HostedZone", "\"Name\": \"store-access.example.com\"", """
                "Name": "store-access.example.com", "HostedZoneConfig": {"Comment": "b"}""",
                "route53:CreateHostedZone", "route53:UpdateHostedZoneComment", "route53:DeleteHostedZone", id -> {
                    try (Route53Client route53 = AwsTestClients.create(Route53Client.builder(), "test",
                            Region.US_EAST_1)) {
                        route53.deleteHostedZone(request -> request.id(id));
                    }
                }),
        SHARE("AWS::RAM::ResourceShare", "\"Name\": \"store-access\"", "\"Name\": \"store-access-renamed\"",
                "ram:CreateResourceShare", "ram:UpdateResourceShare", "ram:DeleteResourceShare", null),
        STACK_SET("AWS::CloudFormation::StackSet", stackSet("a"), stackSet("b"), "cloudformation:CreateStackSet",
                "cloudformation:UpdateStackSet", "cloudformation:DeleteStackSet", null),
        USER_POOL("AWS::Cognito::UserPool", "\"DeletionProtection\": \"INACTIVE\"", """
                "DeletionProtection": "INACTIVE", "UserPoolAddOns": {"AdvancedSecurityMode": "OFF"}""",
                "cognito-idp:CreateUserPool", "cognito-idp:UpdateUserPool", "cognito-idp:DeleteUserPool", null);

        private final String before;
        private final String after;
        private final String create;
        private final String update;
        private final String delete;
        private final Consumer<String> remove;

        Store(String type, String before, String after, String create, String update, String delete,
              Consumer<String> remove) {
            this.before = template(type, before);
            this.after = template(type, after);
            this.create = create;
            this.update = update;
            this.delete = delete;
            this.remove = remove;
        }

        private static String function(String description) {
            return """
                    "Runtime": "python3.13", "Handler": "index.handler", "Description": "%s", "Role": "%s",
                    "Code": {"ZipFile": "def handler(event, context): pass"}""".formatted(description, ROLE);
        }

        private static String cluster(String more) {
            return """
                    "Name": "store-access", "RoleArn": "%s\"%s""".formatted(ROLE, more);
        }

        private static String authority(String more) {
            return """
                    "Type": "ROOT", "KeyAlgorithm": "RSA_2048", "SigningAlgorithm": "SHA256WITHRSA",
                    "Subject": {"CommonName": "store-access"}%s""".formatted(more);
        }

        private static String database(String description) {
            return """
                    "CatalogId": {"Ref": "AWS::AccountId"},
                    "DatabaseInput": {"Name": "store_access", "Description": "%s"}""".formatted(description);
        }

        private static String stackSet(String description) {
            return """
                    "StackSetName": "store-access", "PermissionModel": "SELF_MANAGED", "Description": "%s",
                    "AdministrationRoleARN": "%s", "TemplateBody": "{\\"Resources\\": {\\"Queue\\":
                     {\\"Type\\": \\"AWS::SQS::Queue\\"}}}\"""".formatted(description, ROLE).replace("\n", "");
        }

        /** A rule of the default security group of the default VPC. */
        private static String rule(String description) {
            return """
                    "GroupName": "default", "IpProtocol": "tcp", "FromPort": 4443, "ToPort": 4443,
                    "CidrIp": "10.72.0.0/16", "Description": "%s\"""".formatted(description);
        }
    }

    @BeforeEach
    void clients() {
        EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", "store-access",
                IamTestPolicies.LAMBDA_TRUST_POLICY.replace("\"lambda.amazonaws.com\"",
                        "[\"lambda.amazonaws.com\", \"cloudformation.amazonaws.com\"]"),
                IamTestPolicies.EMPTY_POLICY_DOCUMENT);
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

    @ParameterizedTest
    @EnumSource(Store.class)
    void isMadeChangedAndDeletedOnlyAsTheCallerMay(Store store) {
        grant(store.update, store.delete);
        CfnStackWaits.createStack(deployer, stack, store.before, "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", store.create);
        CfnStackWaits.deleteStack(root, stack);

        grant(store.create);
        CfnStackWaits.createStack(deployer, stack, store.before, "CREATE_COMPLETE");
        CfnStackWaits.updateStack(deployer, stack, store.after, "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", store.update);

        grant(store.update);
        CfnStackWaits.updateStack(deployer, stack, store.after, "UPDATE_COMPLETE");
        deployer.deleteStack(request -> request.stackName(stack));
        CfnStackWaits.awaitStatus(deployer, stack, "DELETE_FAILED");
        assertReason("DELETE_FAILED", store.delete);

        grant(store.delete);
        CfnStackWaits.deleteStack(deployer, stack);
    }

    /** An update of one of the types left out fails when the resource is gone and makes none. */
    @ParameterizedTest
    @EnumSource(value = Store.class, mode = EnumSource.Mode.EXCLUDE,
            names = {"HTTP_API", "GRAPHQL_API", "PACKAGES", "CATALOG", "SHARE", "STACK_SET", "USER_POOL"})
    void isMadeAgainOnlyByWhoMayCreateIt(Store store) {
        CfnStackWaits.createStack(root, stack, store.before, "CREATE_COMPLETE");
        store.remove.accept(root.describeStackResource(request -> request.stackName(stack).logicalResourceId("Store"))
                .stackResourceDetail().physicalResourceId());

        grant(store.update);
        CfnStackWaits.updateStack(deployer, stack, store.after, "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", store.create);

        grant(store.update, store.create);
        CfnStackWaits.updateStack(deployer, stack, store.after, "UPDATE_COMPLETE");
    }

    /** Floci deletes the replaced filter before the update is through, where CloudFormation does it afterwards. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aReplacementThatDeletesAtOnceNeedsBothActions(boolean metric) {
        UnaryOperator<String> template = name -> metric ? metricFilter(name) : subscriptionFilter(name);
        String put = metric ? "logs:PutMetricFilter" : "logs:PutSubscriptionFilter";
        String delete = metric ? "logs:DeleteMetricFilter" : "logs:DeleteSubscriptionFilter";
        CfnStackWaits.createStack(root, stack, template.apply("first"), "CREATE_COMPLETE");

        grant(put);
        CfnStackWaits.updateStack(deployer, stack, template.apply("second"), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", delete);
        assertEquals(List.of("first"), filterNames(metric));

        grant(put, delete);
        CfnStackWaits.updateStack(deployer, stack, template.apply("second"), "UPDATE_COMPLETE");
        assertEquals(List.of("second"), filterNames(metric));
    }

    /** Any other of the many actions an update may take would let its caller open what it may not. */
    @Test
    void whatSaysWhoMayUseAStoreIsChangedOnlyByWhoMaySaySo() {
        String account = "\"" + ACCOUNT + "\"";
        String opened = account + ", \"arn:aws:iam::" + ACCOUNT + ":user/" + user + "\"";
        assertOwnAction("AWS::KMS::Key", keyPolicy(account), keyPolicy(opened), "kms:UpdateKeyDescription",
                "kms:PutKeyPolicy");
    }

    /** What a device may do is what the default version of its policy says. */
    @Test
    void whatDevicesMayDoIsChangedOnlyByWhoMayWriteAVersion() {
        assertOwnAction("AWS::IoT::Policy", devicePolicy("iot:Connect"), devicePolicy("iot:*"),
                "iot:SetDefaultPolicyVersion", "iot:CreatePolicyVersion");
    }

    private static String devicePolicy(String action) {
        return """
                "PolicyDocument": {"Version": "2012-10-17", "Statement": [
                    {"Effect": "Allow", "Action": "%s", "Resource": "*"}]}""".formatted(action);
    }

    @Test
    void aBusIsMadeOpenOnlyByWhoMayPutItsPolicy() {
        String open = template("AWS::Events::EventBus", """
                "Name": "store-access-open", "Policy": {"Version": "2012-10-17", "Statement": [
                    {"Sid": "a", "Effect": "Allow", "Principal": "*", "Action": "events:PutEvents", "Resource":
                     {"Fn::Sub": "arn:${AWS::Partition}:events:${AWS::Region}:${AWS::AccountId}:event-bus/*"}}]}""");
        grant("events:CreateEventBus", "events:DeleteEventBus");
        CfnStackWaits.createStack(deployer, stack, open, "ROLLBACK_COMPLETE");
        assertReason("CREATE_FAILED", "events:PutPermission");
        CfnStackWaits.deleteStack(root, stack);

        grant("events:CreateEventBus", "events:PutPermission");
        CfnStackWaits.createStack(deployer, stack, open, "CREATE_COMPLETE");
    }

    private static String keyPolicy(String principals) {
        return """
                "KeyPolicy": {"Statement": [{"Effect": "Allow", "Action": "kms:*", "Resource": "*",
                                             "Principal": {"AWS": [%s]}}]}""".formatted(principals);
    }

    /** A bucket without its block is as open as its policy and its ACLs make it. */
    @Test
    void theBlockOfPublicAccessIsTakenAwayOnlyByWhoMay() {
        assertOwnAction("AWS::S3::Bucket", """
                "PublicAccessBlockConfiguration": {"BlockPublicPolicy": true}""", "", "s3:PutBucketTagging",
                "s3:PutBucketPublicAccessBlock");
    }

    private void assertOwnAction(String type, String before, String after, String harmless, String own) {
        CfnStackWaits.createStack(root, stack, template(type, before), "CREATE_COMPLETE");

        grant(harmless);
        CfnStackWaits.updateStack(deployer, stack, template(type, after), "UPDATE_ROLLBACK_COMPLETE");
        assertReason("UPDATE_FAILED", own);

        grant(own);
        CfnStackWaits.updateStack(deployer, stack, template(type, after), "UPDATE_COMPLETE");
    }

    private List<String> filterNames(boolean metric) {
        String group = root.describeStackResource(request -> request.stackName(stack).logicalResourceId("Group"))
                .stackResourceDetail().physicalResourceId();
        try (CloudWatchLogsClient logs = AwsTestClients.create(CloudWatchLogsClient.builder(), "test",
                Region.US_EAST_1)) {
            return metric ? logs.describeMetricFilters(request -> request.logGroupName(group)).metricFilters().stream()
                    .map(MetricFilter::filterName).toList()
                    : logs.describeSubscriptionFilters(request -> request.logGroupName(group)).subscriptionFilters()
                    .stream().map(SubscriptionFilter::filterName).toList();
        }
    }

    private static String metricFilter(String name) {
        return """
                {"Resources": {
                  "Group": {"Type": "AWS::Logs::LogGroup"},
                  "Store": {"Type": "AWS::Logs::MetricFilter", "Properties": {
                    "FilterName": "%s", "FilterPattern": "ERROR", "LogGroupName": {"Ref": "Group"},
                    "MetricTransformations": [{"MetricName": "errors", "MetricNamespace": "app",
                                               "MetricValue": "1"}]}}}}""".formatted(name);
    }

    private static String subscriptionFilter(String name) {
        return """
                {"Resources": {
                  "Group": {"Type": "AWS::Logs::LogGroup"},
                  "Role": {"Type": "AWS::IAM::Role", "Properties": {
                    "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                      "Principal": {"Service": "lambda.amazonaws.com"}, "Action": "sts:AssumeRole"}]}}},
                  "Reader": {"Type": "AWS::Lambda::Function", "Properties": {
                    "Runtime": "python3.13", "Handler": "index.handler", "Role": {"Fn::GetAtt": ["Role", "Arn"]},
                    "Code": {"ZipFile": "def handler(event, context): pass"}}},
                  "Invoke": {"Type": "AWS::Lambda::Permission", "Properties": {"Action": "lambda:InvokeFunction",
                    "FunctionName": {"Ref": "Reader"}, "Principal": "logs.amazonaws.com"}},
                  "Store": {"Type": "AWS::Logs::SubscriptionFilter", "DependsOn": "Invoke", "Properties": {
                    "FilterName": "%s", "FilterPattern": "", "LogGroupName": {"Ref": "Group"},
                    "DestinationArn": {"Fn::GetAtt": ["Reader", "Arn"]}}}}}""".formatted(name);
    }

    private static String template(String type, String properties) {
        return "{\"Resources\": {\"Store\": {\"Type\": \"" + type + "\", \"Properties\": {" + properties + "}}}}";
    }

    private void grant(String... actions) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), user, "p", policyOf(
                Stream.concat(STACKS.stream(), Stream.of(actions))
                        .map(action -> statement("Allow", action, "*")).collect(Collectors.joining(","))));
    }

    private void assertReason(String status, String action) {
        List<String> reasons = root.describeStackEvents(request -> request.stackName(stack)).stackEvents().stream()
                .filter(event -> status.equals(event.resourceStatusAsString()))
                .map(event -> String.valueOf(event.resourceStatusReason())).toList();
        assertTrue(reasons.stream().anyMatch(reason -> reason.contains(CfnStackWaits.spelled(action))), reasons::toString);
    }
}
