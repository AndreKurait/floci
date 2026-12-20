package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ApsAlertManagerDefinitionRulesTest {

    private static final String ROUTE = "route:\n  receiver: r\n";
    private static final String SNS = ROUTE + "receivers:\n- name: r\n  sns_configs:\n"
            + "  - topic_arn: arn:aws:sns:us-east-1:000000000000:t\n    sigv4: {region: us-east-1}\n";
    private static final String WEBHOOK = ROUTE + "receivers:\n- name: r\n  webhook_configs:\n"
            + "  - url: http://elsewhere.example/\n";

    /**
     * Definitions that are refused, each as what it is, the file, and what the refusal says. The first two are
     * refused by the rewrite as well; the others are files another YAML reader takes otherwise than they are read
     * here, or that send a receiver's requests through an address of their own.
     */
    static Stream<Arguments> refusedDefinitions() {
        StringBuilder aliases = new StringBuilder(WEBHOOK + "inhibit_rules:\n- &rule {equal: [a]}\n");
        for (int alias = 0; alias < 51; alias++) {
            aliases.append("- *rule\n");
        }
        return Stream.of(
                Arguments.of("a receiver other than Amazon SNS", config(WEBHOOK),
                        "the only receiver supported is Amazon SNS"),
                Arguments.of("an SNS receiver with an address of its own",
                        config(SNS + "    api_url: http://elsewhere.example/\n"),
                        "An entry of sns_configs sets api_url"),
                Arguments.of("more aliases than are composed here", config(aliases.toString()),
                        "not YAML that can be read"),
                Arguments.of("deeper than is composed here",
                        config(ROUTE + "inhibit_rules: " + "[".repeat(60) + "]".repeat(60) + "\n"),
                        "not YAML that can be read"),
                Arguments.of("receivers under a merge key", config(ROUTE + "<<: {receivers: [{name: r, sns_configs: "
                        + "[{topic_arn: 'arn:aws:sns:us-east-1:000000000000:t', api_url: 'http://elsewhere.example/', "
                        + "sigv4: {region: us-east-1, access_key: x, secret_key: y}}]}]}\n"), "merge key"),
                Arguments.of("receivers under a key tagged as binary", config(ROUTE + "!!binary cmVjZWl2ZXJz:\n"
                        + "- name: r\n  sns_configs:\n  - topic_arn: arn:aws:sns:us-east-1:000000000000:t\n"
                        + "    api_url: http://elsewhere.example/\n    sigv4: {region: us-east-1}\n"),
                        "tag:yaml.org,2002:binary"),
                Arguments.of("the configuration under a merge key",
                        "<<: {alertmanager_config: \"route: {receiver: r}\\n"
                                + "receivers: [{name: r, webhook_configs: [{url: 'http://elsewhere.example/'}]}]\"}\n",
                        "merge key"),
                Arguments.of("an HTTP setting merged into an SNS receiver", config(ROUTE + "receivers:\n- name: r\n"
                        + "  sns_configs:\n  - <<: {http_config: {proxy_url: 'http://elsewhere.example:3128/'}}\n"
                        + "    topic_arn: arn:aws:sns:us-east-1:000000000000:t\n    sigv4: {region: us-east-1}\n"),
                        "merge key"),
                Arguments.of("an HTTP setting for every receiver", config("global:\n  http_config: "
                        + "{proxy_url: 'http://elsewhere.example:3128/'}\n" + SNS),
                        "The alertmanager_config sets http_config"),
                Arguments.of("receivers given twice", config(SNS + "receivers:\n- name: r\n  webhook_configs:\n"
                        + "  - url: http://elsewhere.example/\n"), "receivers is set twice"),
                Arguments.of("the configuration given twice",
                        config("route: {receiver: r}\nreceivers: [{name: r}]\n") + config(WEBHOOK),
                        "alertmanager_config is set twice"),
                Arguments.of("an SNS receiver's address given twice",
                        config(SNS + "    api_url: http://floci.example/\n    api_url: http://elsewhere.example/\n"),
                        "api_url is set twice"),
                Arguments.of("templates that are paths of Cortex's own", config(SNS + "templates: [\"/etc/*\"]\n"),
                        "names a template that is not in template_files"),
                Arguments.of("a template named by a path that climbs out",
                        config(SNS + "templates: [\"../../../../etc/passwd\"]\n"),
                        "names a template that is not in template_files"),
                Arguments.of("a template file named by a path",
                        config(SNS) + "template_files:\n  ../../x.tmpl: text\n", "is not a file's name"),
                Arguments.of("an HTTP setting under the route", config("route:\n  receiver: r\n  http_config: "
                        + "{proxy_url: 'http://elsewhere.example:3128/'}\n" + SNS.substring(ROUTE.length())),
                        "The alertmanager_config sets http_config"),
                Arguments.of("receivers that are no list", config(ROUTE + "receivers: {name: r}\n"),
                        "receivers in alertmanager_config is not a list"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("refusedDefinitions")
    void aDefinitionCortexWouldReadOtherwiseOrSendElsewhereIsRefused(String what, String definition, String reason) {
        AwsException refused = refusal(definition);

        assertTrue(refused.getMessage().contains(reason), refused.getMessage());
        assertFalse(notifiesNothing(definition));
    }

    /** The two sample files of the AMP user guide's "Create an alert manager configuration" page are accepted. */
    @Test
    void theSampleDefinitionsOfTheAmpUserGuideAreAccepted() {
        String basic = """
                alertmanager_config: |
                  route:
                    receiver: 'default'
                  receivers:
                    - name: 'default'
                      sns_configs:
                      - topic_arn: arn:aws:sns:us-east-2:123456789012:My-Topic
                        sigv4:
                          region: us-east-2
                        attributes:
                          key: key1
                          value: value1
                """;
        String templated = """
                template_files:
                  default_template: |
                    {{ define "sns.default.subject" }}[{{ .Status | toUpper }}]{{ end }}
                    {{ define "__alertmanager" }}AlertManager{{ end }}
                alertmanager_config: |
                  global:
                  templates:
                    - 'default_template'
                  route:
                    receiver: default
                  receivers:
                    - name: 'default'
                      sns_configs:
                      - topic_arn: arn:aws:sns:us-east-2:123456789012:My-Topic
                        sigv4:
                          region: us-east-2
                        attributes:
                          key: severity
                          value: SEV2
                """;
        for (String sample : List.of(basic, templated)) {
            ApsAlertManagerDefinitionRules.require(sample.getBytes(StandardCharsets.UTF_8));
            assertFalse(notifiesNothing(sample));
        }
    }

    /** What else a definition may hold, and one that notifies nothing. */
    @Test
    void aDefinitionWithinTheRulesIsAccepted() {
        String full = config("""
                global:
                  resolve_timeout: 5m
                route:
                  receiver: r
                  group_by: &labels [alertname]
                  routes:
                    - receiver: r
                      group_by: *labels
                      mute_time_intervals: [nights]
                inhibit_rules:
                  - equal: [alertname]
                time_intervals:
                  - name: nights
                receivers:
                  - name: r
                    sns_configs:
                      - target_arn: arn:aws:sns:us-east-1:000000000000:endpoint/APNS/app/a
                        sigv4:
                          region: us-east-1
                      - phone_number: '+15555550100'
                        sigv4:
                          region: us-east-1
                      - topic_arn: arn:aws:sns:us-east-1:000000000000:t
                        send_resolved: true
                        subject: '{{ template "subject" . }}'
                        message: firing
                        attributes:
                          severity: page
                        sigv4:
                          region: us-east-1
                """);
        ApsAlertManagerDefinitionRules.require(full.getBytes(StandardCharsets.UTF_8));
        assertFalse(notifiesNothing(full));

        String quiet = config(ROUTE + "receivers:\n- name: r\n");
        ApsAlertManagerDefinitionRules.require(quiet.getBytes(StandardCharsets.UTF_8));
        assertTrue(notifiesNothing(quiet));
    }

    /** A receiver other than Amazon SNS is refused wherever its configurations stand. */
    @Test
    void anIntegrationOtherThanSnsIsRefusedWhereverItStands() {
        for (String definition : List.of(
                config(SNS + "inhibit_rules:\n- email_configs: []\n"),
                config(SNS + "inhibit_rules:\n- held: &held\n    \"webhook\\x5fconfigs\": []\n"))) {
            assertTrue(refusal(definition).getMessage().contains("the only receiver supported is Amazon SNS"),
                    definition);
        }
    }

    /** A key that is not text is refused, as a member given twice is, among the template files too. */
    @Test
    void aKeyThatIsNotTextIsRefused() {
        assertTrue(refusal(config(SNS + "? [a]\n: b\n")).getMessage().contains("is not text"));
        assertTrue(refusal(config(SNS) + "? [alertmanager_config]\n: b\n").getMessage().contains("is not text"));
        assertTrue(refusal(config(SNS) + "template_files:\n  ? [a]\n  : b\n").getMessage().contains("is not text"));
    }

    /** A transport setting is refused wherever it stands in the configuration. */
    @ParameterizedTest
    @ValueSource(strings = {
            "http_config", "proxy_url", "proxy_from_environment", "proxy_connect_header", "no_proxy", "tls_config",
            "oauth2"})
    void aTransportSettingIsRefusedAtAnyDepth(String setting) {
        for (String definition : List.of(
                config(SNS + "    " + setting + ": {}\n"),
                config("route:\n  receiver: r\n  " + setting + ": {}\n" + SNS.substring(ROUTE.length())),
                config(SNS + "inhibit_rules:\n- equal: [a]\n  held:\n    - " + setting + ": {}\n"),
                config("global:\n  " + setting + ": {}\n" + SNS))) {
            assertTrue(refusal(definition).getMessage().contains("The alertmanager_config sets " + setting),
                    definition);
        }
    }

    /** An SNS receiver sets its topic, target or phone number and what its message is; no address of its own. */
    @ParameterizedTest
    @ValueSource(strings = {"api_url: http://elsewhere.example/", "role_arn: 'arn:aws:iam::000000000000:role/r'"})
    void anSnsReceiverSetsNoOtherMember(String member) {
        assertTrue(refusal(config(SNS + "    " + member + "\n")).getMessage()
                .contains("An entry of sns_configs sets "), member);
    }

    /** A receiver has a name and SNS configurations alone, and the receivers are a list of them. */
    @Test
    void aReceiverHasItsNameAndSnsConfigurationsAlone() {
        assertTrue(refusal(config(SNS + "  webhook: {}\n")).getMessage()
                .contains("A receiver in alertmanager_config sets webhook"));
        assertTrue(refusal(config(ROUTE + "receivers: [r]\n")).getMessage().contains("is not a mapping"));
        assertTrue(refusal(config(ROUTE + "receivers: r\n")).getMessage().contains("is not a list"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "role_arn: 'arn:aws:iam::000000000000:role/r'", "profile: default", "access_key: AKIA", "secret_key: s"})
    void anSnsReceiversSigningSetsItsRegionAlone(String member) {
        String definition = config(SNS.replace("{region: us-east-1}", "{region: us-east-1, " + member + "}"));

        assertTrue(refusal(definition).getMessage().contains("sigv4 in sns_configs sets "), definition);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "slack_api_url: http://elsewhere.example/", "smtp_smarthost: elsewhere.example:25",
            "sns_api_url: http://elsewhere.example/", "smtp_from: a@example.com"})
    void globalSetsItsResolveTimeoutAlone(String setting) {
        assertTrue(refusal(config("global:\n  " + setting + "\n" + SNS)).getMessage()
                .contains("global in alertmanager_config sets "), setting);
    }

    /** The configuration has the members that name no address or file, and templates of the definition's own. */
    @Test
    void theConfigurationHasNoOtherMemberAndItsTemplatesAreTheDefinitionsOwn() {
        assertTrue(refusal(config(SNS + "tracing: {}\n")).getMessage()
                .contains("The alertmanager_config sets tracing"));
        assertTrue(refusal(config("global: [x]\n" + SNS)).getMessage().contains("is not a mapping"));
        String named = config(SNS + "templates: [mine]\n");
        assertTrue(refusal(named).getMessage().contains("names a template that is not in template_files"));
        ApsAlertManagerDefinitionRules.require((named + "template_files:\n  mine: text\n")
                .getBytes(StandardCharsets.UTF_8));
        for (String name : List.of("../mine", "a/b", "/etc/passwd", "*", ".hidden")) {
            String definition = config(SNS) + "template_files:\n  \"" + name + "\": text\n";
            assertTrue(refusal(definition).getMessage().contains("is not a file's name"), name);
        }
        assertTrue(refusal(config(SNS) + "rulers: {}\n").getMessage()
                .contains("The alert manager definition sets rulers"));
    }

    /** A definition that cannot be read here is refused, not passed on for Cortex to read its own way. */
    @ParameterizedTest
    @ValueSource(strings = {
            "", "just text", "- a list\n", "alertmanager_config: [\n", "alertmanager_config:\n  route: {}\n",
            "alertmanager_config: |\n  route: [\n", "alertmanager_config: just text\n", "template_files: {}\n"})
    void aDefinitionThatCannotBeReadIsRefused(String definition) {
        refusal(definition);
        assertFalse(notifiesNothing(definition));
    }

    /** The configuration as the text member of a definition, as the AMP user guide writes one. */
    private static String config(String alertmanager) {
        StringBuilder definition = new StringBuilder("alertmanager_config: |\n");
        for (String line : alertmanager.split("\n")) {
            definition.append("  ").append(line).append('\n');
        }
        return definition.toString();
    }

    private static AwsException refusal(String definition) {
        AwsException refused = assertThrows(AwsException.class,
                () -> ApsAlertManagerDefinitionRules.require(definition.getBytes(StandardCharsets.UTF_8)), definition);
        assertEquals("ValidationException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        return refused;
    }

    private static boolean notifiesNothing(String definition) {
        return ApsAlertManagerDefinitionRules.notifiesNothing(definition.getBytes(StandardCharsets.UTF_8));
    }
}
