package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.rum.RumDataService;
import io.floci.aws.services.rum.RumMetricsService;
import io.floci.aws.services.rum.RumService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The app monitor a stack deletes, puts back or replaces is the one it made, with all RUM keeps for it. */
class RumCfnProvisionerTest {

    private static final String TYPE = "AWS::RUM::AppMonitor";
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private RumService monitors;
    private RumMetricsService metrics;
    private RumDataService data;
    private RumCfnProvisioner provisioner;

    @BeforeEach
    void setUp() {
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(anyString(), anyString(), any()))
                .thenAnswer(call -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        RegionResolver regions = new RegionResolver(REGION, ACCOUNT);
        monitors = new RumService(storage, regions);
        metrics = new RumMetricsService(storage, monitors, mock(CloudWatchMetricsService.class));
        data = new RumDataService(storage, monitors, metrics, mapper, Clock.systemUTC());
        provisioner = new RumCfnProvisioner(monitors, data);
    }

    @Test
    void aDeletedMonitorLeavesNoPolicyAndNoDestinationToTheNextOneOfItsName() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, properties("shop"), create());
        data.putResourcePolicy(REGION, "shop", mapper.createObjectNode().put("PolicyDocument", POLICY));
        metrics.putDestination(REGION, "shop", mapper.createObjectNode().put("Destination", "CloudWatch"));

        provisioner.delete(r, REGION);
        assertCode("ResourceNotFoundException", () -> monitors.getAppMonitor(REGION, "shop"));

        provisioner.provision(resource(), properties("shop"), create());
        assertCode("PolicyNotFoundException", () -> data.getResourcePolicy(REGION, "shop"));
        assertEquals(0, metrics.listDestinations(REGION, "shop", mapper.createObjectNode()).items().size());
    }

    /** The rollback deletes the monitor a replacement made, and not one made since under its name. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aReplacementIsRolledBackOnTheMonitorItMadeOnly(boolean another) throws Exception {
        StackResource r = replaced("first", "second");
        String later = another ? madeAgain("second") : null;

        provisioner.rollbackUpdate(r);

        assertEquals("first", r.getPhysicalId());
        assertEquals("first", monitors.getAppMonitor(REGION, "first").getName());
        assertOnly("second", later);
    }

    /** So does the cleanup of a committed update with the monitor it replaced. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aCommittedReplacementDeletesTheMonitorItReplacedOnly(boolean another) throws Exception {
        StackResource r = replaced("first", "second");
        String later = another ? madeAgain("first") : null;

        provisioner.completeUpdate(r);

        assertEquals("second", monitors.getAppMonitor(REGION, "second").getName());
        assertOnly("first", later);
    }

    /** The settings an update found are not put on a monitor made since, whose events its own ID names. */
    @Test
    void anUpdateIsNotRolledBackOnAMonitorMadeSince() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, properties("shop"), create());
        provisioner.provision(r, properties("shop").put("CwLogEnabled", true), update(r, properties("shop")));
        String later = madeAgain("shop");

        assertCode("ResourceNotFoundException", () -> provisioner.rollbackUpdate(r));

        assertOnly("shop", later);
    }

    private StackResource replaced(String first, String second) throws Exception {
        StackResource r = resource();
        provisioner.provision(r, properties(first), create());
        Map<String, String> before = new HashMap<>(r.getAttributes());
        ProvisionContext ctx = update(r, properties(first));
        provisioner.provision(r, properties(second), ctx);
        ReplacementCleanup.record(r, ctx, before);
        return r;
    }

    private String madeAgain(String name) {
        data.deleteAppMonitor(REGION, name);
        return monitors.createAppMonitor(REGION, properties(name)).getId();
    }

    /** {@code id} is what the monitor of the name has, or there is none when it is null. */
    private void assertOnly(String name, String id) {
        if (id == null) {
            assertCode("ResourceNotFoundException", () -> monitors.getAppMonitor(REGION, name));
        } else {
            assertEquals(id, monitors.getAppMonitor(REGION, name).getId());
        }
    }

    private static void assertCode(String code, Executable call) {
        assertEquals(code, assertThrows(AwsException.class, call).getErrorCode());
    }

    private static ProvisionContext create() {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, ACCOUNT, "stack", null,
                event -> { }, null);
    }

    private static ProvisionContext update(StackResource r, ObjectNode prior) throws Exception {
        return ProvisionContexts.update(REGION, ACCOUNT, "stack", r.getPhysicalId(), prior.toString());
    }

    private static StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Monitor");
        r.setResourceType(TYPE);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private ObjectNode properties(String name) {
        return mapper.createObjectNode().put("Name", name).put("Domain", "example.com");
    }
}
