package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.HostVolumePolicy;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.UpdateServiceRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * What CreateService and UpdateService refuse, in Amazon ECS's words, and the request next to each that they take:
 * the refused one stores nothing. {@code '} stands for {@code "} in the requests.
 */
class ServiceRulesTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String CONTAINER = "'containerDefinitions':[{'name':'app','image':'app:1','memory':64,"
            + "'portMappings':[{'containerPort':80}]}]";
    private static final String FARGATE_TASK = "'networkMode':'awsvpc','cpu':'256','memory':'512',"
            + "'requiresCompatibilities':['FARGATE']," + CONTAINER;
    private static final String FARGATE = "'taskDefinition':'fargate','launchType':'FARGATE'";
    private static final String NETWORK = network("'subnets':['subnet-1']");
    private static final String TARGET_GROUP = "arn:aws:elasticloadbalancing:us-east-1:" + ACCOUNT
            + ":targetgroup/app/0123456789abcdef";
    private static final String REGISTRY = "arn:aws:servicediscovery:us-east-1:" + ACCOUNT + ":service/srv-1";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private EcsService service;
    private EcsJsonHandler handler;
    private int number;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().mock()).thenReturn(true);
        service = new EcsService(new RegionResolver(REGION, ACCOUNT), mock(EcsContainerManager.class), config,
                mock(EcsLoadBalancerRegistrar.class), null, null);
        handler = new EcsJsonHandler(service, mapper, new HostVolumePolicy(config));
        send("CreateCluster", "");
        send("RegisterTaskDefinition", "'family':'bridge'," + CONTAINER);
        send("RegisterTaskDefinition", "'family':'none','networkMode':'none','containerDefinitions':"
                + "[{'name':'app','image':'app:1','memory':64}]");
        send("RegisterTaskDefinition", "'family':'awsvpc','networkMode':'awsvpc'," + CONTAINER);
        send("RegisterTaskDefinition", "'family':'ec2','networkMode':'awsvpc','requiresCompatibilities':['EC2'],"
                + CONTAINER);
        send("RegisterTaskDefinition", "'family':'fargate'," + FARGATE_TASK);
    }

    @Test
    void aReplicaServiceNamesADesiredCountOfZeroOrMore() {
        String create = "'serviceName':'count','taskDefinition':'bridge'";
        assertEquals("DesiredCount is missing", refusal("CreateService", create).getMessage());
        assertEquals("DesiredCount can not be lesser than 0",
                refusal("CreateService", create + ",'desiredCount':-1").getMessage());
        send("CreateService", create + ",'desiredCount':0");
        updateRefused("Task count can not be lesser than 0", "count", "'desiredCount':-1");

        send("CreateService", "'serviceName':'daemon','taskDefinition':'bridge','schedulingStrategy':'DAEMON'");
    }

    @Test
    void aLaunchTypeAndAStrategyExcludeEachOther() {
        String strategy = "'capacityProviderStrategy':[{'capacityProvider':'FARGATE','weight':1}]";
        createRefused("Specifying both a launch type and capacity provider strategy is not supported. Remove one and"
                + " try again.", FARGATE, NETWORK, strategy);
        created("'taskDefinition':'fargate'", NETWORK, strategy);
        createRefused("launch type should be one of [EC2,FARGATE,EXTERNAL]",
                "'taskDefinition':'bridge','launchType':'fargate'");
    }

    @Test
    void aDefinitionForOtherLaunchTypesIsNotLaunchedOnFargate() {
        createRefused("Task definition does not support launch_type FARGATE.",
                "'taskDefinition':'ec2','launchType':'FARGATE'", NETWORK);
        created("'taskDefinition':'ec2','launchType':'EC2'", NETWORK);
        String name = created(FARGATE, NETWORK);
        updateRefused("Task definition does not support launch_type FARGATE.", name, "'taskDefinition':'ec2'");
        send("UpdateService", "'service':'" + name + "','taskDefinition':'fargate'");
    }

    @Test
    void aDaemonServiceDoesNotRunOnFargate() {
        createRefused("The daemon scheduling strategy does not support the FARGATE launch type. Change the launch type"
                + " and try again", FARGATE, NETWORK, "'schedulingStrategy':'DAEMON'");
    }

    @Test
    void fargateTakesNoPlacement() {
        String spread = "'placementStrategy':[{'type':'spread','field':'instanceId'}]";
        String distinct = "'placementConstraints':[{'type':'distinctInstance'}]";
        String name = created(FARGATE, NETWORK, "'placementStrategy':[]");
        createRefused("Placement strategies are not supported with FARGATE launch type.", FARGATE, NETWORK, spread);
        createRefused("Placement constraints are not supported with FARGATE launch type.", FARGATE, NETWORK, distinct);
        updateRefused("Placement strategies are not supported with FARGATE launch type.", name, spread);
        updateRefused("Placement constraints are not supported with FARGATE launch type.", name, distinct);
        String onInstances = created("'taskDefinition':'bridge','launchType':'EC2'", spread, distinct);
        send("UpdateService", "'service':'" + onInstances + "'," + spread + "," + distinct);
    }

    @Test
    void placementHasItsLimits() {
        String bridge = "'taskDefinition':'bridge','launchType':'EC2'";
        String spread = "{'type':'spread','field':'instanceId'}";
        String distinct = "{'type':'distinctInstance'}";
        createRefused("Maximum number of strategies is 5.", bridge, list("placementStrategy", spread, 6));
        created(bridge, list("placementStrategy", spread, 5));
        createRefused("Maximum number of constraints is 10.", bridge, list("placementConstraints", distinct, 11));
        created(bridge, list("placementConstraints", distinct, 10));
        createRefused("binpack field 'disk' is invalid.", bridge,
                "'placementStrategy':[{'type':'binpack','field':'disk'}]");
        created(bridge, "'placementStrategy':[{'type':'binpack','field':'MEMORY'}]");
    }

    @Test
    void aPlatformVersionIsOneOfFargates() {
        createRefused("The platform version must be null when specifying an EC2 launch type.",
                "'taskDefinition':'bridge','launchType':'EC2','platformVersion':'1.4.0'");
        AwsException unknown = refusal("CreateService", "'serviceName':'platform','desiredCount':0," + FARGATE + ","
                + NETWORK + ",'platformVersion':'9.9.9'");
        assertEquals("PlatformUnknownException", unknown.getErrorCode());
        assertEquals("The specified platform does not exist.", unknown.getMessage());
        String name = created(FARGATE, NETWORK, "'platformVersion':'1.3.0'");
        assertEquals("PlatformUnknownException",
                refusal("UpdateService", "'service':'" + name + "','platformVersion':'2.0.0'").getErrorCode());
        send("UpdateService", "'service':'" + name + "','platformVersion':'LATEST'");
    }

    @Test
    void anAwsvpcDefinitionAloneHasANetworkConfiguration() {
        createRefused("Network Configuration must be provided when networkMode 'awsvpc' is specified.", FARGATE);
        createRefused("Network Configuration is not valid for the given networkMode of this task definition.",
                "'taskDefinition':'bridge'", NETWORK);
        createRefused("subnets can not be empty.", FARGATE, network("'subnets':[]"));
        createRefused("subnets can have at most 16 items.", FARGATE, network(subnets(17)));
        String name = created(FARGATE, network(subnets(16)));
        updateRefused("subnets can not be empty.", name, network("'subnets':[]"));
        createRefused("assign public ip should be one of [DISABLED,ENABLED]", FARGATE,
                network("'subnets':['subnet-1'],'assignPublicIp':'YES'"));
    }

    @Test
    void anInstancesTasksGetNoPublicAddress() {
        String open = network("'subnets':['subnet-1'],'assignPublicIp':'ENABLED'");
        createRefused("Assign public IP is not supported for this launch type.",
                "'taskDefinition':'awsvpc','launchType':'EC2'", open);
        created("'taskDefinition':'awsvpc','launchType':'EC2'",
                network("'subnets':['subnet-1'],'assignPublicIp':'DISABLED'"));
        created(FARGATE, open);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', textBlock = """
            'maximumPercent':99 | maximumPercent must be at least 100
            'minimumHealthyPercent':-1 | minimumHealthyPercent must be at least 0
            'minimumHealthyPercent':101 | minimumHealthyPercent must be at most 100
            'strategy':'SLOW' | Invalid deployment configuration strategy.
            'strategy':'ROLLING','bakeTimeInMinutes':1441 | \
            The bake time must be between 0 and 1440 for ROLLING deployment strategy.
            """)
    void aDeploymentStaysWithinItsBounds(String setting, String message) {
        String name = created("'taskDefinition':'bridge'",
                "'deploymentConfiguration':{'maximumPercent':100,'minimumHealthyPercent':0,'strategy':'ROLLING',"
                        + "'bakeTimeInMinutes':1440}");
        createRefused(message, "'taskDefinition':'bridge'", "'deploymentConfiguration':{" + setting + "}");
        updateRefused(message, name, "'deploymentConfiguration':{" + setting + "}");
    }

    @Test
    void aDeploymentLeavesRoomToReplaceATask() {
        createRefused("Both maximumPercent and minimumHealthyPercent cannot be 100 as this will block deployments.",
                "'taskDefinition':'bridge'",
                "'deploymentConfiguration':{'maximumPercent':100,'minimumHealthyPercent':100}");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', textBlock = """
            'deploymentCircuitBreaker':{'enable':%s,'rollback':false} | \
            Deployment circuit breaker feature is only supported with ECS (rolling update) deployment controller. \
            Update to ECS deployment controller and try again.
            'alarms':{'alarmNames':['a'],'enable':%s,'rollback':false} | \
            Alarm based rollback feature is only supported with ECS deployment controller. \
            Update to ECS deployment controller and try again.
            """)
    void whatWatchesARollingUpdateIsForEcsOwnController(String setting, String message) {
        String codeDeploy = "'deploymentController':{'type':'CODE_DEPLOY'}";
        String on = "'deploymentConfiguration':{" + setting.formatted("true") + "}";
        createRefused(message, FARGATE, NETWORK, codeDeploy, on);
        String name = created(FARGATE, NETWORK, codeDeploy,
                "'deploymentConfiguration':{" + setting.formatted("false") + "}");
        updateRefused(message, name, on);
        created(FARGATE, NETWORK, on);
    }

    @Test
    void codeDeployAloneChangesWhatItsServicesRun() {
        String name = created(FARGATE, NETWORK, "'deploymentController':{'type':'CODE_DEPLOY'}");
        send("RegisterTaskDefinition", "'family':'fargate','networkMode':'awsvpc','cpu':'512','memory':'1024',"
                + "'requiresCompatibilities':['FARGATE']," + CONTAINER);
        updateRefused("Unable to update task definition on services with a CODE_DEPLOY deployment controller. Use AWS"
                + " CodeDeploy to trigger a new deployment.", name, "'taskDefinition':'fargate:2'");
        updateRefused("Unable to update network parameters on services with a CODE_DEPLOY deployment controller. Use"
                + " AWS CodeDeploy to trigger a new deployment.", name, network("'subnets':['subnet-2']"));
        send("UpdateService", "'service':'" + name + "','taskDefinition':'fargate:1','desiredCount':0," + NETWORK);
    }

    @Test
    void aGracePeriodIsNotNegative() {
        createRefused("healthCheckGracePeriod must be at least 0", "'taskDefinition':'bridge'",
                "'healthCheckGracePeriodSeconds':-1");
    }

    @Test
    void aLoadBalancerSendsToAPortOfTheDefinition() {
        send("RegisterTaskDefinition", "'family':'range','networkMode':'awsvpc','containerDefinitions':[{'name':'app',"
                + "'image':'app:1','memory':64,'portMappings':[{'containerPortRange':'9000-9010'}]}]");
        createRefused("The container web does not exist in the task definition.", "'taskDefinition':'bridge'",
                loadBalancer("'containerName':'web','containerPort':80"));
        createRefused("The container app did not have a container port 81 defined.", "'taskDefinition':'bridge'",
                loadBalancer("'containerName':'app','containerPort':81"));
        createRefused("The container app did not have a container port 9011 defined.", "'taskDefinition':'range'",
                NETWORK, loadBalancer("'containerName':'app','containerPort':9011"));
        createRefused("Container Name can not be blank.", "'taskDefinition':'bridge'",
                loadBalancer("'containerPort':80"));
        createRefused("Container Port is missing", "'taskDefinition':'bridge'",
                loadBalancer("'containerName':'app'"));
        created("'taskDefinition':'range'", NETWORK, loadBalancer("'containerName':'app','containerPort':9010"));
        String name = created("'taskDefinition':'bridge'", loadBalancer("'containerName':'app','containerPort':80"));
        updateRefused("The container app did not have a container port 81 defined.", name,
                loadBalancer("'containerName':'app','containerPort':81"));
    }

    @Test
    void aLoadBalancerIsAClassicOneOrATargetGroup() {
        String port = "'containerName':'app','containerPort':80";
        AwsException both = refusal("CreateService", "'serviceName':'both','desiredCount':0,'taskDefinition':'bridge',"
                + loadBalancer("'loadBalancerName':'classic'," + port));
        assertEquals("ClientException", both.getErrorCode());
        assertEquals("loadBalancerName and targetGroupArn cannot both be specified. You must specify either a"
                + " loadBalancerName or a targetGroupArn in all loadBalancer entries", both.getMessage());
        String classic = "'loadBalancers':[{'loadBalancerName':'classic'," + port + "}]";
        createRefused("Classic Load Balancers are not supported with Fargate.", FARGATE, NETWORK, classic);
        created("'taskDefinition':'bridge','launchType':'EC2'", classic);
    }

    @Test
    void aRegistryOfABridgeTaskNamesItsContainerAndPort() {
        String missing = "When specifying 'host' or 'bridge' for networkMode, values for 'containerName' and"
                + " 'containerPort' must be specified from the task definition. Registry: " + REGISTRY;
        String bridge = "'taskDefinition':'bridge'";
        createRefused(missing, bridge, registry(""));
        createRefused(missing, bridge, registry(",'containerName':'app'"));
        createRefused("When specifying 'host' or 'bridge' for networkMode, you can’t specify a value for 'port'."
                + " Instead, specify values for 'containerName' and 'containerPort' from the task definition. "
                + " Registry: " + REGISTRY, bridge, registry(",'port':80"));
        createRefused("The container web is not valid. The value for 'containerName' must already be specified in the"
                + " task definition. Registry: " + REGISTRY, bridge,
                registry(",'containerName':'web','containerPort':80"));
        createRefused("The container app with port 81 is not valid. The value specified for 'containerPort' must"
                + " already be specified in the task definition. Registry: " + REGISTRY, bridge,
                registry(",'containerName':'app','containerPort':81"));
        createRefused("The task definition must specify either 'awsvpc', 'host', or 'bridge' for networkMode when a"
                + " value is specified for serviceRegistries. ", "'taskDefinition':'none'", registry(""));
        created(bridge, registry(",'containerName':'app','containerPort':80"));
        created("'taskDefinition':'awsvpc'", NETWORK, registry(""));
    }

    @Test
    void anInactiveDefinitionIsKeptButNotGiven() {
        String name = created("'taskDefinition':'bridge:1'");
        String other = created("'taskDefinition':'awsvpc'", NETWORK);
        send("DeregisterTaskDefinition", "'taskDefinition':'bridge:1'");
        AwsException created = refusal("CreateService",
                "'serviceName':'late','desiredCount':0,'taskDefinition':'bridge:1'");
        assertEquals("ClientException", created.getErrorCode());
        assertEquals("TaskDefinition is inactive", created.getMessage());
        assertEquals("TaskDefinition is inactive",
                refusal("UpdateService", "'service':'" + other + "','taskDefinition':'bridge:1'").getMessage());
        send("UpdateService", "'service':'" + name + "','taskDefinition':'bridge:1','desiredCount':0");
    }

    /** Its task sets name what they run, so the service has no definition, no deployment and no tasks of its own. */
    @Test
    void anExternalServiceNeedsNoTaskDefinition() {
        String name = "external";
        JsonNode created = send("CreateService", "'serviceName':'" + name + "','desiredCount':2,"
                + "'deploymentController':{'type':'EXTERNAL'}").path("service");
        assertEquals("EC2", created.path("launchType").asString());
        assertFalse(created.has("taskDefinition"));
        assertEquals(0, created.path("deployments").size());

        String set = "'cluster':'default','service':'" + name + "',";
        String first = send("CreateTaskSet", set + "'taskDefinition':'bridge'").at("/taskSet/id").asString();
        JsonNode second = send("CreateTaskSet", set + "'taskDefinition':'awsvpc'," + NETWORK
                + ",'scale':{'value':50,'unit':'PERCENT'}").path("taskSet");
        assertEquals(1, second.path("computedDesiredCount").asInt());
        send("UpdateServicePrimaryTaskSet", set + "'primaryTaskSet':'" + second.path("id").asString() + "'");
        service.reconcileServices();
        service.awaitServiceStable(service.describeServices(null, List.of(name), REGION).getFirst());

        JsonNode described = described(name);
        assertEquals(0, described.path("runningCount").asInt());
        assertEquals(0, described.path("deployments").size());
        assertEquals(List.of("ACTIVE", "PRIMARY"), described.path("taskSets").valueStream()
                .map(taskSet -> taskSet.path("status").asString()).sorted().toList());
        assertEquals(0, send("ListTasks", "").path("taskArns").size());
        assertEquals(0, send("ListServiceDeployments", "'service':'" + name + "'").path("serviceDeployments").size());

        send("UpdateService", "'service':'" + name + "','desiredCount':4,'forceNewDeployment':true");
        assertEquals(0, send("ListServiceDeployments", "'service':'" + name + "'").path("serviceDeployments").size());
        assertEquals(4, described(name).path("desiredCount").asInt());
        updateRefused("Unable to update task definition on services with an EXTERNAL deployment controller. Create a"
                + " new task set.", name, "'taskDefinition':'bridge'");
        send("DeleteTaskSet", set + "'taskSet':'" + first + "','force':true");
        assertEquals("INACTIVE", send("DeleteService", "'service':'" + name + "','force':true")
                .at("/service/status").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "'deploymentController':{'type':'ECS'},",
            "'deploymentController':{'type':'CODE_DEPLOY'},"})
    void anyOtherServiceNamesATaskDefinition(String controller) {
        assertThrows(AwsException.class, () -> send("CreateService", controller
                + "'serviceName':'nothing','desiredCount':0"));
        assertEquals("MISSING", send("DescribeServices", "'services':['nothing']").at("/failures/0/reason").asString());
    }

    /** A service an earlier version took: an update of another member and the way back are not held to the rules. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void whatAServiceHasIsNotCheckedAgain(boolean restored) {
        String name = created(FARGATE, NETWORK);
        UpdateServiceRequest request = new UpdateServiceRequest();
        request.setService(name);
        request.setUnparsed(Map.of("placementConstraints", List.of(Map.of("type", "distinctInstance"))));
        if (restored) {
            assertEquals(LaunchType.FARGATE, service.restoreService(request, REGION).getLaunchType());
            assertEquals("distinctInstance", described(name).at("/placementConstraints/0/type").asString());
            send("UpdateService", "'service':'" + name + "','desiredCount':0,'enableExecuteCommand':true");
        } else {
            assertThrows(AwsException.class, () -> service.updateService(request, REGION));
            assertEquals(0, described(name).path("placementConstraints").size());
        }
    }

    /** A stack names every member of its service in each update, also those a version before the rules took. */
    @ParameterizedTest
    @MethodSource
    void anUpdateMayRepeatWhatAServiceHas(String definition, String held, String other, String message) {
        String name = created(definition);
        store(name, held);
        String family = definition.split("'")[3];
        send("UpdateService", "'service':'" + name + "','taskDefinition':'" + family + ":1','desiredCount':1," + held);
        assertEquals(1, described(name).path("desiredCount").asInt());
        if (!definition.contains("CODE_DEPLOY")) {
            String revision = registered(family, family.equals("fargate") ? FARGATE_TASK : CONTAINER);
            send("UpdateService", "'service':'" + name + "','taskDefinition':'" + revision + "'," + held);
            assertEquals(revision, described(name).path("taskDefinition").asString());
        }
        updateRefused(message, name, other);
    }

    static Stream<Arguments> anUpdateMayRepeatWhatAServiceHas() {
        String bridge = "'taskDefinition':'bridge'";
        String fargate = FARGATE + "," + NETWORK;
        return Stream.of(
                Arguments.of(bridge, loadBalancer("'containerName':'app','containerPort':81"),
                        loadBalancer("'containerName':'app','containerPort':82"),
                        "The container app did not have a container port 82 defined."),
                Arguments.of(bridge, NETWORK, network("'subnets':['subnet-2']"),
                        "Network Configuration is not valid for the given networkMode of this task definition."),
                Arguments.of(bridge, registry(""), registry(",'containerPort':81"),
                        "When specifying 'host' or 'bridge' for networkMode, values for 'containerName' and"
                                + " 'containerPort' must be specified from the task definition. Registry: " + REGISTRY),
                Arguments.of(bridge, "'deploymentConfiguration':{'maximumPercent':100,'minimumHealthyPercent':100}",
                        "'deploymentConfiguration':{'maximumPercent':90,'minimumHealthyPercent':100}",
                        "maximumPercent must be at least 100"),
                Arguments.of(bridge + ",'deploymentController':{'type':'CODE_DEPLOY'}",
                        "'deploymentConfiguration':{'deploymentCircuitBreaker':{'enable':true,'rollback':false}}",
                        "'deploymentConfiguration':{'deploymentCircuitBreaker':{'enable':true,'rollback':true}}",
                        "Deployment circuit breaker feature is only supported with ECS (rolling update) deployment"
                                + " controller. Update to ECS deployment controller and try again."),
                Arguments.of(fargate, "'placementConstraints':[{'type':'distinctInstance'}]",
                        "'placementConstraints':[{'type':'memberOf','expression':'attribute:a == b'}]",
                        "Placement constraints are not supported with FARGATE launch type."),
                Arguments.of(fargate, "'healthCheckGracePeriodSeconds':-1", "'healthCheckGracePeriodSeconds':-2",
                        "healthCheckGracePeriod must be at least 0"));
    }

    /** What the service has is right with its own definition alone. */
    @Test
    void anotherDefinitionFitsWhatTheServiceHas() {
        String balancer = loadBalancer("'containerName':'app','containerPort':80");
        String name = created("'taskDefinition':'bridge'", balancer);
        String revision = registered("bridge", "'containerDefinitions':[{'name':'app','image':'app:1','memory':64}]");
        updateRefused("The container app did not have a container port 80 defined.", name,
                "'taskDefinition':'" + revision + "'," + balancer);

        String onFargate = created(FARGATE, NETWORK);
        updateRefused("Task definition does not support launch_type FARGATE.", onFargate, "'taskDefinition':'ec2'");
        store(onFargate, "'taskDefinition':'ec2'");
        String next = registered("ec2", "'networkMode':'awsvpc','requiresCompatibilities':['EC2']," + CONTAINER);
        send("UpdateService", "'service':'" + onFargate + "','taskDefinition':'" + next + "'," + NETWORK);
        assertEquals(next, described(onFargate).path("taskDefinition").asString());
    }

    private static String network(String configuration) {
        return "'networkConfiguration':{'awsvpcConfiguration':{" + configuration + "}}";
    }

    private static String subnets(int count) {
        return "'subnets':[" + IntStream.range(0, count).mapToObj(i -> "'subnet-" + i + "'")
                .collect(Collectors.joining(",")) + "]";
    }

    private static String list(String member, String entry, int count) {
        return "'" + member + "':[" + String.join(",", Collections.nCopies(count, entry)) + "]";
    }

    private static String loadBalancer(String members) {
        return "'loadBalancers':[{'targetGroupArn':'" + TARGET_GROUP + "'," + members + "}]";
    }

    private static String registry(String members) {
        return "'serviceRegistries':[{'registryArn':'" + REGISTRY + "'" + members + "}]";
    }

    /** The name of a service of no tasks made with {@code members}. */
    private String created(String... members) {
        String name = "svc-" + number++;
        send("CreateService", "'serviceName':'" + name + "','desiredCount':0," + String.join(",", members));
        return name;
    }

    private void createRefused(String message, String... members) {
        String name = "refused-" + number++;
        AwsException refused = refusal("CreateService",
                "'serviceName':'" + name + "','desiredCount':0," + String.join(",", members));
        assertEquals(message, refused.getMessage());
        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals("MISSING", send("DescribeServices", "'services':['" + name + "']")
                .at("/failures/0/reason").asString());
    }

    private void updateRefused(String message, String name, String members) {
        JsonNode before = described(name);
        AwsException refused = refusal("UpdateService", "'service':'" + name + "'," + members);
        assertEquals(message, refused.getMessage());
        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(before, described(name));
    }

    /** Gives a service members as a version without the rules did. */
    private void store(String name, String members) {
        EcsService unchecked = spy(service);
        doAnswer(call -> service.restoreService(call.getArgument(0), call.getArgument(1)))
                .when(unchecked).updateService(any(UpdateServiceRequest.class), anyString());
        new EcsJsonHandler(unchecked, mapper, new HostVolumePolicy(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS)))
                .handle("UpdateService", mapper.readTree(("{'service':'" + name + "'," + members + "}")
                        .replace('\'', '"')), REGION);
    }

    private String registered(String family, String members) {
        return send("RegisterTaskDefinition", "'family':'" + family + "'," + members)
                .at("/taskDefinition/taskDefinitionArn").asString();
    }

    private JsonNode described(String name) {
        return send("DescribeServices", "'services':['" + name + "']").at("/services/0");
    }

    private AwsException refusal(String action, String members) {
        return assertThrows(AwsException.class, () -> send(action, members));
    }

    private JsonNode send(String action, String members) {
        JsonNode request = mapper.readTree("{" + members.replace('\'', '"') + "}");
        return mapper.valueToTree(handler.handle(action, request, REGION).getEntity());
    }
}
