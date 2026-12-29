package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * The actions a listener or a rule can have. The refused and the taken ones, with the messages, are recorded in AWS's
 * evaluation suite unless a case says otherwise.
 *
 * @see <a href="https://github.com/aws/aws-emulator-evaluation-suite/tree/f50b34c641b6/wire/elbv2">wire/elbv2</a>
 */
class ElbV2ActionRulesTest {

    private static final String REGION = "us-west-2";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String FIXED = "{'type': 'fixed-response', 'fixedResponseStatusCode': '200'}";
    private static final String OIDC = "{'type': 'authenticate-oidc', 'order': %d}";

    private ElbV2Service service;
    private String loadBalancerArn;
    private String listenerArn;
    private String ruleArn;
    private String targetGroupArn;

    @BeforeEach
    void setUp() {
        service = ElbV2ServiceTest.serviceWithStorage(ElbV2ServiceTest.sharedStorageFactory(),
                mock(ElbV2DataPlane.class), mock(ElbV2HealthChecker.class));
        loadBalancerArn = service.createLoadBalancer(REGION, "actions", "internal", "application", "ipv4",
                List.of("subnet-a", "subnet-b"), List.of("sg-a"), Map.of()).getLoadBalancerArn();
        targetGroupArn = service.createTargetGroup(REGION, "actions", "HTTP", "HTTP1", 80, "vpc-1", "ip", null, null,
                null, null, null, null, null, null, null, null, Map.of()).getTargetGroupArn();
        listenerArn = createListener(80, actions(FIXED)).getListenerArn();
        ruleArn = service.createRule(REGION, listenerArn, paths("/a"), 10, actions(FIXED), Map.of()).getRuleArn();
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '"', textBlock = """
            {'type': 'redirect', 'redirectPort': '21', 'redirectProtocol': 'FTP', 'redirectStatusCode': 'HTTP_301'};\
            Value 'FTP' at '{list}.1.member.redirectConfig.protocol' failed to satisfy constraint: \
            Member must satisfy regular expression pattern: ^(HTTPS?|#\\{protocol\\})$
            {'type': 'redirect', 'redirectPort': '443', 'redirectStatusCode': 'HTTP_303'};\
            Value 'HTTP_303' at '{list}.1.member.redirectConfig.statusCode' failed to satisfy constraint: \
            Member must satisfy enum value set: [HTTP_301, HTTP_302]
            {'type': 'redirect', 'redirectPort': '443', 'redirectHost': '', 'redirectStatusCode': 'HTTP_301'};\
            Value '' at '{list}.1.member.redirectConfig.host' failed to satisfy constraint: \
            Member must have length greater than or equal to 1
            {'type': 'fixed-response', 'fixedResponseStatusCode': '302'};\
            Value '302' at '{list}.1.member.fixedResponseConfig.statusCode' failed to satisfy constraint: \
            Member must satisfy regular expression pattern: ^(2|4|5)\\d\\d$
            """)
    void aValueTheServiceModelDoesNotAllowIsRefused(String action, String violation) {
        assertRefused(action, "ValidationError", "1 validation error detected: " + violation);
    }

