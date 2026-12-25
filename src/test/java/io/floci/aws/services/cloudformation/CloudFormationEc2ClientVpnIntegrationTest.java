package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.ec2.Ec2ClientVpnService;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.ClientVpnEndpoint;
import io.floci.aws.services.ec2.model.ClientVpnEndpoint.AuthorizationRule;
import io.floci.aws.services.ec2.model.ClientVpnEndpoint.Route;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A Client VPN endpoint of a stack with its subnet, route and authorization rule, and who may change them. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationEc2ClientVpnIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGION = "us-east-1";
    private static final String CERTIFICATE =
            "arn:aws:acm:us-east-1:000000000000:certificate/11111111-2222-3333-4444-555555555555";
    private static final String OLD = """
            "Description": "old", "DnsServers": ["10.0.0.2"], "SplitTunnel": true, "VpnPort": 1194,
            "SessionTimeoutHours": 8, "ClientLoginBannerOptions": {"Enabled": true, "BannerText": "Hello"},""";
    private static final String NEW = "\"Description\": \"new\",";
    private static final String EVERYONE = "\"AuthorizeAllGroups\": true";

    @Inject
    Ec2ClientVpnService clientVpn;

    @Inject
    Ec2Service ec2;

    @Test
    void anEndpointChangesInPlaceAndWhatBelongsToItIsReplaced() {
        deploy("CreateStack", root, template(OLD, "10.1.0.0/16", EVERYONE, ""), "CREATE_COMPLETE");
        ClientVpnEndpoint made = endpoint();
        String id = made.getClientVpnEndpointId();
        assertOld(id);
        assertEquals(Map.of("Owner", "one"), inAccount(() -> ec2.resourceTags(REGION, id)).stream()
                .filter(tag -> !Ec2Service.isAwsTagKey(tag.getKey()))
                .collect(Collectors.toMap(Tag::getKey, Tag::getValue)));
        String association = made.getTargetNetworks().getFirst().getAssociationId();
        assertThat(cfn("DescribeStacks", root).when().post("/").then().statusCode(200).extract().asString(),
                containsString("<OutputValue>" + association + "</OutputValue>"));

        String group = "\"AccessGroupId\": \"admins\"";
        deploy("UpdateStack", root, template(NEW, "10.2.0.0/16", group,
                CfnStackWaits.failingResourceAfter("Route")), "UPDATE_ROLLBACK_COMPLETE");
        assertOld(id);

        deploy("UpdateStack", root, template(NEW, "10.2.0.0/16", group, ""), "UPDATE_COMPLETE");
        ClientVpnEndpoint changed = endpoint();
        assertEquals(id, changed.getClientVpnEndpointId());
        assertEquals("new", changed.getDescription());
        assertEquals(List.of(), changed.getDnsServers());
        assertFalse(changed.isSplitTunnel());
        assertEquals(443, changed.getVpnPort());
        assertEquals(24, changed.getSessionTimeoutHours());
        assertTrue(changed.isClientLoginBannerEnabled(), "no page says what dropping it does");
        assertEquals(List.of("10.2.0.0/16"), added(changed));
        AuthorizationRule rule = changed.getAuthorizationRules().getFirst();
        assertEquals("admins", rule.getGroupId());
        assertEquals(1, changed.getAuthorizationRules().size());

        deleteStack(root);
        assertEquals(List.of(), inAccount(() -> clientVpn.describeEndpoints(REGION, List.of())));
    }

    /** Such an endpoint has only the tags that CloudFormation gives it, and its schema requires a list of them. */
    @Test
    void anEndpointWithoutTagsOfItsOwnIsMadeRolledBackAndChanged() {
        Set<String> own = Set.of("aws:cloudformation:stack-name", "aws:cloudformation:stack-id",
                "aws:cloudformation:logical-id");
        deploy("CreateStack", root, untagged(template(OLD, "10.1.0.0/16", EVERYONE, "")), "CREATE_COMPLETE");
        String id = endpoint().getClientVpnEndpointId();
        assertEquals(own, tagKeys(id));

        deploy("UpdateStack", root, untagged(template(NEW, "10.2.0.0/16", EVERYONE,
                CfnStackWaits.failingResourceAfter("Route"))), "UPDATE_ROLLBACK_COMPLETE");
        assertOld(id);
        assertEquals(own, tagKeys(id));

        deploy("UpdateStack", root, untagged(template(NEW, "10.2.0.0/16", EVERYONE, "")), "UPDATE_COMPLETE");
        assertEquals(id, endpoint().getClientVpnEndpointId());
        assertEquals("new", endpoint().getDescription());
        assertEquals(own, tagKeys(id));
    }

    @Test
    void anEndpointIsOpenedAndChangedOnlyByWhoMayDoItToThatOne() {
        deploy("CreateStack", root, template(OLD, "10.1.0.0/16", EVERYONE, ""), "CREATE_COMPLETE");
        String arn = "arn:aws:ec2:us-east-1:" + account + ":client-vpn-endpoint/" + endpoint().getClientVpnEndpointId();
        String certificate = statement("Allow", "ec2:ModifyClientVpnEndpoint", CERTIFICATE);
        String vpc = statement("Allow", "ec2:ModifyClientVpnEndpoint", "arn:aws:ec2:us-east-1:" + account + ":vpc/*");
        String modify = statement("Allow", "ec2:ModifyClientVpnEndpoint", arn);
        assertRefused(caller(STACKS_ONLY, certificate, vpc,
                        statement("Allow", "ec2:ModifyClientVpnEndpoint", arn + "0")),
                template(NEW, "10.1.0.0/16", EVERYONE, ""), "ec2:ModifyClientVpnEndpoint");
        deploy("UpdateStack", caller(STACKS_ONLY, certificate, vpc, modify), template(NEW, "10.1.0.0/16", EVERYONE, ""),
                "UPDATE_COMPLETE");
        assertRefused(caller(STACKS_ONLY, statement("Allow", "ec2:AuthorizeClientVpnIngress", arn + "0")),
                template(NEW, "10.1.0.0/16", "\"AccessGroupId\": \"admins\"", ""), "ec2:AuthorizeClientVpnIngress");
        assertTrue(endpoint().getAuthorizationRules().getFirst().isAccessAll());
    }

    private void assertRefused(Map<String, String> caller, String template, String action) {
        deploy("UpdateStack", caller, template, "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + action));
    }

    private void assertOld(String id) {
        ClientVpnEndpoint endpoint = endpoint();
        assertEquals(id, endpoint.getClientVpnEndpointId());
        assertEquals("old", endpoint.getDescription());
        assertEquals(List.of("10.0.0.2"), endpoint.getDnsServers());
        assertTrue(endpoint.isSplitTunnel());
        assertEquals(1194, endpoint.getVpnPort());
        assertEquals(8, endpoint.getSessionTimeoutHours());
        assertEquals("Hello", endpoint.getClientLoginBannerText());
        assertEquals(1, endpoint.getTargetNetworks().size());
        assertEquals(List.of("10.1.0.0/16"), added(endpoint));
        assertEquals(1, endpoint.getAuthorizationRules().size());
        assertTrue(endpoint.getAuthorizationRules().getFirst().isAccessAll());
    }

    private Set<String> tagKeys(String id) {
        return inAccount(() -> ec2.resourceTags(REGION, id)).stream().map(Tag::getKey).collect(Collectors.toSet());
    }

    /** {@code template} with no {@code TagSpecifications} for the endpoint. */
    private static String untagged(String template) {
        String untagged = template.replaceFirst("(?s),\\s*\"TagSpecifications\": .*?\\]\\}\\]", "");
        assertNotEquals(template, untagged);
        return untagged;
    }

    /** The routes that no association added. */
    private static List<String> added(ClientVpnEndpoint endpoint) {
        return endpoint.getRoutes().stream().filter(route -> "add-route".equals(route.getOrigin()))
                .map(Route::getDestinationCidr).toList();
    }

    private ClientVpnEndpoint endpoint() {
        return inAccount(() -> clientVpn.describeEndpoints(REGION, List.of())).getFirst();
    }

    private <T> T inAccount(Supplier<T> call) {
        return RequestScopes.callAs(account, REGION, call);
    }

    private static String template(String settings, String routed, String access, String more) {
        return """
                {"Resources": {
                  "Network": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.0.0.0/16"}},
                  "Subnet": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Network"},
                    "CidrBlock": "10.0.0.0/24"}},
                  "Endpoint": {"Type": "AWS::EC2::ClientVpnEndpoint", "Properties": {%s
                    "ClientCidrBlock": "10.100.0.0/22", "ServerCertificateArn": "%s",
                    "VpcId": {"Ref": "Network"}, "ConnectionLogOptions": {"Enabled": false},
                    "AuthenticationOptions": [{"Type": "certificate-authentication",
                      "MutualAuthentication": {"ClientRootCertificateChainArn": "%s"}}],
                    "TagSpecifications": [{"ResourceType": "client-vpn-endpoint",
                      "Tags": [{"Key": "Owner", "Value": "one"}]}]}},
                  "Association": {"Type": "AWS::EC2::ClientVpnTargetNetworkAssociation", "Properties": {
                    "ClientVpnEndpointId": {"Ref": "Endpoint"}, "SubnetId": {"Ref": "Subnet"}}},
                  "Route": {"Type": "AWS::EC2::ClientVpnRoute", "DependsOn": ["Association", "Rule"],
                    "Properties": {
                    "ClientVpnEndpointId": {"Ref": "Endpoint"}, "TargetVpcSubnetId": {"Ref": "Subnet"},
                    "DestinationCidrBlock": "%s"}},
                  "Rule": {"Type": "AWS::EC2::ClientVpnAuthorizationRule", "Properties": {
                    "ClientVpnEndpointId": {"Ref": "Endpoint"}, "TargetNetworkCidr": "10.0.0.0/16", %s}}%s},
                 "Outputs": {"Association": {"Value": {"Ref": "Association"}}}}"""
                .formatted(settings, CERTIFICATE, CERTIFICATE, routed, access, more);
    }
}
