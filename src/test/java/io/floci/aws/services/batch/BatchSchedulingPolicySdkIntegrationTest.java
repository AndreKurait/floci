package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsArnUtils.Arn;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.CreateSchedulingPolicyResponse;
import software.amazon.awssdk.services.batch.model.FairsharePolicy;
import software.amazon.awssdk.services.batch.model.ListSchedulingPoliciesResponse;
import software.amazon.awssdk.services.batch.model.QuotaSharePolicy;
import software.amazon.awssdk.services.batch.model.SchedulingPolicyDetail;
import software.amazon.awssdk.services.batch.model.SchedulingPolicyListingDetail;
import software.amazon.awssdk.services.batch.model.ShareAttributes;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

/** AWS Batch's scheduling policies through the SDK, in accounts of the test's own. */
@QuarkusTest
class BatchSchedulingPolicySdkIntegrationTest {

    private static final FairsharePolicy FAIR = fairshare(600, 25, 1, 2);
    private static final FairsharePolicy SLOW = fairshare(3600, 10, 2, 1);
    private static final FairsharePolicy EVEN = fairshare(1800, 7, 1, 1);

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount other = new TestAccount();
    private final BatchClient batch = account.client(BatchClient.builder());

    @Test
    void fairshareLifecycleKeepsIndependentPoliciesAndRecreatesDeletedName() {
        String a = create("a", FAIR, null);
        String b = create("b", SLOW, null);
        SchedulingPolicyDetail originalB = read(batch, b);
        assertEquals(FAIR, read(batch, a).fairsharePolicy());
        assertEquals(SLOW, originalB.fairsharePolicy());
        assertEquals(Set.of(a, b), new HashSet<>(list(batch, 1)));

        FairsharePolicy changed = fairshare(7200, 2, 2, 1);
        assertEquals(200, batch.updateSchedulingPolicy(r -> r.arn(a).fairsharePolicy(changed))
                .sdkHttpResponse().statusCode());
        assertEquals(changed, read(batch, a).fairsharePolicy());
        assertEquals(tags("a"), read(batch, a).tags());
        assertEquals(originalB, read(batch, b));
        delete(a);
        assertEquals(originalB, read(batch, b));
        assertEquals(List.of(b), list(batch, 1));

        assertEquals(a, create("a", EVEN, null));
        assertEquals(EVEN, read(batch, a).fairsharePolicy());
        assertEquals(originalB, read(batch, b));
        delete(a);
        delete(b);
        assertEquals(List.of(), list(batch, 1));
    }

    @Test
    void omittedFairshareMembersReadBackAsStored() {
        ShareAttributes share = ShareAttributes.builder().shareIdentifier("TeamA").build();
        String policy = create("defaults", FairsharePolicy.builder().shareDistribution(share).build(), null);
        // The decay and the reservation read back as zero; a share sent without a weight reads back without one.
        FairsharePolicy expected = FairsharePolicy.builder().shareDecaySeconds(0).computeReservation(0)
                .shareDistribution(share).build();
        assertEquals(expected, read(batch, policy).fairsharePolicy());
        assertNull(read(batch, policy).quotaSharePolicy());
        assertEquals(200, batch.updateSchedulingPolicy(r -> r.arn(policy)).sdkHttpResponse().statusCode());
        assertEquals(expected, read(batch, policy).fairsharePolicy());
    }

    @Test
    void quotaMetadataRoundTripsWithoutSwitchingThePolicyKind() {
        QuotaSharePolicy quota = QuotaSharePolicy.builder().idleResourceAssignmentStrategy("FIFO").build();
        String policy = create("quota", null, quota);
        SchedulingPolicyDetail before = read(batch, policy);
        assertEquals(quota, before.quotaSharePolicy());
        assertNull(before.fairsharePolicy());
        assertEquals(200, batch.updateSchedulingPolicy(r -> r.arn(policy).quotaSharePolicy(quota))
                .sdkHttpResponse().statusCode());
        assertEquals(before, read(batch, policy));
        assertAwsError("ClientException", 400,
                () -> batch.updateSchedulingPolicy(r -> r.arn(policy).fairsharePolicy(FAIR)));
        assertEquals(before, read(batch, policy));
    }

    @Test
    void policyTagsShareTheDescribeViewAndDoNotChangeAnotherPolicy() {
        String a = create("a", FAIR, null);
        String b = create("b", SLOW, null);
        SchedulingPolicyDetail originalB = read(batch, b);
        assertEquals(tags("a"), listedTags(a));
        assertEquals(204, batch.tagResource(r -> r.resourceArn(a).tags(Map.of("Purpose", "updated", "Empty", "")))
                .sdkHttpResponse().statusCode());
        Map<String, String> expected = Map.of("Slot", "a", "Purpose", "updated", "Empty", "");
        assertEquals(expected, read(batch, a).tags());
        assertEquals(expected, listedTags(a));
        assertEquals(204, batch.untagResource(r -> r.resourceArn(a).tagKeys("Purpose", "Empty"))
                .sdkHttpResponse().statusCode());
        assertEquals(tags("a"), read(batch, a).tags());
        assertEquals(originalB, read(batch, b));
        delete(a);
        assertEquals(originalB, read(batch, b));
        assertEquals(tags("b"), listedTags(b));
    }