    /** Not recorded: the same constraints of the service model, which the requests without them break too. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            {'type': 'answer'}|Value 'answer' at '{list}.1.member.type' failed to satisfy constraint: \
            Member must satisfy enum value set: \
            [forward, authenticate-oidc, authenticate-cognito, redirect, fixed-response, jwt-validation]
            {'type': 'redirect', 'redirectPort': '443'}|\
            Value null at '{list}.1.member.redirectConfig.statusCode' failed to satisfy constraint: \
            Member must not be null
            {'type': 'fixed-response', 'fixedResponseContentType': 'text/css'}|\
            Value null at '{list}.1.member.fixedResponseConfig.statusCode' failed to satisfy constraint: \
            Member must not be null
            {'type': 'fixed-response', 'order': 0, 'fixedResponseStatusCode': '200'}|\
            Value '0' at '{list}.1.member.order' failed to satisfy constraint: \
            Member must have value greater than or equal to 1
            """)
    void aMemberTheServiceModelAsksForIsRequired(String action, String violation) {
        assertRefused(action, "ValidationError", "1 validation error detected: " + violation);
    }

    @ParameterizedTest
    @CsvSource({"redirectPath, redirectConfig.path, 128", "redirectQuery, redirectConfig.query, 128",
            "redirectHost, redirectConfig.host, 128",
            "fixedResponseMessageBody, fixedResponseConfig.messageBody, 1024"})
    void aTextHasALongestLength(String member, String path, int longest) {
        String action = "{'type': '" + (member.startsWith("fixed") ? "fixed-response', 'fixedResponseStatusCode': '200"
                : "redirect', 'redirectPort': '443', 'redirectStatusCode': 'HTTP_301") + "', '" + member + "': '%s'}";
        String text = "/" + "a".repeat(longest - 1);

        assertRefused(action.formatted(text + "a"), "ValidationError", "1 validation error detected: Value '" + text
                + "a' at '{list}.1.member." + path
                + "' failed to satisfy constraint: Member must have length less than or equal to " + longest);
        assertTaken(action.formatted(text));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', textBlock = """
            {'type': 'fixed-response', 'fixedResponseStatusCode': '200', 'fixedResponseContentType': 'image/png'}|\
            InvalidLoadBalancerAction|The ContentType must be one of:'text/html', 'application/json', \
            'application/javascript', 'text/css', 'text/plain'.
            {'type': 'redirect', 'redirectPort': '443', 'redirectPath': 'a', 'redirectStatusCode': 'HTTP_301'}|\
            InvalidLoadBalancerAction|The Path parameter must be a valid path, should start with a '/', and may \
            contain up to one of each of these placeholders: '#{path}', '#{host}', '#{port}'.
            {'type': 'redirect', 'redirectPort': '70000', 'redirectStatusCode': 'HTTP_301'}|InvalidLoadBalancerAction|\
            The Port parameter must be either an integer between 1 and 65535 or '#{port}'.
            {'type': 'redirect', 'redirectStatusCode': 'HTTP_302'}|InvalidLoadBalancerAction|\
            The redirect configuration is not valid because it creates a loop.
            {'type': 'redirect', 'redirectProtocol': '#{protocol}', 'redirectHost': '#{host}', \
            'redirectPort': '#{port}', 'redirectPath': '/#{path}', 'redirectQuery': '#{query}', \
            'redirectStatusCode': 'HTTP_301'}|InvalidLoadBalancerAction|\
            The redirect configuration is not valid because it creates a loop.
            {'type': 'fixed-response', 'order': 1, 'fixedResponseStatusCode': '200'}, \
            {'type': 'fixed-response', 'order': 2, 'fixedResponseStatusCode': '200'}|InvalidLoadBalancerAction|\
            You cannot specify multiple of the following action type: 'fixed-response'
            {'type': 'fixed-response', 'order': 1, 'fixedResponseStatusCode': '200'}, \
            {'type': 'forward', 'order': 2, 'targetGroupArn': '{tg}'}|InvalidLoadBalancerAction|\
            Action types 'fixed-response,forward' cannot be specified together
            {'type': 'forward', 'targetGroupArn': '{tg}'}, \
            {'type': 'redirect', 'redirectPort': '80', 'redirectStatusCode': 'HTTP_302'}|InvalidLoadBalancerAction|\
            Action types 'redirect,forward' cannot be specified together
            {'type': 'authenticate-oidc', 'order': 1}, {'type': 'forward', 'order': 2, 'targetGroupArn': '{tg}'}|\
            InvalidLoadBalancerAction|Actions of type 'authenticate-oidc' are supported only on HTTPS listeners
            {'type': 'forward', 'targetGroups': [{'targetGroupArn': '{tg}', 'weight': 1000}]}|ValidationError|\
            The weight for the target group must be between 1 and 999, inclusive
            {'type': 'forward', 'targetGroups': [{'targetGroupArn': '{tg}'}], 'stickinessEnabled': true}|\
            ValidationError|You must provide a duration when enabling target group stickiness
            {'type': 'forward', 'targetGroups': [{'targetGroupArn': 'a'}, {'targetGroupArn': 'b'}, \
            {'targetGroupArn': 'c'}, {'targetGroupArn': 'd'}, {'targetGroupArn': 'e'}, {'targetGroupArn': 'f'}]}|\
            ValidationError|You cannot specify more than 5 target groups per action
            """)
    void actionsAwsDoesNotCarryOutAreRefused(String actions, String code, String message) {
        assertRefused(actions, code, message);
    }

    /** Not recorded, from the text of the refusal: a placeholder twice, and one a path does not have. */
    @ParameterizedTest
    @ValueSource(strings = {"/#{path}/#{path}", "/#{query}"})
    void aRedirectsPathHasEachOfItsPlaceholdersOnce(String path) {
        assertRefused("{'type': 'redirect', 'redirectPath': '" + path + "', 'redirectStatusCode': 'HTTP_301'}",
                "InvalidLoadBalancerAction", "The Path parameter must be a valid path, should start with a '/', and "
                        + "may contain up to one of each of these placeholders: '#{path}', '#{host}', '#{port}'.");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{'type': 'redirect', 'redirectHost': 'www.#{host}', 'redirectPath': '/new/#{path}', "
                    + "'redirectPort': '8443', 'redirectProtocol': 'HTTPS', 'redirectQuery': 'src=old&#{query}', "
                    + "'redirectStatusCode': 'HTTP_302'}",
            "{'type': 'redirect', 'redirectHost': 'moved.example.com', 'redirectPath': '/#{path}', "
                    + "'redirectPort': '#{port}', 'redirectProtocol': '#{protocol}', 'redirectQuery': '#{query}', "
                    + "'redirectStatusCode': 'HTTP_301'}",
            "{'type': 'redirect', 'redirectPort': '443', 'redirectProtocol': 'HTTPS', 'redirectQuery': '?a=b', "
                    + "'redirectStatusCode': 'HTTP_301'}",
            "{'type': 'redirect', 'redirectPort': '8080', 'redirectProtocol': 'HTTP', "
                    + "'redirectStatusCode': 'HTTP_302'}",
            "{'type': 'fixed-response', 'fixedResponseStatusCode': '404'}",
            "{'type': 'fixed-response', 'fixedResponseStatusCode': '204', 'fixedResponseContentType': 'text/plain'}",
            "{'type': 'forward', 'targetGroups': [{'targetGroupArn': '{tg}', 'weight': 999}]}",
            "{'type': 'forward', 'targetGroups': [{'targetGroupArn': '{tg}', 'weight': 0}]}",
            "{'type': 'forward', 'targetGroups': [{'targetGroupArn': '{tg}'}], 'stickinessEnabled': true, "
                    + "'stickinessDurationSeconds': 3600}"})
    void actionsAwsTakesAreTaken(String actions) {
        assertTaken(actions);
    }

