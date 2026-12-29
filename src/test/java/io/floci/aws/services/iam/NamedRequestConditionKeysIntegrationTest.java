package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.condition;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * Condition keys whose values a request carries in a member of another name, such as {@code servicequotas:service} in
 * {@code ServiceCode}: a policy decides by the value the request gives, and one that gives none has no value.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class NamedRequestConditionKeysIntegrationTest {

    private static final String ACCOUNT = "868799000001";
    private static final String LOGS = "arn:aws:logs:us-east-1:" + ACCOUNT + ":log-group:aws-waf-logs-";
    private static final String TRUST = EnforcementFixtures.serviceTrust("ec2.amazonaws.com");

    /** An action, the key it is decided by, two values of it, and a request that carries one. */
    private enum Given {
        CONTACT("account:PutAlternateContact", "account:AlternateContactTypes", "ForAnyValue:StringEquals",
                "BILLING", "SECURITY", "/putAlternateContact", """
                {"AlternateContactType": "%s", "Name": "Ana", "Title": "Lead", "EmailAddress": "ana@example.com",
                 "PhoneNumber": "555-0100"}"""),
        CONTACT_READ("account:GetAlternateContact", "account:AlternateContactTypes", "ForAnyValue:StringEquals",
                "BILLING", "SECURITY", "/getAlternateContact", """
                {"AlternateContactType": "%s"}"""),
        REGISTRY_SETTING("ecr:PutAccountSetting", "ecr:AccountSetting", "StringEquals", "BASIC_SCAN_TYPE_VERSION",
                "REGISTRY_POLICY_SCOPE", "AmazonEC2ContainerRegistry_V20150921", """
                {"name": "%s", "value": "AWS_NATIVE"}"""),
        IDENTITY_CENTER("iam:CreateOpenIDConnectProvider", "iam:RequestIdentityCenterInstanceArn", "ArnEquals",
                "arn:aws:sso:::instance/ssoins-1111111111111111", "arn:aws:sso:::instance/ssoins-2222222222222222",
                null, "IdentityCenterInstanceArn"),
        SIGN_IN("iam:CreateRole", "iam:RequestSigninSessionDuration", "NumericEquals", "3600", "7200", null,
                "MaxSigninSessionDuration"),
        DELIVERY_SOURCE("logs:PutDeliverySource", "logs:LogGeneratingResourceArns", "ForAnyValue:ArnEquals",
                "arn:aws:events:us-east-1:" + ACCOUNT + ":event-bus/own",
                "arn:aws:events:us-east-1:" + ACCOUNT + ":event-bus/other", "Logs_20140328", """
                {"name": "own", "logType": "ERROR_LOGS", "resourceArn": "%s"}"""),
        DELIVERY_DESTINATION("logs:PutDeliveryDestination", "logs:DeliveryDestinationResourceArn", "ArnEquals",
                LOGS + "own", LOGS + "other", "Logs_20140328", """
                {"name": "own", "deliveryDestinationConfiguration": {"destinationResourceArn": "%s"}}"""),
        QUOTA("servicequotas:RequestServiceQuotaIncrease", "servicequotas:service", "StringEquals", "lambda", "ec2",
                "ServiceQuotasV20190624", """
                {"ServiceCode": "%s", "QuotaCode": "L-B99A9384", "DesiredValue": 2000}"""),
        WEB_ACL_LOGS("wafv2:PutLoggingConfiguration", "wafv2:LogDestinationResource", "ArnEquals", LOGS + "own",
                LOGS + "other", "AWSWAF_20190729", """
                {"LoggingConfiguration": {"LogDestinationConfigs": ["%s"], "ResourceArn":
                 "arn:aws:wafv2:us-east-1:868799000001:regional/webacl/own/0a1b2c3d-0a1b-0a1b-0a1b-0a1b2c3d4e5f"}}"""),
        TRACE_POLICY("xray:PutResourcePolicy", "xray:ResourcePolicyName", "StringEquals", "own", "other",
                "/PutResourcePolicy", """
                {"PolicyName": "%s", "PolicyDocument": "{\\"Version\\":\\"2012-10-17\\",\\"Statement\\":[]}"}""");

        private final String action;
        private final String key;
        private final String operator;
        private final String own;
        private final String other;
        /** The path of a REST request, the prefix of a JSON one's target, or nothing for a Query one. */
        private final String place;
        /** The body, or the parameter of a Query request. */
        private final String body;

        Given(String action, String key, String operator, String own, String other, String place, String body) {
            this.action = action;
            this.key = key;
            this.operator = operator;
            this.own = own;
            this.other = other;
            this.place = place;
            this.body = body;
        }
    }

    @TestHTTPResource
    URI baseUri;
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @EnumSource
    void aRequestIsAllowedByTheValueItGives(Given each) {
        // What else a request asks for, such as events:AllowVendedLogDeliveryForResource, is allowed in any case.
        String caller = caller("{\"Effect\":\"Allow\",\"Resource\":\"*\",\"NotAction\":\"" + each.action + "\"}",
                on("Allow", each.action, condition(each.operator, each.key, each.own)));

        assertRefused(send(each, caller, each.other), each.action);
        assertDecided(send(each, caller, each.own));
    }

    @ParameterizedTest
    @EnumSource
    void aRequestIsDeniedByTheValueItGives(Given each) {
        String caller = caller(statement("Allow", "*", "*"),
                on("Deny", each.action, condition(each.operator, each.key, each.other)));

        assertRefused(send(each, caller, each.other), each.action);
        assertDecided(send(each, caller, each.own));
    }

    @Test
    void aRequestThatLeavesTheMemberOutHasNoValue() {
        String action = "iam:CreateRole";
        String key = "iam:RequestSigninSessionDuration";
        String limited = caller(on("Allow", action, condition("NumericLessThanEquals", key, "3600")));
        assertRefused(role(limited), action);

        String said = caller(statement("Allow", "*", "*"), on("Deny", action, condition("Null", key, "true")));
        assertRefused(role(said), action);
        role(said, "MaxSigninSessionDuration", "3600").statusCode(200);
    }

    private String caller(String... statements) {
        String name = EnforcementFixtures.uniqueName("named-key-");
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), name, "inline",
                policyOf(String.join(",", statements)));
        return key;
    }

    private ValidatableResponse send(Given each, String caller, String value) {
        String service = each.action.substring(0, each.action.indexOf(':'));
        String operation = each.action.substring(each.action.indexOf(':') + 1);
        if (each == Given.SIGN_IN) {
            return role(caller, each.body, value);
        }
        if (each.place == null) {
            return EnforcementFixtures.query(baseUri.getPort(), auth(caller, service), operation,
                    "Url", "https://" + EnforcementFixtures.uniqueName("idp-") + ".example.com", each.body, value);
        }
        boolean rest = each.place.startsWith("/");
        RequestSpecification request = given().header("Authorization", auth(caller, service))
                .contentType(rest ? "application/json" : "application/x-amz-json-1.1")
                .body(each.body.formatted(value));
        return rest ? request.post(each.place).then()
                : request.header("X-Amz-Target", each.place + "." + operation).post("/").then();
    }

    private ValidatableResponse role(String caller, String... parameters) {
        String name = EnforcementFixtures.uniqueName("named-key-role-");
        cleanup.register(() -> EnforcementFixtures.query(baseUri.getPort(), auth(ACCOUNT, "iam"), "DeleteRole",
                "RoleName", name));
        String[] all = new String[parameters.length + 4];
        System.arraycopy(new String[]{"RoleName", name, "AssumeRolePolicyDocument", TRUST}, 0, all, 0, 4);
        System.arraycopy(parameters, 0, all, 4, parameters.length);
        return EnforcementFixtures.query(baseUri.getPort(), auth(caller, "iam"), "CreateRole", all);
    }

    private static String on(String effect, String action, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":"
                + condition + "}";
    }

    private static void assertRefused(ValidatableResponse response, String action) {
        response.body(containsString("is not authorized to perform: " + action));
    }

    /** The request reached its service, whatever that says of what it names. */
    private static void assertDecided(ValidatableResponse response) {
        response.body(not(containsString("is not authorized to perform")));
    }
}
