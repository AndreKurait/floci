package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.ContainerBackedEc2Profile;
import io.floci.aws.testing.Ec2Requests;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.GetConsoleOutputResponse;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import static io.floci.aws.services.ec2.Ec2KeyPairFixtures.REGION;
import static io.floci.aws.services.ec2.Ec2KeyPairFixtures.ec2;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * GetConsoleOutput returns what the instance has written, behind the guest's SSH host keys between the markers
 * cloud-init prints, the part clients read from the console log to verify the host they connect to.
 *
 * <p>It shares the application of {@link Ec2CapturedImageReclaimIntegrationTest}, which turns EC2's
 * mock mode off, with the container manager mocked as there.
 */
@QuarkusTest
@TestProfile(ContainerBackedEc2Profile.class)
class Ec2GetConsoleOutputIntegrationTest {

    private static final String HOST_KEY =
            "ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAII0fBPBUZHaEOBc2mySfmI5btu4mkvFfNRujmF7RH2fj root@guest";
    private static final String HOST_KEY_BLOCK = "-----BEGIN SSH HOST KEY KEYS-----\n" + HOST_KEY
            + "\n-----END SSH HOST KEY KEYS-----\n";

    @Inject
    Ec2Service service;

    /**
     * Stubbed in full before it is installed, never after: it shares its application with classes whose restores and
     * terminations queue route programs, which call the container manager on the instance routes' own thread, and
     * Mockito keeps a stub being made on the mock until the next call on it from any thread. Tests set what
     * {@code readSshHostKeys}, {@code readConsole} and {@code readGuestConsole} answer for a container, and which
     * containers are guest VMs, through the fields below instead.
     */
    Ec2ContainerManager containerManager;

    /** What {@code readSshHostKeys} answers for each container; null, as an unstubbed mock does, for any other. */
    private final Map<String, Answer<String>> hostKeys = new ConcurrentHashMap<>();
    /** What {@code readConsole} answers for each container; empty, as for one that wrote nothing, for any other. */
    private final Map<String, Answer<String>> consoles = new ConcurrentHashMap<>();
    /** What {@code readGuestConsole} answers for each container; null, as an unstubbed mock does, for any other. */
    private final Map<String, Answer<String>> guestConsoles = new ConcurrentHashMap<>();
    /** The containers {@code isGuestVmContainer} answers true for. */
    private final Set<String> guestVms = ConcurrentHashMap.newKeySet();

    @BeforeEach
    void installContainerManager() {
        containerManager = mock(Ec2ContainerManager.class);
        when(containerManager.readSshHostKeys(anyString())).thenAnswer(invocation -> {
            Answer<String> answer = hostKeys.get(invocation.<String>getArgument(0));
            return answer == null ? null : answer.answer(invocation);
        });
        when(containerManager.readConsole(anyString())).thenAnswer(invocation -> {
            Answer<String> answer = consoles.get(invocation.<String>getArgument(0));
            return answer == null ? "" : answer.answer(invocation);
        });
        when(containerManager.readGuestConsole(anyString())).thenAnswer(invocation -> {
            Answer<String> answer = guestConsoles.get(invocation.<String>getArgument(0));
            return answer == null ? null : answer.answer(invocation);
        });
        when(containerManager.isGuestVmContainer(anyString()))
                .thenAnswer(invocation -> guestVms.contains(invocation.<String>getArgument(0)));
        QuarkusMock.installMockForType(containerManager, Ec2ContainerManager.class);
    }

    @Test
    void consoleOutputCarriesTheGuestsSshHostKeysAndWhatItsContainerHasWritten() {
        String containerId = "console-" + UUID.randomUUID();
        Instance instance = storedInstance(containerId, InstanceState.running());
        hostKeys.put(containerId, invocation -> HOST_KEY + "\n");
        consoles.put(containerId, invocation -> "node: started\n");
        try {
            XmlPath response = ec2("GetConsoleOutput").formParam("InstanceId", instance.getInstanceId())
                    .when().post("/")
                    .then().statusCode(200)
                    .body("GetConsoleOutputResponse.instanceId", equalTo(instance.getInstanceId()))
                    .extract().xmlPath();

            String output = decode(response.getString("GetConsoleOutputResponse.output"));
            assertTrue(output.endsWith(HOST_KEY_BLOCK + "node: started\n"), output);
        } finally {
            service.terminateInstances(REGION, List.of(instance.getInstanceId()));
        }
    }

