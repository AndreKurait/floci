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
import io.floci.aws.services.rum.model.RumResourcePolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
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
    private static final String DENY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\"}]}";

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

    // Catches: a policy that is only written with the monitor's settings, one that outlives its property, and a
    // rollback that leaves the policy of the failed update.
    @Test
    void theResourcePolicyFollowsTheTemplateAndGoesBackWithTheUpdate() throws Exception {
        ObjectNode allows = withPolicy(properties("shop"), POLICY, null);
        ObjectNode denies = withPolicy(properties("shop"), DENY, "r1");
        StackResource r = resource();
        provisioner.provision(r, properties("shop"), create());
        provisioner.provision(r, denies, update(r, properties("shop")));
        assertEquals(new RumResourcePolicy(DENY, "r1"), data.getResourcePolicy(REGION, "shop"));
        provisioner.rollbackUpdate(r);
        assertCode("PolicyNotFoundException", () -> data.getResourcePolicy(REGION, "shop"));

        provisioner.provision(r, allows, update(r, properties("shop")));
        provisioner.completeUpdate(r);
        assertEquals(new RumResourcePolicy(POLICY, null), data.getResourcePolicy(REGION, "shop"));
        monitors.updateAppMonitor(REGION, "shop", mapper.createObjectNode().put("Domain", "outside.example.com"));

        provisioner.provision(r, denies, update(r, allows));
        assertEquals(new RumResourcePolicy(DENY, "r1"), data.getResourcePolicy(REGION, "shop"));
        assertEquals("outside.example.com", monitors.getAppMonitor(REGION, "shop").getDomain());
        provisioner.rollbackUpdate(r);
        assertEquals(new RumResourcePolicy(POLICY, null), data.getResourcePolicy(REGION, "shop"));

        provisioner.provision(r, denies, update(r, allows));
        provisioner.completeUpdate(r);
        provisioner.provision(r, properties("shop"), update(r, denies));
        assertCode("PolicyNotFoundException", () -> data.getResourcePolicy(REGION, "shop"));
        provisioner.rollbackUpdate(r);
        assertEquals(new RumResourcePolicy(DENY, "r1"), data.getResourcePolicy(REGION, "shop"));
    }

    // Catches: a policy put outside the stack that an update of something else takes off or writes over.
    @Test
    void anUpdateOfTheSettingsLeavesTheResourcePolicy() throws Exception {
        RumResourcePolicy outside = new RumResourcePolicy(DENY, null);
        for (ObjectNode properties : List.of(properties("plain"), withPolicy(properties("own"), POLICY, null))) {
            String name = properties.path("Name").asString();
            StackResource r = resource();
            provisioner.provision(r, properties, create());
            data.replaceResourcePolicy(REGION, name, outside);

            provisioner.provision(r, properties.deepCopy().put("Domain", "b.example.com"), update(r, properties));

            assertEquals(outside, data.getResourcePolicy(REGION, name));
            assertEquals("b.example.com", monitors.getAppMonitor(REGION, name).getDomain());
        }
    }

    // Catches: a monitor that stays although its policy was refused.
    @Test
    void aRefusedResourcePolicyFailsTheCreateAndLeavesNoMonitor() {
        StackResource r = resource();
        ProvisionContext ctx = create();
        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(r, withPolicy(properties("shop"), "[]", null), ctx));
        assertEquals("MalformedPolicyDocumentException", refused.getErrorCode());

        assertThrows(AwsException.class, () -> provisioner.undoFailedCreate(r, ctx, refused));

        assertCode("ResourceNotFoundException", () -> monitors.getAppMonitor(REGION, "shop"));
    }

    /** An update that an earlier Floci failed to undo has no word on the policy in what it holds. */
    @Test
    void anUndoWithoutAHeldResourcePolicyLeavesTheOneThereIs() throws Exception {
        StackResource r = resource();
        provisioner.provision(r, withPolicy(properties("shop"), POLICY, null), create());
        ObjectNode held = mapper.valueToTree(monitors.getAppMonitor(REGION, "shop"));

        provisioner.restore(TYPE, "shop", held, REGION);

        assertEquals(new RumResourcePolicy(POLICY, null), data.getResourcePolicy(REGION, "shop"));
    }

    private static ObjectNode withPolicy(ObjectNode properties, String document, String revision) {
        ObjectNode policy = properties.putObject("ResourcePolicy").put("PolicyDocument", document);
        if (revision != null) {
            policy.put("PolicyRevisionId", revision);
        }
        return properties;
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