    @Test
    void anHttpsListenerSignsInBeforeItsLastActionAndDoesNotRedirectToHttp() {
        List<Action> signInLast = actions(OIDC.formatted(2) + ", {'type': 'forward', 'order': 1}");
        List<Action> toHttp = actions("{'type': 'redirect', 'redirectProtocol': 'HTTP', 'redirectPort': '8080', "
                + "'redirectStatusCode': 'HTTP_302'}");

        assertRefusal("InvalidLoadBalancerAction", "An action of type 'forward' must have a higher order than all "
                + "other actions", () -> ElbV2ActionRules.require(signInLast, "HTTPS"));
        assertRefusal("InvalidLoadBalancerAction", "You cannot redirect HTTPS to HTTP.",
                () -> ElbV2ActionRules.require(toHttp, "HTTPS"));
        assertDoesNotThrow(() -> ElbV2ActionRules.require(
                actions("{'type': 'forward', 'order': 2}, " + OIDC.formatted(1)), "HTTPS"));
    }

    // Catches: a stack update that could not be rolled back, as a rule stored by an earlier version was refused.
    @Test
    void aRuleGetsBackActionsThatNoRequestCouldGiveIt() {
        Rule before = new Rule();
        before.setConditions(paths("/a"));
        before.setActions(actions("{'type': 'redirect', 'redirectStatusCode': 'HTTP_302'}"));

        service.restoreRuleSettings(REGION, ruleArn, before);

        assertEquals("redirect", rule().getActions().getFirst().getType());
    }

    // Catches: a stack that could change nothing of a listener or rule an earlier version made, as its template
    // names the old actions and conditions with every change.
    @Test
    void aChangeDoesNotCheckAgainWhatIsThere() {
        String loop = "{'type': 'redirect', 'redirectStatusCode': 'HTTP_302'}";
        Listener listener = MAPPER.convertValue(service.requireListener(REGION, listenerArn), Listener.class);
        listener.setDefaultActions(actions(loop));
        service.restoreListenerSettings(REGION, listenerArn, listener);
        Rule stored = new Rule();
        stored.setConditions(paths("a".repeat(129)));
        stored.setActions(actions(loop));
        service.restoreRuleSettings(REGION, ruleArn, stored);

        service.modifyListener(REGION, listenerArn, "HTTP", 8080, null, null, actions(loop), null);
        service.modifyRule(REGION, ruleArn, paths("a".repeat(129)), actions(FIXED));
        assertEquals(8080, service.requireListener(REGION, listenerArn).getPort());
        assertEquals("fixed-response", rule().getActions().getFirst().getType());

        service.restoreRuleSettings(REGION, ruleArn, stored);
        service.modifyRule(REGION, ruleArn, paths("/b"), actions(loop));
        assertEquals(List.of("/b"), rule().getConditions().getFirst().getPathPatternValues());
        assertEquals("redirect", rule().getActions().getFirst().getType());

        List<Action> otherLoop = actions(loop.replace("302", "301"));
        for (Executable change : List.<Executable>of(
                () -> service.modifyListener(REGION, listenerArn, null, null, null, null, otherLoop, null),
                () -> service.modifyRule(REGION, ruleArn, null, otherLoop))) {
            assertEquals("InvalidLoadBalancerAction", assertThrows(AwsException.class, change).getErrorCode());
        }
        assertThrows(AwsException.class,
                () -> service.modifyRule(REGION, ruleArn, paths("b".repeat(129)), null));
    }

