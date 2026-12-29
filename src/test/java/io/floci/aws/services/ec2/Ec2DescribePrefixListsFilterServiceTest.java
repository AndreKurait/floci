package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.ManagedPrefixList;
import io.floci.aws.services.ec2.model.PrefixList;
import io.floci.aws.services.ec2.model.PrefixListEntry;
import io.floci.aws.services.ec2.model.Tag;
import org.junit.jupiter.api.Test;

import java.util.AbstractMap.SimpleEntry;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.services.ec2.Ec2FilterContract.withTag;
import static io.floci.aws.testing.Ec2ServiceFixtures.mockModeService;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The DescribePrefixLists and DescribeManagedPrefixLists filters whose names the service accepts, each answered from
 * what the prefix list stores: a filter that does not match a list must leave it out, not return every list. The names
 * are those of the Filter.N lists in the API reference for
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribePrefixLists.html">DescribePrefixLists</a>
 * and
 * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DescribeManagedPrefixLists.html">
 * DescribeManagedPrefixLists</a>.
 */
class Ec2DescribePrefixListsFilterServiceTest implements Ec2FilterContract {

    private static final String REGION = "us-east-1";
    private static final String S3_LIST = "com.amazonaws.us-east-1.s3";

    private final Ec2Service service = mockModeService();

    private ManagedPrefixList office;

    private void createOffice() {
        office = service.createManagedPrefixList(REGION, "office-ranges", "IPv4", 5,
                List.of(new PrefixListEntry("203.0.113.0/24", "office")), List.of(new Tag("Name", "office")));
    }

    @Override
    public List<FilteredCall> filteredCalls() {
        createOffice();
        return List.of(
                new FilteredCall(withTag(Ec2Service.DESCRIBE_MANAGED_PREFIX_LISTS_FILTER_NAMES), this::managed),
                new FilteredCall(Ec2Service.DESCRIBE_PREFIX_LISTS_FILTER_NAMES, this::legacy, "owner-id"));
    }

    @Test
    void managedListsAreNarrowedByNameIdOwnerAndTag() {
        createOffice();

        assertEquals(Set.of("office-ranges"), managed("prefix-list-name", "office-ranges"));
        assertEquals(Set.of(S3_LIST), managed("prefix-list-name", "com.amazonaws.*.s3"));
        assertEquals(Set.of("office-ranges"), managed("prefix-list-id", office.getPrefixListId()));
        assertEquals(Set.of("office-ranges"), managed("owner-id", office.getOwnerId()));
        assertEquals(Set.of(), managed("owner-id", "999999999999"));
        assertEquals(Set.of("office-ranges"), managed("tag:Name", "office"));
        assertEquals(Set.of(), managed("tag:Name", "other"));
        assertEquals(Set.of("office-ranges"), managed("tag-key", "Name"));
        assertEquals(Set.of("office-ranges"), managed("tag-value", "office"));
    }

    @Test
    void legacyListsAreNarrowedByNameAndIdWithWildcards() {
        assertEquals(Set.of(S3_LIST), legacy("prefix-list-name", S3_LIST));
        assertEquals(Set.of(S3_LIST), legacy("prefix-list-name", "com.amazonaws.*.s3"));
        assertEquals(Set.of(S3_LIST, "com.amazonaws.us-east-1.dynamodb"),
                legacy("prefix-list-name", "com.amazonaws.us-east-1.s3", "com.amazonaws.us-east-1.dynamodb"));
        assertEquals(Set.of(S3_LIST), legacy("prefix-list-id", "pl-63a5400a"));
        assertEquals(Set.of(), legacy("prefix-list-id", "pl-00000000"));
    }

    private Set<String> managed() {
        return service.describeManagedPrefixLists(REGION, List.of(), List.<Map.Entry<String, List<String>>>of())
                .stream().map(ManagedPrefixList::getPrefixListName).collect(Collectors.toSet());
    }

    private Set<String> managed(String filterName, String... values) {
        List<Map.Entry<String, List<String>>> filters = List.of(new SimpleEntry<>(filterName, List.of(values)));
        return service.describeManagedPrefixLists(REGION, List.of(), filters).stream()
                .map(ManagedPrefixList::getPrefixListName).collect(Collectors.toSet());
    }

    private Set<String> legacy(String filterName, String... values) {
        List<Map.Entry<String, List<String>>> filters = List.of(new SimpleEntry<>(filterName, List.of(values)));
        return service.describePrefixLists(REGION, List.of(), filters).stream()
                .map(PrefixList::getPrefixListName).collect(Collectors.toSet());
    }

    private Set<String> legacy() {
        return service.describePrefixLists(REGION, List.of(), List.<Map.Entry<String, List<String>>>of())
                .stream().map(PrefixList::getPrefixListName).collect(Collectors.toSet());
    }
}
