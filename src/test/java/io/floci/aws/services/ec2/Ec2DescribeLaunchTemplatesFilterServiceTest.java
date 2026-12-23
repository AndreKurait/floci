package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.ec2.model.LaunchTemplate;
import io.floci.aws.services.ec2.model.LaunchTemplateData;
import io.floci.aws.services.ec2.model.Tag;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The DescribeLaunchTemplates filters whose names the service accepts, each answered from what the launch template
 * stores: a filter that does not match a template must leave it out, not return every template. The names are those
 * of the Filter.N list in the
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeLaunchTemplates.html">API
 * reference</a>.
 */
class Ec2DescribeLaunchTemplatesFilterServiceTest {

    private static final String REGION = "us-east-1";
    // A value that no launch template has for any filter.
    private static final String NO_SUCH_VALUE = "floci-no-such-value";

    private final Ec2Service service = mockModeService();

    private LaunchTemplate web;
    private LaunchTemplate batch;

    private void createTemplates() {
        LaunchTemplateData data = new LaunchTemplateData();
        data.setImageId("ami-1234567890abcdef0");
        web = service.createLaunchTemplate(REGION, "web-template", data, List.of(new Tag("Name", "web")));
        batch = service.createLaunchTemplate(REGION, "batch-template", data, List.of());
    }

    @Test
    void nameAndIdFiltersReturnOnlyTheTemplatesAskedFor() {
        createTemplates();

        assertEquals(ids(web), described("launch-template-name", "web-template"));
        assertEquals(ids(web, batch), described("launch-template-name", "*-template"));
        assertEquals(ids(), described("launch-template-name", "other-template"));
        assertEquals(ids(batch), described("launch-template-id", batch.getLaunchTemplateId()));
        assertEquals(ids(), described("launch-template-id", "lt-0123456789abcdef0"));
    }

    @Test
    void createTimeFilterReturnsOnlyTemplatesCreatedAtThatTime() {
        createTemplates();
        String createdAt = Ec2Service.ISO_FMT.format(web.getCreateTime());

        assertTrue(described("create-time", createdAt).contains(web.getLaunchTemplateId()));
        assertEquals(ids(web, batch), described("create-time", createdAt.substring(0, 4) + "-*"));
        assertEquals(ids(), described("create-time", "1999-*"));
    }

    @Test
    void tagFiltersReturnOnlyTheTemplatesThatCarryTheTag() {
        createTemplates();

        assertEquals(ids(web), described("tag:Name", "web"));
        assertEquals(ids(), described("tag:Name", "other"));
        assertEquals(ids(web), described("tag-key", "Name"));
        assertEquals(ids(), described("tag-key", "Owner"));
        assertEquals(ids(web), described("tag-value", "web"));
    }

    @Test
    void noAcceptedFilterNameMatchesEveryTemplateForAValueNoTemplateHas() {
        createTemplates();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_LAUNCH_TEMPLATES_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingEverything = new ArrayList<>();
        for (String name : names) {
            if (described(name, NO_SUCH_VALUE).size() == 2) {
                matchingEverything.add(name);
            }
        }

        assertEquals(List.of(), matchingEverything);
    }

    @Test
    void aFilterWithoutValuesMatchesNoTemplateWhateverItsName() {
        createTemplates();
        Set<String> names = new TreeSet<>(Ec2Service.DESCRIBE_LAUNCH_TEMPLATES_FILTER_NAMES);
        names.add("tag:Name");

        List<String> matchingSome = new ArrayList<>();
        for (String name : names) {
            if (!describedWithValues(name, List.of()).isEmpty()) {
                matchingSome.add(name);
            }
        }

        assertEquals(List.of(), matchingSome);
    }

    @Test
    void aFilterNameNoLaunchTemplateFilterTakesIsRefused() {
        createTemplates();

        AwsException refused = assertThrows(AwsException.class, () -> described("not-a-filter", "anything"));

        assertEquals("InvalidParameterValue", refused.getErrorCode());
    }

    private Set<String> ids(LaunchTemplate... templates) {
        return List.of(templates).stream().map(LaunchTemplate::getLaunchTemplateId).collect(Collectors.toSet());
    }

    private Set<String> described(String filterName, String... values) {
        return describedWithValues(filterName, List.of(values));
    }

    private Set<String> describedWithValues(String filterName, List<String> values) {
        List<Map.Entry<String, List<String>>> filters = List.of(new SimpleEntry<>(filterName, values));
        return service.describeLaunchTemplates(REGION, List.of(), List.of(), filters).stream()
                .map(LaunchTemplate::getLaunchTemplateId).collect(Collectors.toSet());
    }
}
