package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appsync.AppSyncClient;
import software.amazon.awssdk.services.appsync.model.DomainNameConfig;
import software.amazon.awssdk.services.appsync.model.NotFoundException;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.CfnStackWaits.output;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A stack's custom domain name and the API it serves, as AppSync's own operations show them. */
@QuarkusTest
class AppSyncDomainCfnIntegrationTest {

    private final String name = uniqueName("appsync-domain-");
    private AppSyncClient appSync;
    private CloudFormationClient cloudFormation;

    @BeforeEach
    void setUp() {
        appSync = AwsTestClients.create(AppSyncClient.builder(), ACCOUNT, Region.US_EAST_1);
        cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void tearDown() {
        appSync.close();
        cloudFormation.close();
    }

    @Test
    void aDomainNameAndItsApi() {
        // Catches: both reported complete with no domain name in AppSync, which a client then can't resolve.
        String first = "a." + name + ".example.com";
        Stack created = CfnStackWaits.createStack(cloudFormation, name, template(first, "One", "old", ""),
                "CREATE_COMPLETE");
        DomainNameConfig domain = domain(first);
        assertEquals("old", domain.description());
        assertEquals(Map.of("stage", "old"), StackTags.others(domain.tags()));
        assertEquals(first, output(created, "Ref"));
        assertEquals(domain.appsyncDomainName(), output(created, "Target"));
        assertEquals(domain.hostedZoneId(), output(created, "Zone"));
        assertEquals(domain.domainNameArn(), output(created, "Arn"));
        assertEquals(output(created, "One"), apiOf(first));

        String failing = failingResourceAfter("Association");
        CfnStackWaits.updateStack(cloudFormation, name, template(first, "Two", "new", failing),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(domain, domain(first));
        assertEquals(output(created, "One"), apiOf(first));

        CfnStackWaits.updateStack(cloudFormation, name, template(first, "Two", "new", ""), "UPDATE_COMPLETE");
        assertEquals("new", domain(first).description());
        assertEquals(Map.of("stage", "new"), StackTags.others(domain(first).tags()));
        assertEquals(domain.appsyncDomainName(), domain(first).appsyncDomainName());
        assertEquals(output(created, "Two"), apiOf(first));

        String second = "b." + name + ".example.com";
        CfnStackWaits.updateStack(cloudFormation, name, template(second, "Two", "new", failing),
                "UPDATE_ROLLBACK_COMPLETE");
        assertGone(second);
        assertEquals(output(created, "Two"), apiOf(first));

        CfnStackWaits.updateStack(cloudFormation, name, template(second, "Two", "new", ""), "UPDATE_COMPLETE");
        assertGone(first);
        assertEquals(output(created, "Two"), apiOf(second));

        CfnStackWaits.deleteStack(cloudFormation, name);
        assertGone(second);
    }

    private DomainNameConfig domain(String domainName) {
        return appSync.getDomainName(request -> request.domainName(domainName)).domainNameConfig();
    }

    private String apiOf(String domainName) {
        return appSync.getApiAssociation(request -> request.domainName(domainName)).apiAssociation().apiId();
    }

    private void assertGone(String domainName) {
        assertThrows(NotFoundException.class, () -> domain(domainName));
    }

    private static String template(String domainName, String api, String setting, String more) {
        return """
                {"Resources": {
                  "One": {"Type": "AWS::AppSync::GraphQLApi", "Properties": {
                    "Name": "one", "AuthenticationType": "API_KEY"}},
                  "Two": {"Type": "AWS::AppSync::GraphQLApi", "Properties": {
                    "Name": "two", "AuthenticationType": "API_KEY"}},
                  "Domain": {"Type": "AWS::AppSync::DomainName", "Properties": {
                    "DomainName": "%s", "Description": "%s", "Tags": [{"Key": "stage", "Value": "%s"}],
                    "CertificateArn": "arn:aws:acm:us-east-1:000000000000:certificate/one"}},
                  "Association": {"Type": "AWS::AppSync::DomainNameApiAssociation", "Properties": {
                    "DomainName": {"Fn::GetAtt": ["Domain", "DomainName"]},
                    "ApiId": {"Fn::GetAtt": ["%s", "ApiId"]}}}%s
                },
                "Outputs": {
                  "Ref": {"Value": {"Ref": "Domain"}},
                  "Target": {"Value": {"Fn::GetAtt": ["Domain", "AppSyncDomainName"]}},
                  "Zone": {"Value": {"Fn::GetAtt": ["Domain", "HostedZoneId"]}},
                  "Arn": {"Value": {"Fn::GetAtt": ["Domain", "DomainNameArn"]}},
                  "One": {"Value": {"Fn::GetAtt": ["One", "ApiId"]}},
                  "Two": {"Value": {"Fn::GetAtt": ["Two", "ApiId"]}}
                }}
                """.formatted(domainName, setting, setting, api, more);
    }
}
