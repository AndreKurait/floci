package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator.TrustDecision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DenyStatementsTest {

    private static final String CALLER = "arn:aws:iam::111122223333:user/alice";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(MAPPER);

    private static String everyoneBut(String deny) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":"*","Action":"sqs:*","Resource":"*"},{"Effect":"Deny",%s}]}
                """.formatted(deny);
    }

    private ResourcePolicyDecision decide(String policy) {
        return evaluator.evaluateResourcePolicy(List.of(policy), CALLER, "sqs:SendMessage", "arn:aws:sqs:::queue",
                Map.of("aws:PrincipalAccount", List.of("111122223333")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"Principal\":{\"AWS\":111122223333},\"Action\":\"sqs:*\",\"Resource\":\"*\"",
            "\"Principal\":{\"AWS\":[111122223333]},\"Action\":\"sqs:*\",\"Resource\":\"*\"",
            "\"Principal\":{\"AWS\":[\"444455556666\",[\"111122223333\"]]},\"Action\":\"sqs:*\",\"Resource\":\"*\"",
            "\"Principal\":{\"AWS\":[[[111122223333]]]},\"Action\":\"sqs:*\",\"Resource\":\"*\"",
            "\"Principal\":\"*\",\"Action\":[[\"sqs:SendMessage\"]],\"Resource\":\"*\"",
            "\"Principal\":\"*\",\"Action\":\"sqs:*\",\"Resource\":[[\"*\"]]",
            "\"Principal\":\"*\",\"Action\":\"sqs:*\",\"Resource\":\"*\","
                    + "\"Condition\":{\"StringEquals\":{\"aws:PrincipalAccount\":[[111122223333]]}}",
            "\"NotPrincipal\":{\"AWS\":[444455556666]},\"Action\":\"sqs:*\",\"Resource\":\"*\"",
            "\"Principal\":\"*\",\"NotAction\":[[\"sqs:ReceiveMessage\"]],\"Resource\":\"*\""})
    void aDenyRefusesWhatItNamesInANumberOrAnInnerList(String deny) {
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, decide(everyoneBut(deny)));
    }

    @Test
    void aDenyStillLeavesOtherCallersOut() {
        assertEquals(ResourcePolicyDecision.ALLOW, decide(everyoneBut(
                "\"Principal\":{\"AWS\":[[444455556666]]},\"Action\":\"sqs:*\",\"Resource\":\"*\"")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"AWS\":111122223333}", "{\"AWS\":[[\"111122223333\"]]}", "[[\"*\"]]"})
    void anAllowGrantsNothingByThem(String principal) {
        assertEquals(ResourcePolicyDecision.NEUTRAL, decide("""
                {"Statement":[{"Effect":"Allow","Principal":%s,"Action":"sqs:*","Resource":"*"}]}
                """.formatted(principal)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[%s]", "[[%s]]"})
    void aStatementInAnInnerListDeniesButGrantsNothing(String list) {
        String everyone = "{\"Effect\":\"%s\",\"Principal\":\"*\",\"Action\":\"sqs:*\",\"Resource\":\"*\"}";
        String allow = everyone.formatted("Allow");
        String deny = everyone.formatted("Deny");

        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY,
                decide("{\"Statement\":[" + list.formatted(deny) + "," + allow + "]}"));
        assertEquals(ResourcePolicyDecision.NEUTRAL, decide("{\"Statement\":[" + list.formatted(allow) + "]}"));
    }

    @Test
    void anExceptionIsNotWidenedByThem() throws Exception {
        JsonNode exceptions = MAPPER.readTree("""
                {"Effect":"Deny","NotPrincipal":{"AWS":["444455556666",[111122223333]]},"NotAction":["sqs:Get*",7],
                 "Condition":{"StringNotEquals":{"aws:PrincipalAccount":["444455556666",[111122223333]]}}}
                """);
        assertEquals(exceptions, DenyStatements.readable(exceptions));
        JsonNode allow = MAPPER.readTree("{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":[[1]]}}");
        assertSame(allow, DenyStatements.readable(allow));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"AWS\":111122223333}", "{\"AWS\":[111122223333]}", "{\"AWS\":[[\"111122223333\"]]}"})
    void aTrustPolicyRefusesTheCallersOfSuchADeny(String denied) {
        String policy = """
                {"Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},"Action":"sts:AssumeRole"},
                              {"Effect":"Deny","Principal":%s,"Action":"sts:AssumeRole"}]}
                """.formatted(CALLER, denied);
        assertEquals(TrustDecision.EXPLICIT_DENY, new AssumeRolePolicyEvaluator(MAPPER, evaluator)
                .decide(policy, new IamService.CallerArns(CALLER, CALLER), "111122223333", Map.of()));
    }

    /** A trust policy's NotAction without a string leaves no action out, so its Deny covers the assume. */
    @ParameterizedTest
    @ValueSource(strings = {"[[\"%s\"]]", "7", "[]"})
    void aTrustPolicyRefusesEveryActionByANotActionThatNamesNone(String notAction) {
        String service = notAction("Service", "lambda.amazonaws.com", "sts:AssumeRole", notAction);
        AssumeRolePolicyEvaluator services = new AssumeRolePolicyEvaluator(MAPPER, evaluator);
        assertFalse(services.allowsService(service, "lambda.amazonaws.com"));
        assertFalse(services.allowsService(service, "lambda.amazonaws.com", null, null));
        assertEquals(TrustDecision.EXPLICIT_DENY, services.decide(
                notAction("AWS", CALLER, "sts:AssumeRole", notAction), new IamService.CallerArns(CALLER, CALLER),
                "111122223333", Map.of()));

        String oidc = "arn:aws:iam::111122223333:oidc-provider/idp.example.com";
        assertFalse(new WebIdentityTrustPolicyEvaluator(MAPPER, evaluator).allows(
                notAction("Federated", oidc, "sts:AssumeRoleWithWebIdentity", notAction), oidc, "idp.example.com",
                Map.of("sub", List.of("user")), "session"));

        String saml = "arn:aws:iam::111122223333:saml-provider/idp";
        assertFalse(new SAMLTrustPolicyEvaluator(MAPPER, evaluator).allows(
                notAction("Federated", saml, "sts:AssumeRoleWithSAML", notAction), saml, Map.of(), "session",
                Map.of()));
    }

    @Test
    void aTrustPolicyRefusesTheServiceOrProviderOfSuchADeny() {
        String service = federated("Service", "lambda.amazonaws.com", "sts:AssumeRole");
        AssumeRolePolicyEvaluator services = new AssumeRolePolicyEvaluator(MAPPER, evaluator);
        assertFalse(services.allowsService(service, "lambda.amazonaws.com"));
        assertFalse(services.allowsService(service, "lambda.amazonaws.com", null, null));

        String oidc = "arn:aws:iam::111122223333:oidc-provider/idp.example.com";
        assertFalse(new WebIdentityTrustPolicyEvaluator(MAPPER, evaluator).allows(
                federated("Federated", oidc, "sts:AssumeRoleWithWebIdentity"), oidc, "idp.example.com",
                Map.of("sub", List.of("user")), "session"));

        String saml = "arn:aws:iam::111122223333:saml-provider/idp";
        assertFalse(new SAMLTrustPolicyEvaluator(MAPPER, evaluator).allows(
                federated("Federated", saml, "sts:AssumeRoleWithSAML"), saml, Map.of(), "session", Map.of()));
    }

    @Test
    void theSameTrustPolicyWithoutTheDenyAllows() {
        String allow = federated("Service", "lambda.amazonaws.com", "sts:AssumeRole").replace("\"Deny\"", "\"Allow\"");
        assertTrue(new AssumeRolePolicyEvaluator(MAPPER, evaluator).allowsService(allow, "lambda.amazonaws.com"));
    }

    private static String notAction(String type, String name, String action, String notAction) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"%1$s":"%2$s"},"Action":"%3$s"},
                  {"Effect":"Deny","Principal":{"%1$s":"%2$s"},"NotAction":%4$s}]}
                """.formatted(type, name, action, notAction.formatted(action));
    }

    private static String federated(String type, String name, String action) {
        return """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Principal":{"%1$s":"%2$s"},"Action":"%3$s"},
                  {"Effect":"Deny","Principal":{"%1$s":[["%2$s"]]},"Action":"%3$s"}]}
                """.formatted(type, name, action);
    }
}