    @Test
    void identicalNamesKeepIndependentAccountAndRegionPolicies() {
        BatchClient otherAccount = other.client(BatchClient.builder());
        BatchClient otherRegion = account.client(BatchClient.builder(), Region.EU_WEST_2);
        String a = create("same", FAIR, null);
        String b = create(otherAccount, other.id(), "us-east-1", "same", SLOW, null);
        String c = create(otherRegion, account.id(), "eu-west-2", "same", EVEN, null);
        assertEquals(3, Set.of(a, b, c).size());
        SchedulingPolicyDetail originalB = read(otherAccount, b);
        SchedulingPolicyDetail originalC = read(otherRegion, c);
        assertEquals(List.of(a), list(batch, 1));
        assertEquals(List.of(b), list(otherAccount, 1));
        assertEquals(List.of(c), list(otherRegion, 1));
        delete(a);
        assertEquals(originalB, read(otherAccount, b));
        assertEquals(originalC, read(otherRegion, c));
        assertEquals(List.of(), list(batch, 1));
    }

    @Test
    void paginatedPoliciesAppearExactlyOnceAndDescribeOmitsUnknownArns() {
        String a = create("page-a", FAIR, null);
        String b = create("page-b", SLOW, null);
        String c = create("page-c", EVEN, null);
        assertEquals(Set.of(a, b, c), new HashSet<>(list(batch, 1)));
        assertEquals(Set.of(a, b, c), new HashSet<>(list(batch, 2)));
        String missing = arn(account.id(), "us-east-1", "missing");
        List<SchedulingPolicyDetail> described = describe(batch, c, missing, a);
        assertEquals(2, described.size());
        assertEquals(Set.of(a, c), described.stream().map(SchedulingPolicyDetail::arn).collect(Collectors.toSet()));
        assertEquals(List.of(), describe(batch, missing));
        String message = assertAwsError("ClientException", 400, () -> describe(batch, a, c, a)).getMessage();
        assertTrue(message.contains("Scheduling policies contains duplicates."), message);
    }

    @Test
    void emptyCollectionHasNoContinuationToken() {
        assertEquals(List.of(), list(batch, 1));
        assertEquals(List.of(), list(batch, 100));
    }

    @Test
    void validUnknownPolicyHasAnEmptyDescribeResult() {
        assertEquals(List.of(), describe(batch, arn(account.id(), "us-east-1", "unknown")));
    }

    private String create(String name, FairsharePolicy fairshare, QuotaSharePolicy quota) {
        return create(batch, account.id(), "us-east-1", name, fairshare, quota);
    }

    /** Creates the policy with the tag {@code Slot}, its name, and gives its ARN. */
    private static String create(BatchClient client, String accountId, String region, String name,
                                 FairsharePolicy fairshare, QuotaSharePolicy quota) {
        CreateSchedulingPolicyResponse created = client.createSchedulingPolicy(r -> r.name(name).tags(tags(name))
                .fairsharePolicy(fairshare).quotaSharePolicy(quota));
        assertEquals(200, created.sdkHttpResponse().statusCode());
        assertEquals(name, created.name());
        assertEquals(arn(accountId, region, name), created.arn());
        assertEquals(name, read(client, created.arn()).name());
        assertEquals(tags(name), read(client, created.arn()).tags());
        return created.arn();
    }

    private static Map<String, String> tags(String name) {
        return Map.of("Slot", name);
    }

    private Map<String, String> listedTags(String arn) {
        return batch.listTagsForResource(r -> r.resourceArn(arn)).tags();
    }

    private static SchedulingPolicyDetail read(BatchClient client, String arn) {
        List<SchedulingPolicyDetail> policies = describe(client, arn);
        assertEquals(List.of(arn), policies.stream().map(SchedulingPolicyDetail::arn).toList());
        return policies.getFirst();
    }

    private static List<SchedulingPolicyDetail> describe(BatchClient client, String... arns) {
        return client.describeSchedulingPolicies(r -> r.arns(arns)).schedulingPolicies();
    }

    private void delete(String arn) {
        assertEquals(200, batch.deleteSchedulingPolicy(r -> r.arn(arn)).sdkHttpResponse().statusCode());
        assertEquals(List.of(), describe(batch, arn));
    }

    /** The policies' ARNs, read in pages of {@code size}. No page is larger, and the last has no token at all. */
    private static List<String> list(BatchClient client, int size) {
        List<String> arns = new ArrayList<>();
        String token = null;
        for (int pages = 0; pages < 5; pages++) {
            String next = token;
            ListSchedulingPoliciesResponse page = client.listSchedulingPolicies(r -> r.maxResults(size).nextToken(next));
            assertTrue(page.schedulingPolicies().size() <= size);
            arns.addAll(page.schedulingPolicies().stream().map(SchedulingPolicyListingDetail::arn).toList());
            token = page.nextToken();
            if (token == null) {
                assertEquals(arns.size(), Set.copyOf(arns).size(), "Duplicate policy across complete pages");
                return arns;
            }
            assertFalse(token.isBlank(), "EOF is an absent token");
        }
        return fail("No last page among the first five");
    }

    private static String arn(String accountId, String region, String name) {
        return Arn.of("batch", region, accountId, "scheduling-policy/" + name).toString();
    }

    private static FairsharePolicy fairshare(int decay, int reservation, float a, float b) {
        return FairsharePolicy.builder().shareDecaySeconds(decay).computeReservation(reservation).shareDistribution(
                ShareAttributes.builder().shareIdentifier("TeamA").weightFactor(a).build(),
                ShareAttributes.builder().shareIdentifier("TeamB").weightFactor(b).build()).build();
    }
}
