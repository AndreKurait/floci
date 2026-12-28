package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.paymentcryptography.PaymentCryptographyService;
import io.floci.aws.services.paymentcryptography.model.PaymentCryptographyKey;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** Each step a stack takes with a payment key, an index, a service or a zone's query logging needs its very right. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationKeysAndViewsIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String SERVICE = "payment-cryptography:";
    private static final String KEY = "AWS::PaymentCryptography::Key";
    private static final String FIXED = """
            "Exportable": true, "KeyAttributes": {"KeyUsage": "TR31_D0_SYMMETRIC_DATA_ENCRYPTION_KEY",
              "KeyClass": "SYMMETRIC_KEY", "KeyAlgorithm": "AES_128",
              "KeyModesOfUse": {"Encrypt": true, "Decrypt": true}}""";
    private static final String POLICY = ", \"Policy\": \"" + ("{'Version':'2012-10-17','Statement':[{'Effect':'Allow',"
            + "'Principal':{'AWS':'222222222222'},'Action':'payment-cryptography:GetKey','Resource':'*'}]}")
            .replace("'", "\\\"") + "\"";

    @Inject
    PaymentCryptographyService keys;

    @Test
    void theRightToMakeAPaymentKeyIsNoneToGiveItAPolicy() {
        assertCreateRefused(caller(STACKS_ONLY, allow(SERVICE + "CreateKey")), key(POLICY),
                SERVICE + "PutResourcePolicy", "Resource");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(SERVICE + "CreateKey", SERVICE + "PutResourcePolicy")),
                key(POLICY), "CREATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow(SERVICE + "PutResourcePolicy")), key(""),
                SERVICE + "DeleteResourcePolicy");
        deploy("UpdateStack", caller(STACKS_ONLY, allow(SERVICE + "DeleteResourcePolicy")), key(""),
                "UPDATE_COMPLETE");
        assertDeleteRefused(caller(STACKS_ONLY, allow(SERVICE + "DeleteResourcePolicy")));
        deleteStack(caller(STACKS_ONLY, allow(SERVICE + "DeleteKey")));
    }

    @Test
    void eachChangeOfAPaymentKeyNeedsItsOwnRight() {
        String off = ", \"Enabled\": false, \"ReplicationRegions\": [\"eu-west-1\"]";
        String on = off.replace("false", "true");
        String none = ", \"Enabled\": true, \"ReplicationRegions\": []";
        deploy("CreateStack", root, key(off), "CREATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow(SERVICE + "StopKeyUsage")), key(on), SERVICE + "StartKeyUsage");
        deploy("UpdateStack", caller(STACKS_ONLY, allow(SERVICE + "StartKeyUsage")), key(on), "UPDATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow(SERVICE + "AddKeyReplicationRegions")), key(none),
                SERVICE + "RemoveKeyReplicationRegions");
        deploy("UpdateStack", caller(STACKS_ONLY, allow(SERVICE + "RemoveKeyReplicationRegions")), key(none),
                "UPDATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, allow(SERVICE + "RemoveKeyReplicationRegions")), key(on),
                SERVICE + "AddKeyReplicationRegions");
        deleteStack(root);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            false, "ReplicationRegions": [] | true, "ReplicationRegions": [] | StartKeyUsage | StopKeyUsage
            true, "ReplicationRegions": [] | false, "ReplicationRegions": [] | StopKeyUsage | StartKeyUsage
            true, "ReplicationRegions": [] | true, "ReplicationRegions": ["eu-west-1"] | AddKeyReplicationRegions \
            | RemoveKeyReplicationRegions
            true, "ReplicationRegions": ["eu-west-1"] | true, "ReplicationRegions": [] | RemoveKeyReplicationRegions \
            | AddKeyReplicationRegions
            true POLICY | true | DeleteResourcePolicy | PutResourcePolicy
            true | true POLICY | PutResourcePolicy | DeleteResourcePolicy
            """)
    void aRollbackOfAPaymentKeyNeedsTheRightToWhatItDoes(String before, String after, String does, String undoes) {
        deploy("CreateStack", root, key(settings(before)), "CREATE_COMPLETE");
        JsonNode held = paymentKey();
        assertUndoRefused(caller(STACKS_ONLY, allow(SERVICE + does)), key(settings(after)), SERVICE + undoes);
        assertNotEquals(held, paymentKey());
        continueRollback(caller(STACKS_ONLY, allow(SERVICE + undoes)), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(held, paymentKey());
        deleteStack(root);
    }

    private static String settings(String enabled) {
        return ", \"Enabled\": " + enabled.replace(" POLICY", POLICY);
    }

    /** What an update can change of the stack's key. */
    private JsonNode paymentKey() {
        String arn = CfnRequests.physicalId(stack, "Resource", root.get("Authorization"));
        return RequestScopes.callAs(account, "us-east-1", () -> {
            PaymentCryptographyKey key = keys.findKey("us-east-1", arn);
            return JacksonConfig.jsonMapper().createObjectNode().put("enabled", key.isEnabled())
                    .put("policy", key.getResourcePolicy()).put("regions", key.getReplicationRegions().toString());
        });
    }

    @Test
    void anAliasIsGivenAKeyOnlyByWhoMayUseBoth() {
        String alias = "arn:aws:payment-cryptography:us-east-1:" + account + ":alias/" + suffix;
        String keys = "arn:aws:payment-cryptography:us-east-1:" + account + ":key/*";
        String template = "{\"Resources\": {\"K\": {\"Type\": \"" + KEY + "\", \"Properties\": {" + FIXED + "}}, "
                + "\"Resource\": {\"Type\": \"AWS::PaymentCryptography::Alias\", \"Properties\": {\"AliasName\": "
                + "\"alias/" + suffix + "\", \"KeyArn\": {\"Ref\": \"K\"}}}}}";
        assertCreateRefused(caller(STACKS_ONLY, allow(SERVICE + "CreateKey", SERVICE + "DeleteKey"),
                statement("Allow", SERVICE + "CreateAlias", alias)), template, SERVICE + "CreateAlias", "key/");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow(SERVICE + "CreateKey"),
                statement("Allow", SERVICE + "CreateAlias", alias), statement("Allow", SERVICE + "CreateAlias", keys)),
                template, "CREATE_COMPLETE");
        deleteStack(root);
    }

    @Test
    void anAggregatorNeedsTheRightToMakeOne() {
        String type = "AWS::ResourceExplorer2::Index";
        String local = resource(type, "\"Type\": \"LOCAL\"");
        String aggregator = resource(type, "\"Type\": \"AGGREGATOR\"");
        Map<String, String> creates = caller(STACKS_ONLY, allow("resource-explorer-2:CreateIndex"));
        assertCreateRefused(creates, aggregator, "resource-explorer-2:UpdateIndexType", "Index");
        deleteStack(root);
        deploy("CreateStack", creates, local, "CREATE_COMPLETE");
        assertUpdateRefused(creates, aggregator, "resource-explorer-2:UpdateIndexType");
        deleteStack(caller(STACKS_ONLY, allow("resource-explorer-2:DeleteIndex")));
    }

    @Test
    void anotherSchedulingPolicyIsNotTheStacksOne() {
        String arn = "arn:aws:batch:us-east-1:" + account + ":scheduling-policy/p-" + suffix;
        String policy = "\"Name\": \"p-" + suffix + "\", \"FairsharePolicy\": {\"ShareDecaySeconds\": %d}";
        String type = "AWS::Batch::SchedulingPolicy";
        String first = resource(type, policy.formatted(600));
        String second = resource(type, policy.formatted(900));
        assertCreateRefused(caller(STACKS_ONLY, statement("Allow", "batch:CreateSchedulingPolicy", arn + "-2")),
                first, "batch:CreateSchedulingPolicy", arn);
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, statement("Allow", "batch:CreateSchedulingPolicy", arn)), first,
                "CREATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, statement("Allow", "batch:UpdateSchedulingPolicy", arn + "-2")),
                second, "batch:UpdateSchedulingPolicy");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", "batch:UpdateSchedulingPolicy", arn)), second,
                "UPDATE_COMPLETE");
        assertDeleteRefused(caller(STACKS_ONLY, statement("Allow", "batch:DeleteSchedulingPolicy", arn + "-2")));
        deleteStack(caller(STACKS_ONLY, statement("Allow", "batch:DeleteSchedulingPolicy", arn)));
    }

    @Test
    void aZonesQueryLoggingIsReplacedOnlyByWhoMayDeleteIt() {
        String template = """
                {"Resources": {"Zone": {"Type": "AWS::Route53::HostedZone", "Properties": {"Name": "%1$s.example.com"}},
                  "Red": {"Type": "AWS::Logs::LogGroup"}, "Blue": {"Type": "AWS::Logs::LogGroup"},
                  "Writes": {"Type": "AWS::Logs::ResourcePolicy", "Properties": {"PolicyName": "p-%1$s",
                    "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                      "Principal": {"Service": "route53.amazonaws.com"}, "Action": "logs:PutLogEvents",
                      "Resource": "*"}]}}},
                  "Resource": {"Type": "AWS::Route53::QueryLoggingConfig", "DependsOn": "Writes", "Properties": {
                    "HostedZoneId": {"Ref": "Zone"},
                    "CloudWatchLogsLogGroupArn": {"Fn::GetAtt": ["%2$s", "Arn"]}}}}}""";
        deploy("CreateStack", root, template.formatted(suffix, "Red"), "CREATE_COMPLETE");
        String blue = template.formatted(suffix, "Blue");
        assertUpdateRefused(caller(STACKS_ONLY, allow("route53:CreateQueryLoggingConfig")), blue,
                "route53:DeleteQueryLoggingConfig");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("route53:CreateQueryLoggingConfig",
                "route53:DeleteQueryLoggingConfig")), blue, "UPDATE_COMPLETE");
        deleteStack(root);
    }

    /** A zone has one such configuration, so another log group takes the delete of the one before. */
    @Test
    void aHostedZonesQueriesGoToAnotherLogGroupOnlyForWhoMayDeleteWhereTheyWent() {
        String create = allow("route53:CreateQueryLoggingConfig");
        String delete = "route53:DeleteQueryLoggingConfig";
        deploy("CreateStack", root, loggedZone(""), "CREATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, create), loggedZone("Red"), delete);
        continueRollback(caller(STACKS_ONLY, allow(delete)), "UPDATE_ROLLBACK_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, create), loggedZone("Red"), "UPDATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, create), loggedZone("Blue"), delete);
        deploy("UpdateStack", caller(STACKS_ONLY, create, allow(delete)), loggedZone("Blue"), "UPDATE_COMPLETE");
        deleteStack(root);
    }

    private String loggedZone(String group) {
        return """
                {"Resources": {"Red": {"Type": "AWS::Logs::LogGroup"}, "Blue": {"Type": "AWS::Logs::LogGroup"},
                  "Writes": {"Type": "AWS::Logs::ResourcePolicy", "Properties": {"PolicyName": "p-%1$s",
                    "PolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                      "Principal": {"Service": "route53.amazonaws.com"}, "Action": "logs:PutLogEvents",
                      "Resource": "*"}]}}},
                  "Resource": {"Type": "AWS::Route53::HostedZone", "DependsOn": "Writes", "Properties": {
                    "Name": "%1$s.example.com"%2$s}}}}""".formatted(suffix, group.isEmpty() ? "" : """
                , "QueryLoggingConfig": {"CloudWatchLogsLogGroupArn": {"Fn::GetAtt": ["%s", "Arn"]}}"""
                .formatted(group));
    }

    @Test
    void anAttributeOfAServiceIsDeletedOnlyByWhoMayDeleteIt() {
        String update = allow("servicediscovery:UpdateServiceAttributes");
        String delete = "servicediscovery:DeleteServiceAttributes";
        String one = attributes("\"team\": \"red\"");
        String both = attributes("\"team\": \"red\", \"tier\": \"web\"");
        deploy("CreateStack", root, one, "CREATE_COMPLETE");
        assertUndoRefused(caller(STACKS_ONLY, update), both, delete);
        continueRollback(caller(STACKS_ONLY, update, allow(delete)), "UPDATE_ROLLBACK_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, update), both, "UPDATE_COMPLETE");
        assertUpdateRefused(caller(STACKS_ONLY, update), one, delete);
        deploy("UpdateStack", caller(STACKS_ONLY, update, allow(delete)), one, "UPDATE_COMPLETE");
        deleteStack(root);
    }

    private String attributes(String attributes) {
        return """
                {"Resources": {"Namespace": {"Type": "AWS::ServiceDiscovery::HttpNamespace",
                    "Properties": {"Name": "n-%1$s"}},
                  "Resource": {"Type": "AWS::ServiceDiscovery::Service", "Properties": {"Name": "s", "Type": "HTTP",
                    "NamespaceId": {"Ref": "Namespace"}, "ServiceAttributes": {%2$s}}}}}"""
                .formatted(suffix, attributes);
    }

    private static String key(String more) {
        return resource(KEY, FIXED + more);
    }

    private void assertUpdateRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private void assertDeleteRefused(Map<String, String> caller) {
        cfn("DeleteStack", caller).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
    }
}
