package io.floci.aws.services.ecs;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ecs.container.EcsContainerManager;
import io.floci.aws.services.ecs.container.HostVolumePolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Collections;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What RunTask and StartTask refuse, in Amazon ECS's words, and the request next to each that they take: the refused
 * one starts no task. {@code '} stands for {@code "} in the requests.
 */
class TaskRulesTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String IMAGE = "'name':'app','image':'app:1'";
    private static final String FARGATE = "'taskDefinition':'fargate','launchType':'FARGATE'";
    private static final String BRIDGE = "'taskDefinition':'bridge','launchType':'FARGATE'";
    private static final String NETWORK = "'networkConfiguration':{'awsvpcConfiguration':{'subnets':['subnet-1']}}";
    private static final String STRATEGY = "'capacityProviderStrategy':[{'capacityProvider':'FARGATE','weight':1}]";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private EcsJsonHandler handler;
    private int started;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().mock()).thenReturn(true);
        EcsService service = new EcsService(new RegionResolver(REGION, ACCOUNT), mock(EcsContainerManager.class),
                config, mock(EcsLoadBalancerRegistrar.class), null, null);
        handler = new EcsJsonHandler(service, mapper, new HostVolumePolicy(config));
        send("CreateCluster", "");
        send("RegisterTaskDefinition", "'family':'bridge','containerDefinitions':[{" + IMAGE
                + ",'memory':128,'memoryReservation':64}]");
        send("RegisterTaskDefinition", "'family':'ec2','requiresCompatibilities':['EC2'],'containerDefinitions':[{"
                + IMAGE + ",'memory':128}]");
        send("RegisterTaskDefinition", "'family':'fargate','networkMode':'awsvpc','cpu':'256','memory':'512',"
                + "'requiresCompatibilities':['FARGATE'],'containerDefinitions':[{" + IMAGE + ",'cpu':64},"
                + "{'name':'side','image':'side:1','cpu':64,'essential':false}]");
    }

    @Test
    void oneCallStartsAtMostTenTasks() {
        refused("Task count can not be greater than 10", BRIDGE + ",'count':11");
        started += 9;
        runs(BRIDGE + ",'count':10");
    }

    @Test
    void aLaunchTypeAndAStrategyExcludeEachOther() {
        refused("You may choose a capacity provider or a launch type but not both.",
                FARGATE + "," + NETWORK + "," + STRATEGY);
        refused("launch type should be one of [EC2,FARGATE,EXTERNAL]", "'taskDefinition':'bridge','launchType':'ec2'");
        runs("'taskDefinition':'fargate'," + NETWORK + "," + STRATEGY);
    }

    @Test
    void aDefinitionForOtherLaunchTypesIsNotLaunchedOnFargate() {
        refused("Task definition does not support launch_type FARGATE.",
                "'taskDefinition':'ec2','launchType':'FARGATE'");
        refused("Task definition does not support launch_type FARGATE.", "'taskDefinition':'ec2'," + STRATEGY);
        send("PutClusterCapacityProviders", "'cluster':'default','capacityProviders':['FARGATE'],"
                + "'defaultCapacityProviderStrategy':[{'capacityProvider':'FARGATE','weight':1}]");
        refused("Task definition does not support launch_type FARGATE.", "'taskDefinition':'ec2'");
        runs("'taskDefinition':'bridge'");
    }

    @Test
    void anInactiveDefinitionStartsNoTask() {
        send("DeregisterTaskDefinition", "'taskDefinition':'bridge:1'");
        refused("TaskDefinition is inactive", "'taskDefinition':'bridge:1','launchType':'FARGATE'");
        assertEquals("TaskDefinition is inactive", refusal("StartTask", "'taskDefinition':'bridge:1',"
                + "'containerInstances':['0123456789abcdef0123456789abcdef']").getMessage());
    }

    @Test
    void anOverriddenContainerFitsInItsTask() {
        String network = "," + NETWORK;
        refused("'memory' setting for container 'app' is greater than for task.",
                FARGATE + network + overrides("'name':'app','memory':513"));
        runs(FARGATE + network + overrides("'name':'app','memory':512"));
        // The other container keeps its 64 units.
        refused("Sum of container 'cpu' greater than task 'cpu'.",
                FARGATE + network + overrides("'name':'app','cpu':193"));
        runs(FARGATE + network + overrides("'name':'app','cpu':192"));
        runs(FARGATE + network + ",'overrides':{'cpu':'512','memory':'1024','containerOverrides':["
                + "{'name':'app','cpu':448,'memory':1024}]}");
    }

    @Test
    void anOverriddenContainerKeepsItsReservation() {
        String message = "Invalid setting for container 'app'. 'memory' must be greater than or equal to"
                + " 'memoryReservation'.";
        refused(message, BRIDGE + overrides("'name':'app','memory':32,'memoryReservation':48"));
        refused(message, BRIDGE + overrides("'name':'app','memory':63"));
        runs(BRIDGE + overrides("'name':'app','memory':64"));
    }

    /** The lengths AWS stopped at, for a variable of three letters and for one of seven. */
    @ParameterizedTest
    @ValueSource(strings = {"PAD", "PADDING"})
    void theOverridesHaveALimit(String name) {
        int longest = 8152 - name.length();
        refused("Container Overrides length must be at most 8192", BRIDGE + variable(name, longest + 1));
        runs(BRIDGE + variable(name, longest));
    }

    @Test
    void anAcceleratorOverrideNamesNone() {
        refused("Override for inferenceAccelerator named device1 is not referenced in any containers",
                BRIDGE + ",'overrides':{'inferenceAcceleratorOverrides':"
                        + "[{'deviceName':'device1','deviceType':'eia2.medium'}]}");
    }

    @Test
    void theConstraintsOfTheDefinitionCountToo() {
        String distinct = "{'type':'distinctInstance'}";
        send("RegisterTaskDefinition", "'family':'placed','placementConstraints':["
                + String.join(",", Collections.nCopies(9, distinct)) + "],'containerDefinitions':[{" + IMAGE
                + ",'memory':64}]");
        send("RegisterContainerInstance", "");
        String placed = "'taskDefinition':'placed','launchType':'EC2','placementConstraints':[";
        refused("Maximum number of constraints is 10.", placed + distinct + "," + distinct + "]");
        runs(placed + distinct + "]");
        refused("Placement constraints are not supported with FARGATE launch type.",
                BRIDGE + ",'placementConstraints':[" + distinct + "]");
    }

    @Test
    void thePlatformIsOneOfFargates() {
        AwsException unknown = refusal("RunTask", FARGATE + "," + NETWORK + ",'platformVersion':'9.9.9'");
        assertEquals("PlatformUnknownException", unknown.getErrorCode());
        runs(FARGATE + "," + NETWORK + ",'platformVersion':'1.3.0'");
    }

    @Test
    void anAwsvpcDefinitionAloneHasANetworkConfiguration() {
        refused("Network Configuration must be provided when networkMode 'awsvpc' is specified.", FARGATE);
        refused("subnets can not be empty.",
                FARGATE + ",'networkConfiguration':{'awsvpcConfiguration':{'subnets':[]}}");
        refused("Network Configuration is not valid for the given networkMode of this task definition.",
                BRIDGE + "," + NETWORK);
    }

    @Test
    void aVolumeIsConfiguredOnlyWhenTheDefinitionLeavesItToTheLaunch() {
        send("RegisterTaskDefinition", "'family':'volumes','volumes':[{'name':'data','configuredAtLaunch':true},"
                + "{'name':'scratch'}],'containerDefinitions':[{" + IMAGE + ",'memory':64}]");
        String volumes = "'taskDefinition':'volumes','launchType':'FARGATE','volumeConfigurations':[{'name':'%s'}]";
        for (String name : new String[] {"archive", "scratch"}) {
            refused("The volume name '" + name + "' in your request does not have a matching volume in your Task"
                    + " Definition that is configurable at launch.", volumes.formatted(name));
        }
        runs(volumes.formatted("data"));
    }

    @Test
    void theTagsAreTheTasksOwnOrTheDefinitions() {
        refused("Invalid value for propagateTags", BRIDGE + ",'propagateTags':'SERVICE'");
        refused("Invalid value for propagateTags", BRIDGE + ",'propagateTags':'CLUSTER'");
        runs(BRIDGE + ",'propagateTags':'TASK_DEFINITION'");
        refused("Tag key must not start with aws:", BRIDGE + ",'tags':[{'key':'aws:owner','value':'probe'}]");
        refused("Some tags contain invalid characters. Valid characters: UTF-8 letters, spaces, numbers and"
                + " _ . / = + - : @.", BRIDGE + ",'tags':[{'key':'team','value':'core\uD83C\uDF89'}]");
        runs(BRIDGE + ",'tags':[{'key':'team name','value':'_./=+-:@ \u00e9 1'}]");
    }

    @Test
    void aClientTokenHasAtMost64Characters() {
        refused("Client Token must have length less than or equal to 64",
                BRIDGE + ",'clientToken':'" + "t".repeat(65) + "'");
        runs(BRIDGE + ",'clientToken':'" + "t".repeat(64) + "'");
    }

    private static String overrides(String container) {
        return ",'overrides':{'containerOverrides':[{" + container + "}]}";
    }

    private static String variable(String name, int length) {
        return overrides("'name':'app','environment':[{'name':'" + name + "','value':'" + "p".repeat(length) + "'}]");
    }

    private void runs(String request) {
        assertEquals(0, send("RunTask", request).path("failures").size());
        assertEquals(++started, tasks());
    }

    private void refused(String message, String request) {
        AwsException refused = refusal("RunTask", request);
        assertEquals(message, refused.getMessage());
        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(started, tasks(), "a refused request starts no task");
    }

    private int tasks() {
        return send("ListTasks", "").path("taskArns").size();
    }

    private AwsException refusal(String action, String members) {
        return assertThrows(AwsException.class, () -> send(action, members));
    }

    private JsonNode send(String action, String members) {
        JsonNode request = mapper.readTree("{" + members.replace('\'', '"') + "}");
        return mapper.valueToTree(handler.handle(action, request, REGION).getEntity());
    }
}
