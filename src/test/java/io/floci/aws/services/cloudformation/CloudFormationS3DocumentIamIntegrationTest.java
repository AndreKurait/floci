package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.UserCredentials;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appsync.AppSyncClient;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.s3.S3Client;

import java.net.URI;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/** With IAM enforcement on, a stack takes a resource's document from S3 only for a caller who may read the object. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationS3DocumentIamIntegrationTest {

    private static final String ACCOUNT = "741681410052";
    private static final Region REGION = Region.US_EAST_1;
    private static final String STACKS = statement("Allow", "cloudformation:*", "*") + ","
            + statement("Allow", "iam:PassRole", "*");
    private static final String API = """
            {"openapi": "3.0.1", "info": {"title": "api", "version": "1"}, "paths": {}}""";
    private static final String STATES = """
            {"StartAt": "Done", "States": {"Done": {"Type": "Succeed"}}}""";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = "cfn-document-" + suffix();
    private CloudFormationClient root;
    private CloudFormationClient caller;
    private S3Client s3;
    private String user;

    @BeforeEach
    void setUp() throws Exception {
        root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION, endpoint);
        s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, REGION, endpoint);
        s3.createBucket(request -> request.bucket(name));
        user = "cfn-" + suffix();
        UserCredentials credentials = EnforcementFixtures.createUser(cleanup, endpoint.getPort(),
                auth(ACCOUNT, REGION.id(), "iam"), user);
        caller = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), REGION, endpoint);
    }

    @AfterEach
    void tearDown() {
        CfnStackWaits.deleteStack(root, name);
        s3.deleteObject(request -> request.bucket(name).key("document"));
        s3.deleteBucket(request -> request.bucket(name));
        root.close();
        caller.close();
        s3.close();
    }

    @Test
    void theCodeOfAnAppSyncFunctionNeedsThePermissionToo() {
        s3.putObject(request -> request.bucket(name).key("document"), RequestBody.fromString("the code"));
        String template = """
                {"Resources": {
                  "Api": {"Type": "AWS::AppSync::GraphQLApi", "Properties": {"Name": "%1$s",
                    "AuthenticationType": "API_KEY"}},
                  "Source": {"Type": "AWS::AppSync::DataSource", "Properties": {"Name": "none", "Type": "NONE",
                    "ApiId": {"Fn::GetAtt": ["Api", "ApiId"]}}},
                  "R": {"Type": "AWS::AppSync::FunctionConfiguration", "Properties": {"Name": "fn",
                    "ApiId": {"Fn::GetAtt": ["Api", "ApiId"]}, "DataSourceName": {"Fn::GetAtt": ["Source", "Name"]},
                    "Runtime": {"Name": "APPSYNC_JS", "RuntimeVersion": "1.0.0"},
                    "CodeS3Location": "s3://%1$s/document"}}},
                 "Outputs": {"Function": {"Value": {"Fn::GetAtt": ["R", "FunctionId"]}},
                             "Api": {"Value": {"Fn::GetAtt": ["Api", "ApiId"]}}}}
                """.formatted(name);

        allow(STACKS);
        create(template, "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(name, auth(ACCOUNT, REGION.id(), "cloudformation")),
                containsString("s3:GetObject on resource: arn:aws:s3:::" + name + "/document"));
        CfnStackWaits.deleteStack(root, name);

        allow(STACKS + "," + statement("Allow", "s3:GetObject", "arn:aws:s3:::" + name + "/document"));
        create(template, "CREATE_COMPLETE");
        Map<String, String> outputs = root.describeStacks(request -> request.stackName(name)).stacks().getFirst()
                .outputs().stream().collect(Collectors.toMap(Output::outputKey, Output::outputValue));
        try (AppSyncClient appSync = AwsTestClients.create(AppSyncClient.builder(), ACCOUNT, REGION, endpoint)) {
            assertThat(appSync.getFunction(request -> request.apiId(outputs.get("Api"))
                    .functionId(outputs.get("Function"))).functionConfiguration().code(), equalTo("the code"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"AWS::ApiGateway::RestApi", "AWS::ApiGatewayV2::Api", "AWS::StepFunctions::StateMachine"})
    void theDocumentNeedsThePermissionOfTheCallerOfTheStackOperation(String type) {
        boolean states = type.startsWith("AWS::StepFunctions");
        s3.putObject(request -> request.bucket(name).key("document"), RequestBody.fromString(states ? STATES : API));
        String template = """
                {"Resources": {"R": {"Type": "%s", "Properties": {%s"%s": {"Bucket": "%s", "Key": "document"}}}}}
                """.formatted(type, states ? "\"RoleArn\": \"" + statesRole() + "\", " : "",
                states ? "DefinitionS3Location" : "BodyS3Location", name);

        allow(STACKS + "," + statement("Allow", "s3:GetObject", "arn:aws:s3:::" + name + "/other"));
        create(template, "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(name, auth(ACCOUNT, REGION.id(), "cloudformation")),
                containsString("s3:GetObject on resource: arn:aws:s3:::" + name + "/document"));
        CfnStackWaits.deleteStack(root, name);

        allow(STACKS + "," + statement("Allow", "s3:GetObject", "arn:aws:s3:::" + name + "/document"));
        create(template, "CREATE_COMPLETE");
    }

    private String statesRole() {
        return EnforcementFixtures.createRole(cleanup, endpoint.getPort(), ACCOUNT, "/", name + "-states", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"sts:AssumeRole",
                  "Principal":{"Service":"states.amazonaws.com"}}]}""",
                policyOf(statement("Allow", "states:ListStateMachines", "*")));
    }

    private void allow(String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, REGION.id(), "iam"), user, "stacks",
                policyOf(statements));
    }

    private void create(String template, String status) {
        caller.createStack(request -> request.stackName(name).templateBody(template));
        CfnStackWaits.awaitStatus(root, name, status);
    }
}