    // The redirect is refused for both protocols and must not hide that the sign-in is refused for the new one.
    @Test
    void aChangeOfTheProtocolChecksEachActionForIt() {
        String kept = "{'type': 'redirect', 'redirectStatusCode': 'HTTP_302'}, {'type': 'authenticate-oidc'}";
        String secure = service.createListener(REGION, loadBalancerArn, "HTTPS", 443, "ELBSecurityPolicy-2016-08",
                List.of("arn:aws:acm:us-east-1:000000000000:certificate/a"), actions(FIXED), List.of(), Map.of())
                .getListenerArn();
        Listener listener = MAPPER.convertValue(service.requireListener(REGION, secure), Listener.class);
        listener.setDefaultActions(actions(kept));
        service.restoreListenerSettings(REGION, secure, listener);

        service.modifyListener(REGION, secure, "HTTPS", 8443, null, null, actions(kept), null);

        assertEquals(8443, service.requireListener(REGION, secure).getPort());
        assertRefusal("InvalidLoadBalancerAction",
                "Actions of type 'authenticate-oidc' are supported only on HTTPS listeners",
                () -> service.modifyListener(REGION, secure, "HTTP", null, null, null, actions(kept), null));
    }

    private void assertRefused(String actions, String code, String message) {
        List<Action> given = actions(actions);
        String ofListener = message.replace("{list}", "defaultActions");
        String ofRule = message.replace("{list}", "actions");

        assertAll(
                () -> assertRefusal(code, ofListener, () -> createListener(81, given)),
                () -> assertRefusal(code, ofListener, () -> service.modifyListener(REGION, listenerArn, null, null,
                        null, null, given, null)),
                () -> assertRefusal(code, ofRule, () -> service.createRule(REGION, listenerArn, paths("/b"), 20, given,
                        Map.of())),
                () -> assertRefusal(code, ofRule, () -> service.modifyRule(REGION, ruleArn, null, given)));
        assertEquals("[200]", service.describeListeners(REGION, loadBalancerArn, null).stream()
                .map(listener -> listener.getDefaultActions().getFirst().getFixedResponseStatusCode()).toList()
                .toString());
        assertEquals("[200, 200]", service.describeRules(REGION, listenerArn, null).stream()
                .map(rule -> rule.getActions().getFirst().getFixedResponseStatusCode()).toList().toString());
    }

    private static void assertRefusal(String code, String message, Executable request) {
        AwsException refused = assertThrows(AwsException.class, request);
        assertEquals(message, refused.getMessage());
        assertEquals(code, refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }

    private void assertTaken(String actions) {
        List<Action> given = actions(actions);
        Listener listener = createListener(81, given);
        service.modifyListener(REGION, listener.getListenerArn(), null, null, null, null, given, null);
        service.createRule(REGION, listener.getListenerArn(), paths("/b"), 20, given, Map.of());
        service.modifyRule(REGION, ruleArn, null, given);

        assertEquals(given.getFirst().getType(), rule().getActions().getFirst().getType());
        service.deleteListener(REGION, listener.getListenerArn());
    }

    private Listener createListener(int port, List<Action> actions) {
        return service.createListener(REGION, loadBalancerArn, "HTTP", port, null, List.of(), actions, List.of(),
                Map.of());
    }

    private Rule rule() {
        return service.describeRules(REGION, null, List.of(ruleArn)).getFirst();
    }

    /** Actions as they are stored, in JSON with single quotes; {@code {tg}} is a target group. */
    private List<Action> actions(String actions) {
        String json = "[" + actions.replace('\'', '"').replace("{tg}", String.valueOf(targetGroupArn)) + "]";
        return MAPPER.readValue(json, new TypeReference<List<Action>>() { });
    }

    private static List<RuleCondition> paths(String path) {
        RuleCondition condition = new RuleCondition();
        condition.setField("path-pattern");
        condition.setPathPatternValues(List.of(path));
        return List.of(condition);
    }
}