    @Test
    void theSdkReadsTheInstanceIdTimestampAndOutput() {
        String containerId = "console-" + UUID.randomUUID();
        Instance instance = storedInstance(containerId, InstanceState.running());
        hostKeys.put(containerId, invocation -> HOST_KEY + "\n");
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            GetConsoleOutputResponse response = client.getConsoleOutput(r -> r.instanceId(instance.getInstanceId()));

            assertEquals(instance.getInstanceId(), response.instanceId());
            assertNotNull(response.timestamp());
            assertTrue(decode(response.output()).contains(HOST_KEY_BLOCK), response.output());
        } finally {
            service.terminateInstances(REGION, List.of(instance.getInstanceId()));
        }
    }

    @Test
    void aGuestVmsConsoleOutputIsWhatItsOwnSerialConsolePrinted() {
        String containerId = "console-vm-" + UUID.randomUUID();
        Instance instance = storedInstance(containerId, InstanceState.running());
        String console = "[    0.000000] Linux version 6.12.113-138.209.amzn2023.x86_64\n"
                + "ci-info: no authorized SSH keys fingerprints found for user ec2-user.\n" + HOST_KEY_BLOCK;
        guestVms.add(containerId);
        guestConsoles.put(containerId, invocation -> console);
        try {
            assertEquals(console, decode(consoleOutput(instance)));
            // The emulator's container holds none of the guest's host keys; nothing is read from it as if it did.
            verify(containerManager, never()).readSshHostKeys(anyString());
        } finally {
            service.terminateInstances(REGION, List.of(instance.getInstanceId()));
        }
    }

    @Test
    void aGuestVmWhoseConsoleCannotBeReadHasAnEmptyConsoleOutput() {
        String containerId = "console-vm-" + UUID.randomUUID();
        Instance instance = storedInstance(containerId, InstanceState.running());
        guestVms.add(containerId);
        guestConsoles.put(containerId, invocation -> {
            throw new IllegalStateException("no such container");
        });
        try {
            assertEquals("", consoleOutput(instance));
            verify(containerManager, never()).readSshHostKeys(anyString());
        } finally {
            service.terminateInstances(REGION, List.of(instance.getInstanceId()));
        }
    }

    @Test
    void anInstanceWithoutAContainerHasAnEmptyConsoleOutput() {
        Instance instance = storedInstance(null, InstanceState.running());
        try {
            assertEquals("", consoleOutput(instance));
        } finally {
            service.terminateInstances(REGION, List.of(instance.getInstanceId()));
        }
    }

    @Test
    void aStoppedInstanceHasWhatItsContainerHadWritten() {
        String containerId = "console-" + UUID.randomUUID();
        Instance instance = storedInstance(containerId, InstanceState.stopped());
        consoles.put(containerId, invocation -> "node: no room for the heap\n");
        try {
            assertEquals("node: no room for the heap\n", decode(consoleOutput(instance)));
            verify(containerManager, never()).readSshHostKeys(anyString());
        } finally {
            service.terminateInstances(REGION, List.of(instance.getInstanceId()));
        }
    }

    @Test
    void anInstanceThatHasEndedKeepsItsConsoleOutput() {
        Instance instance = storedInstance("console-" + UUID.randomUUID(), InstanceState.terminated());
        instance.setLastConsoleOutput("node: no room for the heap\n");

        assertEquals("node: no room for the heap\n", decode(consoleOutput(instance)));
        verify(containerManager, never()).readConsole(anyString());
    }

    @Test
    void anInstanceWhoseContainerStopsMeanwhileHasWhatItHadWritten() {
        String containerId = "console-" + UUID.randomUUID();
        Instance instance = storedInstance(containerId, InstanceState.running());
        hostKeys.put(containerId, invocation -> {
            throw new IllegalStateException("container is not running");
        });
        consoles.put(containerId, invocation -> "node: no room for the heap\n");
        try {
            assertEquals("node: no room for the heap\n", decode(consoleOutput(instance)));
        } finally {
            service.terminateInstances(REGION, List.of(instance.getInstanceId()));
        }
    }

    @Test
    void aContainerThatCannotBeReadGivesAnEmptyConsoleOutput() {
        String containerId = "console-" + UUID.randomUUID();
        Instance instance = storedInstance(containerId, InstanceState.running());
        consoles.put(containerId, invocation -> {
            throw new IllegalStateException("no such container");
        });
        try {
            assertEquals("", consoleOutput(instance));
        } finally {
            service.terminateInstances(REGION, List.of(instance.getInstanceId()));
        }
    }

    @Test
    void anInstanceInAnotherRegionIsNotFound() {
        Instance instance = storedInstance(null, InstanceState.running());
        try {
            Ec2Requests.ec2("GetConsoleOutput", "test", "us-west-2")
                    .formParam("InstanceId", instance.getInstanceId())
                    .when().post("/")
                    .then().statusCode(400)
                    .body("Response.Errors.Error.Code", equalTo("InvalidInstanceID.NotFound"));
        } finally {
            service.terminateInstances(REGION, List.of(instance.getInstanceId()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not-an-instance-id", "i-0123456789abcdef0"})
    void aDryRunIsAnsweredBeforeTheInstanceIsLookedUp(String instanceId) {
        try (Ec2Client client = AwsTestClients.create(Ec2Client.builder(), "test", Region.US_EAST_1)) {
            Ec2Exception error = assertThrows(Ec2Exception.class,
                    () -> client.getConsoleOutput(r -> r.instanceId(instanceId).dryRun(true)));

            assertEquals("DryRunOperation", error.awsErrorDetails().errorCode());
        }
        verify(containerManager, never()).readSshHostKeys(anyString());
    }

    @Test
    void anUnknownInstanceIsNotFound() {
        ec2("GetConsoleOutput").formParam("InstanceId", "i-0123456789abcdef0")
                .when().post("/")
                .then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidInstanceID.NotFound"));
    }

    @Test
    void aRequestWithoutAnInstanceIdIsRejected() {
        ec2("GetConsoleOutput")
                .when().post("/")
                .then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("MissingParameter"));
    }

    private static String consoleOutput(Instance instance) {
        return ec2("GetConsoleOutput").formParam("InstanceId", instance.getInstanceId())
                .when().post("/")
                .then().statusCode(200)
                .extract().xmlPath().getString("GetConsoleOutputResponse.output");
    }

    private static String decode(String output) {
        return new String(Base64.getDecoder().decode(output), StandardCharsets.UTF_8);
    }

    private Instance storedInstance(String containerId, InstanceState state) {
        Instance instance = new Instance();
        instance.setInstanceId("i-" + UUID.randomUUID().toString().replace("-", "").substring(0, 17));
        instance.setRegion(REGION);
        instance.setDockerContainerId(containerId);
        instance.setState(state);
        service.putInstanceForTest(instance);
        return instance;
    }
}
