package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Vpc;
import org.junit.jupiter.api.Test;

import java.util.AbstractMap.SimpleEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The DescribeTags filters whose names the service accepts, each answered from what the tag stores: a filter that
 * does not match a tag must leave it out, not return every tag. The names are those of the Filter.N list in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeTags.html">API reference</a>.
 */
class Ec2DescribeTagsFilterServiceTest {

    private static final String REGION = "us-east-1";
    // A value that no tag has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";

    private final Ec2Service service = mockModeService();

    private String alpha;
    private String beta;

    private void tagTwoVpcs() {
        Vpc first = service.createVpc(REGION, "10.60.0.0/16", false);
        Vpc second = service.createVpc(REGION, "10.61.0.0/16", false);
        alpha = first.getVpcId();
        beta = second.getVpcId();
        service.createTags(REGION, List.of(alpha), List.of(new Tag("Name", "alpha"), new Tag("Team", "core")));
        service.createTags(REGION, List.of(beta), List.of(new Tag("Name", "beta")));
    }

    @Test
    void everyDocumentedFilterReturnsOnlyTheTagsItNames() {
        tagTwoVpcs();

        assertEquals(Set.of(entry(alpha, "Name", "alpha"), entry(beta, "Name", "beta")), described("key", "Name"));
        assertEquals(Set.of(entry(alpha, "Name", "alpha"), entry(alpha, "Team", "core")),
                described("resource-id", alpha));
        assertEquals(Set.of(entry(beta, "Name", "beta")), described("value", "beta"));
        assertEquals(Set.of(entry(alpha, "Name", "alpha"), entry(alpha, "Team", "core"),
                entry(beta, "Name", "beta")), described("resource-type", "vpc"));
        assertEquals(Set.of(), described("resource-type", "subnet"));
        assertEquals(Set.of(entry(alpha, "Team", "core")), described("tag:Team", "core"));
        assertEquals(Set.of(), described("tag:Team", "other"));
    }

    @Test
    void noAcceptedFilterNameMatchesEveryTagForAValueNoTagHas() {
        tagTwoVpcs();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_TAGS_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingSome = new ArrayList<>();
        for (String name : names) {
            if (!described(name, NO_SUCH_VALUE).isEmpty()) {
                matchingSome.add(name);
            }
        }

        assertEquals(List.of(), matchingSome);
    }

    @Test
    void aFilterWithoutValuesMatchesNoTagWhateverItsName() {
        tagTwoVpcs();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_TAGS_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingSome = new ArrayList<>();
        for (String name : names) {
            List<Map.Entry<String, List<String>>> filters = List.of(new SimpleEntry<>(name, List.of()));
            if (!service.describeTags(REGION, filters, null, null).items().isEmpty()) {
                matchingSome.add(name);
            }
        }

        assertEquals(List.of(), matchingSome);
    }

    @Test
    void aFilterNameDescribeTagsDoesNotTakeIsRefused() {
        tagTwoVpcs();

        for (String name : List.of("not-a-filter", "tag-key", "tag-value")) {
            AwsException refused = assertThrows(AwsException.class, () -> described(name, "anything"));

            assertEquals("InvalidParameterValue", refused.getErrorCode());
        }
    }

    private static String entry(String resourceId, String key, String value) {
        return resourceId + " " + key + "=" + value;
    }

    private Set<String> described(String filterName, String... values) {
        List<Map.Entry<String, List<String>>> filters = List.of(new SimpleEntry<>(filterName, List.of(values)));
        return service.describeTags(REGION, filters, null, null).items().stream()
                .map(item -> entry(item.get("resourceId"), item.get("key"), item.get("value")))
                .collect(Collectors.toSet());
    }
}
