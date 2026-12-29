package io.floci.aws.services.memorydb;

import io.floci.aws.services.memorydb.MemoryDbGroupFixture.Answer;
import io.floci.aws.services.memorydb.MemoryDbGroupFixture.Snapshot;
import io.floci.aws.services.memorydb.MemoryDbGroupFixture.User;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkResponse;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.memorydb.MemoryDbClient;
import software.amazon.awssdk.services.memorydb.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.allow;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.answer;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.assertDenied;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.deny;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.invoke;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.json;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.setTimeout;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.tag;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Signed SDK response-scope controls, including state after refused group mutations. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class MemoryDbParameterGroupDenialScopeIntegrationTest {

    /** Two keys that a condition's key matches both, as it does not regard case. */
    private static final Tag[] TEAMS = {tag("Team", "protected"), tag("team", "open")};

    @RegisterExtension
    final MemoryDbGroupFixture groups = new MemoryDbGroupFixture(Region.US_EAST_1);

    @ParameterizedTest
    @ValueSource(strings = {"CreateParameterGroup", "DeleteParameterGroup", "DescribeParameterGroups",
            "DescribeParameters", "UpdateParameterGroup", "ResetParameterGroup",
            "ListTags", "TagResource", "UntagResource"})
    void groupDenialsKeepTheWholeObservableStateAndUse403(String operation) {
        String name = groups.name();
        boolean creates = operation.equals("CreateParameterGroup");
        if (!creates) {
            groups.create(name, tag("mode", "blue"));
            setTimeout(groups.root(), name, "20");
        }
        MemoryDbClient caller = groups.caller(allow("memorydb:*", "*"),
                deny("memorydb:" + operation, creates ? "*" : groups.arn(name)));
        assertDeniedUnchanged(name, operation, () -> invoke(caller, operation, name, groups.arn(name)));
    }

    @Test
    void secondaryTagDenialKeepsTheOriginalCreateRequestResponseScope() {
        String name = groups.name();
        MemoryDbClient caller = groups.caller(allow("memorydb:*", "*"),
                deny("memorydb:TagResource", groups.arn(name)));
        assertDeniedUnchanged(name, "TagResource", () -> create(caller, name, tag("mode", "blue")));
        assertTrue(groups.group(name).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribeClusters", "DescribeUsers", "DescribeACLs"})
    void describeDenialsKeepLegacyJson400AndCurrentSdkCbor403(String operation) {
        User user = groups.user(allow("memorydb:*", "*"), deny("memorydb:" + operation, "*"));
        Answer answer = answer(() -> switch (operation) {
            case "DescribeClusters" -> user.client().describeClusters(request -> {});
            case "DescribeUsers" -> user.client().describeUsers(request -> {});
            case "DescribeACLs" -> user.client().describeACLs(request -> {});
            default -> throw new IllegalArgumentException(operation);
        });
        String action = operation.equals("DescribeACLs") ? "DescribeAcls" : operation;
        assertDenied(403, action, answer);
        assertDenied(400, action, json(user, operation, Map.of()));
    }

    @ParameterizedTest
    @CsvSource({"cluster,ListTags", "cluster,TagResource", "cluster,UntagResource",
            "user,ListTags", "user,TagResource", "user,UntagResource",
            "acl,ListTags", "acl,TagResource", "acl,UntagResource"})
    void tagTargetDenialsKeepLegacyJson400AndCurrentSdkCbor403(String kind, String operation) {
        String target = "arn:aws:memorydb:us-east-1:000000000000:" + kind + "/denial-scope-existing-shape";
        User user = groups.user(allow("memorydb:*", "*"), deny("memorydb:" + operation, "*"));
        assertDenied(operation, () -> invoke(user.client(), operation, "", target));
        assertDenied(400, operation, json(user, operation, switch (operation) {
            case "TagResource" -> Map.of("ResourceArn", target,
                    "Tags", List.of(Map.of("Key", "mode", "Value", "red")));
            case "UntagResource" -> Map.of("ResourceArn", target, "TagKeys", List.of("mode"));
            default -> Map.of("ResourceArn", target);
        }));
    }

    @ParameterizedTest
    @CsvSource({"create,protected", "create,open", "tag,protected", "tag,open"})
    void caseVariantStoredTagsKeepEveryValueForDenial(String writePath, String deniedValue) {
        String name = groups.name();
        if (writePath.equals("create")) {
            groups.create(name, TEAMS);
        } else {
            groups.create(name);
            tagGroup(groups.root(), name, TEAMS);
        }
        assertEquals(Map.of("Team", "protected", "team", "open"), groups.snapshot(name).orElseThrow().tags());
        MemoryDbClient refused = callerDenied("aws:ResourceTag/TEAM", deniedValue);
        assertDeniedUnchanged(name, "UpdateParameterGroup", () -> setTimeout(refused, name, "30"));
        setTimeout(callerDenied("aws:ResourceTag/TEAM", "unrelated"), name, "30");
        assertEquals("30", groups.snapshot(name).orElseThrow().parameters().get("timeout").value());
    }

    @ParameterizedTest
    @CsvSource({"create,protected", "create,open", "tag,protected", "tag,open"})
    void caseVariantRequestedTagsKeepEveryValueForDenial(String writePath, String deniedValue) {
        String name = groups.name();
        MemoryDbClient caller = callerDenied("aws:RequestTag/TEAM", deniedValue);
        if (writePath.equals("create")) {
            assertDeniedUnchanged(name, "CreateParameterGroup", () -> create(caller, name, TEAMS));
        } else {
            groups.create(name);
            assertDeniedUnchanged(name, "TagResource", () -> tagGroup(caller, name, TEAMS));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"create", "tag"})
    void repeatedExactRequestTagKeysUseTheHandlersLastValue(String writePath) {
        String name = groups.name();
        MemoryDbClient caller = callerDenied("aws:RequestTag/TEAM", "protected");
        Tag[] repeated = {tag("Team", "protected"), tag("Team", "open"), tag("team", "open")};
        if (writePath.equals("create")) {
            create(caller, name, repeated);
        } else {
            groups.create(name);
            tagGroup(caller, name, repeated);
        }
        assertEquals(Map.of("Team", "open", "team", "open"), groups.snapshot(name).orElseThrow().tags());
    }

    /** A caller refused what the condition key says {@code deniedValue} for, and allowed everything else. */
    private MemoryDbClient callerDenied(String conditionKey, String deniedValue) {
        return groups.caller(allow("memorydb:*", "*"), deny("memorydb:*", "*",
                Map.of("ForAnyValue:StringEquals", Map.of(conditionKey, deniedValue))));
    }

    private static SdkResponse create(MemoryDbClient client, String name, Tag... tags) {
        return client.createParameterGroup(request -> request.parameterGroupName(name).family("memorydb_redis6")
                .tags(tags));
    }

    private SdkResponse tagGroup(MemoryDbClient client, String name, Tag... tags) {
        return client.tagResource(request -> request.resourceArn(groups.arn(name)).tags(tags));
    }

    private void assertDeniedUnchanged(String name, String action, Supplier<? extends SdkResponse> call) {
        Optional<Snapshot> before = groups.snapshot(name);
        assertDenied(action, call);
        assertEquals(before, groups.snapshot(name));
    }
}
