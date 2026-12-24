package io.floci.aws.services.elbv2;

import io.floci.aws.config.SelfSignedTlsProfile;
import io.floci.aws.services.acm.AcmService;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.elbv2.ElbV2AuthenticateTestSupport.Reply;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.ParallelLocks;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.ResourceLock;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.elasticloadbalancingv2.ElasticLoadBalancingV2Client;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.AuthenticateCognitoActionConfig;
import software.amazon.awssdk.services.elasticloadbalancingv2.model.AuthenticateOidcActionConfig;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.elbv2.ElbV2AuthenticateTestSupport.query;
import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The sign-in actions of a listener and a rule a stack makes: a caller is sent to sign in as the template says, the
 * settings are the ones DescribeListeners and DescribeRules answer, and the client secret is in no answer.
 */
@QuarkusTest
@TestProfile(SelfSignedTlsProfile.class)
@ResourceLock(ParallelLocks.PORTS)
class ElbV2AuthenticateStackIntegrationTest {

    /** What {@link #GIVEN_SECRET} makes: a text the template does not hold, so an answer with it shows the setting. */
    private static final String SECRET = "stack-oidc-client-secret";
    private static final String GIVEN_SECRET =
            "\"ClientSecret\": {\"Fn::Join\": [\"-\", [\"stack\", \"oidc\", \"client\", \"secret\"]]}";
    private static final String KEPT_SECRET = "\"UseExistingClientSecret\": true";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-elbv2-sign-in");

    @Inject
    AcmService acmService;

    @Inject
    ElbV2Service elbV2Service;

    @ConfigProperty(name = "floci.tls.https-port")
    int port;

