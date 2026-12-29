package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.amazonmq.AmazonMqConfigurationService;
import io.floci.aws.services.amazonmq.AmazonMqService;
import io.floci.aws.services.amazonmq.model.MqConfiguration.Revision;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.InMemoryStorageFactory;
import io.floci.aws.testing.MutableClock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** What the rollback of a stack does to the revisions of its Amazon MQ configuration. */
class AmazonMqConfigurationCfnRollbackTest {

    private static final String TYPE = "AWS::AmazonMQ::Configuration";
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final AmazonMqConfigurationService configurations = new AmazonMqConfigurationService(
            new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT), new MutableClock());
    private final AmazonMqCfnProvisioner provisioner =
            new AmazonMqCfnProvisioner(mock(AmazonMqService.class), configurations);

    @Test
    void theStacksOwnRevisionIsTakenOffAgain() {
        StackResource r = created("60");
        List<Revision> before = revisions(r);
        update(r, "60", "120");
        assertEquals("120", latest(r));

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(before, revisions(r));
        assertFalse(InPlaceCfnLifecycle.changedInPlace(r));
    }

    @Test
    void aRevisionSomeoneElseAddedStaysAndTheTemplatesDataComesBack() {
        StackResource r = created("60");
        update(r, "60", "120");
        configurations.update(r.getPhysicalId(), data("180"), "theirs");
        List<Revision> all = revisions(r);

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(all, revisions(r).subList(0, all.size()));
        assertEquals(all.size() + 1, revisions(r).size());
        assertEquals("60", latest(r));
    }

    /** The first try took the stack's revision off and failed after that, so its number was free for another. */
    @Test
    void aSecondTryOfTheRollbackKeepsARevisionThatTookTheNumberOfTheStacks() {
        StackResource r = created("60");
        update(r, "60", "120");
        String snapshot = r.getAttributes().get(InPlaceCfnLifecycle.SNAPSHOT_ATTR);
        int added = revisions(r).getLast().revision();
        assertTrue(provisioner.rollbackUpdate(r));
        configurations.update(r.getPhysicalId(), data("180"), "theirs");
        assertEquals(added, revisions(r).getLast().revision());
        List<Revision> all = revisions(r);
        r.getAttributes().put(InPlaceCfnLifecycle.SNAPSHOT_ATTR, snapshot);

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(all, revisions(r).subList(0, all.size()));
        assertEquals("60", latest(r));
    }

    /** The update found its data there, or changed the tags alone: it added none that the rollback could undo. */
    @Test
    void anUpdateThatAddedNoRevisionLeavesTheOneSomeoneElseAdded() {
        StackResource r = created("60");
        configurations.update(r.getPhysicalId(), data("120"), "stage 120");
        update(r, "60", "120");
        configurations.update(r.getPhysicalId(), data("180"), "theirs");
        List<Revision> all = revisions(r);

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(all, revisions(r));
    }

    /** Floci once noted the whole configuration, and not which revision the update added, and then its number alone. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"revisions\": [\"first\", \"second\"]}",
            "{\"latestRevision\": 2, \"addedRevision\": 3}"})
    void anUpdateNotedByAnOlderFlociGetsItsFormerDataBackAndLosesNoRevision(String held) {
        StackResource r = created("60");
        update(r, "60", "120");
        ObjectNode snapshot = (ObjectNode) CfnRollback.updateSnapshot(r, InPlaceCfnLifecycle.SNAPSHOT_ATTR);
        snapshot.set("held", mapper.readTree(held));
        r.getAttributes().put(InPlaceCfnLifecycle.SNAPSHOT_ATTR, snapshot.toString());
        List<Revision> all = revisions(r);

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(all, revisions(r).subList(0, all.size()));
        assertEquals("60", latest(r));
    }

    private StackResource created(String heartbeat) {
        StackResource r = new StackResource();
        r.setLogicalId("Configuration");
        r.setResourceType(TYPE);
        provisioner.provision(r, properties(heartbeat), context(null, null));
        assertEquals(2, revisions(r).size());
        return r;
    }

    private void update(StackResource r, String former, String heartbeat) {
        provisioner.provision(r, properties(heartbeat), context(r.getPhysicalId(), properties(former)));
        assertTrue(InPlaceCfnLifecycle.changedInPlace(r));
    }

    private ProvisionContext context(String priorPhysicalId, JsonNode priorProperties) {
        CloudFormationTemplateEngine engine =
                CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, "stack", mapper, null);
        return new ProvisionContext(engine, REGION, ACCOUNT, "stack", priorPhysicalId, event -> { }, priorProperties);
    }

    private ObjectNode properties(String heartbeat) {
        return mapper.createObjectNode().put("Name", "orders").put("EngineType", "RABBITMQ")
                .put("Description", "stage " + heartbeat).put("Data", data(heartbeat));
    }

    private List<Revision> revisions(StackResource r) {
        return configurations.describe(r.getPhysicalId()).revisions();
    }

    private String latest(StackResource r) {
        String data = configurations.describe(r.getPhysicalId()).latest().data();
        String text = new String(Base64.getDecoder().decode(data), StandardCharsets.UTF_8);
        return text.substring(text.indexOf('=') + 1).strip();
    }

    private static String data(String heartbeat) {
        return Base64.getEncoder().encodeToString(("heartbeat = " + heartbeat).getBytes(StandardCharsets.UTF_8));
    }
}
