package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A failed update of a stack's listener or rule that did not replace it leaves it as it was, its secret included. */
@QuarkusTest
class CloudFormationElbV2ListenerRollbackIntegrationTest {

    private static final String MAX_AGE = "routing.http.response.access_control_max_age.header_value";
    private static final String REGION = "us-east-1";
    private static final String SECRET = "listener-rollback-secret";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    /** Declared before the stack, so its deletes run after the stack's: a listener still using one refuses it. */
    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-elbv2-listener-rollback");

    @Inject
    ElbV2Service elb;

    @Inject
    AcmService acm;

    private String certificate;
    private String otherCertificate;
    private String extraCertificate;

    @BeforeEach
    void requestCertificates() {
        certificate = certificate();
        otherCertificate = certificate();
        extraCertificate = certificate();
    }

    // Catches: the stack ended in UPDATE_ROLLBACK_FAILED with the listener as the update left it.
    @Test
    void aLaterFailureGivesTheListenerBackAsItWas() {
        String listener = output(stack.create(template(signIn(certificate, SECRET, "openid email"), "a", "120", false)),
                "Listener");
        Map<String, Object> before = stored(listener);
        assertTrue(before.toString().contains(SECRET), "the comparison covers the stored secret");

        stack.update(template(signIn(otherCertificate, "other", "openid"), "b", "200", true),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(before, stored(listener));

        // From HTTPS to HTTP the listener also loses its SSL policy and all of its certificates.
        stack.update(template(plain(), "b", null, true), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(before, stored(listener));

        String events = stack.client(CloudFormationClient.builder())
                .describeStackEvents(request -> request.stackName(stack.name())).toString();
        assertFalse(events.contains(SECRET), events);
    }

    // Catches: a listener changed before its own attributes were refused kept the change in a stack that said it had
    // rolled back.
    @Test
    void aListenerWhoseOwnAttributesAreRefusedIsGivenBackAsItWas() {
        String listener = output(stack.create(template(signIn(certificate, SECRET, "openid email"), "a", "120", false)),
                "Listener");
        Map<String, Object> before = stored(listener);

        String refused = template(plain(), "b", "120", false).replace(MAX_AGE, "tcp.idle_timeout.seconds");
        stack.update(refused, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(before, stored(listener));
    }

    // Catches: a template that only asks to keep the secret, written again, kept the secret of the failed update.
    @Test
    void aRuleGetsBackTheSecretItsTemplateOnlyAsksToKeep() {
        String listener = output(stack.create(withRule(secret("rule-secret"), "openid email", false)), "Listener");
        stack.update(withRule("\"UseExistingClientSecret\": true", "openid email", false), "UPDATE_COMPLETE");
        Map<String, Object> before = stored(listener);
        assertTrue(before.toString().contains("rule-secret"), "the comparison covers the stored secret");

        stack.update(withRule(secret("other"), "openid", true), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(before, stored(listener));
    }

    /** The listener, its rules and its tags, as they are stored. */
    private Map<String, Object> stored(String listener) {
        return Map.of("listener", MAPPER.valueToTree(elb.describeListeners(REGION, null, List.of(listener))),
                "rules", MAPPER.valueToTree(elb.describeRules(REGION, listener, null)),
                "tags", elb.describeTags(List.of(listener)));
    }

    /** An ACM certificate, deleted after the test. */
    private String certificate() {
        String name = "listener-rollback-" + Long.toString(System.nanoTime(), 36) + ".example.com";
        String arn = acm.requestCertificate(name, null, null, null, null, null, null, Map.of(), REGION)
                .getArn();
        cleanup.register(() -> acm.deleteCertificate(arn, REGION));
        return arn;
    }

    private static String signIn(String certificate, String secret, String scope) {
        return """
                "Protocol": "HTTPS", "Port": 443, "SslPolicy": "ELBSecurityPolicy-TLS13-1-2-2021-06",
                "Certificates": [{"CertificateArn": "%s"}],
                "DefaultActions": %s""".formatted(certificate, signInActions(secret(secret), scope));
    }

    private static String secret(String value) {
        return "\"ClientSecret\": \"" + value + "\"";
    }

    private static String signInActions(String secret, String scope) {
        return """
                [{"Type": "authenticate-oidc", "Order": 1, "AuthenticateOidcConfig": {
                    "Issuer": "https://login.example.test",
                    "AuthorizationEndpoint": "https://login.example.test/authorize",
                    "TokenEndpoint": "https://login.example.test/token",
                    "UserInfoEndpoint": "https://login.example.test/userinfo",
                    "ClientId": "client", %s, "Scope": "%s"}},
                  {"Type": "fixed-response", "Order": 2, "FixedResponseConfig": {"StatusCode": "200"}}]"""
                .formatted(secret, scope);
    }

    /** The template of a listener that stays as it is, with a rule that sends its callers to sign in. */
    private String withRule(String secret, String scope, boolean laterFails) {
        String rule = """
                "Rule": {"Type": "AWS::ElasticLoadBalancingV2::ListenerRule", "Properties": {
                    "ListenerArn": {"Ref": "Listener"}, "Priority": 1,
                    "Conditions": [{"Field": "path-pattern", "Values": ["/a"]}], "Actions": %s}}%s,
                  "Extra":""".formatted(signInActions(secret, scope),
                laterFails ? CfnStackWaits.failingResourceAfter("Rule") : "");
        return template(signIn(certificate, SECRET, "openid"), "a", "120", false).replace("\"Extra\":", rule);
    }

    private static String plain() {
        return """
                "Protocol": "HTTP", "Port": 8081,
                "DefaultActions": [{"Type": "fixed-response", "FixedResponseConfig": {"StatusCode": "404"}}]""";
    }

    private String template(String settings, String team, String maxAge, boolean laterFails) {
        String attributes = maxAge == null ? "" : """
                "ListenerAttributes": [{"Key": "%s", "Value": "%s"}],""".formatted(MAX_AGE, maxAge);
        return """
                {"Resources": {
                  "Alb": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer", "Properties": {
                    "Subnets": ["%s", "%s"]}},
                  "Listener": {"Type": "AWS::ElasticLoadBalancingV2::Listener", "Properties": {
                    "LoadBalancerArn": {"Ref": "Alb"}, "Tags": [{"Key": "team", "Value": "%s"}], %s
                    %s}},
                  "Extra": {"Type": "AWS::ElasticLoadBalancingV2::ListenerCertificate", "Properties": {
                    "ListenerArn": {"Ref": "Listener"}, "Certificates": [{"CertificateArn": "%s"}]}}
                  %s
                }, "Outputs": {"Listener": {"Value": {"Ref": "Listener"}}}}
                """.formatted(Ec2Service.defaultSubnetId(REGION, "a", "000000000000"),
                Ec2Service.defaultSubnetId(REGION, "b", "000000000000"), team, attributes, settings, extraCertificate,
                laterFails ? CfnStackWaits.failingResourceAfter("Listener") : "");
    }
}
