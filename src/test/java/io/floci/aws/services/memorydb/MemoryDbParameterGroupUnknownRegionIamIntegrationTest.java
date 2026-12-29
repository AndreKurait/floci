package io.floci.aws.services.memorydb;

import io.floci.aws.services.memorydb.MemoryDbGroupFixture.Snapshot;
import io.floci.aws.services.memorydb.MemoryDbGroupFixture.User;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.memorydb.model.CreateParameterGroupResponse;
import software.amazon.awssdk.services.memorydb.model.ParameterGroup;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.allow;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.assertDenied;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.invoke;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.json;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.setTimeout;
import static io.floci.aws.services.memorydb.MemoryDbGroupFixture.tag;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Actual request-partition controls for a supported local unknown-region configuration. */
@QuarkusTest
@TestProfile(MemoryDbParameterGroupUnknownRegionIamIntegrationTest.ChinaUnknownRegionProfile.class)
class MemoryDbParameterGroupUnknownRegionIamIntegrationTest {

    private static final Region UNKNOWN = Region.of("future-memorydb-audit-1");

    @RegisterExtension
    final MemoryDbGroupFixture groups = new MemoryDbGroupFixture(Region.CN_NORTH_1);
    private final String name = groups.name();

    @Test
    void actualUnknownRegionArnGrantsTheNamedReadAndCommercialSiblingDoesNot() {
        groups.in(UNKNOWN);
        createdInChina();
        invoke(reader("aws-cn").client(), "DescribeParameters", name, null);
        assertDenied("DescribeParameters", () -> invoke(reader("aws").client(), "DescribeParameters", name, null));
    }

    @Test
    void commercialSiblingUpdateGrantCannotChangeAnyStoredGroupState() {
        groups.in(UNKNOWN);
        createdInChina();
        Optional<Snapshot> before = groups.snapshot(name);
        User sibling = user(allow("memorydb:UpdateParameterGroup", groups.arn("aws", name)));
        assertDenied("UpdateParameterGroup", () -> setTimeout(sibling.client(), name, "20"));
        assertEquals(before, groups.snapshot(name));
    }

    @Test
    void mixedCaseTaggedCreateUsesTheActualConfiguredPartitionArn() {
        groups.in(UNKNOWN);
        createTagged(user(allow("memorydb:CreateParameterGroup", "*"),
                allow("memorydb:TagResource", groups.arn("aws-cn", name))));
        Snapshot created = groups.snapshot(name).orElseThrow();
        assertEquals(groups.arn("aws-cn", name), created.group().arn());
        assertEquals(name, created.group().name());
        assertEquals(Map.of("mode", "blue"), created.tags());
    }

    @Test
    void commercialSiblingTagGrantCannotAdmitTaggedCreate() {
        groups.in(UNKNOWN);
        User sibling = user(allow("memorydb:CreateParameterGroup", "*"),
                allow("memorydb:TagResource", groups.arn("aws", name)));
        assertDenied("TagResource", () -> createTagged(sibling));
        assertTrue(groups.group(name).isEmpty());
    }

    @Test
    void aNamedCreateGrantStillRequiresThePrimaryWildcardResource() {
        groups.in(UNKNOWN);
        User named = user(allow("memorydb:CreateParameterGroup", groups.arn("aws-cn", name)));
        assertDenied("CreateParameterGroup", () -> invoke(named.client(), "CreateParameterGroup", name, null));
        assertTrue(groups.group(name).isEmpty());
    }

    @Test
    void publishedRegionControlUsesTheCanonicalArnAndCapturesDenialEnvelope() {
        createdInChina();
        invoke(reader("aws-cn").client(), "DescribeParameters", name, null);
        User sibling = reader("aws");
        assertDenied("DescribeParameters", () -> invoke(sibling.client(), "DescribeParameters", name, null));
        assertDenied(403, "DescribeParameters",
                json(sibling, "DescribeParameters", Map.of("ParameterGroupName", name)));
    }

    private void createdInChina() {
        ParameterGroup group = groups.create(name, tag("mode", "blue"));
        assertEquals(groups.arn("aws-cn", name), group.arn());
        assertEquals(name, group.name());
    }

    private CreateParameterGroupResponse createTagged(User user) {
        return user.client().createParameterGroup(request -> request.parameterGroupName(name.toUpperCase(Locale.ROOT))
                .family("memorydb_redis6").tags(tag("mode", "blue")));
    }

    /** A user that may read the parameters of the group whose ARN has {@code partition}. */
    private User reader(String partition) {
        return user(allow("memorydb:DescribeParameters", groups.arn(partition, name)));
    }

    @SafeVarargs
    private User user(Map<String, ?>... statements) {
        User user = groups.user(statements);
        assertEquals("arn:aws-cn:iam::000000000000:user/" + user.name(), user.arn());
        return user;
    }

    public static final class ChinaUnknownRegionProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci.default-region", "cn-north-1",
                    "floci.partitions.id", "aws-cn",
                    "floci.partitions.allow-unknown-regions", "true",
                    "floci.partitions.strict", "false",
                    "floci.auth.validate-signatures", "true",
                    "floci.services.iam.enforcement-enabled", "true");
        }
    }
}
