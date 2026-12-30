package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.Route53ResolverRequests;
import io.floci.aws.testing.TestAccounts;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.OnFailure;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Settings that are always there, so that a create takes them over, and that no property of the template identifies,
 * declared under another logical ID by an update. The resource the template drops leaves them to the one that has them
 * now, a rolled back update puts back what it found, and the last one resets them.
 */
@QuarkusTest
class CloudFormationRenamedSettingsIntegrationTest {

    private static final String TIER = "/ssm/parameter-store/default-parameter-tier";

    private final String account = TestAccounts.randomId();

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-renamed", account);

    @ParameterizedTest(name = "{0}")
    @MethodSource("settings")
    void settingsUnderAnotherLogicalIdStay(Settings settings) {
        stack.create(settings.template("Former", settings.value(), ""));
        String set = settings.read().apply(this);

        stack.update(settings.template("Renamed", settings.other(), CfnStackWaits.failingResourceAfter("Renamed")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(set, settings.read().apply(this), "After the rollback of the update that renames the resource");

        stack.update(settings.template("Renamed", settings.value(), ""), "UPDATE_COMPLETE");
        assertEquals(set, settings.read().apply(this), "Under the other logical ID");

        stack.update(settings.template(null, null, ""), "UPDATE_COMPLETE");
        assertNotEquals(set, settings.read().apply(this), "Without the resource");
    }

    /** A failed create that is kept is rolled back by RollbackStack, one with {@code OnFailure} DELETE at once. */
    @ParameterizedTest
    @EnumSource(names = {"DO_NOTHING", "DELETE"})
    void aFailedCreateThatIsDeletedPutsTheFormerSettingBack(OnFailure onFailure) {
        Settings tier = setFormerTier();
        CloudFormationClient client = stack.client(CloudFormationClient.builder());
        String id = client.createStack(request -> request.stackName(stack.name() + "-failing").onFailure(onFailure)
                .templateBody(tier.template("Tier", tier.value(), CfnStackWaits.failingResourceAfter("Tier"))))
                .stackId();
        if (onFailure == OnFailure.DO_NOTHING) {
            CfnStackWaits.awaitStatus(client, id, "CREATE_FAILED");
            assertEquals("Advanced", tier.read().apply(this));
            client.rollbackStack(request -> request.stackName(id));
        }
        CfnStackWaits.awaitStatus(client, id, "DELETE_COMPLETE");
        assertEquals("Intelligent-Tiering", tier.read().apply(this));
    }

    /** The rollback of a create deletes a stack that is nested in it. */
    @Test
    void aNestedStackThatIsRolledBackPutsTheFormerSettingBack() {
        Settings tier = setFormerTier();
        String bucket = stack.name();
        S3Client s3 = stack.client(S3Client.builder().forcePathStyle(true));
        s3.createBucket(request -> request.bucket(bucket));
        s3.putObject(request -> request.bucket(bucket).key("child.json"),
                RequestBody.fromString(tier.template("Tier", tier.value(), "")));
        stack.create("""
                {"Resources": {"Nested": {"Type": "AWS::CloudFormation::Stack", "Properties": {
                  "TemplateURL": "http://localhost/%s/child.json"}}%s}}"""
                .formatted(bucket, CfnStackWaits.failingResourceAfter("Nested")), "ROLLBACK_COMPLETE");
        assertEquals("Intelligent-Tiering", tier.read().apply(this));
        s3.deleteObject(request -> request.bucket(bucket).key("child.json"));
        s3.deleteBucket(request -> request.bucket(bucket));
    }

    private Settings setFormerTier() {
        stack.client(SsmClient.builder())
                .updateServiceSetting(request -> request.settingId(TIER).settingValue("Intelligent-Tiering"));
        return settings().getFirst();
    }

    private static List<Settings> settings() {
        return List.of(
                new Settings("SSM::ServiceSetting", "", "\"SettingId\": \"" + TIER + "\", \"SettingValue\": %s",
                        "\"Advanced\"", "\"Intelligent-Tiering\"", test -> test.stack.client(SsmClient.builder())
                        .getServiceSetting(request -> request.settingId(TIER)).serviceSetting().settingValue()),
                new Settings("SecurityHub::OrganizationConfiguration", """
                        , "Organization": {"Type": "AWS::Organizations::Organization",
                          "Properties": {"FeatureSet": "ALL"}},
                        "Hub": {"Type": "AWS::SecurityHub::Hub", "Properties": {"EnableDefaultStandards": false}},
                        "Before": {"Type": "AWS::SecurityHub::DelegatedAdmin", "DependsOn": ["Organization", "Hub"],
                          "Properties": {"AdminAccountId": {"Ref": "AWS::AccountId"}}}""", """
                        "AutoEnable": %s, "AutoEnableStandards": "NONE", "ConfigurationType": "LOCAL"
                        """, "true", "false", test -> SecurityHubStacks.get(test.account, "/organization/configuration")
                        .prettify()),
                new Settings("Route53Resolver::FirewallConfig", """
                        , "Target": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.63.0.0/16"}}""", """
                        "ResourceId": {"Ref": "Target"}, "FirewallFailOpen": %s
                        """, "\"ENABLED\"", "\"DISABLED\"", CloudFormationRenamedSettingsIntegrationTest::failOpen));
    }

    private static String failOpen(CloudFormationRenamedSettingsIntegrationTest test) {
        return Route53ResolverRequests.call("GetFirewallConfig",
                        "{\"ResourceId\": \"" + test.stack.output("Target") + "\"}",
                        EnforcementFixtures.auth(test.account, "route53resolver"))
                .statusCode(200).extract().path("FirewallConfig.FirewallFailOpen");
    }

    /**
     * Settings of {@code type}, declared with {@code properties}, whose {@code %s} is {@code value} or {@code other},
     * beside the resources {@code others}, of which {@code Target} is the one the settings are of and {@code Before}
     * one that they need.
     */
    private record Settings(String type, String others, String properties, String value, String other,
                            Function<CloudFormationRenamedSettingsIntegrationTest, String> read) {

        /** The template that declares them as {@code logicalId} with {@code set}, or not at all for null. */
        private String template(String logicalId, String set, String more) {
            String declared = logicalId == null ? "" : """
                    , "%s": {"Type": "AWS::%s", %s "Properties": {%s}}""".formatted(logicalId, type,
                    others.contains("\"Before\"") ? "\"DependsOn\": \"Before\"," : "", properties.formatted(set));
            return """
                    {"Resources": {"Kept": {"Type": "AWS::CloudFormation::WaitConditionHandle"}%s%s%s}%s}"""
                    .formatted(others, declared, more, others.contains("\"Target\"")
                            ? ", \"Outputs\": {\"Target\": {\"Value\": {\"Ref\": \"Target\"}}}" : "");
        }

        @Override
        public String toString() {
            return type;
        }
    }
}