    @Test
    void aStacksListenerAndRuleSignUsersInAsTheTemplateSays() throws Exception {
        CertificateGenerator.GeneratedCertificate certificate = new CertificateGenerator()
                .generateSelfSignedCertificate("sign-in.example.test", List.of(), KeyAlgorithm.RSA_2048);
        String certificateArn = acmService.importCertificate(certificate.certificatePem(),
                certificate.privateKeyPem(), null, null, Map.of(), "us-east-1").getArn();

        Stack created = stack.create(template(certificateArn, GIVEN_SECRET, "openid email", false));
        String dns = output(created, "Dns");
        String listener = output(created, "Listener");
        String rule = output(created, "Rule");
        String client = output(created, "Client");

        Reply atProvider = ElbV2AuthenticateTestSupport.send(port, dns, "/app");
        assertEquals(302, atProvider.status());
        assertTrue(atProvider.header("location").startsWith("https://login.example.test/authorize?"),
                atProvider.header("location"));
        assertEquals("oidc-client", query(atProvider.header("location")).get("client_id"));
        assertEquals("openid email", query(atProvider.header("location")).get("scope"));
        assertEquals("login", query(atProvider.header("location")).get("prompt"));
        Reply atCognito = ElbV2AuthenticateTestSupport.send(port, dns, "/other");
        assertEquals(302, atCognito.status());
        assertTrue(URI.create(atCognito.header("location")).getPath().endsWith("/oauth2/authorize"),
                atCognito.header("location"));
        assertEquals(client, query(atCognito.header("location")).get("client_id"));

        AuthenticateOidcActionConfig oidc = oidc(rule);
        assertEquals("https://login.example.test", oidc.issuer());
        assertEquals("https://login.example.test/token", oidc.tokenEndpoint());
        assertEquals("https://login.example.test/userinfo", oidc.userInfoEndpoint());
        assertEquals("StackCookie", oidc.sessionCookieName());
        assertEquals(3600, oidc.sessionTimeout());
        assertEquals("authenticate", oidc.onUnauthenticatedRequestAsString());
        assertNull(oidc.clientSecret());
        AuthenticateCognitoActionConfig pools = elb().describeListeners(request -> request.listenerArns(listener))
                .listeners().getFirst().defaultActions().getFirst().authenticateCognitoConfig();
        assertEquals(output(created, "Pool"), pools.userPoolArn());
        assertEquals(client, pools.userPoolClientId());
        assertEquals("alb-domain", pools.userPoolDomain());
        assertEquals("AWSELBAuthSessionCookie", pools.sessionCookieName());
        assertEquals("openid", pools.scope());
        assertEquals(604800, pools.sessionTimeout());
        assertEquals(SECRET, storedSecret(rule));

        stack.update(template(certificateArn, "\"ClientSecret\": \"other\"", "openid phone", true),
                "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("openid email", oidc(rule).scope());
        assertEquals(SECRET, storedSecret(rule), "the secret the rolled back update replaced");

        stack.update(template(certificateArn, KEPT_SECRET, "openid", false), "UPDATE_COMPLETE");
        assertEquals("openid", oidc(rule).scope());
        assertEquals(SECRET, storedSecret(rule), "the secret the update asks to keep");

        for (String action : List.of("DescribeStacks", "DescribeStackEvents", "DescribeStackResources",
                "GetTemplate")) {
            String answer = given().formParam("Action", action).formParam("StackName", stack.name())
                    .header("Authorization",
                            "AWS4-HMAC-SHA256 Credential=test/20261224/us-east-1/cloudformation/aws4_request")
                    .post("/").then().statusCode(200).extract().asString();
            assertFalse(answer.contains(SECRET), action);
        }
    }

    private ElasticLoadBalancingV2Client elb() {
        return stack.client(ElasticLoadBalancingV2Client.builder());
    }

    private AuthenticateOidcActionConfig oidc(String ruleArn) {
        return elb().describeRules(request -> request.ruleArns(ruleArn)).rules().getFirst()
                .actions().getFirst().authenticateOidcConfig();
    }

    private String storedSecret(String ruleArn) {
        return elbV2Service.describeRules("us-east-1", null, List.of(ruleArn)).getFirst()
                .getActions().getFirst().getOidcClientSecret();
    }

    private String template(String certificate, String secret, String scope, boolean laterFails) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.98.0.0/16"}},
                  "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.98.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.98.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "Lb": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer",
                    "Properties": {"Subnets": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}]}},
                  "Pool": {"Type": "AWS::Cognito::UserPool"},
                  "Client": {"Type": "AWS::Cognito::UserPoolClient", "Properties": {"UserPoolId": {"Ref": "Pool"}}},
                  "Https": {"Type": "AWS::ElasticLoadBalancingV2::Listener",
                    "Properties": {"LoadBalancerArn": {"Ref": "Lb"}, "Port": %d, "Protocol": "HTTPS",
                      "Certificates": [{"CertificateArn": "%s"}],
                      "DefaultActions": [
                        {"Type": "authenticate-cognito", "Order": 1, "AuthenticateCognitoConfig": {
                          "UserPoolArn": {"Fn::GetAtt": ["Pool", "Arn"]}, "UserPoolClientId": {"Ref": "Client"},
                          "UserPoolDomain": "alb-domain"}},
                        {"Type": "fixed-response", "Order": 2, "FixedResponseConfig": {"StatusCode": "200"}}]}},
                  "Rule": {"Type": "AWS::ElasticLoadBalancingV2::ListenerRule",
                    "Properties": {"ListenerArn": {"Ref": "Https"}, "Priority": 10,
                      "Conditions": [{"Field": "path-pattern", "PathPatternConfig": {"Values": ["/app*"]}}],
                      "Actions": [
                        {"Type": "authenticate-oidc", "Order": 1, "AuthenticateOidcConfig": {
                          "Issuer": "https://login.example.test",
                          "AuthorizationEndpoint": "https://login.example.test/authorize",
                          "TokenEndpoint": "https://login.example.test/token",
                          "UserInfoEndpoint": "https://login.example.test/userinfo",
                          "ClientId": "oidc-client", %s, "Scope": "%s",
                          "SessionCookieName": "StackCookie", "SessionTimeout": "3600",
                          "OnUnauthenticatedRequest": "authenticate",
                          "AuthenticationRequestExtraParams": {"prompt": "login"}}},
                        {"Type": "fixed-response", "Order": 2, "FixedResponseConfig": {"StatusCode": "200"}}]}}
                  %s
                }, "Outputs": {"Dns": {"Value": {"Fn::GetAtt": ["Lb", "DNSName"]}},
                  "Listener": {"Value": {"Ref": "Https"}}, "Rule": {"Value": {"Ref": "Rule"}},
                  "Pool": {"Value": {"Fn::GetAtt": ["Pool", "Arn"]}}, "Client": {"Value": {"Ref": "Client"}}}}
                """.formatted(port, certificate, secret, scope,
                laterFails ? CfnStackWaits.failingResourceAfter("Rule") : "");
    }
}
