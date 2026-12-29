package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.Digests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.ClientCertificates;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.SamlMetadata;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.Base64;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.condition;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;

/** A stack is checked with the values its requests carry in a member that a condition key names otherwise. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationNamedRequestKeysIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String ALL = statement("Allow", "*", "*");
    private static final String PUT_LOGGING = "wafv2:PutLoggingConfiguration";
    private static final String LOG_DESTINATION = "wafv2:LogDestinationResource";
    private static final String UPDATE_ROLE = "iam:UpdateRole";
    private static final String SIGN_IN = "iam:RequestSigninSessionDuration";
    private static final String ISSUERS = "iam:RequestIdentityProviderIssuers";
    private static final String NOT = "ForAnyValue:StringNotEquals";

    /** A resource whose request carries what the key is, with a value the policy names and another. */
    private enum Made {
        DELIVERY_SOURCE("AWS::Logs::DeliverySource", "logs:PutDeliverySource", "logs:LogGeneratingResourceArns",
                "ForAnyValue:ArnEquals", "arn:aws:events:us-east-1:%s:event-bus/", """
                "Name": "%s", "LogType": "ERROR_LOGS", "ResourceArn": "%s\""""),
        DELIVERY_DESTINATION("AWS::Logs::DeliveryDestination", "logs:PutDeliveryDestination",
                "logs:DeliveryDestinationResourceArn", "ArnEquals",
                "arn:aws:logs:us-east-1:%s:log-group:/aws/events/", """
                "Name": "%s", "DestinationResourceArn": "%s\"""");

        private final String type;
        private final String action;
        private final String key;
        private final String operator;
        private final String values;
        private final String properties;

        Made(String type, String action, String key, String operator, String values, String properties) {
            this.type = type;
            this.action = action;
            this.key = key;
            this.operator = operator;
            this.values = values;
            this.properties = properties;
        }
    }

    @ParameterizedTest
    @EnumSource
    void aResourceIsMadeOnlyWithTheValueThePolicyNames(Made made) {
        String own = made.values.formatted(account) + "own";
        String other = made.values.formatted(account) + "other";
        Map<String, String> caller = caller(but(made.action),
                on("Allow", made.action, condition(made.operator, made.key, own)));

        assertCreateRefused(caller, resource(made.type, made.properties.formatted(suffix, other)), made.action,
                ":" + account + ":");
        deleteStack(root);
        deploy("CreateStack", caller, resource(made.type, made.properties.formatted(suffix, own)), "CREATE_COMPLETE");
        deleteStack(caller);
    }

    @Test
    void aWebAclLogsOnlyWhereThePolicyLetsIt() {
        String acl = webAcl();
        String own = "arn:aws:logs:us-east-1:" + account + ":log-group:aws-waf-logs-own";
        String other = "arn:aws:logs:us-east-1:" + account + ":log-group:aws-waf-logs-other";
        Map<String, String> caller = caller(but(PUT_LOGGING),
                on("Allow", PUT_LOGGING, condition("ArnEquals", LOG_DESTINATION, own)));

        assertCreateRefused(caller, logging(acl, other), PUT_LOGGING, acl);
        deleteStack(root);
        deploy("CreateStack", caller, logging(acl, own), "CREATE_COMPLETE");

        deploy("UpdateStack", caller, logging(acl, other), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + PUT_LOGGING));
        assertUndoRefused(caller(ALL, statement("Deny", "sns:CreateTopic", "*"),
                on("Deny", PUT_LOGGING, condition("ArnEquals", LOG_DESTINATION, own))), logging(acl, other),
                PUT_LOGGING);
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    @Test
    void aRoleIsGivenOnlyTheSignInSessionThePolicyLetsItHave() {
        String create = "iam:CreateRole";
        Map<String, String> caller = caller("{\"Effect\":\"Allow\",\"Resource\":\"*\",\"NotAction\":[\"" + create
                        + "\",\"" + UPDATE_ROLE + "\"]}",
                on("Allow", create, condition("NumericLessThanEquals", SIGN_IN, "7200")),
                on("Allow", UPDATE_ROLE, condition("NumericLessThanEquals", SIGN_IN, "7200")));

        assertCreateRefused(caller, role("14400"), create, ":" + account + ":");
        deleteStack(root);
        deploy("CreateStack", caller, role("7200"), "CREATE_COMPLETE");
        deploy("UpdateStack", caller, role("14400"), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + UPDATE_ROLE));
        deploy("UpdateStack", caller, role("3600"), "UPDATE_COMPLETE");

        assertUndoRefused(caller(ALL, statement("Deny", "sns:CreateTopic", "*"),
                on("Deny", UPDATE_ROLE, condition("NumericEquals", SIGN_IN, "3600"))), role("7200"), UPDATE_ROLE);
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    @Test
    void aUserIsGivenOnlyTheSignInSessionThePolicyLetsItsPasswordHave() {
        String create = "iam:CreateLoginProfile";
        String update = "iam:UpdateLoginProfile";
        Map<String, String> caller = caller("{\"Effect\":\"Allow\",\"Resource\":\"*\",\"NotAction\":[\"" + create
                        + "\",\"" + update + "\"]}",
                on("Allow", create, condition("NumericLessThanEquals", SIGN_IN, "7200")),
                on("Allow", update, condition("NumericLessThanEquals", SIGN_IN, "7200")));

        assertCreateRefused(caller, user("14400"), create, ":" + account + ":");
        deleteStack(root);
        deploy("CreateStack", caller, user("7200"), "CREATE_COMPLETE");
        deploy("UpdateStack", caller, user("14400"), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + update));
        deploy("UpdateStack", caller, user("3600"), "UPDATE_COMPLETE");

        assertUndoRefused(caller(ALL, statement("Deny", "sns:CreateTopic", "*"),
                on("Deny", update, condition("NumericEquals", SIGN_IN, "3600"))), user("7200"), update);
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        iam("GetLoginProfile", "UserName", "sign-in-" + suffix).statusCode(200)
                .body(containsString("<MaxSigninSessionDuration>3600<"));
        deleteStack(root);
    }

    @Test
    void anIdentityProviderIsMadeOnlyOfAnApprovedIssuerAndWithoutPropagation() {
        String issuer = suffix + ".example.com/";
        String create = "iam:CreateOpenIDConnectProvider";
        String update = "iam:UpdateOpenIDConnectProvider";
        String propagation = "iam:EnableIdentityPropagation";
        String context = ", \"ContextProvider\": {\"SubjectSourceKey\": \"sub\"}";
        Map<String, String> caller = caller(ALL,
                on("Deny", create, condition(NOT, ISSUERS, issuer + "own")),
                on("Deny", "iam:*", condition("Bool", propagation, "true")));

        assertCreateRefused(caller, oidc(issuer + "other", ""), create, issuer + "other");
        deleteStack(root);
        assertCreateRefused(caller, oidc(issuer + "own", context), create, issuer + "own");
        deleteStack(root);
        deploy("CreateStack", caller, oidc(issuer + "own", ""), "CREATE_COMPLETE");
        deploy("UpdateStack", caller, oidc(issuer + "own", context), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + update));

        assertUndoRefused(caller(ALL, statement("Deny", "sns:CreateTopic", "*"),
                on("Deny", update, condition("Bool", propagation, "false"))), oidc(issuer + "own", context), update);
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    @Test
    void aSamlProviderIsMadeAndKeptOnlyWithAnApprovedKey() throws Exception {
        ClientCertificates.Identity own = ClientCertificates.root("own");
        ClientCertificates.Identity other = ClientCertificates.root("other");
        String update = "iam:UpdateSAMLProvider";
        Map<String, String> caller = caller(ALL,
                on("Deny", "iam:*", condition(NOT, ISSUERS, hash(own))));

        assertCreateRefused(caller, saml(other), "iam:CreateSAMLProvider", "saml-provider/idp-" + suffix);
        deleteStack(root);
        deploy("CreateStack", caller, saml(own), "CREATE_COMPLETE");
        deploy("UpdateStack", caller, saml(other), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + update));

        assertUndoRefused(caller(ALL, statement("Deny", "sns:CreateTopic", "*"),
                on("Deny", "iam:*", condition("ForAnyValue:StringEquals", ISSUERS, hash(own)))), saml(other), update);
        continueRollback(root, "UPDATE_ROLLBACK_COMPLETE");
        deleteStack(root);
    }

    private static String oidc(String issuer, String more) {
        return resource("AWS::IAM::OIDCProvider", "\"Url\": \"https://" + issuer
                + "\", \"ThumbprintList\": [\"" + "a1".repeat(20) + "\"]" + more);
    }

    private String saml(ClientCertificates.Identity key) throws Exception {
        String metadata = SamlMetadata.forEntity("https://idp.example.com",
                Base64.getEncoder().encodeToString(key.certificate().getEncoded()));
        return resource("AWS::IAM::SAMLProvider", "\"Name\": \"idp-" + suffix + "\", \"SamlMetadataDocument\": \""
                + metadata.replace("\"", "\\\"") + "\"");
    }

    private static String hash(ClientCertificates.Identity key) {
        return Digests.sha384Hex(key.certificate().getPublicKey().getEncoded());
    }

    private String webAcl() {
        return given().contentType("application/x-amz-json-1.1").header("X-Amz-Target", "AWSWAF_20190729.CreateWebACL")
                .header("Authorization", auth(account, "wafv2")).body("""
                        {"Name": "%s", "Scope": "REGIONAL", "DefaultAction": {"Allow": {}}, "VisibilityConfig":
                         {"SampledRequestsEnabled": false, "CloudWatchMetricsEnabled": false, "MetricName": "m"}}"""
                        .formatted(suffix)).post("/").then().statusCode(200).extract().path("Summary.ARN");
    }

    private static String logging(String acl, String destination) {
        return resource("AWS::WAFv2::LoggingConfiguration", "\"ResourceArn\": \"" + acl
                + "\", \"LogDestinationConfigs\": [\"" + destination + "\"]");
    }

    private String role(String signIn) {
        return resource("AWS::IAM::Role", "\"RoleName\": \"sign-in-" + suffix + "\", \"AssumeRolePolicyDocument\": "
                + TRUST_EC2 + ", \"MaxSigninSessionDuration\": " + signIn);
    }

    private String user(String signIn) {
        return resource("AWS::IAM::User", "\"UserName\": \"sign-in-" + suffix + "\", \"LoginProfile\": "
                + "{\"Password\": \"Sup3r$ecret!\", \"MaxSigninSessionDuration\": " + signIn + "}");
    }

    /** Everything else a stack does. */
    private static String but(String action) {
        return "{\"Effect\":\"Allow\",\"Resource\":\"*\",\"NotAction\":\"" + action + "\"}";
    }

    private static String on(String effect, String action, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"" + action + "\",\"Resource\":\"*\",\"Condition\":"
                + condition + "}";
    }
}
