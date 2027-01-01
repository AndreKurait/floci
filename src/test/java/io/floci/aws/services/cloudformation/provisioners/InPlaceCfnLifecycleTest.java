package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CloudFormationService;
import io.floci.aws.services.cloudformation.CloudFormationServiceFixture;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The undo of an update that failed, for a type that keeps what the update found. */
class InPlaceCfnLifecycleTest {

    private static final String REGION = "us-east-1";
    private static final String TYPE = "AWS::ResourceGroups::Group";
    private static final String TEMPLATE = """
            {"Resources": {"One": {"Type": "AWS::ResourceGroups::Group", "Properties": {"Name": "one",
              "Resources": ["%s"], "Tags": [{"Key": "stage", "Value": "%s"}]}}}}""";

    private final List<String> written = new ArrayList<>();
    private final Map<String, String> tags = new TreeMap<>();
    private String description = "before";
    private boolean failsInTheChange;
    private boolean deleted;
    /** What somebody does once the update has failed, before the stack is rolled back. */
    private Runnable meanwhile = () -> { };

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anUpdateIsUndoneWhereverItFails(boolean inTheChange) throws Exception {
        failsInTheChange = inTheChange;

        updateInVain(new InPlace(), "after", "old");

        assertEquals(List.of("before", "after", "before"), written);
    }

    @Test
    void soAreTheTagsOfATypeThatMovesThemApart() throws Exception {
        updateInVain(new Tagged(), "before", "new");

        assertEquals(List.of("before", "tag new", "tag old"), written);
        assertEquals(Map.of("stage", "old"), tags);
    }

    @Test
    void whatSomebodyChangedOnceItHadFailedStays() throws Exception {
        meanwhile = () -> description = "outside";

        updateInVain(new InPlace(), "after", "old");

        assertEquals(List.of("before", "after", "before"), written);
        assertEquals("outside", description);
    }

    @Test
    void soDoesAllOfAResourceThatTheUpdateWroteAsItWas() throws Exception {
        meanwhile = () -> {
            description = "outside";
            written.add("outside");
        };

        updateInVain(new InPlace(), "before", "new");

        assertEquals(List.of("before", "before", "outside", "outside"), written);
        assertEquals("outside", description);
    }

    @Test
    void theTagsOfAResourceThatWasDeletedSinceAreNotPutBack() throws Exception {
        meanwhile = () -> {
            deleted = true;
            tags.clear();
        };

        assertEquals("UPDATE_ROLLBACK_FAILED", statusAfterAFailedUpdate(new Retagged(), "before", "new"));

        assertEquals(List.of("before", "tag new"), written);
        assertEquals(Map.of(), tags);
    }

    @Test
    void thoseOfOneThatIsThereAre() throws Exception {
        updateInVain(new Retagged(), "before", "new");

        assertEquals(List.of("before", "tag new", "tag old"), written);
    }

    /** Creates a stack, fails its update to {@code member} and {@code tag}, and has that rolled back. */
    private void updateInVain(CfnResourceProvisioner provisioner, String member, String tag) throws Exception {
        assertEquals("UPDATE_ROLLBACK_COMPLETE", statusAfterAFailedUpdate(provisioner, member, tag));
    }

    private String statusAfterAFailedUpdate(CfnResourceProvisioner provisioner, String member, String tag)
            throws Exception {
        CloudFormationService service = CloudFormationServiceFixture.create(provisioner);
        run(service, "CREATE", "before", "old");
        run(service, "UPDATE", member, tag);
        return service.describeStacks("stack", REGION, "000000000000").getFirst().getStatus();
    }

    private static void run(CloudFormationService service, String kind, String member, String tag) throws Exception {
        service.createChangeSet("stack", kind, kind, TEMPLATE.formatted(member, tag), null, Map.of(), List.of(),
                Map.of(), REGION);
        service.executeChangeSetWithToken("stack", kind, REGION, false, null).get(30, TimeUnit.SECONDS);
    }

    private void make(StackResource resource, String member) {
        resource.setPhysicalId("one");
        written.add(member);
        tags.put("stage", "old");
    }

    private static AwsException notRead() {
        return new AwsException("InternalFailure", "What the resource has now cannot be read", 500);
    }

    /** Fails each update, in the change or once that is done. */
    private class InPlace extends InPlaceCfnLifecycle {

        @Override
        public Set<String> resourceTypes() {
            return Set.of(TYPE);
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            String member = properties.path("Resources").path(0).asString();
            if (!ctx.isUpdate()) {
                make(resource, member);
                return;
            }
            change(resource, null, Map.of(), ctx, () -> {
                written.add(member);
                if (failsInTheChange) {
                    throw new AwsException("InternalFailure", "Half way", 500);
                }
            });
            throw notRead();
        }

        @Override
        Object held(String resourceType, String physicalId, String region) {
            return Map.of("members", written.getLast(), "description", description);
        }

        @Override
        void restore(String resourceType, String physicalId, JsonNode held, String region) {
            written.add(held.path("members").asString());
            description = held.path("description").asString();
        }

        /** Read first when the update has failed, and again when it is undone. */
        @Override
        public Map<String, JsonNode> undoRecordsNow(StackResource resource) {
            Map<String, JsonNode> now = super.undoRecordsNow(resource);
            meanwhile.run();
            meanwhile = () -> { };
            return now;
        }

        @Override
        Map<String, String> heldTags(String arn, String region) {
            return Map.of();
        }

        @Override
        void tag(String arn, Map<String, String> tags, String region) {
        }

        @Override
        void untag(String arn, List<String> keys, String region) {
        }

        @Override
        public boolean rollbackUpdate(StackResource resource) {
            return undoUpdate(resource);
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
        }
    }

    /** As {@link InPlace}, with tags that it moves itself. Its service takes tags for what is deleted, too. */
    private final class Retagged extends InPlace {

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            if (!ctx.isUpdate()) {
                super.provision(resource, properties, ctx);
                return;
            }
            change(resource, "one", ctx.resolveTags(properties, "Tags"), ctx, () -> { });
            throw notRead();
        }

        @Override
        Object held(String resourceType, String physicalId, String region) {
            if (deleted) {
                throw new AwsException("NotFoundException", "Cannot find the group", 404);
            }
            return super.held(resourceType, physicalId, region);
        }

        @Override
        Map<String, String> heldTags(String arn, String region) {
            return Map.copyOf(tags);
        }

        @Override
        void tag(String arn, Map<String, String> given, String region) {
            tags.putAll(given);
            written.add("tag " + given.get("stage"));
        }
    }

    /** Fails each update once the tags are written. */
    private final class Tagged implements CfnResourceProvisioner {

        @Override
        public Set<String> resourceTypes() {
            return Set.of(TYPE);
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            if (!ctx.isUpdate()) {
                make(resource, properties.path("Resources").path(0).asString());
                return;
            }
            MovedTags.move(resource, properties, ctx, "one", this::tagCalls);
            throw notRead();
        }

        private MovedTags.Calls tagCalls(String arn, String region) {
            return new MovedTags.Calls(() -> Map.copyOf(tags), keys -> keys.forEach(tags::remove), given -> {
                tags.putAll(given);
                written.add("tag " + given.get("stage"));
            });
        }

        @Override
        public boolean rollbackUpdate(StackResource resource) {
            return MovedTags.restore(resource, this::tagCalls);
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
        }
    }
}
