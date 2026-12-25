package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.FunctionRuntime;
import software.amazon.awssdk.services.cloudfront.model.FunctionStage;
import software.amazon.awssdk.services.cloudtrail.CloudTrailClient;
import software.amazon.awssdk.services.cloudtrail.model.Trail;
import software.amazon.awssdk.services.elasticache.ElastiCacheClient;
import software.amazon.awssdk.services.elasticache.model.User;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.eventbridge.model.DescribeRuleResponse;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.FunctionConfiguration;
import software.amazon.awssdk.services.opensearch.OpenSearchClient;
import software.amazon.awssdk.services.opensearch.model.DomainStatus;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.verifiedpermissions.VerifiedPermissionsClient;
import software.amazon.awssdk.services.verifiedpermissions.model.GetPolicyStoreResponse;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * As {@link CloudFormationUnchangedSettingsIamIntegrationTest}, for the types that log, search, decide and run code:
 * an update asks for what it changes, and leaves the rest as it finds it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationUnchangedServiceSettingsIamIntegrationTest extends CloudFormationEnforcementFixture {

    @Test
    void aTrailKeepsTheSettingsThatAnUpdateLeaves() {
        String name = "kept-" + suffix;
        S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, Region.US_EAST_1,
                baseUri);
        s3.createBucket(request -> request.bucket(name));
        s3.putBucketPolicy(request -> request.bucket(name).policy("{\"Version\":\"2012-10-17\",\"Statement\":[{"
                + "\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"cloudtrail.amazonaws.com\"},\"Action\":\"s3:*\","
                + "\"Resource\":[\"arn:aws:s3:::" + name + "\",\"arn:aws:s3:::" + name + "/*\"]}]}"));
        s3.close();
        String template = resource("AWS::CloudTrail::Trail", """
                "TrailName":"%s","S3BucketName":"%s","IsLogging":true,"EnableLogFileValidation":true,
                "IncludeGlobalServiceEvents":true,"Tags":[{"Key":"team","Value":"red"}],
                "EventSelectors":[{"ReadWriteType":"All","IncludeManagementEvents":true}]""".formatted(name, name));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        CloudTrailClient trails = AwsTestClients.create(CloudTrailClient.builder(), account, Region.US_EAST_1,
                baseUri);
        trails.stopLogging(request -> request.name(name));
        trails.updateTrail(request -> request.name(name).enableLogFileValidation(false));
        trails.putEventSelectors(request -> request.trailName(name).eventSelectors(selector ->
                selector.readWriteType("WriteOnly").includeManagementEvents(true)));
        List<String> outside = settings(trails, name);

        String retagged = template.replace("\"red\"", "\"blue\"");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("cloudtrail:AddTags")), retagged, "UPDATE_COMPLETE");
        assertEquals(outside, settings(trails, name));

        deploy("UpdateStack", caller(STACKS_ONLY, allow("cloudtrail:UpdateTrail")),
                retagged.replace("\"IncludeGlobalServiceEvents\":true", "\"IncludeGlobalServiceEvents\":false"),
                "UPDATE_COMPLETE");
        assertEquals(outside, settings(trails, name));
        assertEquals(false, trail(trails, name).includeGlobalServiceEvents());
        trails.close();
    }

    @Test
    void aPolicyStoreKeepsTheSettingsThatAnUpdateLeaves() {
        String template = resource("AWS::VerifiedPermissions::PolicyStore", """
                "ValidationSettings":{"Mode":"STRICT"},"Description":"first","DeletionProtection":{"Mode":"ENABLED"},
                "Tags":[{"Key":"team","Value":"red"}]""");
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        VerifiedPermissionsClient stores = AwsTestClients.create(VerifiedPermissionsClient.builder(), account,
                Region.US_EAST_1, baseUri);
        String id = stores.listPolicyStores(request -> { }).policyStores().getFirst().policyStoreId();
        stores.updatePolicyStore(request -> request.policyStoreId(id).validationSettings(validation ->
                validation.mode("OFF")).deletionProtection("DISABLED"));
        List<String> outside = settings(stores, id);

        String retagged = template.replace("\"red\"", "\"blue\"");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("verifiedpermissions:TagResource")), retagged,
                "UPDATE_COMPLETE");
        assertEquals(outside, settings(stores, id));

        deploy("UpdateStack", caller(STACKS_ONLY, allow("verifiedpermissions:UpdatePolicyStore")),
                retagged.replace("\"first\"", "\"second\""), "UPDATE_COMPLETE");
        assertEquals(outside, settings(stores, id));
        assertEquals("second", stores.getPolicyStore(request -> request.policyStoreId(id)).description());
        stores.updatePolicyStore(request -> request.policyStoreId(id).validationSettings(validation ->
                validation.mode("OFF")).deletionProtection("DISABLED"));
        stores.close();
    }

    @Test
    void aDomainKeepsTheSettingsThatAnUpdateLeaves() {
        String name = "kept-" + suffix.toLowerCase();
        String template = resource("AWS::OpenSearchService::Domain", """
                "DomainName":"%s","EngineVersion":"OpenSearch_2.17",
                "ClusterConfig":{"InstanceType":"r7g.large.search","InstanceCount":1},
                "EBSOptions":{"EBSEnabled":true,"VolumeSize":20,"VolumeType":"gp3"},"AccessPolicies":%s,
                "DomainEndpointOptions":{"EnforceHTTPS":true,"TLSSecurityPolicy":"Policy-Min-TLS-1-2-2019-07"},
                "Tags":[{"Key":"team","Value":"red"}]""".formatted(name, accountPolicy("es:ESHttpGet")));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        OpenSearchClient search = AwsTestClients.create(OpenSearchClient.builder(), account, Region.US_EAST_1,
                baseUri);
        search.updateDomainConfig(request -> request.domainName(name).accessPolicies(accountPolicy("es:ESHttpPut"))
                .domainEndpointOptions(endpoint -> endpoint.enforceHTTPS(false)));
        List<String> outside = settings(search, name);

        String retagged = template.replace("\"red\"", "\"blue\"");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("es:AddTags")), retagged, "UPDATE_COMPLETE");
        assertEquals(outside, settings(search, name));

        deploy("UpdateStack", caller(STACKS_ONLY, allow("es:UpdateDomainConfig")),
                retagged.replace("\"VolumeSize\":20", "\"VolumeSize\":30"), "UPDATE_COMPLETE");
        assertEquals(outside, settings(search, name));
        assertEquals(30, domain(search, name).ebsOptions().volumeSize());
        search.close();
    }

    @Test
    void aFunctionKeepsTheSettingsThatAnUpdateLeaves() {
        String name = "kept-" + suffix;
        String given = functionRole("given");
        String other = functionRole("other");
        String template = resource("AWS::Lambda::Function", """
                "FunctionName":"%s","Role":"%s","Runtime":"nodejs22.x","Handler":"index.handler","Timeout":5,
                "Code":{"ZipFile":"exports.handler = async () => 1;"},"MemorySize":128,
                "Environment":{"Variables":{"MODE":"template"}},"ReservedConcurrentExecutions":5,
                "RecursiveLoop":"Terminate","Tags":[{"Key":"team","Value":"red"}]""".formatted(name, given));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        LambdaClient lambda = AwsTestClients.create(LambdaClient.builder(), account, Region.US_EAST_1, baseUri);
        lambda.updateFunctionConfiguration(request -> request.functionName(name).timeout(9).role(other)
                .environment(environment -> environment.variables(Map.of("MODE", "outside"))));
        lambda.putFunctionConcurrency(request -> request.functionName(name).reservedConcurrentExecutions(1));
        lambda.putFunctionRecursionConfig(request -> request.functionName(name).recursiveLoop("Allow"));
        List<String> outside = settings(lambda, name);

        String mayPass = STACKS_ONLY + "," + allow("iam:PassRole");
        String retagged = template.replace("\"red\"", "\"blue\"");
        deploy("UpdateStack", caller(mayPass, allow("lambda:TagResource")), retagged, "UPDATE_COMPLETE");
        assertEquals(outside, settings(lambda, name));

        deploy("UpdateStack", caller(mayPass, allow("lambda:UpdateFunctionConfiguration")),
                retagged.replace("\"MemorySize\":128", "\"MemorySize\":256"), "UPDATE_COMPLETE");
        assertEquals(outside, settings(lambda, name));
        assertEquals(256, lambda.getFunctionConfiguration(request -> request.functionName(name)).memorySize());
        lambda.close();
    }

    @Test
    void aRuleKeepsTheStateAndTargetsThatAnUpdateLeaves() {
        String name = "kept-" + suffix;
        String queue = "arn:aws:sqs:us-east-1:" + account + ":";
        String template = resource("AWS::Events::Rule", """
                "Name":"%s","ScheduleExpression":"rate(1 day)","State":"ENABLED","Description":"first",
                "Targets":[{"Id":"one","Arn":"%sinside"}]""".formatted(name, queue));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        EventBridgeClient events = AwsTestClients.create(EventBridgeClient.builder(), account, Region.US_EAST_1,
                baseUri);
        events.putTargets(request -> request.rule(name).targets(target -> target.id("one").arn(queue + "outside")));

        deploy("UpdateStack", caller(STACKS_ONLY, allow("events:PutRule")), template.replace("\"first\"", "\"second\""),
                "UPDATE_COMPLETE");
        assertEquals("second", rule(events, name).description());
        assertEquals(queue + "outside", target(events, name));

        events.disableRule(request -> request.name(name));
        deploy("UpdateStack", caller(STACKS_ONLY, allow("events:PutTargets", "events:RemoveTargets")),
                template.replace("\"first\"", "\"second\"").replace("inside", "moved"), "UPDATE_COMPLETE");
        assertEquals("DISABLED", rule(events, name).stateAsString());
        assertEquals(queue + "moved", target(events, name));
        events.close();
    }

    @Test
    void aCacheUserKeepsTheAccessThatAnUpdateLeaves() {
        String name = "kept-" + suffix;
        String template = resource("AWS::ElastiCache::User", """
                "UserId":"%1$s","UserName":"%1$s","Engine":"redis","AccessString":"on ~* +@all",
                "NoPasswordRequired":true""".formatted(name));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        ElastiCacheClient caches = AwsTestClients.create(ElastiCacheClient.builder(), account, Region.US_EAST_1,
                baseUri);
        caches.modifyUser(request -> request.userId(name).passwords("example-password-0123456789"));

        String narrowed = template.replace("+@all", "+@read");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("elasticache:ModifyUser")), narrowed, "UPDATE_COMPLETE");
        assertEquals("password", cacheUser(caches, name).authentication().typeAsString());
        assertEquals("on ~* +@read", cacheUser(caches, name).accessString());

        caches.modifyUser(request -> request.userId(name).accessString("off ~* +@read"));
        deploy("UpdateStack", caller(STACKS_ONLY, allow("elasticache:ModifyUser")), narrowed.replace(
                "\"NoPasswordRequired\":true", "\"Passwords\":[\"example-password-9876543210\"]"), "UPDATE_COMPLETE");
        assertEquals("off ~* +@read", cacheUser(caches, name).accessString());
        caches.close();
    }

    @Test
    void anEdgeFunctionKeepsTheCodeThatAnUpdateLeaves() {
        String name = "kept-" + suffix;
        String template = resource("AWS::CloudFront::Function", """
                "Name":"%s","AutoPublish":true,"FunctionCode":"function handler(event) { return event.request; }",
                "FunctionConfig":{"Comment":"first","Runtime":"cloudfront-js-2.0"},
                "Tags":[{"Key":"team","Value":"red"}]""".formatted(name));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        CloudFrontClient edge = AwsTestClients.create(CloudFrontClient.builder(), account, Region.US_EAST_1, baseUri);
        String changed = "function handler(event) { return event.response; }";
        String etag = edge.describeFunction(request -> request.name(name)).eTag();
        edge.updateFunction(request -> request.name(name).ifMatch(etag).functionCode(SdkBytes.fromUtf8String(changed))
                .functionConfig(config -> config.comment("outside").runtime(FunctionRuntime.CLOUDFRONT_JS_2_0)));

        deploy("UpdateStack", caller(STACKS_ONLY, allow("cloudfront:TagResource")),
                template.replace("\"red\"", "\"blue\""), "UPDATE_COMPLETE");

        assertEquals(changed, edge.getFunction(request -> request.name(name)).functionCode().asUtf8String());
        assertEquals("first", edge.describeFunction(request -> request.name(name).stage(FunctionStage.LIVE))
                .functionSummary().functionConfig().comment());
        edge.close();
    }

    private static DescribeRuleResponse rule(EventBridgeClient events, String name) {
        return events.describeRule(request -> request.name(name));
    }

    private static String target(EventBridgeClient events, String name) {
        return events.listTargetsByRule(request -> request.rule(name)).targets().getFirst().arn();
    }

    private static User cacheUser(ElastiCacheClient caches, String name) {
        return caches.describeUsers(request -> request.userId(name)).users().getFirst();
    }

    private String accountPolicy(String action) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::"
                + account + ":root\"},\"Action\":\"" + action + "\",\"Resource\":\"*\"}]}";
    }

    private static Trail trail(CloudTrailClient trails, String name) {
        return trails.getTrail(request -> request.name(name)).trail();
    }

    private static DomainStatus domain(OpenSearchClient search, String name) {
        return search.describeDomain(request -> request.domainName(name)).domainStatus();
    }

    private static List<String> settings(CloudTrailClient trails, String name) {
        return Stream.of(trail(trails, name).logFileValidationEnabled(),
                trails.getTrailStatus(request -> request.name(name)).isLogging(),
                trails.getEventSelectors(request -> request.trailName(name)).eventSelectors())
                .map(Object::toString).toList();
    }

    private String functionRole(String name) {
        return EnforcementFixtures.createRole(cleanup, port(), account, "/", name + "-" + suffix, """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"Service":"lambda.amazonaws.com"},"Action":"sts:AssumeRole"}]}""",
                EnforcementFixtures.policyOf(allow("logs:PutLogEvents")));
    }

    private static List<String> settings(VerifiedPermissionsClient stores, String id) {
        GetPolicyStoreResponse store = stores.getPolicyStore(request -> request.policyStoreId(id));
        return List.of(store.validationSettings().modeAsString(), store.deletionProtectionAsString());
    }

    private static List<String> settings(OpenSearchClient search, String name) {
        DomainStatus status = domain(search, name);
        return Stream.of(status.accessPolicies(), status.domainEndpointOptions().enforceHTTPS())
                .map(Object::toString).toList();
    }

    private static List<String> settings(LambdaClient lambda, String name) {
        FunctionConfiguration function = lambda.getFunction(request -> request.functionName(name)).configuration();
        return Stream.of(function.timeout(), function.role(), function.environment().variables(),
                lambda.getFunctionConcurrency(request -> request.functionName(name)).reservedConcurrentExecutions(),
                lambda.getFunctionRecursionConfig(request -> request.functionName(name)).recursiveLoopAsString())
                .map(Object::toString).toList();
    }
}
