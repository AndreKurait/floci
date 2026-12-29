package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.eks.model.Cluster;
import io.floci.aws.services.eks.model.ResourcesVpcConfig;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.AvailabilityZone;
import io.floci.aws.services.elbv2.model.Listener;
import io.floci.aws.services.elbv2.model.LoadBalancer;
import io.floci.aws.services.elbv2.model.Rule;
import io.floci.aws.services.elbv2.model.RuleCondition;
import io.floci.aws.services.elbv2.model.TargetDescription;
import io.floci.aws.services.elbv2.model.TargetGroup;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.docker.ContainerExec;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class EksAutoModeIngressesTest {

    private static final String REGION = "us-east-1";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String CLASSES = """
            {"items": [
              {"metadata": {"name": "alb"}, "spec": {"controller": "eks.amazonaws.com/alb",
                 "parameters": {"apiGroup": "eks.amazonaws.com", "kind": "IngressClassParams", "name": "public"}}},
              {"metadata": {"name": "alb-default", "annotations": {"ingressclass.kubernetes.io/is-default-class": "true"}},
               "spec": {"controller": "eks.amazonaws.com/alb"}},
              {"metadata": {"name": "nginx"}, "spec": {"controller": "k8s.io/ingress-nginx"}}
            ]}""";
    private static final String PARAMS = """
            {"items": [{"metadata": {"name": "public"},
                        "spec": {"scheme": "internet-facing", "subnets": {"ids": ["subnet-pub1", "subnet-pub2"]}}}]}""";
    private static final String SERVICES = """
            {"items": [
              {"metadata": {"namespace": "shop", "name": "web"},
               "spec": {"type": "NodePort", "ports": [{"name": "http", "port": 80, "targetPort": "http-web",
                                                      "nodePort": 30080}]}},
              {"metadata": {"namespace": "shop", "name": "api"},
               "spec": {"type": "NodePort", "ports": [{"port": 8080, "targetPort": 9090, "nodePort": 30081}]}},
              {"metadata": {"namespace": "shop", "name": "internal"},
               "spec": {"type": "ClusterIP", "ports": [{"port": 80}]}}
            ]}""";
    /**
     * The Services' EndpointSlices: pods on the node's VPC prefix {@code 10.0.1.240/28}, one not ready, one off it.
     * web's named target port is 8080 on one slice's pods and 8081 on the other's; api's numeric one is 9090.
     */
    private static final String SLICES = """
            {"items": [
              {"metadata": {"namespace": "shop", "name": "web-1", "labels": {"kubernetes.io/service-name": "web"}},
               "addressType": "IPv4", "ports": [{"name": "http", "port": 8080, "protocol": "TCP"}],
               "endpoints": [{"addresses": ["10.0.1.242"], "conditions": {"ready": true}},
                             {"addresses": ["10.0.1.243"], "conditions": {"ready": false}},
                             {"addresses": ["10.42.0.9"], "conditions": {"ready": true}}]},
              {"metadata": {"namespace": "shop", "name": "web-2", "labels": {"kubernetes.io/service-name": "web"}},
               "addressType": "IPv4", "ports": [{"name": "http", "port": 8081, "protocol": "TCP"}],
               "endpoints": [{"addresses": ["10.0.1.247"], "conditions": {"ready": true}}]},
              {"metadata": {"namespace": "shop", "name": "api-1", "labels": {"kubernetes.io/service-name": "api"}},
               "addressType": "IPv4", "ports": [{"name": "", "port": 9090, "protocol": "TCP"}],
               "endpoints": [{"addresses": ["10.0.1.244"]}]},
              {"metadata": {"namespace": "shop", "name": "internal-1", "labels": {"kubernetes.io/service-name": "internal"}},
               "addressType": "IPv4", "ports": [{"port": 80}],
               "endpoints": [{"addresses": ["10.0.1.245"], "conditions": {"ready": true}},
                             {"addresses": ["10.0.1.10"], "conditions": {"ready": true}}]}
            ]}""";
    private static final String INGRESSES = """
            {"items": [
              {"metadata": {"namespace": "shop", "name": "front", "uid": "uid-front",
                            "annotations": {"alb.ingress.kubernetes.io/healthcheck-path": "/healthz"}},
               "spec": {"ingressClassName": "alb", "rules": [
                 {"host": "shop.example.com", "http": {"paths": [
                   {"path": "/api", "pathType": "Prefix", "backend": {"service": {"name": "api", "port": {"number": 8080}}}},
                   {"path": "/", "pathType": "Prefix", "backend": {"service": {"name": "web", "port": {"name": "http"}}}},
                   {"path": "/hidden", "pathType": "Exact",
                    "backend": {"service": {"name": "internal", "port": {"number": 80}}}}]}}]}},
              {"metadata": {"namespace": "shop", "name": "plain"},
               "spec": {"defaultBackend": {"service": {"name": "web", "port": {"number": 80}}}}},
              {"metadata": {"namespace": "shop", "name": "pods",
                            "annotations": {"alb.ingress.kubernetes.io/target-type": "ip"}},
               "spec": {"ingressClassName": "alb-default", "defaultBackend":
                 {"service": {"name": "web", "port": {"number": 80}}}}},
              {"metadata": {"namespace": "shop", "name": "other"},
               "spec": {"ingressClassName": "nginx", "defaultBackend":
                 {"service": {"name": "web", "port": {"number": 80}}}}}
            ]}""";

    private final EksClusterManager clusterManager = mock(EksClusterManager.class);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final ElbV2Service elb = mock(ElbV2Service.class);
    private final EksAutoModeIngresses ingresses = new EksAutoModeIngresses(ec2, elb, new EksAutoModeElb(elb),
            new EksAutoModeKubectl(clusterManager));
    private final List<LoadBalancer> lbs = new ArrayList<>();
    private final List<TargetGroup> groups = new ArrayList<>();
    private final AtomicInteger lbsMade = new AtomicInteger();
    private final AtomicInteger groupsMade = new AtomicInteger();
    private final AtomicInteger rulesMade = new AtomicInteger();
    /** The VPC prefixes the running node hands its pods: none, k3s's own network, unless a test says otherwise. */
    private List<String> podPrefixes = List.of();
    private final List<Rule> rules = new ArrayList<>();
    private final Map<String, List<Listener>> listeners = new HashMap<>();
    private final Map<String, Map<String, String>> tags = new HashMap<>();
    private final Map<String, Subnet> subnetDetails = new HashMap<>();

    @BeforeEach
    void describeClusterSubnets() {
        when(elb.requiresTwoAlbZones(REGION)).thenReturn(true);
        subnet("subnet-a", "us-east-1a", "kubernetes.io/role/internal-elb", "1");
        subnet("subnet-b", "us-east-1b", "kubernetes.io/role/internal-elb", "1");
        when(ec2.subnetMetadata(eq(REGION), anyList())).thenAnswer(inv -> inv.<List<String>>getArgument(1)
                .stream().map(subnetDetails::get).filter(Objects::nonNull).toList());
    }

    @Test
    void ingressesOfAnAlbClassGetOneAsTheirClassParamsAndAnnotationsSay() throws Exception {
        List<EksAutoModeIngresses.AlbIngress> found = EksAutoModeIngresses.albIngresses(json(INGRESSES),
                json(CLASSES), json(PARAMS), json(SERVICES));

        EksAutoModeIngresses.Backend api = new EksAutoModeIngresses.Backend("api", 8080, 30081, "", 9090);
        // web's targetPort names a container port: its number is the endpoints'.
        EksAutoModeIngresses.Backend web = new EksAutoModeIngresses.Backend("web", 80, 30080, "http", 0);
        EksAutoModeIngresses.Backend internal = new EksAutoModeIngresses.Backend("internal", 80, 0);
        // The class's IngressClassParams give the scheme and subnets; the ClusterIP backend has no NodePort but is
        // kept, as target type ip, Auto Mode's default, serves it; the class-less Ingress takes the default ALB
        // class; another controller's Ingress gets none.
        assertEquals(List.of(
                new EksAutoModeIngresses.AlbIngress("shop", "front", "uid-front", "internet-facing",
                        List.of("subnet-pub1", "subnet-pub2"), "/healthz", "ip", List.of(
                        new EksAutoModeIngresses.Route("shop.example.com", List.of("/hidden"), internal),
                        new EksAutoModeIngresses.Route("shop.example.com", List.of("/api", "/api/*"), api),
                        new EksAutoModeIngresses.Route("shop.example.com", List.of("/*"), web)), null),
                new EksAutoModeIngresses.AlbIngress("shop", "plain", "", "internal", List.of(), "/", "ip", List.of(), web),
                new EksAutoModeIngresses.AlbIngress("shop", "pods", "", "internal", List.of(), "/", "ip", List.of(), web)),
                found);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"/|Prefix|/*", "/api|Prefix|/api,/api/*", "/api/|Prefix|/api,/api/*",
        "/exact|Exact|/exact", "/x|ImplementationSpecific|/x"})
    void pathsBecomeAlbPathPatterns(String path, String type, String patterns) throws Exception {
        assertEquals(List.of(patterns.split(",")), EksAutoModeIngresses.pathPatterns(
                json("{\"path\": \"" + path + "\", \"pathType\": \"" + type + "\"}")));
    }

    @Test
    void anIngressGetsAnAlbWithAListenerRulesTargetGroupsOnNodePortsAndItsDnsName() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, INGRESSES);
        holdElb();

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        Map<String, String> lbTags = Map.of(EksAutoModeElb.CLUSTER_TAG, "prod",
                EksAutoModeIngresses.STACK_TAG, "shop/front", EksAutoModeIngresses.RESOURCE_TAG, "LoadBalancer");
        verify(elb).createLoadBalancer(eq(REGION), eq(EksAutoModeElb.resourceName(cluster, EksAutoModeIngresses.KIND, "shop/front", "")),
                eq("internet-facing"), eq("application"), eq("ipv4"), eq(List.of("subnet-pub1", "subnet-pub2")),
                eq(List.of()), eq(lbTags));
        verify(elb).createTargetGroup(eq(REGION), eq(EksAutoModeElb.resourceName(cluster, EksAutoModeIngresses.KIND, "shop/front", "-30081")),
                eq("HTTP"), isNull(), eq(30081), eq("vpc-1"), eq("instance"), eq("HTTP"), eq("traffic-port"), eq(true),
                eq("/healthz"), eq(15), eq(5), isNull(), isNull(), isNull(), eq("ipv4"),
                eq(Map.of(EksAutoModeElb.CLUSTER_TAG, "prod", EksAutoModeIngresses.STACK_TAG, "shop/front",
                        EksAutoModeIngresses.RESOURCE_TAG, "shop/front-api:8080")));
        // Without the VPC pod network target type ip is served as instance: front forwards to api and web, and
        // answers 503 on its ClusterIP route, plain and pods to web: four target groups, each with the node.
        verify(elb, times(4)).registerTargets(eq(REGION), anyString(),
                argThat(targets -> "i-0node".equals(targets.getFirst().getId())));
        verify(elb, never()).createTargetGroup(any(), any(), any(), any(), anyInt(), any(), eq("ip"), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(elb, times(3)).createListener(eq(REGION), anyString(), eq("HTTP"), eq(80), isNull(), isNull(),
                argThat(actions -> "503".equals(actions.getFirst().getFixedResponseStatusCode())), isNull(), any());
        Action notFound = defaultAction(lbs.getFirst());
        assertEquals(List.of("fixed-response", "404", "text/plain"), List.of(notFound.getType(),
                notFound.getFixedResponseStatusCode(), notFound.getFixedResponseContentType()));
        ArgumentCaptor<List<RuleCondition>> conditions = ArgumentCaptor.forClass(List.class);
        verify(elb).createRule(eq(REGION), anyString(), conditions.capture(), eq(2), anyList(), any());
        assertEquals(List.of("host-header", "path-pattern"),
                conditions.getValue().stream().map(RuleCondition::getField).toList());
        assertEquals(List.of("/api", "/api/*"), conditions.getValue().get(1).getValues());
        assertEquals(List.of("shop.example.com [/hidden] 503", "shop.example.com [/api, /api/*] forward",
                "shop.example.com [/*] forward"), routing());
        verify(clusterManager).execInContainerForResult(eq("k3s-prod"), argThat(cmd -> List.of(cmd).equals(List.of(
                "kubectl", "patch", "ingress", "front", "-n", "shop", "--subresource=status", "--type=merge", "-p",
                "{\"metadata\":{\"uid\":\"uid-front\"},\"status\":{\"loadBalancer\":{\"ingress\":[{\"hostname\":\""
                        + "lb-1.elb.test\"}]}}}"))), anyInt());
    }

    @Test
    void anIngressWithoutExplicitSubnetsUsesInternalSubnetsFromEachZone() {
        Cluster cluster = cluster();
        cluster.getResourcesVpcConfig().setSubnetIds(List.of("subnet-pub1", "subnet-priv1",
                "subnet-pub2", "subnet-priv2"));
        subnet("subnet-pub1", "us-east-1a", "kubernetes.io/role/elb", "1");
        subnet("subnet-priv1", "us-east-1a", "kubernetes.io/role/internal-elb", "1");
        subnet("subnet-pub2", "us-east-1b", "kubernetes.io/role/elb", "");
        subnet("subnet-priv2", "us-east-1b", "kubernetes.io/role/internal-elb", "");
        objects(cluster, INGRESSES);
        holdElb();

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb).createLoadBalancer(eq(REGION), eq(EksAutoModeElb.resourceName(cluster,
                EksAutoModeIngresses.KIND, "shop/plain", "")), eq("internal"), eq("application"), eq("ipv4"),
                eq(List.of("subnet-priv1", "subnet-priv2")), eq(List.of()), any());
        // plain and pods, both internal without explicit subnets, each look the cluster's subnets up.
        verify(ec2, times(2)).subnetMetadata(eq(REGION), eq(cluster.getResourcesVpcConfig().getSubnetIds()));
    }

    @Test
    void publicIngressWithoutExplicitSubnetsUsesOnePublicSubnetPerZone() {
        Cluster cluster = cluster();
        cluster.getResourcesVpcConfig().setSubnetIds(List.of("subnet-priv1", "subnet-pub1",
                "subnet-pub1-other", "subnet-priv2", "subnet-pub2", "subnet-invalid"));
        subnet("subnet-priv1", "us-east-1a", "kubernetes.io/role/internal-elb", "1");
        subnet("subnet-pub1", "us-east-1a", "kubernetes.io/role/elb", "1");
        subnet("subnet-pub1-other", "us-east-1a", "kubernetes.io/role/elb", "1");
        subnet("subnet-priv2", "us-east-1b", "kubernetes.io/role/internal-elb", "1");
        subnet("subnet-pub2", "us-east-1b", "kubernetes.io/role/elb", "");
        subnet("subnet-invalid", "us-east-1c", "kubernetes.io/role/elb", "0");
        objects(cluster, """
                {"items": [{"metadata": {"namespace": "shop", "name": "plain",
                              "annotations": {"alb.ingress.kubernetes.io/scheme": "internet-facing"}},
                 "spec": {"defaultBackend": {"service": {"name": "web", "port": {"number": 80}}}}}]}""");
        holdElb();

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb).createLoadBalancer(eq(REGION), eq(EksAutoModeElb.resourceName(cluster,
                EksAutoModeIngresses.KIND, "shop/plain", "")), eq("internet-facing"), eq("application"), eq("ipv4"),
                eq(List.of("subnet-pub1", "subnet-pub2")), eq(List.of()), any());
    }

    @Test
    void explicitIngressClassSubnetsDoNotNeedDiscoveryTags() {
        Cluster cluster = cluster();
        objects(cluster, """
                {"items": [{"metadata": {"namespace": "shop", "name": "front"},
                  "spec": {"ingressClassName": "alb", "defaultBackend":
                    {"service": {"name": "web", "port": {"number": 80}}}}}]}""");
        holdElb();

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb).createLoadBalancer(eq(REGION), eq(EksAutoModeElb.resourceName(cluster,
                EksAutoModeIngresses.KIND, "shop/front", "")), eq("internet-facing"), eq("application"), eq("ipv4"),
                eq(List.of("subnet-pub1", "subnet-pub2")), eq(List.of()), any());
        verify(ec2, never()).subnetMetadata(anyString(), anyList());
    }

    @Test
    void anExistingAlbMovesWhenItsEligibleSubnetChanges() {
        Cluster cluster = cluster();
        cluster.getResourcesVpcConfig().setSubnetIds(List.of("subnet-a", "subnet-c", "subnet-b"));
        subnet("subnet-c", "us-east-1a", "kubernetes.io/role/elb", "1");
        objects(cluster, INGRESSES);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        String plainLb = lbs.stream().filter(lb -> "internal".equals(lb.getScheme())).findFirst()
                .orElseThrow().getLoadBalancerArn();

        subnet("subnet-a", "us-east-1a", "kubernetes.io/role/elb", "1");
        subnet("subnet-c", "us-east-1a", "kubernetes.io/role/internal-elb", "1");
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb).setSubnets(REGION, plainLb, List.of("subnet-c", "subnet-b"));
    }

    @Test
    void anExistingAlbKeepsItsCurrentSubnetsWithoutEligibleReplacements() {
        Cluster cluster = cluster();
        objects(cluster, INGRESSES);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        String plainLb = lbs.stream().filter(lb -> "internal".equals(lb.getScheme())).findFirst()
                .orElseThrow().getLoadBalancerArn();

        subnetDetails.get("subnet-a").setTags(List.of());
        subnetDetails.get("subnet-b").setTags(List.of());
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb, never()).setSubnets(eq(REGION), eq(plainLb), anyList());
        verify(elb, never()).deleteLoadBalancer(REGION, plainLb);
    }

    @Test
    void losingAnEligibleZoneDoesNotBlockRoutingUpdates() {
        Cluster cluster = cluster();
        objects(cluster, plainIngress(null, true));
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        String arn = lbs.getFirst().getLoadBalancerArn();

        subnetDetails.get("subnet-b").setTags(List.of());
        doThrow(new AwsException("ValidationError", "At least two subnets are required", 400))
                .when(elb).setSubnets(REGION, arn, List.of("subnet-a"));
        objects(cluster, plainIngress(null, false));
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb).modifyListener(eq(REGION), eq("arn:listener-" + arn), isNull(), isNull(), isNull(), isNull(),
                argThat(actions -> "fixed-response".equals(actions.getFirst().getType())), isNull());
        verify(elb, never()).setSubnets(REGION, arn, List.of("subnet-a"));
    }

    @Test
    void singleZoneOverrideAllowsAnEligibleOneZoneMove() {
        Cluster cluster = cluster();
        objects(cluster, plainIngress(null, true));
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        String arn = lbs.getFirst().getLoadBalancerArn();

        subnetDetails.get("subnet-b").setTags(List.of());
        when(elb.requiresTwoAlbZones(REGION)).thenReturn(false);
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb).setSubnets(REGION, arn, List.of("subnet-a"));
    }

    @Test
    void schemeChangeWaitsForEligibleReplacementSubnets() {
        Cluster cluster = cluster();
        objects(cluster, plainIngress(null, true));
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        String oldArn = lbs.getFirst().getLoadBalancerArn();
        String oldGroupArn = groups.getFirst().getTargetGroupArn();

        objects(cluster, plainIngress("internet-facing", true));
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb, never()).deleteListener(REGION, "arn:listener-" + oldArn);
        verify(elb, never()).deleteLoadBalancer(REGION, oldArn);
        verify(elb, never()).deleteTargetGroup(REGION, oldGroupArn);
        verify(elb, never()).createLoadBalancer(eq(REGION), anyString(), eq("internet-facing"), eq("application"),
                anyString(), anyList(), anyList(), any());

        subnet("subnet-a", "us-east-1a", "kubernetes.io/role/elb", "1");
        subnet("subnet-b", "us-east-1b", "kubernetes.io/role/elb", "1");
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb).deleteLoadBalancer(REGION, oldArn);
        verify(elb).createLoadBalancer(eq(REGION), anyString(), eq("internet-facing"), eq("application"),
                eq("ipv4"), eq(List.of("subnet-a", "subnet-b")), eq(List.of()), any());
    }

    @Test
    void invalidExplicitReplacementDoesNotDeleteTheCurrentAlb() {
        Cluster cluster = cluster();
        objects(cluster, INGRESSES);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        String frontArn = lbs.getFirst().getLoadBalancerArn();
        String frontGroupArn = groups.getFirst().getTargetGroupArn();

        when(clusterManager.execInContainerForResult(eq("k3s-prod"),
                argThat(cmd -> cmd.length > 2 && "ingressclassparams".equals(cmd[2])), anyInt()))
                .thenReturn(new ContainerExec.Result(0, PARAMS.replace("internet-facing", "internal"), "", false));
        doThrow(new AwsException("SubnetNotFound", "subnet was removed", 400)).when(elb)
                .validateAlbSubnets(REGION, List.of("subnet-pub1", "subnet-pub2"));

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb, never()).deleteListener(REGION, "arn:listener-" + frontArn);
        verify(elb, never()).deleteLoadBalancer(REGION, frontArn);
        verify(elb, never()).deleteTargetGroup(REGION, frontGroupArn);
    }

    @Test
    void aPassThatFindsTheRulesAsTheIngressWantsLeavesThem() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, INGRESSES);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        verify(elb, times(3)).createRule(any(), any(), any(), anyInt(), any(), any());

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb, times(3)).createRule(any(), any(), any(), anyInt(), any(), any());
        verify(elb, never()).deleteRule(any(), any());
    }

    @Test
    void aGoneIngressLosesItsLoadBalancerAndWithoutAnAlbClassNothingElseIsRead() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, INGRESSES);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        String frontLb = lbs.getFirst().getLoadBalancerArn();
        objects(cluster, "{\"items\": []}");
        when(clusterManager.execInContainerForResult(eq("k3s-prod"),
                argThat(cmd -> cmd.length > 2 && "ingressclasses".equals(cmd[2])), anyInt()))
                .thenReturn(new ContainerExec.Result(0, "{\"items\": []}", "", false));

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb).deleteLoadBalancer(REGION, frontLb);
        verify(clusterManager, times(1)).execInContainerForResult(eq("k3s-prod"),
                argThat(cmd -> cmd.length > 2 && "ingresses".equals(cmd[2])), anyInt());
    }

    /** As the Load Balancer Controller: the annotations don't stand in for IngressClassParams that are gone. */
    @Test
    void anIngressWhoseClassParamsAreGoneKeepsItsLoadBalancerAsItIs() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, INGRESSES);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        String frontName = EksAutoModeElb.resourceName(cluster, EksAutoModeIngresses.KIND, "shop/front", "");
        String frontLb = lbs.stream().filter(lb -> frontName.equals(lb.getLoadBalancerName())).findFirst()
                .orElseThrow().getLoadBalancerArn();
        when(clusterManager.execInContainerForResult(eq("k3s-prod"),
                argThat(cmd -> cmd.length > 2 && "ingressclassparams".equals(cmd[2])), anyInt()))
                .thenReturn(new ContainerExec.Result(0, "{\"items\": []}", "", false));

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb, never()).deleteLoadBalancer(REGION, frontLb);
        verify(elb, times(1)).createLoadBalancer(anyString(), eq(frontName), anyString(), anyString(), anyString(),
                anyList(), anyList(), any());
        assertEquals(1, EksAutoModeIngresses.albIngresses(json(INGRESSES), json(CLASSES), json("{\"items\": []}"),
                json(SERVICES)).stream().filter(EksAutoModeIngresses.AlbIngress::held).count());
    }

    // Catches: an Ingress that asks for a login or limits its callers served to everybody.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "auth-type|oidc", "auth-type|cognito", "auth-type|None", "auth-type|", "inbound-cidrs|10.0.0.0/8",
        "inbound-cidrs|10.0.0.0/8, 192.168.0.0/16", "inbound-cidrs|::/0", "inbound-cidrs|0.0.0.0/01", "inbound-cidrs|",
        "security-group-prefix-lists|pl-00000000", "security-groups|sg-0123", "wafv2-acl-arn|arn:aws:wafv2:acl",
        "wafv2-acl-name|acl", "waf-acl-id|acl", "web-acl-id|acl", "mutual-authentication|[{'port': 443, 'mode': 'verify'}]",
        "mutual-authentication|[{'port': 443, 'mode': 'off'}, {'port': 8443, 'mode': 'passthrough'}]",
        "mutual-authentication|[{'port': 443, 'mode': 'off', 'Mode': 'verify'}]", "mutual-authentication|[{'port': 443}]",
        "mutual-authentication|[{'port': 443, 'mode': 'off'}", "mutual-authentication|{'port': 443, 'mode': 'off'}",
        "mutual-authentication|[{'port': 443, 'mode': 'off'}] [{'port': 443, 'mode': 'verify'}]",
        "mutual-authentication|[null]", "mutual-authentication|[]", "mutual-authentication|",
        "jwt-validation|{'issuer': 'https://issuer.example.com'}",
        "conditions.web|[{'field':'source-ip','sourceIpConfig':{'values':['10.0.0.0/8']}}]",
        "actions.blocked|{'type':'fixed-response','fixedResponseConfig':{'statusCode':'403'}}", "actions.blocked|{",
        "actions.blocked|{'redirectConfig':{}}", "actions.blocked|{'type':'forward','Type':'fixed-response'}"})
    void anIngressThatLimitsItsCallersIsNotServedAndTheOthersAre(String annotation, String value) {
        Cluster cluster = cluster();
        String limited = annotated(annotation, value == null ? "" : value);
        objects(cluster, limited);
        holdElb();

        List<LogRecord> logged = LogCapture.captureFromThisThread(EksAutoModeIngresses.class, () -> {
            ingresses.reconcile(cluster, REGION, node(), podPrefixes);
            ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        });

        assertEquals(List.of(albName(cluster, "shop/plain"), albName(cluster, "shop/pods")), albNames());
        assertEquals(List.of("Ingress shop/front of EKS cluster prod is not served: it limits who gets through its load "
                + "balancer, which Floci doesn't apply: annotation alb.ingress.kubernetes.io/" + annotation),
                LogCapture.warnings(logged));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {"auth-type|none", "auth-idp-oidc|{}", "tags|a=b",
        "inbound-cidrs|0.0.0.0/0", "inbound-cidrs|10.0.0.0/8, 0.0.0.0/0,::/0",
        "mutual-authentication|[{'port': 443, 'mode': 'off'}, {'port': 8443, 'mode': 'off'}]",
        "actions.web|{'Type':'redirect','RedirectConfig':{'Port':'443'}}", "actions.web|{'type':'forward'}"})
    void anIngressWhoseAnnotationsLimitNobodyIsServed(String annotation, String value) {
        Cluster cluster = cluster();
        objects(cluster, annotated(annotation, value));
        holdElb();

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        assertEquals(List.of(albName(cluster, "shop/front"), albName(cluster, "shop/plain"), albName(cluster, "shop/pods")),
                albNames());
    }

    // Catches: an Ingress that still serves everybody after it got a limit, also while its class's params are gone.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aServedIngressThatGetsALimitLosesItsLoadBalancerUntilTheLimitIsGone(boolean classParams) {
        Cluster cluster = cluster();
        objects(cluster, INGRESSES);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        String front = albArn(cluster, "shop/front");
        assertEquals(4, groups.size());
        objects(cluster, annotated("auth-type", "oidc"));
        if (!classParams) {
            when(clusterManager.execInContainerForResult(eq("k3s-prod"),
                    argThat(cmd -> cmd.length > 2 && "ingressclassparams".equals(cmd[2])), anyInt()))
                    .thenReturn(new ContainerExec.Result(0, "{\"items\": []}", "", false));
        }

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb).deleteListener(REGION, "arn:listener-" + front);
        assertEquals(List.of(albName(cluster, "shop/plain"), albName(cluster, "shop/pods")), albNames());
        assertEquals(2, groups.size());

        objects(cluster, INGRESSES);
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        assertEquals(List.of(albName(cluster, "shop/plain"), albName(cluster, "shop/pods"), albName(cluster, "shop/front")),
                albNames());
        assertEquals(4, groups.size());
    }

    // Catches: a limited Ingress left with its load balancer by a pass that can't read the node's pod network, and one
    // whose load balancer can't be deleted now that keeps it, or keeps the others from being served.
    @Test
    void aLimitedIngressLosesItsLoadBalancerWhateverElseFails() {
        Cluster cluster = cluster();
        objects(cluster, INGRESSES);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        String front = albArn(cluster, "shop/front");
        objects(cluster, annotated("inbound-cidrs", "10.0.0.0/8"));
        doThrow(new AwsException("OperationNotPermitted", "deletion protection", 400)).doAnswer(inv ->
                lbs.removeIf(lb -> lb.getLoadBalancerArn().equals(front))).when(elb).deleteLoadBalancer(REGION, front);

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        verify(elb).deleteListener(REGION, "arn:listener-" + front);
        verify(elb, times(3)).createLoadBalancer(any(), any(), any(), any(), any(), any(), any(), any());
        ingresses.reconcile(cluster, REGION, node(), null);

        assertEquals(List.of(albName(cluster, "shop/plain"), albName(cluster, "shop/pods")), albNames());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {"inboundCIDRs|['10.0.0.0/8']|true", "prefixListsIDs|['pl-1']|true",
        "PrefixListsIDs|['pl-1']|true", "namespaceSelector|{'matchLabels':{'environment':'prod'}}|true",
        "wafv2AclArn|'arn:aws:wafv2:acl'|true", "wafv2AclName|'acl'|true", "inboundCIDRs|[]|false",
        "inboundCIDRs|['10.0.0.0/8','0.0.0.0/0']|false", "inboundCIDRs|['::/0']|true", "inboundCIDRs|'10.0.0.0/8'|true",
        "namespaceSelector|{}|false", "namespaceSelector|null|false", "group|{'name':'shared'}|false"})
    void anIngressOfAClassThatLimitsItsCallersIsNotServed(String field, String value, boolean limited) throws Exception {
        String params = PARAMS.replace("\"scheme\"", "\"" + field + "\": " + value.replace('\'', '"') + ", \"scheme\"");

        List<List<String>> limits = limits(INGRESSES, params, SERVICES);

        assertEquals(List.of(limited ? List.of("IngressClassParams field " + field) : List.of(), List.of(), List.of()), limits);
    }

    // Catches: a login asked for on a backend's Service, where the controller reads it too, left out unsaid.
    @ParameterizedTest
    @CsvSource({"oidc,true", "none,false"})
    void anIngressWhoseServiceAsksForALoginIsNotServed(String type, boolean limited) throws Exception {
        String services = SERVICES.replace("\"name\": \"api\"}", "\"name\": \"api\", \"annotations\": "
                + "{\"alb.ingress.kubernetes.io/auth-type\": \"" + type + "\"}}");

        List<List<String>> limits = limits(INGRESSES, PARAMS, services);

        assertEquals(List.of(limited ? List.of("annotation alb.ingress.kubernetes.io/auth-type of Service shop/api")
                : List.of(), List.of(), List.of()), limits);
    }

    // Catches: an Ingress of a group served to everybody, where the group's one load balancer on AWS has a limit.
    @Test
    void aLimitOfTheSharedLoadBalancerHoldsForTheWholeGroup() throws Exception {
        String group = PARAMS.replace("\"scheme\"", "\"group\": {\"name\": \"shared\"}, \"scheme\"");
        String all = annotated("wafv2-acl-arn", "acl").replace("\"spec\": {\"defaultBackend\"",
                "\"spec\": {\"ingressClassName\": \"alb\", \"defaultBackend\"");
        String acl = "annotation alb.ingress.kubernetes.io/wafv2-acl-arn";

        assertEquals(List.of(List.of(acl), List.of(acl + " of Ingress shop/front in its group"), List.of()),
                limits(all, group, SERVICES));
        assertEquals(List.of(List.of(acl), List.of(), List.of()), limits(all, PARAMS, SERVICES));
        // A login holds for its own Ingress's routes.
        assertEquals(List.of(List.of("annotation alb.ingress.kubernetes.io/auth-type"), List.of(), List.of()),
                limits(all.replace("wafv2-acl-arn", "auth-type"), group, SERVICES));
    }

    @Test
    void anIngressElbV2RefusesLeavesTheOthersServed() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, INGRESSES);
        holdElb();
        when(elb.createLoadBalancer(anyString(), eq(EksAutoModeElb.resourceName(cluster, EksAutoModeIngresses.KIND, "shop/front", "")), anyString(),
                anyString(), anyString(), anyList(), anyList(), any()))
                .thenThrow(new AwsException("ValidationError", "At least two subnets in two different Availability "
                        + "Zones must be specified", 400));

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb).createLoadBalancer(eq(REGION), eq(EksAutoModeElb.resourceName(cluster, EksAutoModeIngresses.KIND, "shop/plain", "")),
                anyString(), eq("application"), anyString(), anyList(), anyList(), any());
    }

    // Catches: an Ingress whose other hosts lose their rules to one ELBv2 refuses, or are unserved while rules change.
    @Test
    void aHostElbV2RefusesIsLeftOutAndTheOtherHostsStayServed() throws Exception {
        String ingress = """
                {"items": [{"metadata": {"namespace": "shop", "name": "store"},
                  "spec": {"ingressClassName": "alb", "rules": [
                    {"host": "old.example.com", "http": {"paths": [
                      {"path": "/", "pathType": "Prefix",
                       "backend": {"service": {"name": "web", "port": {"number": 80}}}}]}},
                    {"host": "a.example.com", "http": {"paths": [
                      {"path": "/", "pathType": "Prefix",
                       "backend": {"service": {"name": "web", "port": {"number": 80}}}}]}}]}}]}""";
        Cluster cluster = cluster();
        objects(cluster, ingress);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        objects(cluster, ingress.replace("old.example.com", "localhost"));

        List<LogRecord> logged = LogCapture.captureFromThisThread(EksAutoModeIngresses.class, () -> {
            ingresses.reconcile(cluster, REGION, node(), podPrefixes);
            ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        });

        assertEquals(List.of("a.example.com"), rules.stream()
                .map(rule -> rule.getConditions().getFirst().getValues().getFirst()).toList());
        InOrder order = inOrder(elb);
        order.verify(elb).createRule(any(), any(), any(), eq(3), any(), any());
        order.verify(elb, times(2)).deleteRule(any(), any());
        verify(elb, times(3)).createRule(any(), any(), any(), anyInt(), any(), any());
        assertEquals(List.of("Ingress shop/store of EKS cluster prod leaves out a route for host localhost: Condition "
                + "value 'localhost' contains a character that is not valid"), LogCapture.warnings(logged));
    }

    // Catches: the requests of a route that isn't served taken by the backend of a wider one, or that left unsaid.
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', value = {
        "'service': {'name': 'gone', 'port': {'number': 80}} | its routes to Service gone port 80, which isn't there",
        "'service': {'name': 'web', 'port': {'number': 81}} | its routes to Service web port 81, which isn't there",
        "'service': {'name': 'web', 'port': {'name': 'https'}} | its routes to Service web port https, which isn't there",
        "'service': {'name': 'internal', 'port': {'number': 80}} | its routes to Service internal port 80: it has no "
                + "NodePort, and without the VPC pod network (FLOCI_SERVICES_EKS_VPC_POD_NETWORK) Floci's load balancers "
                + "reach the node, not its pods",
        "'service': {'name': 'move', 'port': {'name': 'use-annotation'}} | its routes to the custom action of annotation "
                + "alb.ingress.kubernetes.io/actions.move, which Floci doesn't apply",
        "'resource': {'apiGroup': 'example.com', 'kind': 'Bucket', 'name': 'b'} | its routes to a resource, which Floci "
                + "doesn't serve"})
    void aRouteThatIsNotServedAnswers503InsteadOfAWiderOne(String backend, String why) throws Exception {
        Cluster cluster = cluster();
        objects(cluster, store("/admin", backend));
        holdElb();

        List<LogRecord> logged = LogCapture.captureFromThisThread(EksAutoModeIngresses.class, () -> {
            ingresses.reconcile(cluster, REGION, node(), podPrefixes);
            ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        });

        assertEquals(List.of("shop.example.com [/admin, /admin/*] 503", "shop.example.com [/*] forward"), routing());
        verify(elb, times(2)).createRule(any(), any(), any(), anyInt(), any(), any());
        assertEquals(List.of("Ingress shop/store of EKS cluster prod answers 503 on " + why), LogCapture.warnings(logged));
    }

    @Test
    void aRouteFollowsItsServiceAsItGoesAndComesBack() throws Exception {
        Cluster cluster = cluster();
        String ingress = store("/api", "'service': {'name': 'api', 'port': {'number': 8080}}");
        objects(cluster, ingress);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        assertEquals(List.of("shop.example.com [/api, /api/*] forward", "shop.example.com [/*] forward"), routing());
        assertEquals(2, groups.size());

        objects(cluster, ingress, SLICES, SERVICES.replace("\"name\": \"api\"", "\"name\": \"renamed\""));
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        assertEquals(List.of("shop.example.com [/api, /api/*] 503", "shop.example.com [/*] forward"), routing());
        assertEquals(1, groups.size());
        // The wider one of the old rules goes first, so it never takes the requests of the narrower one.
        InOrder order = inOrder(elb);
        order.verify(elb).deleteRule(REGION, "arn:rule-2");
        order.verify(elb).deleteRule(REGION, "arn:rule-1");

        objects(cluster, ingress);
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        assertEquals(List.of("shop.example.com [/api, /api/*] forward", "shop.example.com [/*] forward"), routing());
        assertEquals(2, groups.size());
    }

    @Test
    void aDefaultBackendThatIsNotThereAnswers503() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, """
                {"items": [{"metadata": {"namespace": "shop", "name": "store"},
                  "spec": {"ingressClassName": "alb", "defaultBackend":
                    {"service": {"name": "gone", "port": {"number": 80}}}}}]}""");
        holdElb();

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        assertEquals("fixed-response", defaultAction(lbs.getFirst()).getType());
        assertEquals("503", defaultAction(lbs.getFirst()).getFixedResponseStatusCode());
    }

    // Catches: a new listener forwarding to the default backend what a rule that isn't there yet sends elsewhere.
    @Test
    void aNewListenerAnswers503UntilItsRulesAreThere() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, defaultAndPath("web", "/admin"));
        holdElb();

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        InOrder order = inOrder(elb);
        order.verify(elb).createListener(any(), any(), any(), eq(80), any(), any(), argThat(actions ->
                "fixed-response".equals(actions.getFirst().getType())
                        && "503".equals(actions.getFirst().getFixedResponseStatusCode())), any(), any());
        order.verify(elb).createRule(any(), any(), any(), anyInt(), any(), any());
        order.verify(elb).modifyListener(any(), any(), any(), any(), any(), any(),
                argThat(actions -> "forward".equals(actions.getFirst().getType())), any());
        order.verify(elb, never()).createRule(any(), any(), any(), anyInt(), any(), any());
        assertEquals("forward", defaultAction(lbs.getFirst()).getType());
    }

    @Test
    void aNewListenerWhoseRulesElbV2RefusesKeepsAnswering503UntilItTakesThem() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, defaultAndPath("web", "/admin"));
        holdElb();
        AtomicInteger refusals = new AtomicInteger(2);
        when(elb.createRule(any(), any(), any(), anyInt(), any(), any())).thenAnswer(inv -> {
            if (refusals.getAndDecrement() > 0) {
                throw new AwsException("TooManyRules", "refused", 400);
            }
            return new Rule();
        });

        for (int pass = 0; pass < 2; pass++) {
            ingresses.reconcile(cluster, REGION, node(), podPrefixes);

            verify(elb, never()).modifyListener(any(), any(), any(), any(), any(), any(), any(), any());
            assertEquals("503", defaultAction(lbs.getFirst()).getFixedResponseStatusCode());
        }
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        assertEquals("forward", defaultAction(lbs.getFirst()).getType());
    }

    // Catches: a new default backend getting the requests of a new rule before it is there, or of an old one once gone.
    @Test
    void aNewDefaultBackendTakesOverAfterTheNewRulesAndBeforeTheOldOnesGo() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, defaultAndPath("web", "/old"));
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        String web = defaultAction(lbs.getFirst()).getTargetGroupArn();
        String old = rules.getFirst().getRuleArn();
        clearInvocations(elb);
        objects(cluster, defaultAndPath("api", "/new"));

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        InOrder order = inOrder(elb);
        order.verify(elb).createRule(any(), any(), any(), anyInt(), any(), any());
        order.verify(elb).modifyListener(any(), any(), any(), any(), any(), any(),
                argThat(actions -> !web.equals(actions.getFirst().getTargetGroupArn())), any());
        order.verify(elb).deleteRule(REGION, old);
        assertEquals(List.of("/new", "/new/*"), rules.getFirst().getConditions().getFirst().getValues());
        assertEquals(1, rules.size());
    }

    // Catches: working rules or a working default lost to a change ELBv2 refuses half of.
    @Test
    void aDefaultBackendElbV2RefusesLeavesTheOldRules() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, defaultAndPath("web", "/old"));
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        List<Rule> old = List.copyOf(rules);
        doThrow(new AwsException("TargetGroupNotFound", "refused", 400)).when(elb).modifyListener(any(), any(), any(),
                any(), any(), any(), any(), any());
        objects(cluster, defaultAndPath("api", "/new"));

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        assertEquals(old, rules);
    }

    /** An Ingress whose default backend is {@code service} and whose {@code path} goes to the other of web and api. */
    private static String defaultAndPath(String service, String path) {
        String web = "{\"service\": {\"name\": \"web\", \"port\": {\"number\": 80}}}";
        String api = "{\"service\": {\"name\": \"api\", \"port\": {\"number\": 8080}}}";
        return """
                {"items": [{"metadata": {"namespace": "shop", "name": "store"},
                  "spec": {"ingressClassName": "alb", "defaultBackend": %s, "rules": [{"http": {"paths": [
                    {"path": "%s", "pathType": "Prefix", "backend": %s}]}}]}}]}""".formatted(
                "web".equals(service) ? web : api, path, "web".equals(service) ? api : web);
    }

    // A rule takes at most 128 characters: the longest beginning of the path keeps a wider route from its requests.
    @Test
    void aPathTooLongForARuleAnswers503ForAllThatBeginsAsItDoes() throws Exception {
        Cluster cluster = cluster();
        String path = "/" + "a".repeat(127);
        objects(cluster, store(path, "'service': {'name': 'api', 'port': {'number': 8080}}"));
        holdElb();

        List<LogRecord> logged = LogCapture.captureFromThisThread(EksAutoModeIngresses.class, () -> {
            ingresses.reconcile(cluster, REGION, node(), podPrefixes);
            ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        });

        // The path itself fits; its pattern for what is below it doesn't.
        String beginning = path.substring(0, 127) + "*";
        assertEquals(List.of("shop.example.com [" + path + ", " + beginning + "] 503", "shop.example.com [/*] forward"),
                routing());
        verify(elb, times(2)).createRule(any(), any(), any(), anyInt(), any(), any());
        assertEquals(List.of("Ingress shop/store of EKS cluster prod answers 503 for host shop.example.com on " + path + ", "
                + beginning + ": Condition value for 'path-pattern' cannot contain more than 128 characters"),
                LogCapture.warnings(logged));
    }

    // Without its own rule the requests of such a host would go to the route for every host.
    @Test
    void aWildcardHostTooLongForARuleAnswers503ForAllThatBeginsAsItDoes() throws Exception {
        Cluster cluster = cluster();
        String host = "*." + "a".repeat(60) + "." + "b".repeat(60) + ".example.com";
        String web = """
                "http": {"paths": [{"path": "/", "pathType": "Prefix",
                  "backend": {"service": {"name": "web", "port": {"number": 80}}}}]}""";
        objects(cluster, """
                {"items": [{"metadata": {"namespace": "shop", "name": "store"},
                  "spec": {"ingressClassName": "alb", "rules": [{"host": "%s", %s}, {%s}]}}]}""".formatted(
                host, web, web));
        holdElb();

        List<LogRecord> logged = LogCapture.captureFromThisThread(EksAutoModeIngresses.class,
                () -> ingresses.reconcile(cluster, REGION, node(), podPrefixes));

        String beginning = host.substring(0, 127) + "*";
        Rule first = Collections.min(rules, Comparator.comparingInt(rule -> Integer.parseInt(rule.getPriority())));
        assertEquals(List.of(beginning), first.getConditions().getFirst().getValues());
        assertEquals("503", first.getActions().getFirst().getFixedResponseStatusCode());
        assertEquals(List.of("Ingress shop/store of EKS cluster prod answers 503 for host " + beginning
                + " on /*: Condition value for 'host-header' cannot contain more than 128 characters"),
                LogCapture.warnings(logged));
    }

    // A rule takes at most six wildcards in all, and a prefix is two patterns.
    @ParameterizedTest
    @CsvSource({
        "/a/*/b/*/c/*/d, '/a/*/b/*/c/*/d, /a/*/b/*/c/*'",
        "/a/*/b/?/c/*/d/*/e, /a/*/b/?/c/*"})
    void aPathWithTooManyWildcardsAnswers503ForAllThatBeginsAsItDoes(String path, String patterns) throws Exception {
        Cluster cluster = cluster();
        objects(cluster, store(path, "'service': {'name': 'api', 'port': {'number': 8080}}"));
        holdElb();

        List<LogRecord> logged = LogCapture.captureFromThisThread(EksAutoModeIngresses.class,
                () -> ingresses.reconcile(cluster, REGION, node(), podPrefixes));

        assertEquals(List.of("shop.example.com [" + patterns + "] 503", "shop.example.com [/*] forward"), routing());
        assertEquals(List.of("Ingress shop/store of EKS cluster prod answers 503 for host shop.example.com on "
                + patterns + ": A rule can only have '6' condition wildcards"), LogCapture.warnings(logged));
    }

    /** An Ingress of one host with this path's backend, {@code '} standing for a double quote, and web for the rest. */
    private static String store(String path, String backend) {
        return """
                {"items": [{"metadata": {"namespace": "shop", "name": "store", "annotations":
                    {"alb.ingress.kubernetes.io/actions.move": "{\\"type\\": \\"redirect\\"}"}},
                  "spec": {"ingressClassName": "alb", "rules": [{"host": "shop.example.com", "http": {"paths": [
                    {"path": "/", "pathType": "Prefix",
                     "backend": {"service": {"name": "web", "port": {"number": 80}}}},
                    {"path": "%s", "pathType": "Prefix", "backend": {%s}}]}}]}}]}""".formatted(path,
                backend.replace('\'', '"'));
    }

    /** The rules by priority: the host and paths each matches, and {@code forward} or the status it answers. */
    private List<String> routing() {
        return rules.stream().sorted(Comparator.comparingInt((Rule rule) -> Integer.parseInt(rule.getPriority())))
                .map(rule -> {
                    Action action = rule.getActions().getFirst();
                    return rule.getConditions().getFirst().getValues().getFirst() + " "
                            + rule.getConditions().get(1).getValues() + " " + ("fixed-response".equals(action.getType())
                            ? action.getFixedResponseStatusCode() : action.getType());
                }).toList();
    }

    // Catches: the working rules deleted, or some of the new ones left beside them, when ELBv2 refuses one.
    @Test
    void aRuleThatElbV2RefusesLeavesTheOldRules() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, INGRESSES);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        List<Rule> old = List.copyOf(rules);
        objects(cluster, INGRESSES.replace("shop.example.com", "new.example.com"));
        doThrow(new AwsException("TooManyRules", "refused", 400)).when(elb).createRule(any(), any(), any(), eq(6),
                any(), any());

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb).createRule(any(), any(), any(), eq(5), any(), any());
        InOrder order = inOrder(elb);
        order.verify(elb).deleteRule(REGION, "arn:rule-5");
        order.verify(elb).deleteRule(REGION, "arn:rule-4");
        assertEquals(old, rules);
    }

    @Test
    void aServiceAndAnIngressOfOneNameGetTwoNames() {
        Cluster cluster = cluster();
        assertNotEquals(EksAutoModeElb.resourceName(cluster, "shop/web", ""),
                EksAutoModeElb.resourceName(cluster, EksAutoModeIngresses.KIND, "shop/web", ""));
    }

    /** As the Load Balancer Controller orders paths: Exact, then Prefix longest first, then ImplementationSpecific. */
    @Test
    void rulesFollowTheLoadBalancerControllersPathOrder() throws Exception {
        List<JsonNode> paths = List.of(json("{\"path\": \"/long/implementation\", \"pathType\": \"ImplementationSpecific\"}"),
                json("{\"path\": \"/\", \"pathType\": \"Prefix\"}"),
                json("{\"path\": \"/api\", \"pathType\": \"Prefix\"}"),
                json("{\"path\": \"/x\", \"pathType\": \"ImplementationSpecific\"}"),
                json("{\"path\": \"/api/health\", \"pathType\": \"Exact\"}"),
                json("{\"path\": \"/static\", \"pathType\": \"Prefix\"}"));

        assertEquals(List.of(4, 5, 2, 1, 0, 3), EksAutoModeIngresses.precedence(paths));
    }

    /** Paths are ordered within each rule; the rules keep the order the Ingress lists them in. */
    @Test
    void eachRulesPathsAreOrderedAndTheRulesKeepTheirOrder() throws Exception {
        String ingress = """
                {"items": [{"metadata": {"namespace": "shop", "name": "store"},
                  "spec": {"ingressClassName": "alb", "rules": [
                    {"http": {"paths": [
                      {"path": "/", "pathType": "Prefix", "backend": {"service": {"name": "web", "port": {"number": 80}}}}]}},
                    {"host": "x.com", "http": {"paths": [
                      {"path": "/", "pathType": "Prefix", "backend": {"service": {"name": "web", "port": {"number": 80}}}},
                      {"path": "/api", "pathType": "Prefix", "backend": {"service": {"name": "api", "port": {"number": 8080}}}}]}}]}}]}""";

        List<EksAutoModeIngresses.Route> routes = EksAutoModeIngresses.albIngresses(json(ingress), json(CLASSES),
                json(PARAMS), json(SERVICES)).getFirst().routes();

        assertEquals(List.of("null /* 30080", "x.com /api,/api/* 30081", "x.com /* 30080"), routes.stream()
                .map(r -> r.host() + " " + String.join(",", r.paths()) + " " + r.backend().nodePort()).toList());
    }

    @Test
    void aBackendPortServedOverUdpAndTcpTakesTheTcpNodePort() throws Exception {
        String services = """
                {"items": [{"metadata": {"namespace": "shop", "name": "dns"},
                  "spec": {"type": "NodePort", "ports": [{"protocol": "UDP", "port": 53, "nodePort": 30053},
                                                         {"protocol": "TCP", "port": 53, "nodePort": 31053}]}}]}""";
        String ingress = """
                {"items": [{"metadata": {"namespace": "shop", "name": "dns"},
                  "spec": {"ingressClassName": "alb", "defaultBackend": {"service": {"name": "dns", "port": {"number": 53}}}}}]}""";

        List<EksAutoModeIngresses.AlbIngress> found = EksAutoModeIngresses.albIngresses(json(ingress), json(CLASSES),
                json(PARAMS), json(services));

        assertEquals(31053, found.getFirst().defaultBackend().nodePort());
    }

    @Test
    void changedSettingsReachTheLoadBalancerItsListenerAndTargetGroups() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, INGRESSES);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        LoadBalancer plain = lbs.get(1);

        // plain loses its default backend, front's health check path changes, and front turns internal.
        objects(cluster, INGRESSES.replace(
                "\"spec\": {\"defaultBackend\": {\"service\": {\"name\": \"web\", \"port\": {\"number\": 80}}}}}",
                "\"spec\": {\"rules\": []}}")
                .replace("/healthz", "/ready"));
        when(clusterManager.execInContainerForResult(eq("k3s-prod"),
                argThat(cmd -> cmd.length > 2 && "ingressclassparams".equals(cmd[2])), anyInt()))
                .thenReturn(new ContainerExec.Result(0, PARAMS.replace("internet-facing", "internal"), "", false));
        String frontLb = lbs.getFirst().getLoadBalancerArn();

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb).modifyListener(eq(REGION), eq("arn:listener-" + plain.getLoadBalancerArn()), isNull(), isNull(),
                isNull(), isNull(), argThat(actions -> "fixed-response".equals(actions.getFirst().getType())), isNull());
        verify(elb).deleteLoadBalancer(REGION, frontLb);
        verify(elb).createLoadBalancer(eq(REGION), eq(EksAutoModeElb.resourceName(cluster, EksAutoModeIngresses.KIND,
                "shop/front", "")), eq("internal"), eq("application"), anyString(), anyList(), anyList(), any());
        // front's target groups went with its load balancer: api and web are made again with the new path.
        verify(elb, times(2)).createTargetGroup(eq(REGION), anyString(), anyString(), any(), anyInt(), any(),
                anyString(), any(), any(), any(), eq("/ready"), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aChangedHealthCheckPathReachesTheTargetGroups() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, INGRESSES);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        objects(cluster, INGRESSES.replace("/healthz", "/ready"));
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        // front's two target groups, api and web, both take the new health check path.
        verify(elb, times(2)).modifyTargetGroup(eq(REGION), anyString(), isNull(), isNull(), isNull(), eq("/ready"), isNull(),
                isNull(), isNull(), isNull(), isNull());
    }

    @Test
    void aFailedParamsReadOtherThanAMissingKindStopsThePass() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, INGRESSES);
        holdElb();
        when(clusterManager.execInContainerForResult(eq("k3s-prod"),
                argThat(cmd -> cmd.length > 2 && "ingressclassparams".equals(cmd[2])), anyInt()))
                .thenReturn(new ContainerExec.Result(1, "", "Unable to connect to the server", false));

        assertThrows(IllegalStateException.class, () -> ingresses.reconcile(cluster, REGION, node(), podPrefixes));
        verify(elb, never()).createLoadBalancer(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void noAddressIsWrittenUntilTheNodeIsRegistered() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, INGRESSES);
        holdElb();

        ingresses.reconcile(cluster, REGION, null, podPrefixes);

        verify(elb, never()).registerTargets(any(), any(), any());
        verify(clusterManager, never()).execInContainerForResult(any(), argThat(cmd -> "patch".equals(cmd[1])), anyInt());
    }

    /** Of each Service port, the ready endpoints the load balancers reach: on the node's prefixes, or the node's own. */
    @Test
    void readyEndpointsAreThoseOnTheNodesPrefixesOrItsOwnAddress() throws Exception {
        Map<String, List<EksAutoModeIngresses.Endpoint>> found = EksAutoModeIngresses.readyEndpoints(json(SLICES),
                List.of("10.0.1.240/28"), node());

        assertEquals(Map.of(
                "shop/web:http", List.of(new EksAutoModeIngresses.Endpoint("10.0.1.242", 8080),
                        new EksAutoModeIngresses.Endpoint("10.0.1.247", 8081)),
                "shop/api:", List.of(new EksAutoModeIngresses.Endpoint("10.0.1.244", 9090)),
                "shop/internal:", List.of(new EksAutoModeIngresses.Endpoint("10.0.1.245", 80),
                        new EksAutoModeIngresses.Endpoint("10.0.1.10", 80))), found);
    }

    /** The issue's case: on the VPC pod network a ClusterIP backend gets an ip target group of its pods, and a rule. */
    @Test
    void onTheVpcPodNetworkAnIngressGetsIpTargetGroupsOfItsServicesReadyPods() throws Exception {
        Cluster cluster = vpcPodCluster();
        objects(cluster, INGRESSES);
        holdElb();

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        EksAutoModeIngresses.Backend internal = new EksAutoModeIngresses.Backend("internal", 80, 0);
        String internalGroup = EksAutoModeIngresses.ipGroupName(cluster, "shop/front", internal);
        verify(elb).createTargetGroup(eq(REGION), eq(internalGroup), eq("HTTP"), isNull(), eq(80), eq("vpc-1"),
                eq("ip"), eq("HTTP"), eq("traffic-port"), eq(true), eq("/healthz"), eq(15), eq(5), isNull(), isNull(),
                isNull(), eq("ipv4"), eq(Map.of(EksAutoModeElb.CLUSTER_TAG, "prod", EksAutoModeIngresses.STACK_TAG,
                        "shop/front", EksAutoModeIngresses.RESOURCE_TAG, "shop/front-internal:80")));
        assertEquals(List.of("10.0.1.245:80", "10.0.1.10:80"), targets(groupNamed(internalGroup)));
        // Each target at its pod's port, not the Service's: api's numeric targetPort is its group's port too, and
        // web's named one resolves per slice, its group taking the first endpoint's.
        TargetGroup api = groupNamed(EksAutoModeIngresses.ipGroupName(cluster, "shop/front",
                new EksAutoModeIngresses.Backend("api", 8080, 30081)));
        assertEquals(List.of("10.0.1.244:9090"), targets(api));
        assertEquals(9090, api.getPort());
        TargetGroup web = groupNamed(EksAutoModeIngresses.ipGroupName(cluster, "shop/front",
                new EksAutoModeIngresses.Backend("web", 80, 30080)));
        assertEquals(List.of("10.0.1.242:8080", "10.0.1.247:8081"), targets(web));
        assertEquals(8080, web.getPort());
        verify(elb, never()).createTargetGroup(any(), any(), any(), any(), anyInt(), any(), eq("instance"), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(elb, never()).registerTargets(any(), any(), argThat(t -> "i-0node".equals(t.getFirst().getId())));
        // front's Exact /hidden rule comes first, then /api and /, as the Load Balancer Controller orders them.
        ArgumentCaptor<List<RuleCondition>> conditions = ArgumentCaptor.forClass(List.class);
        ArgumentCaptor<List<Action>> actions = ArgumentCaptor.forClass(List.class);
        verify(elb).createRule(eq(REGION), anyString(), conditions.capture(), eq(1), actions.capture(), any());
        assertEquals(List.of("/hidden"), conditions.getValue().get(1).getValues());
        assertEquals(groupNamed(internalGroup).getTargetGroupArn(), actions.getValue().getFirst().getTargetGroupArn());
        verify(elb, times(3)).createRule(eq(REGION), eq("arn:listener-arn:lb-1"), anyList(), anyInt(), anyList(), any());
    }

    @Test
    void ipTargetsFollowTheServicesReadyPods() throws Exception {
        Cluster cluster = vpcPodCluster();
        objects(cluster, INGRESSES);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        String webGroup = EksAutoModeIngresses.ipGroupName(cluster, "shop/plain",
                new EksAutoModeIngresses.Backend("web", 80, 30080, "http", 80));

        // The ready pod is replaced, and the one that wasn't ready becomes ready.
        objects(cluster, INGRESSES, SLICES.replace("\"10.0.1.242\"", "\"10.0.1.246\"").replace("\"ready\": false", "\"ready\": true"));
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        assertEquals(List.of("10.0.1.247:8081", "10.0.1.246:8080", "10.0.1.243:8080"), targets(groupNamed(webGroup)));
        // The new pods are registered before the gone one leaves, so the group is never empty.
        InOrder order = inOrder(elb);
        order.verify(elb).registerTargets(eq(REGION), eq(groupNamed(webGroup).getTargetGroupArn()),
                argThat(t -> t.size() == 2 && "10.0.1.246".equals(t.getFirst().getId())));
        order.verify(elb).deregisterTargets(eq(REGION), eq(groupNamed(webGroup).getTargetGroupArn()),
                argThat(t -> t.size() == 1 && "10.0.1.242".equals(t.getFirst().getId())));
    }

    /** Without its pods, the load balancer still has its address: an ip target group needs no node. */
    @Test
    void anIpIngressGetsItsAddressWithoutTheNode() throws Exception {
        Cluster cluster = vpcPodCluster();
        objects(cluster, INGRESSES);
        holdElb();

        ingresses.reconcile(cluster, REGION, null, podPrefixes);

        verify(clusterManager).execInContainerForResult(eq("k3s-prod"),
                argThat(cmd -> "patch".equals(cmd[1]) && "front".equals(cmd[3])), anyInt());
    }

    /** A target group's type can't change: the ip groups are made, the rules moved to them, then the old ones go. */
    @Test
    void aNodeThatGainsTheVpcPodNetworkMovesItsIngressesToIpTargetGroups() throws Exception {
        Cluster cluster = cluster();
        objects(cluster, INGRESSES);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        String instanceGroup = groupNamed(EksAutoModeElb.resourceName(cluster, EksAutoModeIngresses.KIND, "shop/front",
                "-30081")).getTargetGroupArn();

        podPrefixes = List.of("10.0.1.240/28");
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        verify(elb).deleteTargetGroup(REGION, instanceGroup);
        assertEquals(List.of("ip"), groups.stream().map(TargetGroup::getTargetType).distinct().toList());
        assertEquals(List.of("10.0.1.244:9090"), targets(groupNamed(EksAutoModeIngresses.ipGroupName(cluster,
                "shop/front", new EksAutoModeIngresses.Backend("api", 8080, 30081)))));

        // A gone Ingress takes its ip target groups with it.
        objects(cluster, "{\"items\": []}");
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        assertEquals(List.of(), groups);
    }

    /** Two Services of one Ingress serving one port number, front's web and internal on 80, get two ip target groups. */
    @Test
    void ipTargetGroupsOfOnePortNumberAreNamedByTheirService() throws Exception {
        Cluster cluster = vpcPodCluster();
        objects(cluster, INGRESSES);
        holdElb();

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        String web = EksAutoModeIngresses.ipGroupName(cluster, "shop/front", new EksAutoModeIngresses.Backend("web", 80, 0));
        String internal = EksAutoModeIngresses.ipGroupName(cluster, "shop/front",
                new EksAutoModeIngresses.Backend("internal", 80, 0));
        assertNotEquals(web, internal);
        assertEquals(List.of("10.0.1.242:8080", "10.0.1.247:8081"), targets(groupNamed(web)));
        assertEquals(List.of("10.0.1.245:80", "10.0.1.10:80"), targets(groupNamed(internal)));
    }

    /**
     * A node that holds VPC prefixes but declined the VPC pod network, for an external CNI say, doesn't reach its
     * pods at them: its Ingresses are served as instance, through NodePorts.
     */
    @Test
    void aNodeThatHoldsPrefixesButRunsAnotherPodNetworkServesIngressesAsInstance() throws Exception {
        Cluster cluster = cluster();
        cluster.setNodePodPrefixes(List.of("10.0.1.240/28"));
        objects(cluster, INGRESSES);
        holdElb();

        ingresses.reconcile(cluster, REGION, node(), List.of());

        assertEquals(List.of("instance"), groups.stream().map(TargetGroup::getTargetType).distinct().toList());
        verify(clusterManager, never()).execInContainerForResult(any(),
                argThat(cmd -> cmd.length > 2 && "endpointslices".equals(cmd[2])), anyInt());
    }

    /**
     * When the node's pod network can't be read, as when a Docker lookup fails, an ip Ingress is left as it is: its
     * groups aren't replaced by instance ones, nor its ClusterIP routes dropped. A gone Ingress still goes.
     */
    @Test
    void anUnreadablePodNetworkLeavesTheIpIngressesAsTheyAre() throws Exception {
        Cluster cluster = vpcPodCluster();
        objects(cluster, INGRESSES);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        List<String> before = groups.stream().map(TargetGroup::getTargetGroupName).toList();
        String plainLb = lbs.get(1).getLoadBalancerArn();
        objects(cluster, INGRESSES.replace(
                "\"spec\": {\"defaultBackend\": {\"service\": {\"name\": \"web\", \"port\": {\"number\": 80}}}}}",
                "\"spec\": {\"ingressClassName\": \"nginx\"}}"));

        ingresses.reconcile(cluster, REGION, node(), null);

        // Only plain's group went, with its load balancer; front's and pods' ip groups stay.
        String plainGroup = EksAutoModeIngresses.ipGroupName(cluster, "shop/plain",
                new EksAutoModeIngresses.Backend("web", 80, 30080));
        assertEquals(before.stream().filter(name -> !name.equals(plainGroup)).toList(),
                groups.stream().map(TargetGroup::getTargetGroupName).toList());
        verify(elb, never()).createTargetGroup(any(), any(), any(), any(), anyInt(), any(), eq("instance"), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(elb, never()).deleteRule(any(), any());
        verify(elb).deleteLoadBalancer(REGION, plainLb);
        verify(elb, times(1)).deleteLoadBalancer(any(), any());
    }

    /** A failed endpoints read leaves the ip groups' targets as they are, and the rest of the pass goes on. */
    @Test
    void aFailedEndpointsReadKeepsTheIpTargetsAndServesTheOtherIngresses() throws Exception {
        Cluster cluster = vpcPodCluster();
        objects(cluster, INGRESSES);
        holdElb();
        ingresses.reconcile(cluster, REGION, node(), podPrefixes);
        String plainLb = lbs.get(1).getLoadBalancerArn();
        TargetGroup api = groupNamed(EksAutoModeIngresses.ipGroupName(cluster, "shop/front",
                new EksAutoModeIngresses.Backend("api", 8080, 30081)));

        // plain moves to another controller's class, and the EndpointSlices can't be read.
        objects(cluster, INGRESSES.replace("\"spec\": {\"defaultBackend\": {\"service\": {\"name\": \"web\", \"port\": {\"number\": 80}}}}}",
                        "\"spec\": {\"ingressClassName\": \"nginx\"}}"));
        when(clusterManager.execInContainerForResult(eq("k3s-prod"),
                argThat(cmd -> cmd.length > 2 && "endpointslices".equals(cmd[2])), anyInt()))
                .thenReturn(new ContainerExec.Result(1, "", "Unable to connect to the server", false));

        ingresses.reconcile(cluster, REGION, node(), podPrefixes);

        assertEquals(List.of("10.0.1.244:9090"), targets(api));
        verify(elb, never()).deregisterTargets(any(), any(), any());
        verify(elb).deleteLoadBalancer(REGION, plainLb);
    }

    /** IngressClassParams' targetType outranks the annotation, which outranks Auto Mode's default, ip. */
    @Test
    void theTargetTypeIsTheClassParamssElseTheAnnotationsElseIp() throws Exception {
        String params = PARAMS.replace("\"scheme\"", "\"targetType\": \"instance\", \"scheme\"");
        String ingress = """
                {"items": [{"metadata": {"namespace": "shop", "name": "a",
                                         "annotations": {"alb.ingress.kubernetes.io/target-type": "ip"}},
                            "spec": {"ingressClassName": "alb", "rules": []}},
                           {"metadata": {"namespace": "shop", "name": "b",
                                         "annotations": {"alb.ingress.kubernetes.io/target-type": "instance"}},
                            "spec": {"ingressClassName": "alb-default", "rules": []}},
                           {"metadata": {"namespace": "shop", "name": "c"},
                            "spec": {"ingressClassName": "alb-default", "rules": []}}]}""";

        assertEquals(List.of("instance", "instance", "ip"), EksAutoModeIngresses.albIngresses(json(ingress),
                json(CLASSES), json(params), json(SERVICES)).stream()
                .map(EksAutoModeIngresses.AlbIngress::targetType).toList());
    }

    /** The cluster's objects, by the kind {@code kubectl get} asks for. */
    private void objects(Cluster cluster, String ingressList) {
        objects(cluster, ingressList, SLICES);
    }

    private void objects(Cluster cluster, String ingressList, String slices) {
        objects(cluster, ingressList, slices, SERVICES);
    }

    private void objects(Cluster cluster, String ingressList, String slices, String services) {
        Map<String, String> lists = Map.of("ingresses", ingressList, "ingressclasses", CLASSES,
                "ingressclassparams", PARAMS, "services", services, "endpointslices", slices);
        when(clusterManager.execInContainerForResult(eq(cluster.getContainerId()),
                argThat(cmd -> cmd.length > 2 && "get".equals(cmd[1])), anyInt())).thenAnswer(inv -> {
                    String[] cmd = inv.getArgument(1);
                    return new ContainerExec.Result(0, lists.get(cmd[2]), "", false);
                });
        when(clusterManager.execInContainerForResult(eq(cluster.getContainerId()),
                argThat(cmd -> cmd.length > 2 && "patch".equals(cmd[1])), anyInt()))
                .thenReturn(new ContainerExec.Result(0, "patched", "", false));
    }

    /** The mocked ELBv2 lists and tags what the reconciler puts in it. */
    private void holdElb() {
        when(elb.describeLoadBalancers(REGION, null, null, null, null)).thenAnswer(inv -> List.copyOf(lbs));
        when(elb.describeTargetGroups(REGION, null, null, null)).thenAnswer(inv -> List.copyOf(groups));
        when(elb.describeTags(anyList())).thenAnswer(inv -> {
            Map<String, Map<String, String>> found = new HashMap<>();
            for (String arn : inv.<List<String>>getArgument(0)) {
                found.put(arn, tags.getOrDefault(arn, Map.of()));
            }
            return found;
        });
        when(elb.createLoadBalancer(anyString(), anyString(), anyString(), anyString(), anyString(), anyList(),
                anyList(), any())).thenAnswer(inv -> {
                    LoadBalancer lb = new LoadBalancer();
                    int number = lbsMade.incrementAndGet();
                    lb.setLoadBalancerArn("arn:lb-" + number);
                    lb.setLoadBalancerName(inv.getArgument(1));
                    lb.setType(inv.getArgument(3));
                    lb.setScheme(inv.getArgument(2));
                    List<AvailabilityZone> zones = new ArrayList<>();
                    for (String subnet : inv.<List<String>>getArgument(5)) {
                        AvailabilityZone zone = new AvailabilityZone();
                        zone.setSubnetId(subnet);
                        zones.add(zone);
                    }
                    lb.setAvailabilityZones(zones);
                    lb.setDnsName("lb-" + number + ".elb.test");
                    lbs.add(lb);
                    tags.put(lb.getLoadBalancerArn(), inv.getArgument(7));
                    return lb;
                });
        when(elb.createTargetGroup(anyString(), anyString(), anyString(), any(), anyInt(), any(), anyString(), any(),
                any(), any(), any(), any(), any(), any(), any(), any(), any(), any())).thenAnswer(inv -> {
                    TargetGroup group = new TargetGroup();
                    group.setTargetGroupArn("arn:tg-" + groupsMade.incrementAndGet());
                    group.setTargetGroupName(inv.getArgument(1));
                    group.setPort(inv.getArgument(4));
                    group.setTargetType(inv.getArgument(6));
                    group.setHealthCheckPath(inv.getArgument(10));
                    group.setTargets(new ArrayList<TargetDescription>());
                    groups.add(group);
                    tags.put(group.getTargetGroupArn(), inv.getArgument(17));
                    return group;
                });
        doAnswer(inv -> {
            group(inv.getArgument(1)).getTargets().addAll(inv.<List<TargetDescription>>getArgument(2));
            return null;
        }).when(elb).registerTargets(anyString(), anyString(), anyList());
        doAnswer(inv -> {
            List<TargetDescription> gone = inv.getArgument(2);
            group(inv.getArgument(1)).getTargets().removeIf(t -> gone.stream()
                    .anyMatch(g -> g.getId().equals(t.getId()) && Objects.equals(g.getPort(), t.getPort())));
            return null;
        }).when(elb).deregisterTargets(anyString(), anyString(), anyList());
        doAnswer(inv -> lbs.removeIf(lb -> lb.getLoadBalancerArn().equals(inv.getArgument(1))))
                .when(elb).deleteLoadBalancer(anyString(), anyString());
        doAnswer(inv -> groups.removeIf(g -> g.getTargetGroupArn().equals(inv.getArgument(1))))
                .when(elb).deleteTargetGroup(anyString(), anyString());
        when(elb.createListener(anyString(), anyString(), anyString(), anyInt(), any(), any(), anyList(), any(), any()))
                .thenAnswer(inv -> {
                    Listener listener = new Listener();
                    listener.setListenerArn("arn:listener-" + inv.getArgument(1));
                    listener.setPort(inv.getArgument(3));
                    listener.setDefaultActions(inv.getArgument(6));
                    listeners.computeIfAbsent(inv.getArgument(1), k -> new ArrayList<>()).add(listener);
                    return listener;
                });
        doAnswer(inv -> {
            listeners.values().stream().flatMap(List::stream)
                    .filter(listener -> listener.getListenerArn().equals(inv.getArgument(1)))
                    .forEach(listener -> listener.setDefaultActions(inv.getArgument(6)));
            return null;
        }).when(elb).modifyListener(anyString(), anyString(), any(), any(), any(), any(), anyList(), any());
        when(elb.describeListeners(anyString(), anyString(), isNull()))
                .thenAnswer(inv -> List.copyOf(listeners.getOrDefault(inv.getArgument(1), List.of())));
        when(elb.createRule(anyString(), anyString(), anyList(), anyInt(), anyList(), any())).thenAnswer(inv -> {
            Rule rule = new Rule();
            rule.setRuleArn("arn:rule-" + rulesMade.incrementAndGet());
            rule.setListenerArn(inv.getArgument(1));
            rule.setPriority(String.valueOf((int) inv.getArgument(3)));
            rule.setConditions(inv.getArgument(2));
            rule.setActions(inv.getArgument(4));
            rules.add(rule);
            return rule;
        });
        doAnswer(inv -> rules.removeIf(rule -> rule.getRuleArn().equals(inv.getArgument(1))))
                .when(elb).deleteRule(anyString(), anyString());
        when(elb.describeRules(anyString(), anyString(), isNull())).thenAnswer(inv -> rules.stream()
                .filter(rule -> rule.getListenerArn().equals(inv.getArgument(1))).toList());
    }

    private Action defaultAction(LoadBalancer lb) {
        return listeners.get(lb.getLoadBalancerArn()).getFirst().getDefaultActions().getFirst();
    }

    private static Instance node() {
        Instance node = new Instance();
        node.setInstanceId("i-0node");
        node.setPrivateIpAddress("10.0.1.10");
        return node;
    }

    private TargetGroup group(String arn) {
        return groups.stream().filter(g -> g.getTargetGroupArn().equals(arn)).findFirst().orElseThrow();
    }

    private TargetGroup groupNamed(String name) {
        return groups.stream().filter(g -> g.getTargetGroupName().equals(name)).findFirst().orElseThrow();
    }

    private static List<String> targets(TargetGroup group) {
        return group.getTargets().stream().map(t -> t.getId() + ":" + t.getPort()).toList();
    }

    /** A cluster whose running node uses the VPC pod network, its pods holding addresses of {@code 10.0.1.240/28}. */
    private Cluster vpcPodCluster() {
        Cluster cluster = cluster();
        cluster.setNodePodPrefixes(List.of("10.0.1.240/28"));
        podPrefixes = List.of("10.0.1.240/28");
        return cluster;
    }

    private void subnet(String id, String zone, String role, String value) {
        Subnet subnet = new Subnet();
        subnet.setSubnetId(id);
        subnet.setAvailabilityZone(zone);
        subnet.setTags(List.of(new Tag(role, value)));
        subnetDetails.put(id, subnet);
    }

    /** {@link #INGRESSES} with one more annotation on front; {@code '} in its value stands for a double quote. */
    private static String annotated(String annotation, String value) {
        return INGRESSES.replace("\"alb.ingress.kubernetes.io/healthcheck-path\"", "\"alb.ingress.kubernetes.io/"
                + annotation + "\": \"" + value.replace("'", "\\\"") + "\", \"alb.ingress.kubernetes.io/healthcheck-path\"");
    }

    /** What limits front, plain and pods, in this order. */
    private static List<List<String>> limits(String ingressList, String params, String services) throws Exception {
        return EksAutoModeIngresses.albIngresses(json(ingressList), json(CLASSES), json(params), json(services)).stream()
                .map(EksAutoModeIngresses.AlbIngress::limits).toList();
    }

    private static String albName(Cluster cluster, String stack) {
        return EksAutoModeElb.resourceName(cluster, EksAutoModeIngresses.KIND, stack, "");
    }

    private List<String> albNames() {
        return lbs.stream().map(LoadBalancer::getLoadBalancerName).toList();
    }

    private String albArn(Cluster cluster, String stack) {
        return lbs.stream().filter(lb -> albName(cluster, stack).equals(lb.getLoadBalancerName())).findFirst()
                .orElseThrow().getLoadBalancerArn();
    }

    private static String plainIngress(String scheme, boolean backend) {
        String annotation = scheme == null ? "" : ", \"annotations\": {\"alb.ingress.kubernetes.io/scheme\": \""
                + scheme + "\"}";
        String spec = backend ? "\"defaultBackend\": {\"service\": {\"name\": \"web\", \"port\": {\"number\": 80}}}"
                : "\"rules\": []";
        return "{\"items\": [{\"metadata\": {\"namespace\": \"shop\", \"name\": \"plain\"" + annotation
                + "}, \"spec\": {" + spec + "}}]}";
    }

    private static Cluster cluster() {
        Cluster cluster = new Cluster();
        cluster.setName("prod");
        cluster.setArn("arn:aws:eks:us-east-1:000000000000:cluster/prod");
        cluster.setContainerId("k3s-prod");
        ResourcesVpcConfig vpc = new ResourcesVpcConfig();
        vpc.setSubnetIds(List.of("subnet-a", "subnet-b"));
        vpc.setVpcId("vpc-1");
        cluster.setResourcesVpcConfig(vpc);
        return cluster;
    }

    private static JsonNode json(String text) throws Exception {
        return MAPPER.readTree(text);
    }
}
