package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnHandlerAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.services.elbv2.model.SubnetAddresses;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mockito;
import org.mockito.stubbing.Stubber;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The ELBv2 CFN provisioner in isolation: one mocked service, no Quarkus boot.
 * {@code CloudFormationIntegrationTest} covers the four types end to end.
 */
class ElbV2CfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String LB_ARN =
            "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/web/50dc6c495c0c9188";
    private static final String TG_ARN =
            "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/web-tg/73e2d6bc24d8a067";
    private static final String LISTENER_ARN =
            "arn:aws:elasticloadbalancing:us-east-1:000000000000:listener/app/web/50dc6c495c0c9188/f2f7dc8efc522ab2";
    private static final String RULE_ARN = LISTENER_ARN.replace(":listener/", ":listener-rule/") + "/9683b2d02a6cabee";

    private static final String HEALTH_SNAPSHOT = "__FlociTargetGroupHealthUpdateSnapshot";
    private static final String TAG_KEYS = "__FlociElbV2TagKeys";
    private static final String TAGS_SNAPSHOT = "__FlociElbV2TagsUpdateSnapshot";
    private static final String PRIOR_TEAM_TAG =
            "{\"touched\":[\"team\"],\"tags\":{\"team\":\"a\"},\"tagKeys\":null}";

    private static final List<String> TWO_SUBNETS = List.of("subnet-1", "subnet-2");
    private static final String DECLARED_TARGETS = "__FlociTargetGroupTargets";
    private static final String DECLARED_TARGETS_PRIOR = "__FlociTargetGroupTargetsPrior";
    private static final String TARGETS_SNAPSHOT = CfnRollback.TARGET_GROUP_TARGETS_UPDATE_SNAPSHOT_ATTR;
    

    private final ElbV2Service elb = mock(ElbV2Service.class);
    private final ElbV2CfnProvisioner provisioner = new ElbV2CfnProvisioner(elb, CfnResourceAccesses.unchecked());
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    /** The target group the Targets tests provision: on port 80, nothing registered until a test registers targets. */
    private final TargetGroup group = targetGroupOnPort80();
    /** The stack resource the target group tests provision. */
    private final StackResource tgResource = resource("AWS::ElasticLoadBalancingV2::TargetGroup", "Tg");
    /** The previous resource the engine restores when a target group update fails. */
    private final StackResource restored = new StackResource();

    private final TargetGroup healthGroup = targetGroup("web-tg");
    private final StackResource healthResource = resource("AWS::ElasticLoadBalancingV2::TargetGroup", "Group");

    @BeforeEach
    void defaultListenerLoadBalancer() {
        LoadBalancer lb = new LoadBalancer();
        lb.setType("application");
        when(elb.describeLoadBalancers(eq(REGION), anyList(), isNull(), isNull(), isNull()))
                .thenReturn(List.of(lb));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void gatewayListenerLeavesProtocolAndPortUnset(boolean update) {
        LoadBalancer lb = new LoadBalancer();
        lb.setType("gateway");
        when(elb.describeLoadBalancers(REGION, List.of(LB_ARN), null, null, null)).thenReturn(List.of(lb));
        if (update) {
            when(elb.describeListeners(REGION, null, List.of(LISTENER_ARN))).thenReturn(List.of(listener(LB_ARN)));
            when(elb.modifyListener(eq(REGION), eq(LISTENER_ARN), isNull(), isNull(), isNull(),
                    anyList(), anyList(), isNull(), isNull())).thenReturn(listener(LB_ARN));
        } else {
            when(elb.createListener(eq(REGION), eq(LB_ARN), isNull(), isNull(), isNull(),
                    anyList(), anyList(), isNull(), isNull(), eq(Map.of()))).thenReturn(listener(LB_ARN));
        }
        StackResource resource = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");

        provisioner.provision(resource, mapper.createObjectNode().put("LoadBalancerArn", LB_ARN),
                ctx(update ? LISTENER_ARN : null));

        assertEquals(LISTENER_ARN, resource.getPhysicalId());
        assertEquals(LISTENER_ARN, resource.getAttributes().get("ListenerArn"));
        if (update) {
            verify(elb).modifyListener(eq(REGION), eq(LISTENER_ARN), isNull(), isNull(), isNull(),
                    anyList(), anyList(), isNull(), isNull());
        } else {
            verify(elb).createListener(eq(REGION), eq(LB_ARN), isNull(), isNull(), isNull(),
                    anyList(), anyList(), isNull(), isNull(), eq(Map.of()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"HTTP", ""})
    void gatewayListenerPassesExplicitProtocolToService(String protocol) {
        LoadBalancer lb = new LoadBalancer();
        lb.setType("gateway");
        when(elb.describeLoadBalancers(REGION, List.of(LB_ARN), null, null, null)).thenReturn(List.of(lb));
        when(elb.createListener(eq(REGION), eq(LB_ARN), eq(protocol), isNull(), isNull(),
                anyList(), anyList(), isNull(), isNull(), eq(Map.of()))).thenReturn(listener(LB_ARN));
        StackResource resource = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");

        provisioner.provision(resource, mapper.createObjectNode().put("LoadBalancerArn", LB_ARN)
                .put("Protocol", protocol), ctx());

        verify(elb).createListener(eq(REGION), eq(LB_ARN), eq(protocol), isNull(), isNull(),
                anyList(), anyList(), isNull(), isNull(), eq(Map.of()));
    }

    private ProvisionContext ctx() {
        return ctx(null);
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.omitNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        // resolveStringList delegates to the real engine method; for the literal arrays these
        // tests use it just walks the array and calls resolve(...) per element, stubbed above.
        when(engine.resolveStringList(any())).thenCallRealMethod();
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", priorPhysicalId);
    }

    private StackResource update(StackResource r, String priorId, JsonNode props) {
        r.setPhysicalId(priorId);
        return ProvisionContexts.provisionUpdate(provisioner, r, props, ctx(priorId));
    }

    /** Load balancer properties given Subnets, which CreateLoadBalancer requires of every type. */
    private static ObjectNode onTwoSubnets(ObjectNode props) {
        ArrayNode subnets = props.putArray("Subnets");
        TWO_SUBNETS.forEach(subnets::add);
        return props;
    }

    private StackResource resource(String type, String logicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private LoadBalancer loadBalancer(String name) {
        LoadBalancer lb = new LoadBalancer();
        lb.setLoadBalancerName(name);
        lb.setLoadBalancerArn(LB_ARN);
        lb.setDnsName(name + "-123.us-east-1.elb.amazonaws.com");
        lb.setCanonicalHostedZoneId("Z35SXDOTRQ7X7K");
        return lb;
    }

    private TargetGroup targetGroup(String name) {
        TargetGroup tg = new TargetGroup();
        tg.setTargetGroupName(name);
        tg.setTargetGroupArn(TG_ARN);
        return tg;
    }

    private Listener listener(String lbArn) {
        Listener l = new Listener();
        // A listener under another balancer is a different listener with its own ARN.
        l.setListenerArn(lbArn.equals(LB_ARN) ? LISTENER_ARN : LISTENER_ARN.replace("/web/", "/other/"));
        l.setLoadBalancerArn(lbArn);
        return l;
    }

    private Rule rule(String listenerArn) {
        Rule rule = new Rule();
        rule.setRuleArn(listenerArn.equals(LISTENER_ARN) ? RULE_ARN : RULE_ARN.replace("/web/", "/other/"));
        rule.setListenerArn(listenerArn);
        rule.setPriority("1");
        rule.setDefault(false);
        return rule;
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"Targets\":{}}", "{\"Targets\":[{}]}",
            "{\"Targets\":[{\"Id\":[],\"Port\":8080}]}",
            "{\"Targets\":[{\"Id\":\"i-1\",\"Port\":\"not-a-port\"}]}"})
    void malformedTargetModelsFailBeforeAnyServiceMutation(String json) throws Exception {
        when(anyCreateTargetGroup(elb)).thenReturn(group);
        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(tgResource, mapper.readTree(json), ctx()));
        assertEquals(400, failure.getHttpStatus());
        anyCreateTargetGroup(verify(elb, never()));
        verify(elb, never()).registerTargets(any(), any(), any());
    }

    @Test
    void aModeledTargetConvertsItsTextPortAndRetainsItsZone() throws Exception {
        when(anyCreateTargetGroup(elb)).thenReturn(group);
        provisioner.provision(tgResource, mapper.readTree("""
                {"Targets":[{"Id":"i-123","Port":"8080","AvailabilityZone":"all"}]}
                """), ctx());
        assertEquals(List.of("i-123:8080:all"), registeredBy(1));
    }

    @Test
    void declaresTheFiveTypes() {
        assertEquals(Set.of("AWS::ElasticLoadBalancingV2::LoadBalancer", "AWS::ElasticLoadBalancingV2::TargetGroup",
                "AWS::ElasticLoadBalancingV2::Listener", "AWS::ElasticLoadBalancingV2::ListenerRule",
                "AWS::ElasticLoadBalancingV2::ListenerCertificate"), provisioner.resourceTypes());
    }

    @Test
    void loadBalancerExposesExactlyTheDocumentedAttributes() {
        LoadBalancer balancer = loadBalancerOn("web", "subnet-1", "subnet-2");
        balancer.setSecurityGroups(List.of("sg-1", "sg-2"));
        when(elb.createLoadBalancer(eq(REGION), eq("web"), eq("internet-facing"), eq("application"), isNull(),
                eq(List.of("subnet-1", "subnet-2")), eq(List.of("sg-1")), eq(Map.of("env", "test")), anyMap()))
                .thenReturn(balancer);
        ObjectNode props = mapper.createObjectNode().put("Name", "web").put("Scheme", "internet-facing")
                .put("Type", "application");
        props.putArray("Subnets").add("subnet-1").add("subnet-2");
        props.putArray("SecurityGroups").add("sg-1");
        props.putArray("Tags").addObject().put("Key", "env").put("Value", "test");

        StackResource r = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        provisioner.provision(r, props, ctx());

        assertEquals(LB_ARN, r.getPhysicalId());
        // Fn::GetAtt resolves no __Floci key, so those are the hidden bookkeeping, not attributes.
        assertEquals(Set.of("LoadBalancerArn", "DNSName", "CanonicalHostedZoneID", "LoadBalancerName",
                "LoadBalancerFullName", "SecurityGroups"), r.getAttributes().keySet().stream()
                .filter(key -> !key.startsWith("__Floci")).collect(Collectors.toSet()));
        assertEquals("app/web/50dc6c495c0c9188", r.getAttributes().get("LoadBalancerFullName"));
        assertEquals("web", r.getAttributes().get("LoadBalancerName"));
        assertEquals("Z35SXDOTRQ7X7K", r.getAttributes().get("CanonicalHostedZoneID"));
        assertEquals("sg-1,sg-2", r.getAttributes().get("SecurityGroups"));
    }

    @Test
    void anUnnamedLoadBalancerGetsAnElbSafeNameAndKeepsItOnUpdate() {
        when(elb.createLoadBalancer(eq(REGION), anyString(), isNull(), isNull(), isNull(), eq(TWO_SUBNETS), anyList(),
                any(), anyMap()))
                .thenAnswer(inv -> loadBalancer(inv.getArgument(1)));
        StackResource created = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb_With_Underscores");
        provisioner.provision(created, onTwoSubnets(mapper.createObjectNode()), ctx());
        String generated = created.getAttributes().get("LoadBalancerName");
        // 32 characters at most, [A-Za-z0-9-] only, so the underscores are stripped and the
        // descriptive part is cut to make room for the 8-character suffix.
        assertTrue(generated.matches("[A-Za-z0-9-]{1,32}"), generated);
        assertTrue(generated.startsWith("my-stack-AlbWithUndersc-"), generated);

        StackResource updated = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb_With_Underscores");
        updated.getAttributes().put("LoadBalancerName", generated);
        provisioner.provision(updated, onTwoSubnets(mapper.createObjectNode()), ctx(LB_ARN));

        verify(elb, Mockito.times(2)).createLoadBalancer(eq(REGION), eq(generated), isNull(), isNull(),
                isNull(), eq(TWO_SUBNETS), anyList(), any(), anyMap());
    }

    @Test
    void theLoadBalancerTheResourceHasUnderTheNameIsKept() {
        when(elb.createLoadBalancer(eq(REGION), eq("web"), isNull(), isNull(), isNull(), anyList(), anyList(),
                any(), anyMap()))
                .thenThrow(new AwsException("DuplicateLoadBalancerName", "exists", 400));
        when(elb.describeLoadBalancers(REGION, null, List.of("web"), null, null)).thenReturn(List.of(loadBalancer("web")));

        StackResource r = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        provisioner.provision(r, mapper.createObjectNode().put("Name", "web"), ctx(LB_ARN));

        assertEquals(LB_ARN, r.getPhysicalId());
    }

    @Test
    void targetGroupParsesHealthCheckAndMatcherAndExposesLoadBalancerArns() {
        TargetGroup tg = targetGroup("web-tg");
        tg.setLoadBalancerArns(List.of(LB_ARN));
        when(elb.createTargetGroup(eq(REGION), eq("web-tg"), eq("HTTP"), eq("HTTP1"), eq(8080), eq("vpc-1"), eq("ip"),
                eq("HTTP"), eq("traffic-port"), eq(true), eq("/health"), eq(15), eq(5), eq(2), eq(3), eq("200-299"),
                isNull(), isNull(), eq(Map.of()))).thenReturn(tg);
        ObjectNode props = mapper.createObjectNode().put("Name", "web-tg").put("Protocol", "HTTP")
                .put("ProtocolVersion", "HTTP1").put("Port", "8080").put("VpcId", "vpc-1").put("TargetType", "ip")
                .put("HealthCheckProtocol", "HTTP").put("HealthCheckPort", "traffic-port").put("HealthCheckEnabled", "true")
                .put("HealthCheckPath", "/health").put("HealthCheckIntervalSeconds", "15")
                .put("HealthCheckTimeoutSeconds", "5").put("HealthyThresholdCount", "2").put("UnhealthyThresholdCount", "3");
        props.putObject("Matcher").put("HttpCode", "200-299");

        provisioner.provision(tgResource, props, ctx());

        assertEquals(TG_ARN, tgResource.getPhysicalId());
        assertEquals(Set.of("TargetGroupArn", "TargetGroupName", "TargetGroupFullName", "LoadBalancerArns",
                DECLARED_TARGETS, "__FlociElbV2TagKeys"), tgResource.getAttributes().keySet());
        assertEquals("targetgroup/web-tg/73e2d6bc24d8a067", tgResource.getAttributes().get("TargetGroupFullName"));
        assertEquals(mapper.valueToTree(List.of(LB_ARN)), loadBalancerArns(tgResource));
    }

    @Test
    void targetGroupLoadBalancerArnsResolveToAList() {
        TargetGroup tg = targetGroup("web-tg");
        when(elb.createTargetGroup(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(tg);
        ObjectNode props = mapper.createObjectNode().put("Name", "web-tg");

        provisioner.provision(tgResource, props, ctx());
        assertEquals(mapper.createArrayNode(), loadBalancerArns(tgResource));

        tg.setLoadBalancerArns(List.of(LB_ARN, LB_ARN + "-2"));
        provisioner.provision(tgResource, props, ctx());
        assertEquals(mapper.valueToTree(List.of(LB_ARN, LB_ARN + "-2")), loadBalancerArns(tgResource));
    }

    private JsonNode loadBalancerArns(StackResource group) {
        return provisioner.attributeValue(group.getResourceType(), "LoadBalancerArns",
                group.getAttributes().get("LoadBalancerArns"));
    }

    @Test
    void listenerDefaultsToHttp80AndParsesCertificatesAndForwardAction() {
        when(elb.createListener(eq(REGION), eq(LB_ARN), eq("HTTP"), eq(80), isNull(), eq(List.of("arn:aws:acm:cert")),
                anyList(), isNull(), isNull(), eq(Map.of()))).thenReturn(listener(LB_ARN));
        ObjectNode props = mapper.createObjectNode().put("LoadBalancerArn", LB_ARN);
        props.putArray("Certificates").addObject().put("CertificateArn", "arn:aws:acm:cert");
        ObjectNode action = props.putArray("DefaultActions").addObject().put("Type", "forward").put("Order", 1);
        action.putObject("ForwardConfig").putArray("TargetGroups").addObject().put("TargetGroupArn", TG_ARN).put("Weight", 7);

        StackResource r = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");
        provisioner.provision(r, props, ctx());

        assertEquals(LISTENER_ARN, r.getPhysicalId());
        assertEquals(Set.of("ListenerArn", TAG_KEYS), r.getAttributes().keySet());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Action>> actions = ArgumentCaptor.forClass(List.class);
        verify(elb).createListener(eq(REGION), eq(LB_ARN), eq("HTTP"), eq(80), isNull(), anyList(), actions.capture(),
                isNull(), isNull(), eq(Map.of()));
        Action parsed = actions.getValue().get(0);
        assertEquals("forward", parsed.getType());
        assertEquals(TG_ARN, parsed.getTargetGroups().get(0).getTargetGroupArn());
        assertEquals(7, parsed.getTargetGroups().get(0).getWeight());
    }

    @Test
    void anUnchangedListenerIsModifiedInPlace() {
        when(elb.describeListeners(REGION, null, List.of(LISTENER_ARN))).thenReturn(List.of(listener(LB_ARN)));
        when(elb.modifyListener(eq(REGION), eq(LISTENER_ARN), eq("HTTPS"), eq(443), eq("ELBSecurityPolicy-2016-08"),
                anyList(), anyList(), isNull(), isNull())).thenReturn(listener(LB_ARN));

        StackResource r = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");
        provisioner.provision(r, mapper.createObjectNode().put("LoadBalancerArn", LB_ARN).put("Protocol", "HTTPS")
                .put("Port", "443").put("SslPolicy", "ELBSecurityPolicy-2016-08"), ctx(LISTENER_ARN));

        assertEquals(LISTENER_ARN, r.getPhysicalId());
        verify(elb, never()).createListener(anyString(), anyString(), anyString(), anyInt(), any(), anyList(), anyList(),
                any(), any(), any());
    }

    @Test
    void aListenerMovedToAnotherLoadBalancerIsCreatedAsAReplacement() {
        String otherLb = LB_ARN.replace("/web/", "/other/");
        when(elb.describeListeners(REGION, null, List.of(LISTENER_ARN))).thenReturn(List.of(listener(LB_ARN)));
        when(elb.createListener(eq(REGION), eq(otherLb), eq("HTTP"), eq(80), isNull(), anyList(), anyList(), isNull(),
                isNull(), eq(Map.of()))).thenReturn(listener(otherLb));

        StackResource r = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");
        r = update(r, LISTENER_ARN, mapper.createObjectNode().put("LoadBalancerArn", otherLb));

        verify(elb, never()).modifyListener(anyString(), anyString(), anyString(), anyInt(), any(), anyList(), anyList(),
                any(), any());
        // The displaced listener outlives provision and is deleted by the committed-update cleanup.
        verify(elb, never()).deleteListener(anyString(), anyString());
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(LISTENER_ARN, provisioner.updateCleanupPhysicalId(r));

        UpdateCleanupResult cleanup = provisioner.completeUpdate(r);

        InOrder order = inOrder(elb);
        order.verify(elb).createListener(eq(REGION), eq(otherLb), eq("HTTP"), eq(80), isNull(), anyList(), anyList(),
                isNull(), isNull(), eq(Map.of()));
        order.verify(elb).deleteListener(REGION, LISTENER_ARN);
        assertEquals(new UpdateCleanupResult(true, true, LISTENER_ARN, 0, null), cleanup);
        provisioner.clearUpdate(r);
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aListenerRemovedOutOfBandIsCreatedAgain() {
        when(elb.describeListeners(REGION, null, List.of(LISTENER_ARN)))
                .thenThrow(new AwsException("ListenerNotFound", "gone", 400));
        when(elb.createListener(eq(REGION), eq(LB_ARN), eq("HTTP"), eq(80), isNull(), anyList(), anyList(), isNull(),
                isNull(), eq(Map.of()))).thenReturn(listener(LB_ARN));

        StackResource r = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");
        provisioner.provision(r, mapper.createObjectNode().put("LoadBalancerArn", LB_ARN), ctx(LISTENER_ARN));

        assertEquals(LISTENER_ARN, r.getPhysicalId());
    }

    private static final String USE_EXISTING_SECRET = "UseExistingClientSecret";

    /** A listener's properties with an authenticate-oidc action whose secret is {@code secret}, none when null. */
    private ObjectNode signInListener(String loadBalancerArn, String secret) {
        ObjectNode props = mapper.createObjectNode().put("LoadBalancerArn", loadBalancerArn);
        ObjectNode config = props.putArray("DefaultActions").addObject().put("Type", "authenticate-oidc")
                .putObject("AuthenticateOidcConfig").put("Issuer", "https://login").put("ClientId", "client")
                .put("AuthorizationEndpoint", "https://login/authorize").put("TokenEndpoint", "https://login/token")
                .put("UserInfoEndpoint", "https://login/userinfo");
        if (secret != null) {
            config.put("ClientSecret", secret);
        }
        return props;
    }

    private static ObjectNode oidcConfig(ObjectNode props) {
        return (ObjectNode) props.path("DefaultActions").path(0).path("AuthenticateOidcConfig");
    }

    @Test
    void aListenersOidcActionKeepsItsSettingsAndGetsTheDefaultsOfTheOthers() {
        when(elb.createListener(anyString(), anyString(), anyString(), anyInt(), any(), anyList(), anyList(), any(),
                any(), any())).thenReturn(listener(LB_ARN));
        ObjectNode props = signInListener(LB_ARN, "s3cret");
        oidcConfig(props).put("SessionTimeout", 60).put("OnUnauthenticatedRequest", "deny")
                .putObject("AuthenticationRequestExtraParams").put("prompt", "login");
        StackResource r = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");

        provisioner.provision(r, props, ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Action>> actions = ArgumentCaptor.forClass(List.class);
        verify(elb).createListener(anyString(), anyString(), anyString(), anyInt(), any(), anyList(),
                actions.capture(), any(), any(), any());
        Action oidc = actions.getValue().getFirst();
        assertEquals("https://login", oidc.getOidcIssuer());
        assertEquals("https://login/authorize", oidc.getOidcAuthorizationEndpoint());
        assertEquals("https://login/token", oidc.getOidcTokenEndpoint());
        assertEquals("https://login/userinfo", oidc.getOidcUserInfoEndpoint());
        assertEquals("client", oidc.getOidcClientId());
        assertEquals("s3cret", oidc.getOidcClientSecret());
        assertEquals(60, oidc.getOidcSessionTimeout());
        assertEquals("deny", oidc.getOidcOnUnauthenticatedRequest());
        assertEquals(Map.of("prompt", "login"), oidc.getOidcAuthenticationRequestExtraParams());
        assertEquals("openid", oidc.getOidcScope());
        assertEquals("AWSELBAuthSessionCookie", oidc.getOidcSessionCookieName());
        assertFalse(r.getAttributes().toString().contains("s3cret"), r.getAttributes().toString());
    }

    @Test
    void aSignInActionWithoutItsSettingsIsRefusedBeforeTheListenerOrRuleIsMade() {
        ObjectNode listener = mapper.createObjectNode().put("LoadBalancerArn", LB_ARN);
        listener.putArray("DefaultActions").addObject().put("Type", "authenticate-oidc");
        ObjectNode rule = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN).put("Priority", "10");
        rule.putArray("Actions").addObject().put("Type", "authenticate-cognito");

        assertRefused("Issuer is required.", "Listener", listener, ctx());
        assertRefused("ClientSecret is required.", "Listener", signInListener(LB_ARN, null), ctx());
        assertRefused("UserPoolArn is required.", "ListenerRule", rule, ctx());

        verify(elb, never()).createListener(anyString(), anyString(), anyString(), anyInt(), any(), anyList(),
                anyList(), any(), any(), any());
        verify(elb, never()).createRule(anyString(), anyString(), anyList(), anyInt(), anyList(), anyList(), any());
    }

    @Test
    void aChangedListenerKeepsItsClientSecretOnlyWhenTheTemplateAsksForIt() {
        Action stored = new Action();
        stored.setType("authenticate-oidc");
        stored.setOidcClientSecret("s3cret");
        Listener prior = listener(LB_ARN);
        prior.setDefaultActions(List.of(stored));
        when(elb.describeListeners(REGION, null, List.of(LISTENER_ARN))).thenReturn(List.of(prior));
        when(elb.modifyListener(anyString(), anyString(), anyString(), anyInt(), any(), anyList(), anyList(), any(), any()))
                .thenReturn(prior);

        assertRefused("ClientSecret is required unless UseExistingClientSecret is true.", "Listener",
                signInListener(LB_ARN, null), ctx(LISTENER_ARN));
        ObjectNode moved = signInListener(LB_ARN.replace("/web/", "/other/"), null);
        oidcConfig(moved).put(USE_EXISTING_SECRET, true);
        assertRefused("ClientSecret is required.", "Listener", moved, ctx(LISTENER_ARN));
        ObjectNode kept = signInListener(LB_ARN, null);
        oidcConfig(kept).put(USE_EXISTING_SECRET, true);
        provisioner.provision(resource("AWS::ElasticLoadBalancingV2::Listener", "Listener"), kept, ctx(LISTENER_ARN));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Action>> actions = ArgumentCaptor.forClass(List.class);
        verify(elb).modifyListener(anyString(), anyString(), anyString(), anyInt(), any(), anyList(),
                actions.capture(), any(), any());
        assertEquals("s3cret", actions.getValue().getFirst().getOidcClientSecret());
    }

    private void assertRefused(String message, String type, ObjectNode props, ProvisionContext ctx) {
        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::ElasticLoadBalancingV2::" + type, type), props, ctx));
        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
    }

    @Test
    void ruleParsesConditionsAndExposesRuleArnAndIsDefault() {
        when(elb.createRule(eq(REGION), eq(LISTENER_ARN), anyList(), eq(10), anyList(), anyList(), eq(Map.of())))
                .thenReturn(rule(LISTENER_ARN));
        ObjectNode props = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN).put("Priority", "10");
        ArrayNode conditions = props.putArray("Conditions");
        conditions.addObject().put("Field", "path-pattern").putObject("PathPatternConfig").putArray("Values").add("/api/*");
        ObjectNode header = conditions.addObject().put("Field", "http-header");
        header.putObject("HttpHeaderConfig").put("HttpHeaderName", "X-Env").putArray("Values").add("prod");
        conditions.addObject().put("Field", "query-string").putObject("QueryStringConfig").putArray("Values")
                .addObject().put("Key", "v").put("Value", "2");
        props.putArray("Actions").addObject().put("Type", "forward").put("TargetGroupArn", TG_ARN);

        StackResource r = resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule");
        provisioner.provision(r, props, ctx());

        assertEquals(RULE_ARN, r.getPhysicalId());
        assertEquals(Set.of("RuleArn", "IsDefault", TAG_KEYS), r.getAttributes().keySet());
        assertEquals("false", r.getAttributes().get("IsDefault"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<RuleCondition>> conds = ArgumentCaptor.forClass(List.class);
        verify(elb).createRule(eq(REGION), eq(LISTENER_ARN), conds.capture(), eq(10), anyList(), anyList(),
                eq(Map.of()));
        assertEquals(List.of("/api/*"), conds.getValue().get(0).getPathPatternValues());
        assertEquals("X-Env", conds.getValue().get(1).getHttpHeaderName());
        assertEquals("v", conds.getValue().get(2).getQueryStringValues().get(0).getKey());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void invalidRuleRegexIsRejectedBeforeCreateOrUpdate(boolean update) {
        when(elb.describeRules(REGION, null, List.of(RULE_ARN))).thenReturn(List.of(rule(LISTENER_ARN)));
        for (String invalid : List.of("", "a".repeat(129))) {
            ObjectNode props = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN).put("Priority", "75");
            props.putArray("Conditions").addObject().put("Field", "path-pattern").putObject("PathPatternConfig")
                    .putArray("RegexValues").add(invalid);
            AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(
                    resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule"), props,
                    update ? ctx(RULE_ARN) : ctx()));
            assertEquals("ValidationError", error.getErrorCode());
            assertEquals(400, error.getHttpStatus());
        }
        verify(elb, never()).createRule(anyString(), anyString(), anyList(), anyInt(), anyList(), anyList(), any());
        verify(elb, never()).modifyRule(anyString(), anyString(), anyList(), anyList(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ruleRejectsUncompilableRegexWithTheAwsMessage(boolean update) {
        for (String invalid : List.of("^/bad/(unclosed", "/a(?=b)", "\\p{L}")) {
            ObjectNode props = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN).put("Priority", "75");
            props.putArray("Conditions").addObject().put("Field", "path-pattern").putObject("PathPatternConfig")
                    .putArray("RegexValues").add(invalid);
            AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(
                    resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule"), props,
                    update ? ctx(RULE_ARN) : ctx()));
            assertEquals("ValidationError", error.getErrorCode());
            assertEquals(400, error.getHttpStatus());
            assertEquals("One or more provided condition regex values are not valid", error.getMessage());
        }
        verify(elb, never()).createRule(anyString(), anyString(), anyList(), anyInt(), anyList(), anyList(), any());
        verify(elb, never()).modifyRule(anyString(), anyString(), anyList(), anyList(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void mixedGlobAndRegexIsRejectedBeforeCreateOrUpdate(boolean update) {
        when(elb.describeRules(REGION, null, List.of(RULE_ARN))).thenReturn(List.of(rule(LISTENER_ARN)));
        for (boolean legacy : List.of(false, true)) {
            ObjectNode props = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN).put("Priority", "75");
            ObjectNode condition = props.putArray("Conditions").addObject().put("Field", "path-pattern");
            ObjectNode path = condition.putObject("PathPatternConfig");
            path.putArray("RegexValues").add("^/api/.*$");
            (legacy ? condition : path).putArray("Values").add("/api/*");
            AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(
                    resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule"), props,
                    update ? ctx(RULE_ARN) : ctx()));
            assertEquals("ValidationError", error.getErrorCode());
            assertEquals(400, error.getHttpStatus());
            assertEquals("You must provide exactly one of the following: ['Values' 'RegexValues']"
                    + " for config of type 'PathPatternConfig'",
                    error.getMessage());
        }
        verify(elb, never()).createRule(anyString(), anyString(), anyList(), anyInt(), anyList(), anyList(), any());
        verify(elb, never()).modifyRule(anyString(), anyString(), anyList(), anyList(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void misplacedRegexAndEvaluationOverflowAreRejectedBeforeCreateOrUpdate(boolean update) throws Exception {
        when(elb.describeRules(REGION, null, List.of(RULE_ARN))).thenReturn(List.of(rule(LISTENER_ARN)));
        List<String> invalidConditions = List.of(
                """
                [{
                  "Field": "host-header",
                  "PathPatternConfig": {"RegexValues": ["("]}
                }]
                """,
                """
                [{
                  "Field": "path-pattern",
                  "PathPatternConfig": {"RegexValues": ["/a", "/b", "/c", "/d"]}
                }]
                """,
                """
                [
                  {
                    "Field": "path-pattern",
                    "PathPatternConfig": {"RegexValues": ["/a", "/b", "/c"]}
                  },
                  {
                    "Field": "host-header",
                    "HostHeaderConfig": {"Values": ["a.example.com", "b.example.com", "c.example.com"]}
                  }
                ]
                """);
        List<String> expectedMessages = List.of(
                "PathPatternConfig.RegexValues requires the path-pattern field.",
                "A condition can have at most three match evaluations.",
                "A rule can only have '5' condition values and regex values");
        for (int i = 0; i < invalidConditions.size(); i++) {
            ObjectNode props = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN).put("Priority", "75");
            props.set("Conditions", mapper.readTree(invalidConditions.get(i)));
            AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(
                    resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule"), props,
                    update ? ctx(RULE_ARN) : ctx()));
            assertEquals("ValidationError", error.getErrorCode());
            assertEquals(400, error.getHttpStatus());
            assertEquals(expectedMessages.get(i), error.getMessage());
        }
        verify(elb, never()).createRule(anyString(), anyString(), anyList(), anyInt(), anyList(), anyList(), any());
        verify(elb, never()).modifyRule(anyString(), anyString(), anyList(), anyList(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ruleParsesPathPatternRegexValues(boolean update) {
        when(elb.describeRules(REGION, null, List.of(RULE_ARN))).thenReturn(List.of(rule(LISTENER_ARN)));
        when(elb.modifyRule(eq(REGION), eq(RULE_ARN), anyList(), anyList(), any())).thenReturn(rule(LISTENER_ARN));
        when(elb.createRule(eq(REGION), eq(LISTENER_ARN), anyList(), eq(75), anyList(), anyList(), eq(Map.of())))
                .thenReturn(rule(LISTENER_ARN));
        ObjectNode props = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN).put("Priority", "75");
        props.putArray("Conditions").addObject().put("Field", "path-pattern").putObject("PathPatternConfig")
                .putArray("RegexValues").add("^/api/(items|orders)(/.*)?$").add("/a").add("/b");
        props.withArray("Conditions").addObject().put("Field", "host-header").putObject("HostHeaderConfig")
                .putArray("Values").add("a.example.com").add("b.example.com");
        props.putArray("Actions").addObject().put("Type", "forward").put("TargetGroupArn", TG_ARN);

        provisioner.provision(resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule"), props,
                update ? ctx(RULE_ARN) : ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<RuleCondition>> conds = ArgumentCaptor.forClass(List.class);
        if (update) {
            verify(elb).modifyRule(eq(REGION), eq(RULE_ARN), conds.capture(), anyList(), any());
        } else {
            verify(elb).createRule(eq(REGION), eq(LISTENER_ARN), conds.capture(), eq(75), anyList(), anyList(),
                    eq(Map.of()));
        }
        assertEquals(List.of("^/api/(items|orders)(/.*)?$", "/a", "/b"),
                conds.getValue().get(0).getPathPatternRegexValues());
        assertEquals(List.of(), conds.getValue().get(0).getPathPatternValues());
    }

    @Test
    void anUnchangedRuleIsModifiedInPlaceAndAMovedRuleIsReplaced() {
        when(elb.describeRules(REGION, null, List.of(RULE_ARN))).thenReturn(List.of(rule(LISTENER_ARN)));
        when(elb.modifyRule(eq(REGION), eq(RULE_ARN), anyList(), anyList(), any())).thenReturn(rule(LISTENER_ARN));
        StackResource same = resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule");
        same = update(same, RULE_ARN, mapper.createObjectNode().put("ListenerArn", LISTENER_ARN));
        verify(elb).modifyRule(eq(REGION), eq(RULE_ARN), anyList(), anyList(), any());

        String otherListener = LISTENER_ARN.replace("/web/", "/other/");
        when(elb.createRule(eq(REGION), eq(otherListener), anyList(), eq(1), anyList(), anyList(), eq(Map.of())))
                .thenReturn(rule(otherListener));
        StackResource moved = resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule");
        moved = update(moved, RULE_ARN, mapper.createObjectNode().put("ListenerArn", otherListener));
        verify(elb).createRule(eq(REGION), eq(otherListener), anyList(), eq(1), anyList(), anyList(), eq(Map.of()));
        assertFalse(provisioner.hasReplacementUpdate(same), "an in-place update owes no cleanup");
        assertEquals(RULE_ARN, provisioner.updateCleanupPhysicalId(moved));
        assertEquals(new UpdateCleanupResult(true, true, RULE_ARN, 0, null), provisioner.completeUpdate(moved));
        verify(elb).deleteRule(REGION, RULE_ARN);
    }

    @Test
    void aListenerIsCreatedWithItsAlpnPolicyAndTagsAndTheStackOwnsTheTagKeys() {
        when(elb.createListener(eq(REGION), eq(LB_ARN), eq("TLS"), eq(443), isNull(), anyList(), anyList(),
                eq(List.of("HTTP2Preferred")), isNull(), eq(Map.of("env", "test")))).thenReturn(listener(LB_ARN));
        ObjectNode props = mapper.createObjectNode().put("LoadBalancerArn", LB_ARN).put("Protocol", "TLS")
                .put("Port", "443");
        props.putArray("AlpnPolicy").add("HTTP2Preferred");
        props.putArray("Tags").addObject().put("Key", "env").put("Value", "test");

        StackResource r = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");
        provisioner.provision(r, props, ctx());

        assertEquals(LISTENER_ARN, r.getPhysicalId());
        assertEquals("[\"env\"]", r.getAttributes().get(TAG_KEYS));
        verify(elb, never()).addTags(anyList(), any());
        verify(elb, never()).removeTags(anyList(), anyList());
    }

    @Test
    void anUpdatedListenerGetsItsAlpnPolicyAndTheTagsTheStackOwnsReconciled() {
        when(elb.describeListeners(REGION, null, List.of(LISTENER_ARN))).thenReturn(List.of(listener(LB_ARN)));
        when(elb.modifyListener(eq(REGION), eq(LISTENER_ARN), eq("HTTP"), eq(80), isNull(), anyList(), anyList(),
                eq(List.of("HTTP1Only")), isNull())).thenReturn(listener(LB_ARN));
        when(elb.describeTags(List.of(LISTENER_ARN)))
                .thenReturn(Map.of(LISTENER_ARN, Map.of("old", "1", "kept", "1", "outside", "x")));
        StackResource r = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");
        r.getAttributes().put(TAG_KEYS, "[\"old\",\"kept\"]");
        ObjectNode props = mapper.createObjectNode().put("LoadBalancerArn", LB_ARN);
        props.putArray("AlpnPolicy").add("HTTP1Only");
        ArrayNode tags = props.putArray("Tags");
        tags.addObject().put("Key", "kept").put("Value", "1");
        tags.addObject().put("Key", "new").put("Value", "2");

        provisioner.provision(r, props, ctx(LISTENER_ARN));

        verify(elb).removeTags(List.of(LISTENER_ARN), List.of("old"));
        verify(elb).addTags(List.of(LISTENER_ARN), Map.of("kept", "1", "new", "2"));
        assertEquals("[\"kept\",\"new\"]", r.getAttributes().get(TAG_KEYS));
    }

    @Test
    void anUpdatedListenerDeclaringTheTagsItAlreadyHasChangesNone() {
        when(elb.describeListeners(REGION, null, List.of(LISTENER_ARN))).thenReturn(List.of(listener(LB_ARN)));
        when(elb.modifyListener(eq(REGION), eq(LISTENER_ARN), eq("HTTP"), eq(80), isNull(), anyList(), anyList(),
                isNull(), isNull())).thenReturn(listener(LB_ARN));
        when(elb.describeTags(List.of(LISTENER_ARN))).thenReturn(Map.of(LISTENER_ARN, Map.of("kept", "1")));
        StackResource r = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");
        r.getAttributes().put(TAG_KEYS, "[\"kept\"]");
        ObjectNode props = mapper.createObjectNode().put("LoadBalancerArn", LB_ARN);
        props.putArray("Tags").addObject().put("Key", "kept").put("Value", "1");

        provisioner.provision(r, props, ctx(LISTENER_ARN));

        verify(elb, never()).addTags(anyList(), any());
        verify(elb, never()).removeTags(anyList(), anyList());
    }

    @Test
    void aListenerWhoseTagsAreAllDroppedLosesTheOnesTheStackOwnedAndKeepsTheOthers() {
        when(elb.describeListeners(REGION, null, List.of(LISTENER_ARN))).thenReturn(List.of(listener(LB_ARN)));
        when(elb.modifyListener(eq(REGION), eq(LISTENER_ARN), eq("HTTP"), eq(80), isNull(), anyList(), anyList(),
                isNull(), isNull())).thenReturn(listener(LB_ARN));
        when(elb.describeTags(List.of(LISTENER_ARN)))
                .thenReturn(Map.of(LISTENER_ARN, Map.of("owned", "1", "outside", "x")));
        StackResource r = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");
        r.getAttributes().put(TAG_KEYS, "[\"owned\"]");

        provisioner.provision(r, mapper.createObjectNode().put("LoadBalancerArn", LB_ARN), ctx(LISTENER_ARN));

        verify(elb).removeTags(List.of(LISTENER_ARN), List.of("owned"));
        verify(elb, never()).addTags(anyList(), any());
        assertEquals("[]", r.getAttributes().get(TAG_KEYS));
    }

    @Test
    void aRuleIsCreatedWithItsTags() {
        when(elb.createRule(eq(REGION), eq(LISTENER_ARN), anyList(), eq(10), anyList(), anyList(),
                eq(Map.of("env", "test"))))
                .thenReturn(rule(LISTENER_ARN));
        ObjectNode props = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN).put("Priority", "10");
        props.putArray("Tags").addObject().put("Key", "env").put("Value", "test");

        StackResource r = resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule");
        provisioner.provision(r, props, ctx());

        assertEquals(RULE_ARN, r.getPhysicalId());
        assertEquals("[\"env\"]", r.getAttributes().get(TAG_KEYS));
        verify(elb, never()).addTags(anyList(), any());
    }

    @Test
    void anUpdatedRuleGetsTheTagsTheStackOwnsReconciled() {
        when(elb.describeRules(REGION, null, List.of(RULE_ARN))).thenReturn(List.of(rule(LISTENER_ARN)));
        when(elb.modifyRule(eq(REGION), eq(RULE_ARN), anyList(), anyList(), any())).thenReturn(rule(LISTENER_ARN));
        when(elb.describeTags(List.of(RULE_ARN)))
                .thenReturn(Map.of(RULE_ARN, Map.of("old", "1", "changed", "1", "outside", "x")));
        StackResource r = resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule");
        r.getAttributes().put(TAG_KEYS, "[\"old\",\"changed\"]");
        ObjectNode props = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN);
        ArrayNode tags = props.putArray("Tags");
        tags.addObject().put("Key", "changed").put("Value", "2");
        tags.addObject().put("Key", "added").put("Value", "y");

        provisioner.provision(r, props, ctx(RULE_ARN));

        verify(elb).removeTags(List.of(RULE_ARN), List.of("old"));
        verify(elb).addTags(List.of(RULE_ARN), Map.of("changed", "2", "added", "y"));
        assertEquals("[\"changed\",\"added\"]", r.getAttributes().get(TAG_KEYS));
    }

    @Test
    void aRuleMovedToAnotherListenerIsCreatedWithItsTagsAndTagsNothingElse() {
        String otherListener = LISTENER_ARN.replace("/web/", "/other/");
        when(elb.describeRules(REGION, null, List.of(RULE_ARN))).thenReturn(List.of(rule(LISTENER_ARN)));
        when(elb.createRule(eq(REGION), eq(otherListener), anyList(), eq(1), anyList(), anyList(),
                eq(Map.of("env", "test"))))
                .thenReturn(rule(otherListener));
        ObjectNode props = mapper.createObjectNode().put("ListenerArn", otherListener);
        props.putArray("Tags").addObject().put("Key", "env").put("Value", "test");
        StackResource r = resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule");
        r.getAttributes().put(TAG_KEYS, "[\"env\"]");

        provisioner.provision(r, props, ctx(RULE_ARN));

        verify(elb, never()).addTags(anyList(), any());
        verify(elb, never()).removeTags(anyList(), anyList());
    }

    @Test
    void aFailedUpdateGivesAListenerItsPriorTagsBack() {
        when(elb.describeListeners(REGION, null, List.of(LISTENER_ARN))).thenReturn(List.of(listener(LB_ARN)));
        when(elb.modifyListener(eq(REGION), eq(LISTENER_ARN), eq("HTTP"), eq(80), isNull(), anyList(), anyList(),
                isNull(), isNull())).thenReturn(listener(LB_ARN));
        when(elb.describeTags(List.of(LISTENER_ARN))).thenReturn(Map.of(LISTENER_ARN, Map.of("old", "1")));
        StackResource r = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");
        r.getAttributes().put(TAG_KEYS, "[\"old\"]");
        ObjectNode props = mapper.createObjectNode().put("LoadBalancerArn", LB_ARN);
        props.putArray("Tags").addObject().put("Key", "new").put("Value", "2");
        provisioner.provision(r, props, ctx(LISTENER_ARN));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(elb).removeTags(List.of(LISTENER_ARN), List.of("new"));
        verify(elb).addTags(List.of(LISTENER_ARN), Map.of("old", "1"));
        assertEquals("[\"old\"]", r.getAttributes().get(TAG_KEYS));
    }

    @Test
    void aFailedUpdateGivesARuleItsPriorTagsBack() {
        when(elb.describeRules(REGION, null, List.of(RULE_ARN))).thenReturn(List.of(rule(LISTENER_ARN)));
        when(elb.modifyRule(eq(REGION), eq(RULE_ARN), anyList(), anyList(), any())).thenReturn(rule(LISTENER_ARN));
        when(elb.describeTags(List.of(RULE_ARN))).thenReturn(Map.of(RULE_ARN, Map.of("old", "1")));
        StackResource r = resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule");
        r.getAttributes().put(TAG_KEYS, "[\"old\"]");
        ObjectNode props = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN);
        props.putArray("Tags").addObject().put("Key", "new").put("Value", "2");
        provisioner.provision(r, props, ctx(RULE_ARN));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(elb).removeTags(List.of(RULE_ARN), List.of("new"));
        verify(elb).addTags(List.of(RULE_ARN), Map.of("old", "1"));
        assertEquals("[\"old\"]", r.getAttributes().get(TAG_KEYS));
    }

    /** What the rollback gives the listener back is what it had, also where no template named it. */
    @ParameterizedTest
    @CsvSource(nullValues = "none", textBlock = """
            HTTP,  none, TCP,   none, '{"Protocol":"HTTP"}'
            HTTPS, old,  HTTPS, new,  '{"SslPolicy":"old"}'
            HTTPS, old,  HTTP,  none, '{"Protocol":"HTTPS","SslPolicy":"old"}'
            HTTP,  none, HTTPS, new,  '{"Protocol":"HTTP"}'
            HTTPS, old,  HTTPS, none, none
            HTTP,  none, none,  none, none
            """)
    void theRollbackOfAListenerAsksForTheProtocolAndPolicyItGivesBack(String held, String heldPolicy, String protocol,
                                                                      String policy, String undone) {
        Listener current = listener(LB_ARN);
        current.setProtocol(held);
        current.setSslPolicy(heldPolicy);
        when(elb.describeListeners(REGION, null, List.of(LISTENER_ARN))).thenReturn(List.of(current));
        when(elb.modifyListener(any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(current);
        CfnResourceAccess access = mock(CfnResourceAccess.class);
        when(access.enforces()).thenReturn(true);
        CfnHandlerWork work = new CfnHandlerWork(access, new CfnHandlerAccess(CfnResourceAccesses.unchecked()),
                provisioner, false);
        StackResource r = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");
        r.setPhysicalId(LISTENER_ARN);

        provisioner.provision(r, mapper.createObjectNode().put("LoadBalancerArn", LB_ARN).put("Protocol", protocol)
                .put("Port", "443").put("SslPolicy", policy), new ProvisionContext(ctx().engine(), REGION,
                "000000000000", "my-stack", LISTENER_ARN, event -> { }, null, null, null, null, null, null,
                new CfnPassedRoles(null, false), work));

        String calls = r.getAttributes().get(CfnHandlerWork.CALLS_ATTR);
        ObjectNode call = undone == null ? null : mapper.createObjectNode()
                .put("operation", "elasticloadbalancing:ModifyListener");
        if (call != null) {
            call.putObject("body").put("ListenerArn", LISTENER_ARN).setAll((ObjectNode) mapper.readTree(undone));
        }
        assertEquals(call == null ? null : mapper.createArrayNode().add(call),
                calls == null ? null : mapper.readTree(calls));
    }

    @Test
    void anUpdateRefusedAtItsFirstStepAsksForNoUndo() {
        AwsException refused = new AwsException("ValidationError", "refused", 400);
        when(elb.describeListeners(REGION, null, List.of(LISTENER_ARN))).thenReturn(List.of(listener(LB_ARN)));
        when(elb.modifyListener(any(), any(), any(), any(), any(), any(), any(), any(), any())).thenThrow(refused);
        assertUndoIsNotAskedFor("Listener", LISTENER_ARN, "LoadBalancerArn", LB_ARN);

        when(elb.describeRules(REGION, null, List.of(RULE_ARN))).thenReturn(List.of(rule(LISTENER_ARN)));
        when(elb.modifyRule(any(), any(), any(), any(), any())).thenThrow(refused);
        assertUndoIsNotAskedFor("ListenerRule", RULE_ARN, "ListenerArn", LISTENER_ARN);
    }

    private void assertUndoIsNotAskedFor(String type, String arn, String property, String value) {
        ObjectNode props = mapper.createObjectNode().put(property, value);
        props.putArray("Tags").addObject().put("Key", "new").put("Value", "2");
        ProvisionContexts.assertUndoIsNotAskedFor(provisioner,
                resource("AWS::ElasticLoadBalancingV2::" + type, "One"), props, ctx(arn));
    }

    // Catches: a rule given a new priority whose actions were then refused kept the new priority, so a
    // rule that answered first no longer did after the failed update, and nothing moved it back.
    @Test
    void aRuleWhoseActionsAreRefusedAfterItsNewPriorityTookGetsItsPriorityBack() {
        Rule current = rule(LISTENER_ARN);
        current.setPriority("10");
        when(elb.describeRules(REGION, null, List.of(RULE_ARN))).thenReturn(List.of(current));
        keepPriority(current);
        AwsException refused = new AwsException("TargetGroupNotFound", "no such target group", 400);
        when(elb.modifyRule(eq(REGION), eq(RULE_ARN), anyList(), anyList(), any())).thenThrow(refused);
        ObjectNode props = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN).put("Priority", "20");
        props.putArray("Actions").addObject().put("Type", "forward").put("TargetGroupArn", TG_ARN);

        AwsException thrown = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule"), props, ctx(RULE_ARN)));

        assertSame(refused, thrown);
        InOrder order = inOrder(elb);
        order.verify(elb).setRulePriorities(REGION, Map.of(RULE_ARN, 20));
        order.verify(elb).modifyRule(eq(REGION), eq(RULE_ARN), anyList(), anyList(), any());
        order.verify(elb).setRulePriorities(REGION, Map.of(RULE_ARN, 10));
    }

    /** The service describes the rule it keeps, so setting the priority changes what the description says. */
    private void keepPriority(Rule current) {
        doAnswer(invocation -> {
            Map<String, Integer> priorities = invocation.getArgument(1);
            current.setPriority(String.valueOf(priorities.get(RULE_ARN)));
            return null;
        }).when(elb).setRulePriorities(eq(REGION), anyMap());
    }

    /** Gives {@code current} the actions of a modification, and those a rollback puts back. */
    private void keepActions(Rule current) {
        when(elb.modifyRule(eq(REGION), eq(RULE_ARN), anyList(), anyList(), any())).thenAnswer(modify -> {
            current.setActions(modify.getArgument(3));
            return current;
        });
        doAnswer(restore -> {
            current.setActions(restore.<Rule>getArgument(2).getActions());
            return null;
        }).when(elb).restoreRuleSettings(eq(REGION), eq(RULE_ARN), any());
    }

    // Catches: a rule changed before its own tags were refused kept the change, in a stack that said it had rolled back.
    @Test
    void aRuleWhoseNewTagsAreRefusedGetsItsActionsBack() {
        Rule current = rule(LISTENER_ARN);
        when(elb.describeRules(REGION, null, List.of(RULE_ARN))).thenReturn(List.of(current));
        keepActions(current);
        when(elb.describeTags(List.of(RULE_ARN))).thenReturn(Map.of(RULE_ARN, Map.of()));
        AwsException refused = new AwsException("TooManyTags", "too many", 400);
        doThrow(refused).when(elb).addTags(List.of(RULE_ARN), Map.of("new", "2"));
        ObjectNode props = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN);
        props.putArray("Actions").addObject().put("Type", "forward").put("TargetGroupArn", TG_ARN);
        props.putArray("Tags").addObject().put("Key", "new").put("Value", "2");

        assertSame(refused, assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule"), props, ctx(RULE_ARN))));

        verify(elb).modifyRule(eq(REGION), eq(RULE_ARN), anyList(), anyList(), any());
        assertEquals(List.of(), current.getActions());
    }

    // Catches: a rule whose earlier priority another rule had taken kept the failed update's actions too.
    @Test
    void aRuleWhosePriorityIsTakenGetsItsActionsBackAndIsOwedThePriority() {
        Rule current = rule(LISTENER_ARN);
        current.setPriority("10");
        when(elb.describeRules(REGION, null, List.of(RULE_ARN))).thenReturn(List.of(current));
        keepActions(current);
        keepPriority(current);
        ObjectNode props = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN).put("Priority", "20");
        props.putArray("Actions").addObject().put("Type", "forward").put("TargetGroupArn", TG_ARN);
        StackResource r = resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule");
        provisioner.provision(r, props, ctx(RULE_ARN));
        AwsException taken = new AwsException("PriorityInUse", "taken meanwhile", 400);
        doThrow(taken).when(elb).setRulePriorities(REGION, Map.of(RULE_ARN, 10));

        assertSame(taken, assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r)));
        assertEquals(List.of(), current.getActions());

        // Once the priority is free, a ContinueUpdateRollback completes it.
        keepPriority(current);
        assertTrue(provisioner.rollbackUpdate(r));
        assertEquals("10", current.getPriority());
    }

    @Test
    void aRuleThatKeepsItsPriorityHasNoPriorityToGiveBack() {
        Rule current = rule(LISTENER_ARN);
        current.setPriority("10");
        when(elb.describeRules(REGION, null, List.of(RULE_ARN))).thenReturn(List.of(current));
        when(elb.modifyRule(eq(REGION), eq(RULE_ARN), anyList(), anyList(), any()))
                .thenThrow(new AwsException("TargetGroupNotFound", "no such target group", 400));
        ObjectNode props = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN).put("Priority", "10");

        assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule"), props, ctx(RULE_ARN)));

        verify(elb, never()).setRulePriorities(anyString(), any());
    }

    @Test
    void aRuleWhosePriorityCannotBeGivenBackReportsTheRefusedActionsAndKeepsTheOtherFailure() {
        Rule current = rule(LISTENER_ARN);
        current.setPriority("10");
        when(elb.describeRules(REGION, null, List.of(RULE_ARN))).thenReturn(List.of(current));
        AwsException refused = new AwsException("TargetGroupNotFound", "no such target group", 400);
        when(elb.modifyRule(eq(REGION), eq(RULE_ARN), anyList(), anyList(), any())).thenThrow(refused);
        keepPriority(current);
        AwsException taken = new AwsException("PriorityInUse", "taken meanwhile", 400);
        doThrow(taken).when(elb).setRulePriorities(REGION, Map.of(RULE_ARN, 10));
        ObjectNode props = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN).put("Priority", "20");

        AwsException thrown = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule"), props, ctx(RULE_ARN)));

        assertSame(refused, thrown);
        assertEquals(List.of(taken), List.of(thrown.getSuppressed()));
    }

    @Test
    void aRenamedLoadBalancerIsReplacedAndTheOldOneCleanedUpUnlessRetained() {
        LoadBalancer renamed = loadBalancer("web-v2");
        renamed.setLoadBalancerArn(LB_ARN.replace("/web/", "/web-v2/"));
        when(elb.createLoadBalancer(eq(REGION), eq("web-v2"), isNull(), isNull(), isNull(), eq(TWO_SUBNETS), anyList(),
                any(), anyMap()))
                .thenReturn(renamed);

        StackResource r = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        r.getAttributes().put("LoadBalancerName", "web");
        r = update(r, LB_ARN, onTwoSubnets(mapper.createObjectNode().put("Name", "web-v2")));
        assertEquals(renamed.getLoadBalancerArn(), r.getPhysicalId());
        assertEquals(LB_ARN, provisioner.updateCleanupPhysicalId(r));
        assertEquals(new UpdateCleanupResult(true, true, LB_ARN, 0, null), provisioner.completeUpdate(r));
        verify(elb).deleteLoadBalancer(REGION, LB_ARN);

        StackResource retained = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        retained.getAttributes().put("LoadBalancerName", "web");
        retained = update(retained, LB_ARN,
                onTwoSubnets(mapper.createObjectNode().put("Name", "web-v2")));
        retained.setUpdateReplacePolicy("Retain");
        assertNull(provisioner.updateCleanupPhysicalId(retained));
        assertEquals(new UpdateCleanupResult(true, true, LB_ARN, 0, null), provisioner.completeUpdate(retained));
        verify(elb, Mockito.times(1)).deleteLoadBalancer(REGION, LB_ARN);
    }

    @Test
    void aFailingCleanupDeleteIsRetriedThreeTimesThenReported() {
        String otherLb = LB_ARN.replace("/web/", "/other/");
        when(elb.describeListeners(REGION, null, List.of(LISTENER_ARN))).thenReturn(List.of(listener(LB_ARN)));
        when(elb.createListener(eq(REGION), eq(otherLb), eq("HTTP"), eq(80), isNull(), anyList(), anyList(), isNull(),
                isNull(), eq(Map.of()))).thenReturn(listener(otherLb));
        doThrow(new AwsException("ResourceInUse", "still forwarding", 400)).when(elb).deleteListener(REGION, LISTENER_ARN);
        StackResource r = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");
        r = update(r, LISTENER_ARN, mapper.createObjectNode().put("LoadBalancerArn", otherLb));

        UpdateCleanupResult first = provisioner.completeUpdate(r);
        assertFalse(first.complete());
        assertEquals(1, first.attempts());
        assertEquals("still forwarding", first.failureReason());
        provisioner.completeUpdate(r);
        UpdateCleanupResult third = provisioner.completeUpdate(r);
        assertEquals(3, third.attempts());
        assertEquals(3, provisioner.completeUpdate(r).attempts(), "no fourth attempt");
        verify(elb, Mockito.times(3)).deleteListener(REGION, LISTENER_ARN);
    }

    @Test
    void aFailedStackUpdateRollsAListenerMoveBackAndDeletesTheReplacement() {
        String otherLb = LB_ARN.replace("/web/", "/other/");
        when(elb.describeListeners(REGION, null, List.of(LISTENER_ARN))).thenReturn(List.of(listener(LB_ARN)));
        when(elb.createListener(eq(REGION), eq(otherLb), eq("HTTP"), eq(80), isNull(), anyList(), anyList(), isNull(),
                isNull(), eq(Map.of()))).thenReturn(listener(otherLb));
        StackResource r = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");
        r.getAttributes().put("ListenerArn", LISTENER_ARN);
        r = update(r, LISTENER_ARN, mapper.createObjectNode().put("LoadBalancerArn", otherLb));
        String replacementArn = r.getPhysicalId();

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(LISTENER_ARN, r.getPhysicalId());
        assertEquals(LISTENER_ARN, r.getAttributes().get("ListenerArn"));
        verify(elb).deleteListener(REGION, replacementArn);
        verify(elb, never()).deleteListener(REGION, LISTENER_ARN);
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    /** The name of the load balancer it replaces stays taken unless the template gives another one or another type. */
    @ParameterizedTest
    @CsvSource(value = {"Type, application, network, -", "Scheme, internal, internet-facing, -",
            "Type, application, network, web"}, nullValues = "-")
    void anotherTypeOrSchemeReplacesALoadBalancer(String property, String before, String after, String name) {
        LoadBalancer other = loadBalancer("other");
        other.setLoadBalancerArn(LB_ARN.replace("/web/", "/other/"));
        when(elb.createLoadBalancer(any(), any(), any(), any(), any(), anyList(), anyList(), any(), anyMap()))
                .thenReturn(other);
        ObjectNode props = onTwoSubnets(mapper.createObjectNode().put(property, after));
        if (name != null) {
            props.put("Name", name);
        }
        ObjectNode prior = props.deepCopy().put(property, before);
        StackResource r = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        r.getAttributes().put("LoadBalancerName", "web");
        r = ProvisionContexts.provisionUpdate(provisioner, withId(r, LB_ARN), props,
                ProvisionContexts.standalone(LB_ARN, prior));

        ArgumentCaptor<String> made = ArgumentCaptor.forClass(String.class);
        verify(elb).createLoadBalancer(eq(REGION), made.capture(), any(), any(), any(), anyList(), anyList(), any(),
                anyMap());
        assertEquals(name != null, "web".equals(made.getValue()), made.getValue());
        assertEquals(other.getLoadBalancerArn(), r.getPhysicalId());
        assertEquals(LB_ARN, provisioner.updateCleanupPhysicalId(r));
        verify(elb, never()).describeLoadBalancers(any(), any(), any(), any(), any());
    }

    @Test
    void aReplacementUnderATakenNameIsRefusedAndChangesNothing() {
        AwsException taken = new AwsException("DuplicateLoadBalancerName", "exists", 400);
        when(elb.createLoadBalancer(any(), any(), any(), any(), any(), anyList(), anyList(), any(), anyMap()))
                .thenThrow(taken);
        ObjectNode props = onTwoSubnets(mapper.createObjectNode().put("Name", "web").put("Scheme", "internal"));
        ObjectNode prior = props.deepCopy();
        prior.remove("Scheme");
        StackResource r = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        r.getAttributes().put("LoadBalancerName", "web");

        assertSame(taken, assertThrows(AwsException.class, () -> provisioner.provision(withId(r, LB_ARN), props,
                ProvisionContexts.standalone(LB_ARN, prior))));

        verify(elb, never()).describeLoadBalancers(any(), any(), any(), any(), any());
        assertEquals(LB_ARN, r.getPhysicalId());
    }

    @ParameterizedTest
    @CsvSource({"Port, 80, 8080", "Protocol, HTTP, HTTPS", "ProtocolVersion, HTTP1, GRPC", "VpcId, vpc-1, vpc-2",
            "TargetType, ip, instance", "IpAddressType, ipv4, ipv6"})
    void anotherCreateOnlySettingReplacesATargetGroup(String property, String before, String after) {
        TargetGroup other = targetGroup("other");
        other.setTargetGroupArn(TG_ARN.replace("/web-tg/", "/other/"));
        when(anyCreateTargetGroup(elb)).thenReturn(other);
        ObjectNode props = mapper.createObjectNode().put("Port", "80").put(property, after);
        ObjectNode prior = props.deepCopy().put(property, before);
        StackResource r = resource("AWS::ElasticLoadBalancingV2::TargetGroup", "Group");
        r.getAttributes().put("TargetGroupName", "web-tg");

        r = ProvisionContexts.provisionUpdate(provisioner, withId(r, TG_ARN), props,
                ProvisionContexts.standalone(TG_ARN, prior));

        verify(elb).createTargetGroup(eq(REGION), argThat(name -> !"web-tg".equals(name)), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        assertEquals(other.getTargetGroupArn(), r.getPhysicalId());
        assertEquals(TG_ARN, provisioner.updateCleanupPhysicalId(r));
    }

    private static StackResource withId(StackResource r, String physicalId) {
        r.setPhysicalId(physicalId);
        return r;
    }

    @Test
    void anUnchangedLoadBalancerOrTargetGroupHasNothingToRollBack() {
        when(elb.createLoadBalancer(eq(REGION), eq("web"), isNull(), isNull(), isNull(), anyList(), anyList(),
                any(), anyMap()))
                .thenThrow(new AwsException("DuplicateLoadBalancerName", "exists", 400));
        when(elb.describeLoadBalancers(REGION, null, List.of("web"), null, null)).thenReturn(List.of(loadBalancer("web")));
        StackResource lb = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        lb.getAttributes().put("LoadBalancerName", "web");
        lb = update(lb, LB_ARN, mapper.createObjectNode().put("Name", "web"));

        // The update declared no subnets, so it only described the existing balancer and a rollback
        // is complete with nothing to do; the engine must not report it as unimplemented.
        assertTrue(provisioner.rollbackUpdate(lb));
        assertEquals(LB_ARN, lb.getPhysicalId());
        verify(elb, never()).deleteLoadBalancer(anyString(), anyString());
    }

    private LoadBalancer loadBalancerOn(String name, String... subnetIds) {
        LoadBalancer lb = loadBalancer(name);
        for (String subnetId : subnetIds) {
            AvailabilityZone zone = new AvailabilityZone();
            zone.setSubnetId(subnetId);
            lb.getAvailabilityZones().add(zone);
        }
        return lb;
    }

    private StackResource keptLoadBalancerUpdatedTo(LoadBalancer existing, String... subnets) {
        when(elb.createLoadBalancer(eq(REGION), eq("web"), isNull(), isNull(), isNull(), anyList(), anyList(),
                any(), anyMap()))
                .thenThrow(new AwsException("DuplicateLoadBalancerName", "exists", 400));
        when(elb.describeLoadBalancers(REGION, null, List.of("web"), null, null)).thenReturn(List.of(existing));
        doAnswer(invocation -> {
            existing.setAvailabilityZones(loadBalancerOn("web", subnets).getAvailabilityZones());
            return null;
        }).when(elb).setSubnets(REGION, LB_ARN, List.of(subnets), Map.of(), null);
        ObjectNode props = mapper.createObjectNode().put("Name", "web");
        ArrayNode subnetList = props.putArray("Subnets");
        for (String subnet : subnets) {
            subnetList.add(subnet);
        }
        StackResource lb = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        lb.getAttributes().put("LoadBalancerName", "web");
        provisioner.provision(lb, props, ctx(LB_ARN));
        return lb;
    }

    @Test
    void anUpdateMovesTheKeptLoadBalancerOntoTheTemplateSubnetsAndARollbackMovesItBack() {
        StackResource lb = keptLoadBalancerUpdatedTo(loadBalancerOn("web", "subnet-1", "subnet-2"),
                "subnet-1", "subnet-3");

        verify(elb).setSubnets(REGION, LB_ARN, List.of("subnet-1", "subnet-3"), Map.of(), null);
        assertEquals(LB_ARN, lb.getPhysicalId());

        assertTrue(provisioner.rollbackUpdate(lb));
        verify(elb).restoreSubnetSnapshot(REGION, LB_ARN, List.of("subnet-1", "subnet-2"), Map.of());
    }

    /** The subnets a load balancer is on, as its hidden uses attributes record them. */
    private static Set<String> usedSubnets(StackResource lb) {
        Set<String> used = new HashSet<>();
        lb.getAttributes().forEach((key, value) -> {
            if (key.startsWith(CfnRollback.USES_ATTR_PREFIX)) {
                used.add(value);
            }
        });
        return used;
    }

    @Test
    void theLoadBalancerRecordsTheSubnetsItIsOnAcrossAMoveAndAMoveBack() {
        when(elb.createLoadBalancer(eq(REGION), eq("web"), isNull(), isNull(), isNull(),
                eq(List.of("subnet-1", "subnet-2")), anyList(), any(), anyMap()))
                .thenReturn(loadBalancerOn("web", "subnet-1", "subnet-2"));
        ObjectNode props = mapper.createObjectNode().put("Name", "web");
        props.putArray("Subnets").add("subnet-1").add("subnet-2");
        StackResource created = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        provisioner.provision(created, props, ctx());
        assertEquals(Set.of("subnet-1", "subnet-2"), usedSubnets(created));

        StackResource moved = keptLoadBalancerUpdatedTo(loadBalancerOn("web", "subnet-1", "subnet-2"),
                "subnet-3", "subnet-4");
        assertEquals(Set.of("subnet-3", "subnet-4"), usedSubnets(moved));

        assertTrue(provisioner.rollbackUpdate(moved));
        assertEquals(Set.of("subnet-1", "subnet-2"), usedSubnets(moved));
    }

    /**
     * An update whose template names neither {@code Subnets} nor {@code SubnetMappings} leaves the kept
     * load balancer on its subnets: it does not call ElbV2Service.setSubnets, which would move the
     * balancer onto none.
     */
    @Test
    void anUpdateThatNamesNoSubnetsLeavesTheKeptLoadBalancerOnItsSubnets() {
        when(elb.createLoadBalancer(eq(REGION), eq("web"), isNull(), isNull(), isNull(), anyList(), anyList(),
                any(), anyMap()))
                .thenThrow(new AwsException("DuplicateLoadBalancerName", "exists", 400));
        when(elb.describeLoadBalancers(REGION, null, List.of("web"), null, null))
                .thenReturn(List.of(loadBalancerOn("web", "subnet-1", "subnet-2")));
        StackResource lb = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        lb.getAttributes().put("LoadBalancerName", "web");

        provisioner.provision(lb, mapper.createObjectNode().put("Name", "web"), ctx(LB_ARN));

        assertEquals(Set.of("subnet-1", "subnet-2"), usedSubnets(lb));
        assertTrue(provisioner.rollbackUpdate(lb));
        verify(elb, never()).setSubnets(anyString(), anyString(), anyList(), anyMap(), any());
    }

    /**
     * A load balancer an earlier Floci version saved without subnets is moved back onto none when an
     * update that gave it subnets rolls back: the move back goes through ElbV2Service.setSubnets, which
     * takes an empty list, where the SetSubnets action refuses one.
     */
    @Test
    void aRollbackMovesALoadBalancerSavedWithoutSubnetsBackOntoNone() {
        StackResource lb = keptLoadBalancerUpdatedTo(loadBalancerOn("web"), "subnet-1", "subnet-2");
        verify(elb).setSubnets(REGION, LB_ARN, List.of("subnet-1", "subnet-2"), Map.of(), null);

        assertTrue(provisioner.rollbackUpdate(lb));

        verify(elb).restoreSubnetSnapshot(REGION, LB_ARN, List.of(), Map.of());
        assertEquals(Set.of(), usedSubnets(lb));
    }

    @Test
    void theSameSubnetsInAnotherOrderLeaveTheKeptLoadBalancerAlone() {
        StackResource lb = keptLoadBalancerUpdatedTo(loadBalancerOn("web", "subnet-1", "subnet-2"),
                "subnet-2", "subnet-1");

        assertTrue(provisioner.rollbackUpdate(lb));
        verify(elb, never()).setSubnets(anyString(), anyString(), anyList(), anyMap(), any());
    }

    @Test
    void aCommittedUpdateForgetsThePriorSubnets() {
        StackResource lb = keptLoadBalancerUpdatedTo(loadBalancerOn("web", "subnet-1", "subnet-2"),
                "subnet-1", "subnet-3");
        lb.setStatus("UPDATE_COMPLETE");

        provisioner.completeUpdate(lb);

        assertTrue(provisioner.rollbackUpdate(lb));
        verify(elb).setSubnets(REGION, LB_ARN, List.of("subnet-1", "subnet-3"), Map.of(), null);
        verify(elb, never()).restoreSubnetSnapshot(REGION, LB_ARN, List.of("subnet-1", "subnet-2"), Map.of());
    }

    @Test
    void aFailedMoveBackPropagatesAndKeepsThePriorSubnetsForAnotherTry() {
        StackResource lb = keptLoadBalancerUpdatedTo(loadBalancerOn("web", "subnet-1", "subnet-2"),
                "subnet-1", "subnet-3");
        doThrow(new AwsException("SubnetNotFound", "The subnet ID 'subnet-2' does not exist", 400)).doNothing()
                .when(elb).restoreSubnetSnapshot(REGION, LB_ARN, List.of("subnet-1", "subnet-2"), Map.of());

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(lb));
        assertEquals("SubnetNotFound", failure.getErrorCode());
        assertTrue(provisioner.rollbackUpdate(lb));
        verify(elb, times(2)).restoreSubnetSnapshot(REGION, LB_ARN, List.of("subnet-1", "subnet-2"), Map.of());
    }

    @Test
    void aClearedUpdateForgetsThePriorSubnets() {
        StackResource lb = keptLoadBalancerUpdatedTo(loadBalancerOn("web", "subnet-1", "subnet-2"),
                "subnet-1", "subnet-3");

        provisioner.clearUpdate(lb);

        assertTrue(provisioner.rollbackUpdate(lb));
        verify(elb, never()).restoreSubnetSnapshot(REGION, LB_ARN, List.of("subnet-1", "subnet-2"), Map.of());
    }

    @Test
    void aLaterUpdateThatLeavesTheSubnetsAloneDropsAStaleSnapshot() {
        StackResource lb = keptLoadBalancerUpdatedTo(loadBalancerOn("web", "subnet-1", "subnet-2"),
                "subnet-1", "subnet-3");
        ObjectNode props = mapper.createObjectNode().put("Name", "web");
        props.putArray("Subnets").add("subnet-2").add("subnet-1");

        provisioner.provision(lb, props, ctx(LB_ARN));

        assertTrue(provisioner.rollbackUpdate(lb));
        verify(elb, never()).restoreSubnetSnapshot(REGION, LB_ARN, List.of("subnet-1", "subnet-2"), Map.of());
    }

    @Test
    void aLoadBalancerOfSomebodyElseIsNotTakenOver() {
        AwsException taken = new AwsException("DuplicateLoadBalancerName", "exists", 400);
        when(elb.createLoadBalancer(eq(REGION), eq("web"), isNull(), isNull(), isNull(), anyList(), anyList(),
                any(), anyMap())).thenThrow(taken);
        when(elb.describeLoadBalancers(REGION, null, List.of("web"), null, null))
                .thenReturn(List.of(loadBalancerOn("web", "subnet-1", "subnet-2")));
        ObjectNode props = mapper.createObjectNode().put("Name", "web");
        props.putArray("Subnets").add("subnet-3").add("subnet-4");
        StackResource r = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");

        assertSame(taken, assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx())));

        assertNull(r.getPhysicalId(), "the stack would delete what it has no part in");
        // An update whose own load balancer is gone meets another one under the name as well.
        assertSame(taken, assertThrows(AwsException.class,
                () -> provisioner.provision(r, props, ctx(LB_ARN.replace("/web/", "/gone/")))));
        verify(elb, never()).setSubnets(anyString(), anyString(), anyList(), anyMap(), any());
    }

    @Test
    void subnetMappingsGiveTheSubnetsAndTheirAddressesWhenSubnetsIsAbsent() {
        when(elb.createLoadBalancer(eq(REGION), eq("nlb"), isNull(), eq("network"), isNull(),
                eq(List.of("subnet-1", "subnet-2", "subnet-3")), anyList(), any(),
                eq(Map.of("subnet-1", new SubnetAddresses("eipalloc-1", null, "2001:db8::1234"),
                        "subnet-3", new SubnetAddresses(null, "10.0.3.8", null)))))
                .thenReturn(loadBalancer("nlb"));
        ObjectNode props = mapper.createObjectNode().put("Name", "nlb").put("Type", "network");
        ArrayNode mappings = props.putArray("SubnetMappings");
        mappings.addObject().put("SubnetId", "subnet-1").put("AllocationId", "eipalloc-1")
                .put("IPv6Address", "2001:db8::1234");
        mappings.addObject().put("SubnetId", "subnet-2");
        mappings.addObject().put("SubnetId", "subnet-3").put("PrivateIPv4Address", "10.0.3.8");

        StackResource r = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Nlb");
        provisioner.provision(r, props, ctx());

        assertEquals(LB_ARN, r.getPhysicalId());
    }

    /**
     * {@code SubnetId} is required in a {@code SubnetMapping}. A mapping without one fails the
     * resource before any load balancer is created, rather than leaving a balancer with no subnets.
     */
    @Test
    void aSubnetMappingWithoutASubnetIdIsRefusedBeforeTheLoadBalancerIsCreated() {
        ObjectNode props = mapper.createObjectNode().put("Name", "nlb").put("Type", "network");
        props.putArray("SubnetMappings").addObject().put("AllocationId", "eipalloc-1");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Nlb"), props, ctx()));

        assertEquals("InvalidRequest", e.getErrorCode());
        assertTrue(e.getMessage().contains("#/SubnetMappings/0: required key [SubnetId] not found"), e.getMessage());
        verify(elb, never()).createLoadBalancer(anyString(), anyString(), any(), any(), any(), anyList(), anyList(),
                any(), anyMap());
    }

    /** The same mapping on an update of a kept load balancer fails before it is moved anywhere. */
    @Test
    void anUpdateWithASubnetMappingWithoutASubnetIdLeavesTheKeptLoadBalancerAlone() {
        ObjectNode props = mapper.createObjectNode().put("Name", "web");
        ArrayNode mappings = props.putArray("SubnetMappings");
        mappings.addObject().put("SubnetId", "subnet-1");
        mappings.addObject().put("PrivateIPv4Address", "10.0.2.10");
        StackResource lb = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        lb.getAttributes().put("LoadBalancerName", "web");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(lb, props, ctx(LB_ARN)));

        assertTrue(e.getMessage().contains("#/SubnetMappings/1: required key [SubnetId] not found"), e.getMessage());
        verify(elb, never()).createLoadBalancer(anyString(), anyString(), any(), any(), any(), anyList(), anyList(),
                any(), anyMap());
        verify(elb, never()).setSubnets(anyString(), anyString(), anyList(), anyMap(), any());
    }

    /**
     * A blank {@code SubnetId} is passed on as given, so ELBv2 refuses it as an unknown subnet
     * rather than the mapping being dropped and the balancer created without it.
     */
    @Test
    void aBlankSubnetIdIsPassedOnRatherThanDropped() {
        when(elb.createLoadBalancer(eq(REGION), eq("nlb"), isNull(), eq("network"), isNull(),
                eq(List.of(" ")), anyList(), any(), anyMap()))
                .thenThrow(new AwsException("SubnetNotFound", "The subnet ID ' ' does not exist", 400));
        ObjectNode props = mapper.createObjectNode().put("Name", "nlb").put("Type", "network");
        props.putArray("SubnetMappings").addObject().put("SubnetId", " ");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Nlb"), props, ctx()));

        assertEquals("SubnetNotFound", e.getErrorCode());
    }

    /**
     * On an update of a kept Network Load Balancer, a blank {@code SubnetId} reaches SetSubnets for ELBv2
     * to refuse as an unknown subnet. An Application Load Balancer would get the subnet count error first.
     */
    @Test
    void anUpdateWithABlankSubnetIdIsRefusedByTheMoveAndKeepsNoSnapshot() {
        when(elb.createLoadBalancer(eq(REGION), eq("web"), isNull(), eq("network"), isNull(), anyList(), anyList(),
                any(), anyMap())).thenThrow(new AwsException("DuplicateLoadBalancerName", "exists", 400));
        LoadBalancer kept = loadBalancerOn("web", "subnet-1", "subnet-2");
        kept.setType("network");
        when(elb.describeLoadBalancers(REGION, null, List.of("web"), null, null)).thenReturn(List.of(kept));
        doThrow(new AwsException("SubnetNotFound", "The subnet ID ' ' does not exist", 400))
                .when(elb).setSubnets(REGION, LB_ARN, List.of(" "), Map.of(), null);
        ObjectNode props = mapper.createObjectNode().put("Name", "web").put("Type", "network");
        props.putArray("SubnetMappings").addObject().put("SubnetId", " ");
        StackResource lb = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Nlb");
        lb.getAttributes().put("LoadBalancerName", "web");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(lb, props, ctx(LB_ARN)));

        assertEquals("SubnetNotFound", e.getErrorCode());
        assertNull(lb.getAttributes().get(CfnRollback.LOAD_BALANCER_SUBNETS_UPDATE_SNAPSHOT_ATTR));
    }

    /**
     * {@code Subnets} and {@code SubnetMappings} together fail the resource with the error ELBv2's
     * CreateLoadBalancer gives for both, before any load balancer is created.
     */
    @Test
    void subnetsAndSubnetMappingsTogetherAreRefusedBeforeTheLoadBalancerIsCreated() {
        ObjectNode props = mapper.createObjectNode().put("Name", "nlb").put("Type", "network");
        props.putArray("Subnets").add("subnet-1");
        props.putArray("SubnetMappings").addObject().put("SubnetId", "subnet-2");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(
                resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Nlb"), props, ctx()));

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("You can specify either subnets or subnet mappings, not both", e.getMessage());
        verify(elb, never()).createLoadBalancer(anyString(), anyString(), any(), any(), any(), anyList(), anyList(),
                any(), anyMap());
    }

    /** An empty {@code SubnetMappings} beside {@code Subnets}, as an Fn::If that drops each leaves, is allowed. */
    @Test
    void anEmptySubnetMappingsBesideSubnetsIsAllowed() {
        when(elb.createLoadBalancer(eq(REGION), eq("alb"), isNull(), isNull(), isNull(),
                eq(List.of("subnet-1", "subnet-2")), anyList(), any(), anyMap())).thenReturn(loadBalancer("alb"));
        ObjectNode props = mapper.createObjectNode().put("Name", "alb");
        props.putArray("Subnets").add("subnet-1").add("subnet-2");
        props.putArray("SubnetMappings");

        StackResource r = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        provisioner.provision(r, props, ctx());

        assertEquals(LB_ARN, r.getPhysicalId());
    }

    /** The same on an update of a kept load balancer, before it is moved anywhere. */
    @Test
    void anUpdateWithSubnetsAndSubnetMappingsTogetherLeavesTheKeptLoadBalancerAlone() {
        ObjectNode props = mapper.createObjectNode().put("Name", "web");
        props.putArray("Subnets").add("subnet-1").add("subnet-3");
        props.putArray("SubnetMappings").addObject().put("SubnetId", "subnet-3");
        StackResource lb = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        lb.getAttributes().put("LoadBalancerName", "web");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(lb, props, ctx(LB_ARN)));

        assertEquals("ValidationError", e.getErrorCode());
        verify(elb, never()).createLoadBalancer(anyString(), anyString(), any(), any(), any(), anyList(), anyList(),
                any(), anyMap());
        verify(elb, never()).setSubnets(anyString(), anyString(), anyList(), anyMap(), any());
    }

    /** A stack that goes back gives a listener and a rule the actions they had, also ones a new request may not ask for. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aStackThatGoesBackTakesTheFormerActionsOfAListenerAndARule(boolean created) {
        String listenerType = "AWS::ElasticLoadBalancingV2::Listener";
        String ruleType = "AWS::ElasticLoadBalancingV2::ListenerRule";
        when(elb.describeListeners(REGION, null, List.of(LISTENER_ARN))).thenReturn(List.of(listener(LB_ARN)));
        when(elb.describeRules(REGION, null, List.of(RULE_ARN))).thenReturn(List.of(rule(LISTENER_ARN)));
        when(elb.createListener(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), eq(true)))
                .thenReturn(listener(LB_ARN));
        when(elb.createRule(any(), any(), any(), anyInt(), any(), any(), any(), eq(true)))
                .thenReturn(rule(LISTENER_ARN));
        ObjectNode listener = mapper.createObjectNode().put("LoadBalancerArn", LB_ARN);
        listener.putArray("DefaultActions").addObject().put("Type", "forward").put("TargetGroupArn", TG_ARN);
        ObjectNode rule = mapper.createObjectNode().put("ListenerArn", LISTENER_ARN).put("Priority", "1");
        rule.putArray("Conditions").addObject().put("Field", "path-pattern").putArray("Values").add("/a/*");
        rule.set("Actions", listener.get("DefaultActions"));
        ObjectNode otherListener = listener.deepCopy();
        otherListener.withArray("DefaultActions").addObject().put("Type", "fixed-response");
        ObjectNode otherRule = rule.deepCopy();
        otherRule.withArray("Actions").addObject().put("Type", "fixed-response");

        provisioner.provision(withId(resource(listenerType, "Listener"), created ? null : LISTENER_ARN), listener,
                ProvisionContexts.goingBack(listenerType, created ? null : LISTENER_ARN, otherListener, listener));
        provisioner.provision(withId(resource(ruleType, "Rule"), created ? null : RULE_ARN), rule,
                ProvisionContexts.goingBack(ruleType, created ? null : RULE_ARN, otherRule, rule));

        verify(elb, times(created ? 1 : 0)).createListener(eq(REGION), eq(LB_ARN), eq("HTTP"), eq(80), isNull(),
                anyList(), anyList(), isNull(), isNull(), eq(Map.of()), eq(true));
        verify(elb, times(created ? 1 : 0)).createRule(eq(REGION), eq(LISTENER_ARN), anyList(), eq(1), anyList(),
                eq(List.of()), eq(Map.of()), eq(true));
        verify(elb, times(created ? 0 : 1)).modifyListener(eq(REGION), eq(LISTENER_ARN), eq("HTTP"), eq(80), isNull(),
                anyList(), anyList(), isNull(), isNull(), eq(true));
        verify(elb, times(created ? 0 : 1)).modifyRule(eq(REGION), eq(RULE_ARN), anyList(), anyList(), any(), eq(true));
    }

    @Test
    void anInPlaceListenerUpdateIsRolledBackToTheListenersEarlierSettings() {
        Listener stored = listener(LB_ARN);
        stored.setPort(80);
        when(elb.describeListeners(REGION, null, List.of(LISTENER_ARN))).thenReturn(List.of(stored));
        when(elb.modifyListener(eq(REGION), eq(LISTENER_ARN), eq("HTTP"), eq(8080), isNull(), anyList(), anyList(),
                isNull(), isNull()))
                .thenAnswer(modify -> {
                    stored.setPort(8080);
                    return stored;
                });
        StackResource r = update(resource("AWS::ElasticLoadBalancingV2::Listener", "Listener"), LISTENER_ARN,
                mapper.createObjectNode().put("LoadBalancerArn", LB_ARN).put("Port", "8080"));

        // A restore that fails is owed until a ContinueUpdateRollback completes it.
        doThrow(new AwsException("CertificateNotFound", "gone", 400)).doNothing()
                .when(elb).restoreListenerSettings(eq(REGION), eq(LISTENER_ARN), any());
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        assertTrue(provisioner.rollbackUpdate(r));

        ArgumentCaptor<Listener> restored = ArgumentCaptor.forClass(Listener.class);
        verify(elb, times(2)).restoreListenerSettings(eq(REGION), eq(LISTENER_ARN), restored.capture());
        assertEquals(80, restored.getValue().getPort());
        assertTrue(provisioner.rollbackUpdate(r));
        verify(elb, times(2)).restoreListenerSettings(any(), any(), any());
        verify(elb, never()).deleteListener(anyString(), anyString());
    }

    @Test
    void aRollbackWhoseDeleteFailsStillPointsTheResourceAtThePriorAndPropagates() {
        LoadBalancer renamed = loadBalancer("web-v2");
        renamed.setLoadBalancerArn(LB_ARN.replace("/web/", "/web-v2/"));
        when(elb.createLoadBalancer(eq(REGION), eq("web-v2"), isNull(), isNull(), isNull(), eq(TWO_SUBNETS), anyList(),
                any(), anyMap()))
                .thenReturn(renamed);
        doThrow(new AwsException("ResourceInUse", "listeners attached", 400))
                .when(elb).deleteLoadBalancer(REGION, renamed.getLoadBalancerArn());
        StackResource prior = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        prior.getAttributes().put("LoadBalancerName", "web");
        prior.getAttributes().put("DNSName", "web-123.us-east-1.elb.amazonaws.com");
        StackResource r = update(prior, LB_ARN,
                onTwoSubnets(mapper.createObjectNode().put("Name", "web-v2")));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        assertEquals("ResourceInUse", e.getErrorCode());
        assertEquals(LB_ARN, r.getPhysicalId());
        assertEquals("web", r.getAttributes().get("LoadBalancerName"));
        assertEquals("web-123.us-east-1.elb.amazonaws.com", r.getAttributes().get("DNSName"));

        // The replacement the failed update created stays owed a delete; the restored prior does not.
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(renamed.getLoadBalancerArn(), provisioner.updateCleanupPhysicalId(r));
        Mockito.reset(elb);
        // A retried rollback (ContinueUpdateRollback) re-attempts the delete that failed; succeeding,
        // it owes nothing more and never touches the restored prior.
        assertTrue(provisioner.rollbackUpdate(r));
        verify(elb).deleteLoadBalancer(REGION, renamed.getLoadBalancerArn());
        verify(elb, never()).deleteLoadBalancer(REGION, LB_ARN);
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void anOrphanFromAFailedRollbackSurvivesTheNextProvisionAndIsDeletedWithTheNextReplacement() {
        String orphanArn = LB_ARN.replace("/web/", "/web-v2/");
        LoadBalancer renamed = loadBalancer("web-v2");
        renamed.setLoadBalancerArn(orphanArn);
        when(elb.createLoadBalancer(eq(REGION), eq("web-v2"), isNull(), isNull(), isNull(), eq(TWO_SUBNETS), anyList(),
                any(), anyMap()))
                .thenReturn(renamed);
        doThrow(new AwsException("ResourceInUse", "listeners attached", 400)).when(elb).deleteLoadBalancer(REGION, orphanArn);
        StackResource r = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        r.getAttributes().put("LoadBalancerName", "web");
        r = update(r, LB_ARN, onTwoSubnets(mapper.createObjectNode().put("Name", "web-v2")));
        StackResource replacement = r;
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(replacement));
        assertEquals(LB_ARN, r.getPhysicalId());

        // The next update keeps the name: nothing replaced, but the orphan is still owed.
        when(elb.createLoadBalancer(eq(REGION), eq("web"), isNull(), isNull(), isNull(), anyList(), anyList(),
                any(), anyMap()))
                .thenThrow(new AwsException("DuplicateLoadBalancerName", "exists", 400));
        when(elb.describeLoadBalancers(REGION, null, List.of("web"), null, null)).thenReturn(List.of(loadBalancer("web")));
        r = update(r, LB_ARN, mapper.createObjectNode().put("Name", "web"));
        assertTrue(provisioner.hasReplacementUpdate(r));
        assertEquals(orphanArn, provisioner.updateCleanupPhysicalId(r));
        provisioner.rollbackUpdate(r);
        assertTrue(provisioner.hasReplacementUpdate(r), "a rollback with no replacement of its own does not forget the orphan");
        assertEquals(LB_ARN, r.getPhysicalId());

        // A later replacement adds the prior to the same list; the committed cleanup deletes both.
        LoadBalancer third = loadBalancer("web-v3");
        third.setLoadBalancerArn(LB_ARN.replace("/web/", "/web-v3/"));
        when(elb.createLoadBalancer(eq(REGION), eq("web-v3"), isNull(), isNull(), isNull(), eq(TWO_SUBNETS), anyList(),
                any(), anyMap()))
                .thenReturn(third);
        r = update(r, LB_ARN, onTwoSubnets(mapper.createObjectNode().put("Name", "web-v3")));
        Mockito.reset(elb);
        UpdateCleanupResult cleanup = provisioner.completeUpdate(r);
        assertTrue(cleanup.complete(), cleanup.toString());
        verify(elb).deleteLoadBalancer(REGION, orphanArn);
        verify(elb).deleteLoadBalancer(REGION, LB_ARN);
        verify(elb, never()).deleteLoadBalancer(REGION, third.getLoadBalancerArn());
        assertFalse(provisioner.hasReplacementUpdate(r));
    }

    @Test
    void aFailingEntryDoesNotStopTheOtherEntriesFromBeingTried() {
        String orphanArn = LB_ARN.replace("/web/", "/web-v2/");
        LoadBalancer renamed = loadBalancer("web-v2");
        renamed.setLoadBalancerArn(orphanArn);
        when(elb.createLoadBalancer(eq(REGION), eq("web-v2"), isNull(), isNull(), isNull(), eq(TWO_SUBNETS), anyList(),
                any(), anyMap()))
                .thenReturn(renamed);
        doThrow(new AwsException("ResourceInUse", "listeners attached", 400)).when(elb).deleteLoadBalancer(REGION, orphanArn);
        StackResource r = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        r.getAttributes().put("LoadBalancerName", "web");
        r = update(r, LB_ARN, onTwoSubnets(mapper.createObjectNode().put("Name", "web-v2")));
        StackResource replacement = r;
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(replacement));
        LoadBalancer third = loadBalancer("web-v3");
        third.setLoadBalancerArn(LB_ARN.replace("/web/", "/web-v3/"));
        when(elb.createLoadBalancer(eq(REGION), eq("web-v3"), isNull(), isNull(), isNull(), eq(TWO_SUBNETS), anyList(),
                any(), anyMap()))
                .thenReturn(third);
        r = update(r, LB_ARN, onTwoSubnets(mapper.createObjectNode().put("Name", "web-v3")));

        // The orphan keeps failing; the prior is deleted on the first pass all the same, and the
        // failing entry is reported with its own attempt count until the engine gives up.
        UpdateCleanupResult first = provisioner.completeUpdate(r);
        assertFalse(first.complete());
        assertEquals(orphanArn, first.previousPhysicalId());
        assertEquals(1, first.attempts());
        verify(elb).deleteLoadBalancer(REGION, LB_ARN);
        provisioner.completeUpdate(r);
        UpdateCleanupResult third3 = provisioner.completeUpdate(r);
        assertEquals(3, third3.attempts());
        assertEquals("listeners attached", third3.failureReason());
        verify(elb, Mockito.times(1)).deleteLoadBalancer(REGION, LB_ARN);
        verify(elb, Mockito.times(4)).deleteLoadBalancer(REGION, orphanArn);
    }

    @Test
    void givingUpOnOneEntityDoesNotForgetAnotherThatStillHasAttemptsLeft() {
        String orphanArn = LB_ARN.replace("/web/", "/web-v2/");
        LoadBalancer renamed = loadBalancer("web-v2");
        renamed.setLoadBalancerArn(orphanArn);
        when(elb.createLoadBalancer(eq(REGION), eq("web-v2"), isNull(), isNull(), isNull(), eq(TWO_SUBNETS), anyList(),
                any(), anyMap()))
                .thenReturn(renamed);
        doThrow(new AwsException("ResourceInUse", "listeners attached", 400)).when(elb).deleteLoadBalancer(REGION, orphanArn);
        StackResource r = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        r.getAttributes().put("LoadBalancerName", "web");
        r = update(r, LB_ARN, onTwoSubnets(mapper.createObjectNode().put("Name", "web-v2")));
        StackResource replacement = r;
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(replacement));
        // The orphan uses up its three attempts in a cleanup where it is the only entry.
        for (int i = 0; i < 3; i++) {
            provisioner.completeUpdate(r);
        }
        assertEquals(3, provisioner.completeUpdate(r).attempts());

        // A later replacement lists the prior beside the exhausted orphan; its delete fails once.
        LoadBalancer third = loadBalancer("web-v3");
        third.setLoadBalancerArn(LB_ARN.replace("/web/", "/web-v3/"));
        when(elb.createLoadBalancer(eq(REGION), eq("web-v3"), isNull(), isNull(), isNull(), eq(TWO_SUBNETS), anyList(),
                any(), anyMap()))
                .thenReturn(third);
        r = update(r, LB_ARN, onTwoSubnets(mapper.createObjectNode().put("Name", "web-v3")));
        doThrow(new AwsException("ResourceInUse", "listeners attached", 400)).when(elb).deleteLoadBalancer(REGION, LB_ARN);
        UpdateCleanupResult first = provisioner.completeUpdate(r);
        assertFalse(first.complete());
        assertEquals(1, first.attempts(), "the entry with attempts left is what the engine retries for");
        assertEquals(LB_ARN, first.previousPhysicalId());
        assertEquals(first.previousPhysicalId(), provisioner.updateCleanupPhysicalId(r),
                "progress and failure events name the same entity");

        Mockito.doNothing().when(elb).deleteLoadBalancer(REGION, LB_ARN);
        UpdateCleanupResult second = provisioner.completeUpdate(r);
        assertEquals(3, second.attempts(), "only the exhausted orphan remains");
        assertEquals(orphanArn, second.previousPhysicalId());
        provisioner.clearUpdate(r);
        assertFalse(provisioner.hasReplacementUpdate(r));
        verify(elb, Mockito.times(4)).deleteLoadBalancer(REGION, orphanArn);
    }

    @Test
    void clearingAfterAGiveUpKeepsAnEntryThatStillHasAttemptsLeft() {
        String orphanArn = LB_ARN.replace("/web/", "/web-v2/");
        LoadBalancer renamed = loadBalancer("web-v2");
        renamed.setLoadBalancerArn(orphanArn);
        when(elb.createLoadBalancer(eq(REGION), eq("web-v2"), isNull(), isNull(), isNull(), eq(TWO_SUBNETS), anyList(),
                any(), anyMap()))
                .thenReturn(renamed);
        doThrow(new AwsException("ResourceInUse", "listeners attached", 400)).when(elb).deleteLoadBalancer(REGION, orphanArn);
        StackResource prior = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        prior.getAttributes().put("LoadBalancerName", "web");
        StackResource r = update(prior, LB_ARN,
                onTwoSubnets(mapper.createObjectNode().put("Name", "web-v2")));
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        provisioner.completeUpdate(r);

        provisioner.clearUpdate(r);
        assertTrue(provisioner.hasReplacementUpdate(r), "cleared with attempts left, the orphan is not forgotten");
        assertEquals(orphanArn, provisioner.updateCleanupPhysicalId(r));
    }

    @Test
    void aNonIntegerPortOrPriorityIsAValidationError() {
        StackResource listener = resource("AWS::ElasticLoadBalancingV2::Listener", "Listener");
        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(listener,
                mapper.createObjectNode().put("LoadBalancerArn", LB_ARN).put("Port", "eighty"), ctx()));
        assertEquals("ValidationError", e.getErrorCode());
        assertNull(listener.getPhysicalId());

        StackResource rule = resource("AWS::ElasticLoadBalancingV2::ListenerRule", "Rule");
        assertThrows(AwsException.class, () -> provisioner.provision(rule,
                mapper.createObjectNode().put("ListenerArn", LISTENER_ARN).put("Priority", "high"), ctx()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Port", "HealthCheckIntervalSeconds", "HealthCheckTimeoutSeconds",
            "HealthyThresholdCount", "UnhealthyThresholdCount"})
    void aNonIntegerTargetGroupIntegerIsAValidationError(String property) {
        assertRejected(property, "ten");
    }

    @ParameterizedTest
    @ValueSource(strings = {"Port", "HealthCheckIntervalSeconds", "HealthCheckTimeoutSeconds",
            "HealthyThresholdCount", "UnhealthyThresholdCount"})
    void aLiteralBlankTargetGroupIntegerIsAValidationError(String property) {
        assertRejected(property, "");
        assertRejected(property, "  ");
    }

    private void assertRejected(String property, String value) {
        ObjectNode props = mapper.createObjectNode().put("Name", "web-tg").put(property, value);

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(tgResource, props, ctx()));

        assertEquals("ValidationError", e.getErrorCode());
        assertEquals("Value of property " + property + " must be an integer.", e.getMessage());
        assertNull(tgResource.getPhysicalId());
        anyCreateTargetGroup(verify(elb, never()));
    }

    @Test
    void anIntegerAnIntrinsicResolvesToNothingReachesTheServiceUnset() {
        // Fn::If [cond, 30, AWS::NoValue] drops the property; the engine resolves AWS::NoValue to blank.
        ObjectNode props = lambdaGroup();
        props.putObject("HealthCheckIntervalSeconds").put("Ref", "AWS::NoValue");

        assertCreatedWithEveryOptionalUnset(props);
    }

    @Test
    void absentTargetGroupIntegersReachTheServiceUnset() {
        assertCreatedWithEveryOptionalUnset(lambdaGroup());
    }

    /** Properties of a Lambda target group that name only the group and its type. */
    private ObjectNode lambdaGroup() {
        return mapper.createObjectNode().put("Name", "fn-tg").put("TargetType", "lambda");
    }

    /**
     * Provisions {@code props}, a Lambda group named fn-tg, and asserts the group was created, which the
     * stub allows only when CreateTargetGroup got every optional argument unset.
     */
    private void assertCreatedWithEveryOptionalUnset(ObjectNode props) {
        when(elb.createTargetGroup(eq(REGION), eq("fn-tg"), isNull(), isNull(), isNull(), isNull(), eq("lambda"),
                isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(), isNull(),
                isNull(), eq(Map.of()))).thenReturn(targetGroup("fn-tg"));

        provisioner.provision(tgResource, props, ctx());

        assertEquals(TG_ARN, tgResource.getPhysicalId());
    }

    /** A target as the group and the record carry it: its Id, port and zone, the last two null when unset. */
    private TargetDescription target(String id, Integer port, String zone) {
        return mapper.convertValue(mapper.createObjectNode().put("id", id).put("port", port)
                .put("availabilityZone", zone), TargetDescription.class);
    }

    private TargetDescription target(String id) {
        return target(id, null, null);
    }

    private static List<String> described(List<TargetDescription> targets) {
        return targets.stream().map(t -> t.getId() + ":" + t.getPort() + ":" + t.getAvailabilityZone()).toList();
    }

    private String recordOf(TargetDescription... targets) {
        return mapper.valueToTree(List.of(targets)).toString();
    }

    /** Target group properties declaring {@code targets}, or no Targets when there are none. */
    private ObjectNode declaring(TargetDescription... targets) {
        ObjectNode props = mapper.createObjectNode().put("Name", "web-tg").put("Port", "80");
        if (targets.length > 0) {
            ArrayNode list = props.putArray("Targets");
            for (TargetDescription target : targets) {
                ObjectNode item = list.addObject().put("Id", target.getId());
                if (target.getPort() != null) {
                    item.put("Port", String.valueOf(target.getPort()));
                }
                if (target.getAvailabilityZone() != null) {
                    item.put("AvailabilityZone", target.getAvailabilityZone());
                }
            }
        }
        return props;
    }

    private TargetGroup targetGroupOnPort80() {
        TargetGroup tg = targetGroup("web-tg");
        tg.setPort(80);
        return tg;
    }

    private void priorHealth() {
        group.setHealthCheckProtocol("TCP");
        group.setHealthCheckPort("traffic-port");
        group.setHealthCheckEnabled(true);
        group.setHealthCheckPath("/");
        group.setHealthCheckIntervalSeconds(30);
        group.setHealthCheckTimeoutSeconds(5);
        group.setHealthyThresholdCount(5);
        group.setUnhealthyThresholdCount(2);
        group.setMatcher("200");
    }

    private ObjectNode changedHealth(TargetDescription... targets) {
        ObjectNode props = declaring(targets).put("HealthCheckProtocol", "HTTP")
                .put("HealthCheckPort", "8888").put("HealthCheckEnabled", false)
                .put("HealthCheckPath", "/ready").put("HealthCheckIntervalSeconds", 15)
                .put("HealthCheckTimeoutSeconds", 4).put("HealthyThresholdCount", 4)
                .put("UnhealthyThresholdCount", 5);
        props.putObject("Matcher").put("HttpCode", "200-299");
        return props;
    }

    private void verifyHealthRestored(int calls) {
        verify(elb, times(calls)).restoreHealthCheck(eq(REGION), eq(TG_ARN),
                argThat(ElbV2CfnProvisionerTest::isPriorHealth));
    }

    private static boolean isPriorHealth(TargetGroup prior) {
        return "TCP".equals(prior.getHealthCheckProtocol()) && "traffic-port".equals(prior.getHealthCheckPort())
                && Boolean.TRUE.equals(prior.getHealthCheckEnabled()) && "/".equals(prior.getHealthCheckPath())
                && Integer.valueOf(30).equals(prior.getHealthCheckIntervalSeconds())
                && Integer.valueOf(5).equals(prior.getHealthCheckTimeoutSeconds())
                && Integer.valueOf(5).equals(prior.getHealthyThresholdCount())
                && Integer.valueOf(2).equals(prior.getUnhealthyThresholdCount()) && "200".equals(prior.getMatcher());
    }

    @Test
    void keptGroupUpdatesHealthAndRetainsSnapshotUntilCommit() {
        priorHealth();
        keptTargetGroupUpdatedTo(List.of(), changedHealth(), null);

        verify(elb).modifyTargetGroup(REGION, TG_ARN, "HTTP", "8888", false,
                "/ready", 15, 4, 4, 5, "200-299", null);
        assertTrue(tgResource.getAttributes().containsKey(HEALTH_SNAPSHOT));
        provisioner.completeUpdate(tgResource);
        assertFalse(tgResource.getAttributes().containsKey(HEALTH_SNAPSHOT));
        provisioner.rollbackUpdate(tgResource);
        verifyHealthRestored(0);
    }

    @Test
    void omittedHealthFieldsRemainUnsetInTheUpdate() {
        priorHealth();
        keptTargetGroupUpdatedTo(List.of(), declaring().put("HealthCheckPath", "/ready"), null);

        verify(elb).modifyTargetGroup(REGION, TG_ARN, null, null, null,
                "/ready", null, null, null, null, null, null);
        assertTrue(provisioner.rollbackUpdate(tgResource));
        verifyHealthRestored(1);
    }

    /** An update of the kept group from {@code prior} to {@code props}, each of them health check settings. */
    private void healthUpdated(ObjectNode prior, ObjectNode props) throws Exception {
        priorHealth();
        keptTargetGroupUpdatedTo(List.of(), props, null,
                ProvisionContexts.update(REGION, "000000000000", "my-stack", TG_ARN, prior.toString()));
    }

    @Test
    void droppedHealthSettingsGoBackToTheirDefaultsAndARollbackRestoresThem() throws Exception {
        group.setProtocol("HTTP");
        group.setTargetType("ip");
        healthUpdated(changedHealth().put("Port", "80"), declaring());

        verify(elb).modifyTargetGroup(REGION, TG_ARN, "HTTP", "traffic-port", true, "/", 30, 5, 5, 2, "200", null);
        assertTrue(provisioner.rollbackUpdate(tgResource));
        verifyHealthRestored(1);
    }

    @Test
    void aTcpGroupThatDropsItsHttpCheckGetsATcpCheckWithoutPathAndMatcher() throws Exception {
        group.setProtocol("TCP");
        group.setTargetType("ip");
        healthUpdated(changedHealth().put("Port", "80"), declaring());

        verify(elb).modifyTargetGroup(REGION, TG_ARN, "TCP", "traffic-port", true, null, 30, 5, 5, 2, null, null);
    }

    @Test
    void aDroppedMatcherOfAGrpcGroupGoesBackToTheGrpcDefault() throws Exception {
        group.setProtocol("HTTP");
        group.setProtocolVersion("GRPC");
        ObjectNode prior = declaring().put("HealthCheckProtocol", "HTTP");
        prior.putObject("Matcher").put("GrpcCode", "0-5");
        healthUpdated(prior, declaring().put("HealthCheckProtocol", "HTTP"));

        verify(elb).modifyTargetGroup(REGION, TG_ARN, "HTTP", null, null, null, null, null, null, null, "200", "12");
    }

    @Test
    void onlyTheDroppedHealthSettingIsReset() throws Exception {
        healthUpdated(declaring().put("HealthCheckIntervalSeconds", 11).put("HealthCheckPort", "81"),
                declaring().put("HealthCheckPort", "82"));

        verify(elb).modifyTargetGroup(REGION, TG_ARN, null, "82", null, null, 30, null, null, null, null, null);
    }

    @Test
    void matcherUpdateIncludesTheGrpcCodeAndRestoresItOnRollback() {
        group.setHealthCheckProtocol("HTTP");
        group.setMatcher("200");
        group.setGrpcMatcher("0");
        ObjectNode props = declaring().put("ProtocolVersion", "GRPC");
        props.putObject("Matcher").put("GrpcCode", "0-5");
        keptTargetGroupUpdatedTo(List.of(), props, null);

        verify(elb).modifyTargetGroup(REGION, TG_ARN, null, null, null,
                null, null, null, null, null, null, "0-5");
        assertTrue(provisioner.rollbackUpdate(tgResource));
        verify(elb).restoreHealthCheck(eq(REGION), eq(TG_ARN),
                argThat(saved -> "0".equals(saved.getGrpcMatcher()) && "200".equals(saved.getMatcher())));
    }

    @Test
    void aTargetGroupOfSomebodyElseIsNotTakenOver() {
        AwsException taken = new AwsException("DuplicateTargetGroupName", "exists", 400);
        when(anyCreateTargetGroup(elb)).thenThrow(taken);
        when(elb.describeTargetGroups(REGION, null, null, List.of("web-tg"))).thenReturn(List.of(group));
        ObjectNode props = changedHealth(target("10.0.0.5", 80, null)).put("Name", "web-tg");

        assertSame(taken, assertThrows(AwsException.class, () -> provisioner.provision(tgResource, props, ctx())));

        assertNull(tgResource.getPhysicalId(), "the stack would delete what it has no part in");
        verify(elb, never()).registerTargets(any(), any(), anyList());
        verify(elb, never()).deleteTargetGroup(any(), any());
    }

    @Test
    void aCreateDoesNotModifyHealth() {
        priorHealth();
        when(anyCreateTargetGroup(elb)).thenReturn(group);
        provisioner.provision(tgResource, changedHealth().put("Name", "web-tg"), ctx());

        verify(elb, never()).modifyTargetGroup(any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any());
        assertFalse(tgResource.getAttributes().containsKey(HEALTH_SNAPSHOT));
    }

    @Test
    void registrationFailureRestoresHealthImmediately() {
        priorHealth();
        AwsException refusal = refusingRegistration();
        assertEquals(refusal, assertThrows(AwsException.class, () -> keptTargetGroupUpdatedTo(
                List.of(), changedHealth(target("10.0.0.5", 70000, null)), null)));

        verifyHealthRestored(1);
        assertFalse(tgResource.getAttributes().containsKey(HEALTH_SNAPSHOT));
        verify(elb, never()).deleteTargetGroup(any(), any());
    }

    @Test
    void anUpdateSendsNoAttributeValueTheTargetGroupHas() {
        when(elb.describeTargetGroupAttributes(REGION, TG_ARN))
                .thenReturn(Map.of("proxy_protocol_v2.enabled", "false", "earlier.key", "x"));
        ObjectNode desired = declaring();
        desired.putArray("TargetGroupAttributes")
                .add(mapper.createObjectNode().put("Key", "earlier.key").put("Value", "x"))
                .add(mapper.createObjectNode().put("Key", "proxy_protocol_v2.enabled").put("Value", "true"));

        keptTargetGroupUpdatedTo(List.of(), desired, null);

        verify(elb).modifyTargetGroupAttributes(REGION, TG_ARN, Map.of("proxy_protocol_v2.enabled", "true"));
    }

    @Test
    void registrationFailureRestoresDeclaredAttributesAndHealthIndependently() {
        priorHealth();
        when(elb.describeTargetGroupAttributes(REGION, TG_ARN))
                .thenReturn(Map.of("proxy_protocol_v2.enabled", "false"));
        ObjectNode desired = changedHealth(target("10.0.0.5", 70000, null));
        desired.putArray("TargetGroupAttributes").addObject()
                .put("Key", "proxy_protocol_v2.enabled").put("Value", "true");
        AwsException refusal = refusingRegistration();

        assertSame(refusal, assertThrows(AwsException.class,
                () -> keptTargetGroupUpdatedTo(List.of(), desired, null)));

        verify(elb).modifyTargetGroupAttributes(REGION, TG_ARN, Map.of("proxy_protocol_v2.enabled", "true"));
        verify(elb).restoreTargetGroupAttributes(REGION, TG_ARN, Map.of("proxy_protocol_v2.enabled", "false"));
        verifyHealthRestored(1);
        verify(elb, never()).deregisterTargets(any(), any(), any());
        assertFalse(tgResource.getAttributes().containsKey(CfnRollback.TARGET_GROUP_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR));
        assertFalse(tgResource.getAttributes().containsKey(HEALTH_SNAPSHOT));
    }

    // Catches: a stack an earlier version left in the middle of an update, whose former attribute is refused by now.
    @ParameterizedTest
    @ValueSource(strings = {"AWS::ElasticLoadBalancingV2::LoadBalancer", "AWS::ElasticLoadBalancingV2::TargetGroup"})
    void theAttributesOfAnEarlierVersionsUpdateArePutBackUnchecked(String type) {
        StackResource r = resource(type, "Res");
        boolean loadBalancer = type.endsWith("LoadBalancer");
        r.setPhysicalId(loadBalancer ? LB_ARN : TG_ARN);
        r.getAttributes().put(ElbV2CfnProvisioner.ATTRIBUTES_UPDATE_SNAPSHOT_ATTR,
                "{\"slow_start.duration_seconds\":\"30\"}");

        assertTrue(provisioner.rollbackUpdate(r));

        Map<String, String> prior = Map.of("slow_start.duration_seconds", "30");
        if (loadBalancer) {
            verify(elb).restoreLoadBalancerAttributes(REGION, LB_ARN, prior);
        } else {
            verify(elb).restoreTargetGroupAttributes(REGION, TG_ARN, prior);
        }
        assertFalse(r.getAttributes().containsKey(ElbV2CfnProvisioner.ATTRIBUTES_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void failedAttributeUndoStillRestoresHealthAndCarriesItsSnapshotForRetry() {
        priorHealth();
        Map<String, String> prior = Map.of("proxy_protocol_v2.enabled", "false");
        when(elb.describeTargetGroupAttributes(REGION, TG_ARN)).thenReturn(prior);
        ObjectNode desired = changedHealth(target("10.0.0.5", 70000, null));
        desired.putArray("TargetGroupAttributes").addObject()
                .put("Key", "proxy_protocol_v2.enabled").put("Value", "true");
        AwsException undoFailure = internalFailure();
        doThrow(undoFailure).doNothing().when(elb).restoreTargetGroupAttributes(REGION, TG_ARN, prior);
        AwsException refusal = refusingRegistration();

        assertSame(refusal, assertThrows(AwsException.class,
                () -> keptTargetGroupUpdatedTo(List.of(), desired, null)));

        assertEquals(List.of(undoFailure), List.of(refusal.getSuppressed()));
        verifyHealthRestored(1);
        assertTrue(tgResource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        assertTrue(tgResource.getAttributes().containsKey(CfnRollback.TARGET_GROUP_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR));
        restored.setPhysicalId(TG_ARN);
        restored.setResourceType(tgResource.getResourceType());
        provisioner.mergeFailedUpdateResourceTracking(restored, tgResource);
        assertTrue(restored.getAttributes().containsKey(CfnRollback.TARGET_GROUP_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR));
        assertTrue(provisioner.rollbackUpdate(restored));
        verify(elb, times(2)).restoreTargetGroupAttributes(REGION, TG_ARN, prior);
        assertFalse(restored.getAttributes().containsKey(CfnRollback.TARGET_GROUP_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR));
        verify(elb, never()).deregisterTargets(any(), any(), any());
    }

    @Test
    void laterRollbackRestoresBothHealthAndRegistrations() {
        priorHealth();
        keptTargetGroupUpdatedTo(List.of(target("10.0.0.1", 80, null)),
                changedHealth(target("10.0.0.2")), recordOf(target("10.0.0.1")));

        assertTrue(provisioner.rollbackUpdate(tgResource));

        assertSecondTargetSwappedBack();
        verifyHealthRestored(1);
        assertFalse(tgResource.getAttributes().containsKey(HEALTH_SNAPSHOT));
    }

    @Test
    void failedHealthUndoSurvivesRestoringThePreviousResourceAndCanBeRetried() {
        priorHealth();
        doThrow(internalFailure()).doNothing().when(elb).restoreHealthCheck(eq(REGION), eq(TG_ARN),
                argThat(ElbV2CfnProvisionerTest::isPriorHealth));
        refusingRegistration();
        assertThrows(AwsException.class, () -> keptTargetGroupUpdatedTo(
                List.of(), changedHealth(target("10.0.0.5", 70000, null)), null));

        assertTrue(tgResource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        restored.setPhysicalId(TG_ARN);
        restored.setResourceType(tgResource.getResourceType());
        provisioner.mergeFailedUpdateResourceTracking(restored, tgResource);
        assertTrue(restored.getAttributes().containsKey(HEALTH_SNAPSHOT));
        assertTrue(provisioner.rollbackUpdate(restored));
        verifyHealthRestored(2);
        assertFalse(restored.getAttributes().containsKey(HEALTH_SNAPSHOT));
    }

    @Test
    void aRollbackPutsBackAnAttributeValueAnEarlierVersionStored() {
        tgResource.setPhysicalId(TG_ARN);
        tgResource.getAttributes().put(ElbV2CfnProvisioner.ATTRIBUTES_UPDATE_SNAPSHOT_ATTR,
                "{\"deregistration_delay.timeout_seconds\":\"soon\"}");

        assertTrue(provisioner.rollbackUpdate(tgResource));

        verify(elb).restoreTargetGroupAttributes(REGION, TG_ARN,
                Map.of("deregistration_delay.timeout_seconds", "soon"));
        assertFalse(tgResource.getAttributes().containsKey(ElbV2CfnProvisioner.ATTRIBUTES_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void failedAttributeUndoStillRestoresTheTagsAndRetainsTheAttributeRetry() {
        tgResource.setPhysicalId(TG_ARN);
        tgResource.getAttributes().put(ElbV2CfnProvisioner.ATTRIBUTES_UPDATE_SNAPSHOT_ATTR,
                "{\"stickiness.enabled\":\"false\"}");
        tgResource.getAttributes().put(TAGS_SNAPSHOT, PRIOR_TEAM_TAG);
        doThrow(internalFailure()).when(elb).restoreTargetGroupAttributes(REGION, TG_ARN,
                Map.of("stickiness.enabled", "false"));

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(tgResource));

        verify(elb).addTags(List.of(TG_ARN), Map.of("team", "a"));
        assertFalse(tgResource.getAttributes().containsKey(TAGS_SNAPSHOT));
        assertTrue(tgResource.getAttributes().containsKey(ElbV2CfnProvisioner.ATTRIBUTES_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void failedTagUndoStillRestoresTheAttributesOfALoadBalancerAndRetainsTheTagRetry() {
        StackResource balancer = resource("AWS::ElasticLoadBalancingV2::LoadBalancer", "Alb");
        balancer.setPhysicalId(LB_ARN);
        balancer.getAttributes().put(ElbV2CfnProvisioner.ATTRIBUTES_UPDATE_SNAPSHOT_ATTR,
                "{\"idle_timeout.timeout_seconds\":\"60\"}");
        balancer.getAttributes().put(TAGS_SNAPSHOT, PRIOR_TEAM_TAG);
        doThrow(internalFailure()).when(elb).addTags(List.of(LB_ARN), Map.of("team", "a"));

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(balancer));

        verify(elb).restoreLoadBalancerAttributes(REGION, LB_ARN, Map.of("idle_timeout.timeout_seconds", "60"));
        assertFalse(balancer.getAttributes().containsKey(ElbV2CfnProvisioner.ATTRIBUTES_UPDATE_SNAPSHOT_ATTR));
        assertTrue(balancer.getAttributes().containsKey(TAGS_SNAPSHOT));
    }

    @Test
    void failedRegistrationUndoStillRestoresHealthAndRetainsRegistrationRetry() {
        priorHealth();
        keptTargetGroupUpdatedTo(List.of(target("10.0.0.1", 80, null)),
                changedHealth(target("10.0.0.2")), recordOf(target("10.0.0.1")));
        failingDeregistration(internalFailure(), 1);

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(tgResource));

        verifyHealthRestored(1);
        assertFalse(tgResource.getAttributes().containsKey(HEALTH_SNAPSHOT));
        assertTrue(tgResource.getAttributes().containsKey(TARGETS_SNAPSHOT));
        assertTrue(provisioner.rollbackUpdate(tgResource));
        verifyHealthRestored(1);
        assertFalse(tgResource.getAttributes().containsKey(TARGETS_SNAPSHOT));
    }

    @Test
    void mutationBeforePersistenceFailureStillRestoresThePriorHealthSnapshot() {
        priorHealth();
        Mockito.doAnswer(invocation -> {
            group.setHealthCheckProtocol("HTTP");
            group.setHealthCheckPort("8888");
            throw internalFailure();
        }).when(elb).modifyTargetGroup(REGION, TG_ARN, "HTTP", "8888", false,
                "/ready", 15, 4, 4, 5, "200-299", null);

        assertThrows(AwsException.class, () -> keptTargetGroupUpdatedTo(List.of(), changedHealth(), null));

        verifyHealthRestored(1);
        assertFalse(tgResource.getAttributes().containsKey(HEALTH_SNAPSHOT));
    }

    /** Replaces what is registered on {@link #group}. */
    private void registered(List<TargetDescription> targets) {
        group.getTargets().clear();
        group.getTargets().addAll(targets);
    }

    /** CreateTargetGroup with any arguments, called on {@code service}: the mock, or a verification of it. */
    private static TargetGroup anyCreateTargetGroup(ElbV2Service service) {
        return service.createTargetGroup(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    /** Provisions {@link #tgResource} as {@link #group}, which the provision creates, declaring {@code targets}. */
    private void createdTargetGroupDeclaring(ProvisionContext ctx, TargetDescription... targets) {
        when(anyCreateTargetGroup(elb)).thenReturn(group);
        provisioner.provision(tgResource, declaring(targets), ctx);
    }

    /**
     * Provisions an update of {@link #tgResource}, whose group the stack keeps with {@code onTheGroup}
     * registered, to {@code props}, with {@code record} as the targets the last template declared, or
     * none recorded when it is null.
     */
    private void keptTargetGroupUpdatedTo(List<TargetDescription> onTheGroup, ObjectNode props, String record) {
        keptTargetGroupUpdatedTo(onTheGroup, props, record, ctx(TG_ARN));
    }

    private void keptTargetGroupUpdatedTo(List<TargetDescription> onTheGroup, ObjectNode props, String record,
                                          ProvisionContext ctx) {
        registered(onTheGroup);
        when(elb.getTargetGroup(REGION, TG_ARN)).thenReturn(group);
        tgResource.setPhysicalId(TG_ARN);
        tgResource.getAttributes().put("TargetGroupName", "web-tg");
        if (record != null) {
            tgResource.getAttributes().put(DECLARED_TARGETS, record);
        }
        provisioner.provision(tgResource, props, ctx);
    }

    /**
     * An update of the kept group from a template declaring 10.0.0.1 to one declaring 10.0.0.2, with
     * 10.0.0.1 and 10.0.0.9, registered outside the stack, on the group.
     */
    private void keptGroupSwitchedToASecondTarget() {
        keptTargetGroupUpdatedTo(List.of(target("10.0.0.1", 80, null), target("10.0.0.9", 80, null)),
                declaring(target("10.0.0.2")), recordOf(target("10.0.0.1")));
    }

    /** {@link #keptGroupSwitchedToASecondTarget}, checked to leave the snapshot and prior record for a later step. */
    private void keptGroupSwitchedLeavingItsRecords() {
        keptGroupSwitchedToASecondTarget();
        assertTrue(tgResource.getAttributes().containsKey(TARGETS_SNAPSHOT));
        assertTrue(tgResource.getAttributes().containsKey(DECLARED_TARGETS_PRIOR));
    }

    /** Asserts that 10.0.0.2 was registered and deregistered again, and 10.0.0.1 deregistered and registered again. */
    private void assertSecondTargetSwappedBack() {
        assertEquals(List.of("10.0.0.2:null:null", "10.0.0.1:80:null"), registeredBy(2));
        assertEquals(List.of("10.0.0.1:80:null", "10.0.0.2:null:null"), deregisteredBy(2));
    }

    private static AwsException internalFailure() {
        return new AwsException("InternalFailure", "storage failed", 500);
    }

    /** Makes deleting {@link #group} fail, and returns the failure. */
    private AwsException failingGroupDelete() {
        AwsException deleteFailure = internalFailure();
        doThrow(deleteFailure).when(elb).deleteTargetGroup(REGION, TG_ARN);
        return deleteFailure;
    }

    /** Makes the first RegisterTargets call refuse its targets, as it refuses a port out of range, and returns it. */
    private AwsException refusingRegistration() {
        AwsException refusal = new AwsException("ValidationError", "port out of range", 400);
        doThrow(refusal).doNothing().when(elb).registerTargets(eq(REGION), eq(TG_ARN), anyList());
        return refusal;
    }

    /** Makes DeregisterTargets throw {@code failure} on its first {@code calls} calls, and returns it. */
    private AwsException failingDeregistration(AwsException failure, int calls) {
        Stubber stub = doThrow(failure);
        for (int i = 1; i < calls; i++) {
            stub = stub.doThrow(failure);
        }
        stub.doNothing().when(elb).deregisterTargets(eq(REGION), eq(TG_ARN), anyList());
        return failure;
    }

    private List<String> registeredBy(int calls) {
        return targetsSentBy(calls,
                (service, sent) -> service.registerTargets(eq(REGION), eq(TG_ARN), sent.capture()));
    }

    private List<String> deregisteredBy(int calls) {
        return targetsSentBy(calls,
                (service, sent) -> service.deregisterTargets(eq(REGION), eq(TG_ARN), sent.capture()));
    }

    /** The targets handed to {@code call}, made on a verification of the mock, over its {@code calls} calls. */
    @SuppressWarnings("unchecked")
    private List<String> targetsSentBy(int calls,
                                       BiConsumer<ElbV2Service, ArgumentCaptor<List<TargetDescription>>> call) {
        ArgumentCaptor<List<TargetDescription>> sent = ArgumentCaptor.forClass(List.class);
        call.accept(verify(elb, times(calls)), sent);
        return sent.getAllValues().stream().flatMap(targets -> described(targets).stream()).toList();
    }

    @Test
    void aCreatedTargetGroupRegistersTheDeclaredTargetsAndRecordsThem() {
        createdTargetGroupDeclaring(ctx(), target("i-1"), target("i-1", 8080, null));

        assertEquals(List.of("i-1:null:null", "i-1:8080:null"), registeredBy(1));
        verify(elb, never()).deregisterTargets(any(), any(), any());
        assertEquals(recordOf(target("i-1"), target("i-1", 8080, null)),
                tgResource.getAttributes().get(DECLARED_TARGETS));
        assertFalse(tgResource.getAttributes().containsKey(TARGETS_SNAPSHOT), "a create has nothing to roll back");
    }

    @Test
    void aTargetWithoutAnIdFailsBeforeTheGroupIsCreated() {
        ObjectNode props = declaring();
        props.putArray("Targets").addObject().put("Port", "80");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(tgResource, props, ctx()));

        assertEquals("InvalidRequest", e.getErrorCode());
        assertEquals("Model validation failed (#/Targets/0: required key [Id] not found)", e.getMessage());
        anyCreateTargetGroup(verify(elb, never()));
    }

    @Test
    void refusedTargetsDeleteTheGroupThisProvisionCreated() {
        AwsException refusal = refusingRegistration();
        AwsException deleteFailure = failingGroupDelete();

        AwsException e = assertThrows(AwsException.class,
                () -> createdTargetGroupDeclaring(ctx(), target("10.0.0.5", 70000, null)));

        assertEquals(refusal, e);
        assertEquals(List.of(deleteFailure), List.of(e.getSuppressed()));
        verify(elb).deleteTargetGroup(REGION, TG_ARN);
        // A group whose delete failed stays marked as the stack's, so the stack's rollback deletes it.
        assertEquals(TG_ARN, tgResource.getPhysicalId());
        assertEquals("true", tgResource.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    @Test
    void aTargetRefusedOnAKeptGroupIsNotDeregisteredOnTheWayBack() {
        AwsException refusal = refusingRegistration();

        assertEquals(refusal, assertThrows(AwsException.class, this::keptGroupSwitchedToASecondTarget));

        // RegisterTargets registered nothing, so the way back has nothing to deregister.
        verify(elb, never()).deregisterTargets(any(), any(), any());
        verify(elb, never()).deleteTargetGroup(any(), any());
        assertFalse(tgResource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void aFailedDeregistrationPutsAKeptGroupBack() {
        AwsException failure = failingDeregistration(internalFailure(), 1);

        assertEquals(failure, assertThrows(AwsException.class, this::keptGroupSwitchedToASecondTarget));

        assertSecondTargetSwappedBack();
        verify(elb, never()).deleteTargetGroup(any(), any());
        assertFalse(tgResource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void anUndoThatFailsLeavesItsSnapshotForTheRestoredResource() {
        failingDeregistration(internalFailure(), 2);
        assertThrows(AwsException.class, this::keptGroupSwitchedToASecondTarget);

        provisioner.mergeFailedUpdateResourceTracking(restored, tgResource);

        assertTrue(tgResource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        assertTrue(restored.getAttributes().containsKey(TARGETS_SNAPSHOT));
        assertEquals(tgResource.getAttributes().get(TARGETS_SNAPSHOT), restored.getAttributes().get(TARGETS_SNAPSHOT));
    }

    @Test
    void aSnapshotWithoutAFailedUndoStaysWithTheFailedAttempt() {
        tgResource.getAttributes().put(TARGETS_SNAPSHOT, "{\"added\":[],\"removed\":[]}");

        provisioner.mergeFailedUpdateResourceTracking(restored, tgResource);

        assertFalse(restored.getAttributes().containsKey(TARGETS_SNAPSHOT));
    }

    @Test
    void aReplacementRegistersOnTheNewGroupAndItsRollbackRestoresTheRecordEvenWhenTheDeleteFails() {
        String priorArn = TG_ARN.replace("web-tg/73e2d6bc24d8a067", "old-tg/0123456789abcdef");
        StackResource prior = resource("AWS::ElasticLoadBalancingV2::TargetGroup", "Tg");
        prior.getAttributes().put(DECLARED_TARGETS, recordOf(target("10.0.0.1")));

        when(anyCreateTargetGroup(elb)).thenReturn(group);
        StackResource updated = update(prior, priorArn, declaring(target("10.0.0.2")));

        assertEquals(TG_ARN, updated.getPhysicalId());
        assertEquals(List.of("10.0.0.2:null:null"), registeredBy(1));
        verify(elb, never()).deregisterTargets(any(), any(), any());
        assertFalse(updated.getAttributes().containsKey(TARGETS_SNAPSHOT), "the new group has nothing to put back");
        failingGroupDelete();

        AwsException e = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(updated));

        assertEquals("InternalFailure", e.getErrorCode(), "the replacement's delete failed");
        assertEquals(priorArn, updated.getPhysicalId());
        assertEquals(recordOf(target("10.0.0.1")), updated.getAttributes().get(DECLARED_TARGETS));
        assertFalse(updated.getAttributes().containsKey(DECLARED_TARGETS_PRIOR));
    }

    @Test
    void anUpdateSwapsTheDeclaredTargetsAndARollbackSwapsThemBack() {
        keptGroupSwitchedToASecondTarget();

        assertEquals(List.of("10.0.0.2:null:null"), registeredBy(1));
        assertEquals(List.of("10.0.0.1:80:null"), deregisteredBy(1), "the target registered outside the stack stays");
        InOrder order = inOrder(elb);
        order.verify(elb).registerTargets(eq(REGION), eq(TG_ARN), anyList());
        order.verify(elb).deregisterTargets(eq(REGION), eq(TG_ARN), anyList());
        assertEquals(recordOf(target("10.0.0.2")), tgResource.getAttributes().get(DECLARED_TARGETS));
        verify(elb).requireAllowedTargets(eq(REGION), eq(TG_ARN), anyList());

        assertTrue(provisioner.rollbackUpdate(tgResource));

        assertSecondTargetSwappedBack();
        // What the group had goes back whatever it was, so a target registered before the check does too.
        verify(elb).requireAllowedTargets(eq(REGION), eq(TG_ARN), anyList());
        assertEquals(recordOf(target("10.0.0.1")), tgResource.getAttributes().get(DECLARED_TARGETS));
        assertFalse(tgResource.getAttributes().containsKey(DECLARED_TARGETS_PRIOR));
        assertFalse(tgResource.getAttributes().containsKey(TARGETS_SNAPSHOT));
    }

    @Test
    void aTargetDeclaredInAnotherZoneIsRegisteredOverAndARollbackPutsTheZoneBack() {
        keptTargetGroupUpdatedTo(List.of(target("10.0.0.1", 80, null)), declaring(target("10.0.0.1", null, "all")),
                recordOf(target("10.0.0.1")));

        assertEquals(List.of("10.0.0.1:null:all"), registeredBy(1));
        verify(elb, never()).deregisterTargets(any(), any(), any());

        assertTrue(provisioner.rollbackUpdate(tgResource));

        assertEquals(List.of("10.0.0.1:null:all", "10.0.0.1:80:null"), registeredBy(2));
        verify(elb, never()).deregisterTargets(any(), any(), any());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "not json")
    void aGroupWithNoReadableRecordRegistersItsTargetsAndDeregistersNothing(String record) {
        // Provisioned before Floci registered targets, or with a record that cannot be read, so nothing
        // registered is known to be the stack's.
        keptTargetGroupUpdatedTo(List.of(target("10.0.0.1", 80, null)), declaring(target("10.0.0.2")), record);

        assertEquals(List.of("10.0.0.2:null:null"), registeredBy(1));
        verify(elb, never()).deregisterTargets(any(), any(), any());
        assertEquals(recordOf(target("10.0.0.2")), tgResource.getAttributes().get(DECLARED_TARGETS));
    }

    @Test
    void droppingTargetsDeregistersOnlyTheDeclaredOnes() {
        keptTargetGroupUpdatedTo(List.of(target("i-1", 80, null), target("i-1", 8080, null), target("i-2", 80, null)),
                declaring(), recordOf(target("i-1"), target("i-2", 80, null)));

        assertEquals(List.of("i-1:80:null", "i-2:80:null"), deregisteredBy(1));
        verify(elb, never()).registerTargets(any(), any(), any());
        assertEquals("[]", tgResource.getAttributes().get(DECLARED_TARGETS));
    }

    @Test
    void anUpdateThatChangesNoRegistrationDropsAnEarlierSnapshotAndHasNothingToRollBack() {
        keptGroupSwitchedLeavingItsRecords();
        registered(List.of(target("10.0.0.2", 80, null), target("10.0.0.9", 80, null)));

        provisioner.provision(tgResource, declaring(target("10.0.0.2", 80, null)), ctx(TG_ARN));

        assertFalse(tgResource.getAttributes().containsKey(TARGETS_SNAPSHOT));
        assertTrue(provisioner.rollbackUpdate(tgResource));
        assertEquals(List.of("10.0.0.2:null:null"), registeredBy(1));
        assertEquals(List.of("10.0.0.1:80:null"), deregisteredBy(1));
    }

    @Test
    void aRollbackOfAGroupGoneSinceTheUpdateFailsAndKeepsTheSnapshot() {
        keptGroupSwitchedToASecondTarget();
        failingDeregistration(new AwsException("TargetGroupNotFound", "gone", 400), 1);

        AwsException e = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(tgResource));

        assertEquals("TargetGroupNotFound", e.getErrorCode());
        assertTrue(tgResource.getAttributes().containsKey(TARGETS_SNAPSHOT), "a retried rollback tries again");
    }

    @Test
    void aCommittedUpdateSpendsTheTargetSnapshotAndPriorRecord() {
        keptGroupSwitchedLeavingItsRecords();

        provisioner.completeUpdate(tgResource);

        assertFalse(tgResource.getAttributes().containsKey(TARGETS_SNAPSHOT));
        assertFalse(tgResource.getAttributes().containsKey(DECLARED_TARGETS_PRIOR));
        assertEquals(recordOf(target("10.0.0.2")), tgResource.getAttributes().get(DECLARED_TARGETS));
    }

    @Test
    void deletesCallTheServiceAndPropagateItsRefusals() {
        provisioner.delete("AWS::ElasticLoadBalancingV2::LoadBalancer", LB_ARN, REGION);
        provisioner.delete("AWS::ElasticLoadBalancingV2::Listener", LISTENER_ARN, REGION);
        provisioner.delete("AWS::ElasticLoadBalancingV2::ListenerRule", RULE_ARN, REGION);
        verify(elb).deleteLoadBalancer(REGION, LB_ARN);
        verify(elb).deleteListener(REGION, LISTENER_ARN);
        verify(elb).deleteRule(REGION, RULE_ARN);

        doThrow(new AwsException("ResourceInUse", "in use", 400)).when(elb).deleteTargetGroup(REGION, TG_ARN);
        AwsException e = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::ElasticLoadBalancingV2::TargetGroup", TG_ARN, REGION));
        assertEquals("ResourceInUse", e.getErrorCode());

        // Only the type's own not-found code is delete-complete.
        doThrow(new AwsException("LoadBalancerNotFound", "gone", 400)).when(elb).deleteLoadBalancer(REGION, "gone-arn");
        provisioner.delete("AWS::ElasticLoadBalancingV2::LoadBalancer", "gone-arn", REGION);

        provisioner.delete("AWS::ElasticLoadBalancingV2::LoadBalancer", null, REGION);
        verify(elb, never()).deleteLoadBalancer(eq(REGION), isNull());
    }

    @Test
    void rejectsAResourceTypeItDoesNotOwn() {
        StackResource r = resource("AWS::ElasticLoadBalancingV2::TrustStore", "Ts");
        assertThrows(IllegalStateException.class, () -> provisioner.provision(r, mapper.createObjectNode(), ctx()));
    }

    private ObjectNode changedHealth() {
        ObjectNode props = mapper.createObjectNode().put("Name", "web-tg")
                .put("HealthCheckProtocol", "HTTP").put("HealthCheckPort", "8888")
                .put("HealthCheckEnabled", false).put("HealthCheckPath", "/ready")
                .put("HealthCheckIntervalSeconds", 15).put("HealthCheckTimeoutSeconds", 4)
                .put("HealthyThresholdCount", 4).put("UnhealthyThresholdCount", 5);
        props.putObject("Matcher").put("HttpCode", "200-299");
        return props;
    }

    private void priorHealth(boolean stays) {
        healthGroup.setHealthCheckProtocol("TCP");
        healthGroup.setHealthCheckPort("traffic-port");
        healthGroup.setHealthCheckEnabled(true);
        healthGroup.setHealthCheckPath("/");
        healthGroup.setHealthCheckIntervalSeconds(30);
        healthGroup.setHealthCheckTimeoutSeconds(5);
        healthGroup.setHealthyThresholdCount(5);
        healthGroup.setUnhealthyThresholdCount(2);
        healthGroup.setMatcher("200");
        when(elb.describeTargetGroups(REGION, null, List.of(TG_ARN), null)).thenReturn(List.of(healthGroup));
        Mockito.doAnswer(call -> {
            List<TargetDescription> rows = call.getArgument(2);
            healthGroup.getTargets().addAll(rows);
            return null;
        }).when(elb).registerTargets(eq(REGION), eq(TG_ARN), anyList());
        if (stays) {
            when(elb.getTargetGroup(REGION, TG_ARN)).thenReturn(healthGroup);
        } else {
            when(elb.createTargetGroup(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(healthGroup);
        }
    }

    

    

    

    

    

    

    @Test
    void failedAttributeUndoStillRestoresHealthAndRetainsAttributeRetry() {
        priorHealth(true);
        ObjectNode props = changedHealth();
        props.putArray("TargetGroupAttributes").addObject().put("Key", "deregistration_delay.timeout_seconds")
                .put("Value", "10");
        when(elb.describeTargetGroupAttributes(REGION, TG_ARN))
                .thenReturn(Map.of("deregistration_delay.timeout_seconds", "300"));
        provisioner.provision(healthResource, props, ctx(TG_ARN));
        doThrow(new AwsException("InternalFailure", "restore failed", 500)).doNothing()
                .when(elb).restoreTargetGroupAttributes(eq(REGION), eq(TG_ARN), any());
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(healthResource));
        verifyHealthRestored(1);
        assertFalse(healthResource.getAttributes().containsKey(HEALTH_SNAPSHOT));
        assertTrue(healthResource.getAttributes().containsKey(CfnRollback.TARGET_GROUP_ATTRIBUTES_UPDATE_SNAPSHOT_ATTR));
        assertTrue(provisioner.rollbackUpdate(healthResource));
        verifyHealthRestored(1);
    }

    


    

    @Test
    void updateWithoutHealthFieldsLeavesHealthUnchanged() {
        priorHealth(true);
        provisioner.provision(healthResource, mapper.createObjectNode().put("Name", "web-tg"), ctx(TG_ARN));
        verify(elb, never()).modifyTargetGroup(any(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), any());
        assertFalse(healthResource.getAttributes().containsKey(HEALTH_SNAPSHOT));
    }

    @Test
    void anUpdateWritesTheTargetControlPortAndItsRollbackRestoresIt() {
        priorHealth(true);
        when(elb.targetControlPort(REGION, TG_ARN)).thenReturn(8000);
        provisioner.provision(healthResource,
                mapper.createObjectNode().put("Name", "web-tg").put("TargetControlPort", 9000), ctx(TG_ARN));
        verify(elb).setTargetControlPort(REGION, TG_ARN, 9000);
        assertTrue(healthResource.getAttributes().containsKey(CfnRollback.TARGET_GROUP_CONTROL_PORT_UPDATE_SNAPSHOT_ATTR));
        assertTrue(provisioner.rollbackUpdate(healthResource));
        verify(elb).restoreTargetControlPort(REGION, TG_ARN, 8000);
        assertFalse(healthResource.getAttributes()
                .containsKey(CfnRollback.TARGET_GROUP_CONTROL_PORT_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void aNewTargetGroupGetsTheDeclaredTargetControlPort() {
        priorHealth(false);
        provisioner.provision(healthResource,
                mapper.createObjectNode().put("Name", "web-tg").put("TargetControlPort", 9000), ctx());
        verify(elb).setTargetControlPort(REGION, TG_ARN, 9000);
        assertFalse(healthResource.getAttributes()
                .containsKey(CfnRollback.TARGET_GROUP_CONTROL_PORT_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void anUpdateThatDropsTheTargetControlPortLeavesTheStoredPort() {
        priorHealth(true);
        when(elb.targetControlPort(REGION, TG_ARN)).thenReturn(8000);
        provisioner.provision(healthResource, mapper.createObjectNode().put("Name", "web-tg"), ctx(TG_ARN));
        verify(elb, never()).setTargetControlPort(any(), any(), any());
        verify(elb, never()).restoreTargetControlPort(any(), any(), any());
    }

}
