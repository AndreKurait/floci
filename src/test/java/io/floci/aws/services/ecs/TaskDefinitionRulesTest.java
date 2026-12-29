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
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * What RegisterTaskDefinition refuses, in Amazon ECS's words, and the definition next to each that it takes: the
 * refused one adds no revision. {@code '} stands for {@code "} in the requests.
 */
class TaskDefinitionRulesTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "'executionRoleArn':'arn:aws:iam::" + ACCOUNT + ":role/exec'";
    private static final String FARGATE = "'requiresCompatibilities':['FARGATE'],'networkMode':'awsvpc',"
            + "'cpu':'256','memory':'512'";
    private static final String ECR_IMAGE = ACCOUNT + ".dkr.ecr.us-east-1.amazonaws.com/app:1";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private EcsJsonHandler handler;
    private int revision;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecs().mock()).thenReturn(true);
        EcsService service = new EcsService(new RegionResolver(REGION, ACCOUNT), mock(EcsContainerManager.class),
                config, mock(EcsLoadBalancerRegistrar.class), null, null);
        handler = new EcsJsonHandler(service, mapper, new HostVolumePolicy(config));
    }

    @Test
    void theContainersAreAListOfOneToTen() {
        refused("Container list cannot be empty.", "'networkMode':'bridge'");
        refused("Too many containers.", "'networkMode':'bridge'", numbered(11));
        taken("'networkMode':'bridge'", numbered(10));
    }

    @Test
    void namesAndImagesAreRequiredAndNamesAreUnique() {
        refused("Container.name should not be null or empty.", "'networkMode':'bridge'", "'image':'app'");
        refused("Container.name contains invalid characters.", "'networkMode':'bridge'",
                "'name':'my app!','image':'app'");
        refused("Container.image should not be null or empty.", "'networkMode':'bridge'", "'name':'app'");
        refused("Container names must be unique within a task definition.", "'networkMode':'bridge'",
                app(""), app(""));
        taken("'networkMode':'bridge'", "'name':'my-app_1','image':'app'");
    }

    @Test
    void theFamilyAndTheVolumesHaveNamesToo() {
        AwsException refusal = assertThrows(AwsException.class, () -> handler.handle("RegisterTaskDefinition",
                json("{'family':'not a family','containerDefinitions':[{" + app("") + "}]}"), REGION));
        assertEquals("Family contains invalid characters.", refusal.getMessage());
        refused("volume.name contains invalid characters.", "'volumes':[{'name':'bad vol!'}]", app(""));
        taken("'volumes':[{'name':'good-vol'}]", app(",'mountPoints':[{'sourceVolume':'good-vol',"
                + "'containerPath':'/data'}]"));
    }

    @Test
    void oneContainerIsEssential() {
        refused("Task definition doesn't have any essential container.", "'networkMode':'bridge'",
                app(",'essential':false"));
    }

    @Test
    void aContainersOwnSizeFitsItselfAndItsTask() {
        refused("Invalid 'cpu' setting for container 'app'.", "'networkMode':'bridge'", app(",'cpu':-100"));
        refused("Invalid setting for container 'app'. 'memory' must be greater than or equal to 'memoryReservation'.",
                "'networkMode':'bridge'", app(",'memory':128,'memoryReservation':256"));
        refused("The sum of all container 'cpu' values cannot be greater than the value of the task 'cpu'.", FARGATE,
                app(",'cpu':200"), "'name':'side','image':'side','cpu':57");
        refused("The 'memory' setting for container 'app' is greater than for the task.", FARGATE,
                app(",'memory':1024"));
        refused("Invalid 'cpu' setting for task. For more information, see the Troubleshooting section of the Amazon"
                + " ECS Developer Guide.", "'cpu':'64'", app(",'memory':64"));
        taken("'cpu':'128'", app(",'cpu':128,'memory':128,'memoryReservation':128"));
        taken(FARGATE, app(",'cpu':200,'memory':512"), "'name':'side','image':'side','cpu':56");
    }

    @ParameterizedTest
    @CsvSource({"interval,5,300", "timeout,2,60", "retries,1,10", "startPeriod,0,300"})
    void aHealthChecksNumbersHaveBounds(String member, int min, int max) {
        String check = ",'healthCheck':{'command':['CMD-SHELL','true'],'" + member + "':";
        refused("Health check " + member + " must be greater than or equal to the minimum allowed value " + min
                + " for container 'app'", "'networkMode':'bridge'", app(check + (min - 1) + "}"));
        refused("Health check " + member + " must be less than or equal to the maximum allowed value " + max
                + " for container 'app'", "'networkMode':'bridge'", app(check + (max + 1) + "}"));
        taken("'networkMode':'bridge'", app(check + min + "}"));
        taken("'networkMode':'bridge'", app(check + max + "}"));
    }

    @Test
    void aRestartPolicyHasBounds() {
        String policy = ",'restartPolicy':{'enabled':true,";
        refused("The 'restartAttemptPeriod' setting for container 'app' must be between 60 and 1800.",
                "'networkMode':'bridge'", app(policy + "'restartAttemptPeriod':59}"));
        String codes = IntStream.rangeClosed(0, 50).mapToObj(Integer::toString).collect(Collectors.joining(","));
        refused("'ignoredExitCodes' for container 'app' exceeds the maximum limit of 50 values",
                "'networkMode':'bridge'", app(policy + "'ignoredExitCodes':[" + codes + "]}"));
    }

    @Test
    void aContainerNamesOnlyVolumesAndContainersOfItsDefinition() {
        refused("Unknown volume 'undeclared'.", "'networkMode':'bridge'",
                app(",'mountPoints':[{'sourceVolume':'undeclared','containerPath':'/data'}]"));
        refused("Invalid 'volumesFrom' setting. Unknown container: 'ghost'.", "'networkMode':'bridge'",
                app(",'volumesFrom':[{'sourceContainer':'ghost'}]"));
    }

    @Test
    void aContainerThatIsWaitedForCanGetThere() {
        String waits = "'name':'main','image':'main','dependsOn':[{'containerName':'app','condition':'%s'}]";
        refused("A dependency container with HEALTHY condition must have health check configured",
                "'networkMode':'bridge'", app(""), waits.formatted("HEALTHY"));
        for (String exit : new String[]{"SUCCESS", "COMPLETE"}) {
            refused("A dependency container with SUCCESS or COMPLETE condition cannot be an essential container",
                    "'networkMode':'bridge'", app(""), waits.formatted(exit));
            taken("'networkMode':'bridge'", app(",'essential':false"), waits.formatted(exit));
        }
        taken("'networkMode':'bridge'", app(",'healthCheck':{'command':['CMD-SHELL','true']}"),
                waits.formatted("HEALTHY"));
        taken("'networkMode':'bridge'", app(""), waits.formatted("START"));
    }

    @Test
    void aContainerSetsNoLabelOfTheAgentAndNoSoftLimitAboveTheHardOne() {
        refused("Docker label key com.amazonaws.ecs.cluster must not start with Amazon ECS Agent prefix"
                + " com.amazonaws.ecs", "'networkMode':'bridge'",
                app(",'dockerLabels':{'com.amazonaws.ecs.cluster':'x'}"));
        taken("'networkMode':'bridge'", app(",'dockerLabels':{'example.ecs.cluster':'x'}"));
        String limit = ",'ulimits':[{'name':'nofile','softLimit':%d,'hardLimit':%d}]";
        refused("Soft limit exceeds hard limit for ulimit nofile", "'networkMode':'bridge'",
                app(limit.formatted(8192, 4096)));
        taken("'networkMode':'bridge'", app(limit.formatted(4096, 4096)));
        taken("'networkMode':'bridge'", app(limit.formatted(4096, -1)));
    }

    @Test
    void aSystemControlIsOneOfTheContainersNamespaces() {
        String control = ",'systemControls':[{'namespace':'%s','value':'10'}]";
        refused("The 'systemControls' namespace vm.swappiness must start with ipc prefix 'fs.mqueue.' or network prefix"
                + " 'net.' or be one of: [kernel.msgmax, kernel.msgmnb, kernel.msgmni, kernel.sem, kernel.shmall,"
                + " kernel.shmmax, kernel.shmmni, kernel.shm_rmid_forced]'. Change the value and try again.",
                "'networkMode':'bridge'", app(control.formatted("vm.swappiness")));
        for (String own : new String[]{"net.core.somaxconn", "fs.mqueue.msg_max", "kernel.sem"}) {
            taken("'networkMode':'bridge'", app(control.formatted(own)));
        }
    }

    @Test
    void aContainerWithATaskInterfaceKeepsItsNetworkSettings() {
        refused("Links are not supported when networkMode=awsvpc.", "'networkMode':'awsvpc'", app(",'links':['b']"),
                "'name':'b','image':'b'");
        refused("hostname is not supported on container when networkMode=awsvpc.", "'networkMode':'awsvpc'",
                app(",'hostname':'inventory-node'"));
        for (String task : new String[]{"'networkMode':'awsvpc'", FARGATE}) {
            refused("DNS servers are not supported on container when networkMode=awsvpc.", task,
                    app(",'dnsServers':['192.0.2.53']"));
            refused("Extra hosts are not supported on container when networkMode=awsvpc.", task,
                    app(",'extraHosts':[{'hostname':'db.example.com','ipAddress':'192.0.2.10'}]"));
        }
        taken("'networkMode':'bridge'", app(",'hostname':'inventory-node','dnsServers':['192.0.2.53'],"
                + "'extraHosts':[{'hostname':'db.example.com','ipAddress':'192.0.2.10'}],'links':['b']"),
                "'name':'b','image':'b'");
    }

    @ParameterizedTest
    @ValueSource(strings = {"awsvpc", "host"})
    void aHostPortIsTheContainersOwnWithoutABridge(String mode) {
        String task = "'networkMode':'" + mode + "'";
        refused("When networkMode=" + mode + ", the host ports and container ports in port mappings must match.", task,
                app(",'portMappings':[{'containerPort':80,'hostPort':8080}]"));
        taken(task, app(",'portMappings':[{'containerPort':80,'hostPort':80}]"));
        taken(task, app(",'portMappings':[{'containerPort':80}]"));
        taken("'networkMode':'bridge'", app(",'portMappings':[{'containerPort':80,'hostPort':8080}]"));
    }

    @Test
    void aPortMappingHasANameServiceConnectCanUse() {
        refused("When networkMode=bridge, port mapping name must match the expected pattern"
                + " ^[a-z0-9_][a-z0-9_-]{0,63}$", "'networkMode':'bridge'",
                app(",'portMappings':[{'containerPort':80,'name':'-Web!'}]"));
        taken("'networkMode':'bridge'", app(",'portMappings':[{'containerPort':80,'name':'web'}]"));
    }

    @Test
    void theTasksOtherMembers() {
        refused("Only AWSVPC and HOST Network Modes are supported for enabling Fault Injection.",
                "'networkMode':'bridge','enableFaultInjection':true", app(""));
        taken("'networkMode':'host','enableFaultInjection':true", app(""));
        refused("Unsupported field 'inferenceAccelerators'.",
                "'inferenceAccelerators':[{'deviceName':'device1','deviceType':'eia2.medium'}]", app(""));
        refused("maximum number of constraints is 10.", "'placementConstraints':[" + constraints(11) + "]", app(""));
        taken("'placementConstraints':[" + constraints(10) + "]", app(""));
    }

    @Test
    void awsfirelensNeedsARouter() {
        String routed = app(",'logConfiguration':{'logDriver':'awsfirelens'}");
        refused("When awsfirelens log driver is specified in log configuration, a firelens configuration object must be"
                + " configured in one of the containers.", "'networkMode':'bridge'", routed);
        taken("'networkMode':'bridge'", routed,
                "'name':'router','image':'router','firelensConfiguration':{'type':'fluentbit'}");
    }

    @Test
    void aRoleIsOneOfTheAccount() {
        for (String role : new String[]{"executionRoleArn", "taskRoleArn"}) {
            refused("Role is not valid", "'" + role + "':'arn:aws:iam::111122223333:role/exec'", app(""));
            refused("Role is not valid", "'" + role + "':'arn:aws:iam::" + ACCOUNT + ":user/exec'", app(""));
            taken("'" + role + "':'arn:aws:iam::" + ACCOUNT + ":role/service/exec'", app(""));
            taken("'" + role + "':'exec'", app(""));
        }
    }

    @Test
    void secretsAndAPrivateRegistryNeedTheExecutionRole() {
        String secret = app(",'secrets':[{'name':'TOKEN','valueFrom':'token'}]");
        refused("When you are specifying container secrets, you must also specify a value for 'executionRoleArn'.",
                FARGATE, secret);
        taken(FARGATE + "," + ROLE, secret);
        String registry = app(",'repositoryCredentials':{'credentialsParameter':'registry'}");
        refused("Private repository authentication requires that the task definition specify a value for"
                + " executionRoleArn.", "'networkMode':'bridge'", registry);
        taken("'networkMode':'bridge'," + ROLE, registry);
    }

    @Test
    void fargateNeedsTheExecutionRoleForAnImageOfEcrAndForALog() {
        String ecr = "'name':'app','image':'" + ECR_IMAGE + "'";
        refused("Fargate requires task definition to have execution role ARN to support ECR images.", FARGATE, ecr);
        refused("Fargate requires task definition to have execution role ARN to support ECR images.",
                FARGATE + ",'taskRoleArn':'arn:aws:iam::" + ACCOUNT + ":role/task'", ecr);
        taken(FARGATE + "," + ROLE, ecr);
        String log = app(",'logConfiguration':{'logDriver':'awslogs','options':{'awslogs-group':'g',"
                + "'awslogs-region':'us-east-1'%s}}");
        refused("Fargate requires task definition to have execution role ARN to support log driver awslogs.", FARGATE,
                log.formatted(",'awslogs-stream-prefix':'p'"));
        refused("Fargate requires log configuration options to include awslogs-stream-prefix to support log driver"
                + " awslogs.", FARGATE + "," + ROLE, log.formatted(""));
        taken(FARGATE + "," + ROLE, log.formatted(",'awslogs-stream-prefix':'p'"));
        taken("'networkMode':'bridge'", log.formatted(""));
    }

    @Test
    void anImageOfEcrWithoutAnExecutionRoleLeavesFargateOut() {
        String sized = "'networkMode':'awsvpc','cpu':'256','memory':'512'";
        assertEquals("[\"EC2\"]", taken(sized, "'name':'app','image':'" + ECR_IMAGE + "'")
                .path("compatibilities").toString());
        assertEquals("[\"EC2\",\"FARGATE\"]", taken(sized + "," + ROLE, "'name':'app','image':'" + ECR_IMAGE + "'")
                .path("compatibilities").toString());
        assertEquals("[\"EC2\",\"FARGATE\"]", taken(sized, app("")).path("compatibilities").toString());
    }

    @Test
    void fargateHasItsOwnBounds() {
        refused("Granular stop timeout on container 'app' must be at least 2 seconds.", FARGATE,
                app(",'stopTimeout':1"));
        refused("Tasks using the Fargate launch type must have a container stop timeout of less than 120 seconds.",
                FARGATE, app(",'stopTimeout':121"));
        taken(FARGATE, app(",'stopTimeout':2"));
        taken(FARGATE, app(",'stopTimeout':120"));
        refused("EphemeralStorage size should be at least 21", FARGATE + ",'ephemeralStorage':{'sizeInGiB':20}",
                app(""));
        refused("EphemeralStorage size should be at most 200", FARGATE + ",'ephemeralStorage':{'sizeInGiB':201}",
                app(""));
        taken(FARGATE + ",'ephemeralStorage':{'sizeInGiB':21}", app(""));
        String task = "'requiresCompatibilities':['FARGATE'],'networkMode':'awsvpc',";
        refused("No Fargate configuration exists for given values: 256 CPU, 4096 memory. See the Amazon ECS"
                + " documentation for the valid values.", task + "'cpu':'256','memory':'4096'", app(""));
        refused("No Fargate configuration exists for given values: 1024 CPU, 1024 memory. See the Amazon ECS"
                + " documentation for the valid values.", task + "'cpu':'1 vcpu','memory':'1 GB'", app(""));
    }

    @Test
    void fargateRefusesWhatItDoesNotOffer() {
        refused("Fargate only supports network mode \u2018awsvpc\u2019.",
                "'requiresCompatibilities':['FARGATE'],'networkMode':'bridge','cpu':'256','memory':'512'", app(""));
        refused("Tasks using the Fargate launch type do not support pidMode 'host'. The supported value for pidMode is"
                + " 'task'.", FARGATE + ",'pidMode':'host'", app(""));
        refused("Tasks using the Fargate launch type do not support GPU resource requirements.", FARGATE,
                app(",'resourceRequirements':[{'type':'GPU','value':'1'}]"));
    }

    /** A container {@code app} with {@code members} besides its name and image. */
    private static String app(String members) {
        return "'name':'app','image':'public.ecr.aws/docker/library/busybox:1.36'" + members;
    }

    private static String[] numbered(int count) {
        return IntStream.range(0, count).mapToObj(i -> "'name':'c" + i + "','image':'app'").toArray(String[]::new);
    }

    private static String constraints(int count) {
        return IntStream.range(0, count)
                .mapToObj(i -> "{'type':'memberOf','expression':'attribute:slot" + i + " == on'}")
                .collect(Collectors.joining(","));
    }

    private void refused(String message, String task, String... containers) {
        AwsException refusal = assertThrows(AwsException.class, () -> register(task, containers));
        assertEquals("ClientException", refusal.getErrorCode());
        assertEquals(message, refusal.getMessage());
        assertEquals(400, refusal.getHttpStatus());
    }

    private JsonNode taken(String task, String... containers) {
        JsonNode definition = register(task, containers);
        assertEquals(++revision, definition.path("revision").asInt(), "a refused definition takes no revision");
        return definition;
    }

    private JsonNode register(String task, String... containers) {
        String definitions = Stream.of(containers).map(container -> "{" + container + "}")
                .collect(Collectors.joining(","));
        return mapper.valueToTree(handler.handle("RegisterTaskDefinition",
                json("{'family':'rules'," + task + ",'containerDefinitions':[" + definitions + "]}"), REGION)
                .getEntity()).path("taskDefinition");
    }

    private JsonNode json(String request) {
        return mapper.readTree(request.replace('\'', '"'));
    }
}
