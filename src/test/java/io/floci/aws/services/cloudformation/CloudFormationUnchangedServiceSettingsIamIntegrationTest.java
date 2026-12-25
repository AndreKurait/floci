package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudtrail.CloudTrailClient;
import software.amazon.awssdk.services.cloudtrail.model.Trail;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.FunctionConfiguration;
import software.amazon.awssdk.services.opensearch.OpenSearchClient;
import software.amazon.awssdk.services.opensearch.model.DomainStatus;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.verifiedpermissions.VerifiedPermissionsClient;
import software.amazon.awssdk.services.verifiedpermissions.model.GetPolicyStoreResponse;

import java.util.List;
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
