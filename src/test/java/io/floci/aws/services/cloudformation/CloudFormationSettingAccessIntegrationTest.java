package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.ParseJSON;
import software.amazon.awssdk.services.cloudwatchlogs.model.Processor;
import software.amazon.awssdk.services.ssm.SsmClient;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.failingResourceAfter;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A log group's transformer and a Systems Manager service setting in stacks, each asked for as its API call is. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationSettingAccessIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String TIER = "/ssm/parameter-store/default-parameter-tier";

    private CloudWatchLogsClient logs;
    private SsmClient ssm;

    @BeforeEach
    void clients() {
        logs = AwsTestClients.create(CloudWatchLogsClient.builder(), account, Region.US_EAST_1);
        ssm = AwsTestClients.create(SsmClient.builder(), account, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        logs.close();
        ssm.close();
    }

    @Test
    void aTransformerFollowsTheTemplate() {
        logs.createLogGroup(r -> r.logGroupName("app"));
        logs.createLogGroup(r -> r.logGroupName("other"));
        String group = "arn:aws:logs:us-east-1:" + account + ":log-group:";
        Map<String, String> writer = caller(STACKS_ONLY, statement("Allow", "logs:PutTransformer", group + "app*"));
        assertCreateRefused(writer, transformer("other", "first", ""), "logs:PutTransformer", "log-group:other");
        deleteStack(root);
        deploy("CreateStack", writer, transformer("app", "first", ""), "CREATE_COMPLETE");
        assertEquals(List.of("first"), destinations("app"));

        deploy("UpdateStack", root, transformer("app", "second", failingResourceAfter("Resource")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(List.of("first"), destinations("app"));
        deploy("UpdateStack", writer, transformer("app", "second", ""), "UPDATE_COMPLETE");
        assertEquals(List.of("second"), destinations("app"));
        deploy("UpdateStack", root, transformer(group + "other", "second", ""), "UPDATE_COMPLETE");
        assertEquals(List.of(), destinations("app"));
        assertEquals(List.of("second"), destinations("other"));

        deleteRefused(writer, "logs:DeleteTransformer");
        deleteStack(caller(STACKS_ONLY, statement("Allow", "logs:DeleteTransformer", group + "other*")));
        assertEquals(List.of(), destinations("other"));
    }

    @Test
    void aGroupsTransformerIsNotTakenOver() {
        logs.createLogGroup(r -> r.logGroupName("app"));
        logs.putTransformer(r -> r.logGroupIdentifier("app").transformerConfig(parse("mine")));
        deploy("CreateStack", root, transformer("app", "theirs", ""), "ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("already exists"));
        assertEquals(List.of("mine"), destinations("app"));
    }

    @Test
    void aServiceSettingIsTakenOverAndResetToItsDefault() {
        String arn = "arn:aws:ssm:us-east-1:" + account + ":servicesetting" + TIER;
        String update = "ssm:UpdateServiceSetting";
        assertCreateRefused(caller(STACKS_ONLY, statement("Allow", update, arn + "s")), setting("Advanced", ""),
                update, arn);
        deleteStack(root);
        ssm.updateServiceSetting(r -> r.settingId(TIER).settingValue("Intelligent-Tiering"));
        deploy("CreateStack", root, setting("Advanced", failingResourceAfter("Resource")), "ROLLBACK_COMPLETE");
        assertEquals("Intelligent-Tiering", tier());
        deleteStack(root);

        Map<String, String> writer = caller(STACKS_ONLY, statement("Allow", update, arn));
        deploy("CreateStack", writer, setting("Advanced", ""), "CREATE_COMPLETE");
        assertEquals("Advanced", tier());
        deploy("UpdateStack", root, setting("Standard", failingResourceAfter("Resource")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("Advanced", tier());
        deploy("UpdateStack", writer, setting("Intelligent-Tiering", ""), "UPDATE_COMPLETE");
        assertEquals("Intelligent-Tiering", tier());

        deleteRefused(writer, "ssm:ResetServiceSetting");
        deleteStack(caller(STACKS_ONLY, statement("Allow", "ssm:ResetServiceSetting", arn)));
        assertEquals("Standard", tier());
        assertEquals("Default", ssm.getServiceSetting(r -> r.settingId(TIER)).serviceSetting().status());
    }

    private static String transformer(String group, String destination, String more) {
        return with(resource("AWS::Logs::Transformer", "\"LogGroupIdentifier\": \"" + group
                + "\", \"TransformerConfig\": [{\"ParseJSON\": {\"Destination\": \"" + destination + "\"}}]"), more);
    }

    private static String setting(String tier, String more) {
        return with(resource("AWS::SSM::ServiceSetting", "\"SettingId\": \"" + TIER + "\", \"SettingValue\": \""
                + tier + "\""), more);
    }

    /** {@code template} with {@code more}, another of its resources. */
    private static String with(String template, String more) {
        return template.substring(0, template.length() - 2) + more + "}}";
    }

    private static Processor parse(String destination) {
        return Processor.builder().parseJSON(ParseJSON.builder().destination(destination).build()).build();
    }

    private List<String> destinations(String group) {
        return logs.getTransformer(r -> r.logGroupIdentifier(group)).transformerConfig().stream()
                .map(processor -> processor.parseJSON().destination()).toList();
    }

    private String tier() {
        return ssm.getServiceSetting(r -> r.settingId(TIER)).serviceSetting().settingValue();
    }

    private void deleteRefused(Map<String, String> caller, String action) {
        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        assertEquals("DELETE_FAILED", terminal());
        assertThat(stackEvents(), containsString("is not authorized to perform: " + action));
    }
}
