package io.floci.aws.services.ssm;

import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.CreatePatchBaselineRequest;
import software.amazon.awssdk.services.ssm.model.DescribePatchBaselinesResponse;
import software.amazon.awssdk.services.ssm.model.DescribePatchGroupsResponse;
import software.amazon.awssdk.services.ssm.model.GetPatchBaselineResponse;
import software.amazon.awssdk.services.ssm.model.PatchFilter;
import software.amazon.awssdk.services.ssm.model.PatchFilterGroup;
import software.amazon.awssdk.services.ssm.model.PatchRule;
import software.amazon.awssdk.services.ssm.model.PatchRuleGroup;
import software.amazon.awssdk.services.ssm.model.PatchSource;
import software.amazon.awssdk.services.ssm.model.SsmException;
import software.amazon.awssdk.services.ssm.model.Tag;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class SsmPatchBaselineSdkIntegrationTest {

    private static final PatchRuleGroup RULES = PatchRuleGroup.builder()
            .patchRules(PatchRule.builder().approveAfterDays(0).enableNonSecurity(false)
                    .patchFilterGroup(PatchFilterGroup.builder().patchFilters(
                            PatchFilter.builder().key("CLASSIFICATION").values("Security").build()).build())
                    .build()).build();
    private static final PatchSource SOURCE = PatchSource.builder().name("example-repository")
            .products("*").configuration("[example]\nname=Example repository\nbaseurl=file:///repo\nenabled=1\n")
            .build();

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount other = new TestAccount();

    private final SsmClient client = account.client(SsmClient.builder());

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1"})
    void lifecyclePreservesRulesSourcesAndTimestampTypes(String region) {
        SsmClient client = account.client(SsmClient.builder(), Region.of(region));
        String name = name();
        Instant before = Instant.now().minusSeconds(1);
        String id = client.createPatchBaseline(request -> request.name(name)
                .operatingSystem("AMAZON_LINUX_2").description("initial")
                .approvalRules(RULES).approvedPatches("kernel*", "bootloader*")
                .approvedPatchesEnableNonSecurity(true).sources(SOURCE)
                .tags(Tag.builder().key("owner").value("initial").build())).baselineId();
        assertTrue(id.matches("pb-[0-9a-f]{17}"), id);
        GetPatchBaselineResponse initial = client.getPatchBaseline(request -> request.baselineId(id));
        assertEquals(name, initial.name());
        assertEquals("AMAZON_LINUX_2", initial.operatingSystemAsString());
        assertEquals(List.of("kernel*", "bootloader*"), initial.approvedPatches());
        assertEquals(List.of(SOURCE), initial.sources());
        assertEquals("CLASSIFICATION",
                initial.approvalRules().patchRules().getFirst().patchFilterGroup()
                        .patchFilters().getFirst().keyAsString());
        assertEquals(0, initial.approvalRules().patchRules().getFirst().approveAfterDays());
        assertEquals("UNSPECIFIED", initial.approvedPatchesComplianceLevelAsString());
        assertEquals("ALLOW_AS_DEPENDENCY", initial.rejectedPatchesActionAsString());
        assertNotNull(initial.createdDate());
        assertFalse(initial.createdDate().isBefore(before));
        assertFalse(initial.modifiedDate().isBefore(initial.createdDate()));
        client.updatePatchBaseline(request -> request.baselineId(id).description("updated"));
        GetPatchBaselineResponse updated = client.getPatchBaseline(request -> request.baselineId(id));
        assertEquals("updated", updated.description());
        assertEquals(initial.createdDate(), updated.createdDate());
        assertEquals(initial.approvalRules(), updated.approvalRules());
        assertEquals(initial.sources(), updated.sources());
        assertEquals(initial.approvedPatches(), updated.approvedPatches());
        client.addTagsToResource(request -> request.resourceType("PatchBaseline").resourceId(id)
                .tags(Tag.builder().key("owner").value("updated").build(),
                        Tag.builder().key("stage").value("test").build()));
        assertEquals(Set.of(Tag.builder().key("owner").value("updated").build(),
                        Tag.builder().key("stage").value("test").build()),
                new HashSet<>(client.listTagsForResource(request -> request
                        .resourceType("PatchBaseline").resourceId(id)).tagList()));
        client.removeTagsFromResource(request -> request.resourceType("PatchBaseline")
                .resourceId(id).tagKeys("stage"));
        assertEquals(List.of(Tag.builder().key("owner").value("updated").build()),
                client.listTagsForResource(request -> request.resourceType("PatchBaseline")
                        .resourceId(id)).tagList());
        client.deletePatchBaseline(request -> request.baselineId(id));
        assertError("DoesNotExistException", () -> client.getPatchBaseline(request -> request.baselineId(id)));
        assertEquals(id, client.deletePatchBaseline(request -> request.baselineId(id)).baselineId());
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1"})
    void replaceClearsOptionalConfigurationAndKeepsOperatingSystem(String region) {
        SsmClient client = account.client(SsmClient.builder(), Region.of(region));
        String name = name();
        String id = client.createPatchBaseline(request -> request.name(name).operatingSystem("AMAZON_LINUX_2")
                .description("discard").approvalRules(RULES).approvedPatches("kernel*")
                .approvedPatchesEnableNonSecurity(true).sources(SOURCE)).baselineId();
        assertError("ValidationException", () -> client.updatePatchBaseline(
                request -> request.baselineId(id).replace(true)));
        assertEquals("discard", client.getPatchBaseline(request -> request.baselineId(id)).description());
        client.updatePatchBaseline(request -> request.baselineId(id).name(name).replace(true));
        GetPatchBaselineResponse replaced = client.getPatchBaseline(request -> request.baselineId(id));
        assertEquals("AMAZON_LINUX_2", replaced.operatingSystemAsString());
        assertTrue(replaced.approvedPatches().isEmpty());
        assertTrue(replaced.sources().isEmpty());
        assertFalse(replaced.approvedPatchesEnableNonSecurity());
        assertTrue(replaced.description() == null || replaced.description().isEmpty());
    }

    @Test
    void concurrentIdempotentCreatesHaveOneIdentity() throws Exception {
        try (ExecutorService executor = Executors.newFixedThreadPool(6)) {
            CreatePatchBaselineRequest request = CreatePatchBaselineRequest.builder().name(name())
                    .clientToken(UUID.randomUUID().toString()).description("same").build();
            List<Callable<String>> calls = new ArrayList<>();
            for (int i = 0; i < 6; i++) {
                calls.add(() -> client.createPatchBaseline(request).baselineId());
            }
            Set<String> ids = new HashSet<>();
            for (Future<String> future : executor.invokeAll(calls)) {
                ids.add(future.get());
            }
            assertEquals(1, ids.size());
            assertError("IdempotentParameterMismatch", () -> client.createPatchBaseline(
                    request.toBuilder().description("different").build()));
        }
    }

    @Test
    void patchGroupRegistrationControlsSelectionAndPreventsDeletion() {
        String first = create();
        String second = create();
        String group = "group-" + UUID.randomUUID();
        client.registerPatchBaselineForPatchGroup(request -> request.baselineId(first).patchGroup(group));
        assertEquals(first, baselineOf(group));
        assertEquals(List.of(group),
                client.getPatchBaseline(request -> request.baselineId(first)).patchGroups());
        assertError("ResourceInUseException", () -> client.deletePatchBaseline(
                request -> request.baselineId(first)));
        assertError("AlreadyExistsException", () -> client.registerPatchBaselineForPatchGroup(
                request -> request.baselineId(second).patchGroup(group)));
        client.deregisterPatchBaselineForPatchGroup(request -> request.baselineId(first).patchGroup(group));
        assertTrue(client.getPatchBaseline(request -> request.baselineId(first)).patchGroups().isEmpty());
        assertEquals(defaultOf(client), baselineOf(group));
        client.registerPatchBaselineForPatchGroup(request -> request.baselineId(second).patchGroup(group));
    }

    @Test
    void defaultsAndCustomerBaselinesAreScopedByAccountAndRegion() {
        SsmClient otherAccount = other.client(SsmClient.builder());
        SsmClient otherRegion = account.client(SsmClient.builder(), Region.US_GOV_WEST_1);
        String id = create();
        assertError("DoesNotExistException", () -> otherAccount.getPatchBaseline(
                request -> request.baselineId(id)));
        assertError("DoesNotExistException", () -> otherRegion.getPatchBaseline(
                request -> request.baselineId(id)));
        client.registerDefaultPatchBaseline(request -> request.baselineId(id));
        assertEquals(id, defaultOf(client));
        assertNotEquals(id, defaultOf(otherAccount));
        assertNotEquals(id, defaultOf(otherRegion));
        client.deletePatchBaseline(request -> request.baselineId(id));
        assertNotEquals(id, defaultOf(client));
    }

    @Test
    void describePaginatesCustomerBaselinesWithOwnerAndNameFilters() {
        String prefix = name();
        Set<String> ids = new HashSet<>();
        for (int i = 0; i < 3; i++) {
            String name = prefix + "-" + i;
            ids.add(client.createPatchBaseline(request -> request.name(name)).baselineId());
        }
        Set<String> seen = new HashSet<>();
        String token = null;
        do {
            String next = token;
            DescribePatchBaselinesResponse page = client.describePatchBaselines(request -> request
                    .maxResults(1).nextToken(next).filters(
                            filter -> filter.key("OWNER").values("Self"),
                            filter -> filter.key("NAME_PREFIX").values(prefix)));
            assertEquals(1, page.baselineIdentities().size());
            assertTrue(seen.add(page.baselineIdentities().getFirst().baselineId()));
            token = page.nextToken();
        } while (token != null);
        assertEquals(ids, seen);
        assertTrue(client.describePatchBaselines(request -> request.filters(
                filter -> filter.key("OWNER").values("AWS"),
                filter -> filter.key("NAME_PREFIX").values(prefix))).baselineIdentities().isEmpty());
    }

    @Test
    void invalidRulesAndSourcesDoNotChangeTheExistingBaseline() {
        String id = client.createPatchBaseline(request -> request.name(name())
                .operatingSystem("AMAZON_LINUX_2").approvalRules(RULES).sources(SOURCE)).baselineId();
        GetPatchBaselineResponse before = client.getPatchBaseline(request -> request.baselineId(id));
        PatchRule original = RULES.patchRules().getFirst();
        for (PatchRule invalid : List.of(original.toBuilder().approveAfterDays(-1).build(),
                original.toBuilder().approveUntilDate("2026-11-04").build(),
                original.toBuilder().approveAfterDays((Integer) null).build(),
                original.toBuilder().approveAfterDays((Integer) null)
                        .approveUntilDate("2026-11-31").build())) {
            assertError("ValidationException", () -> client.updatePatchBaseline(request -> request
                    .baselineId(id).approvalRules(group -> group.patchRules(invalid))));
            assertTrue(before.equalsBySdkFields(client.getPatchBaseline(request -> request.baselineId(id))));
        }
        assertError("ValidationException", () -> client.updatePatchBaseline(request -> request
                .baselineId(id).sources(SOURCE.toBuilder().configuration("").build())));
        assertTrue(before.equalsBySdkFields(client.getPatchBaseline(request -> request.baselineId(id))));
        assertError("ValidationException", () -> client.describePatchBaselines(request -> request.maxResults(0)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"DEBIAN", "UBUNTU"})
    void aptBasedSystemsAcceptRulesWithoutDateBasedApproval(String os) {
        PatchRule rule = PatchRule.builder().patchFilterGroup(group -> group.patchFilters(
                filter -> filter.key("PRIORITY").values("Required"))).build();
        String id = client.createPatchBaseline(request -> request.name(name()).operatingSystem(os)
                .approvalRules(group -> group.patchRules(rule))).baselineId();
        GetPatchBaselineResponse before = client.getPatchBaseline(request -> request.baselineId(id));
        assertEquals(rule, before.approvalRules().patchRules().getFirst());
        for (PatchRule invalid : List.of(rule.toBuilder().approveAfterDays(0).build(),
                rule.toBuilder().approveUntilDate("2026-11-04").build())) {
            assertError("ValidationException", () -> client.updatePatchBaseline(request -> request
                    .baselineId(id).approvalRules(group -> group.patchRules(invalid))));
            assertTrue(before.equalsBySdkFields(client.getPatchBaseline(request -> request.baselineId(id))));
        }
        client.updatePatchBaseline(request -> request.baselineId(id).replace(true).name(before.name())
                .approvalRules(group -> group.patchRules(rule.toBuilder().enableNonSecurity(true).build())));
        assertTrue(client.getPatchBaseline(request -> request.baselineId(id))
                .approvalRules().patchRules().getFirst().enableNonSecurity());
    }

    @Test
    void groupPaginationUsesNamePrefixesAndScopedCursors() {
        SsmClient stranger = other.client(SsmClient.builder());
        String prefix = "group-" + UUID.randomUUID();
        String id = create();
        List<String> groups = List.of(prefix + "-one", prefix + "-two", prefix + "-three");
        for (String group : groups) {
            client.registerPatchBaselineForPatchGroup(request -> request.baselineId(id).patchGroup(group));
        }
        DescribePatchGroupsResponse first = client.describePatchGroups(request -> request.maxResults(1)
                .filters(filter -> filter.key("NAME_PREFIX").values(prefix + "*")));
        assertEquals(1, first.mappings().size());
        assertNotNull(first.nextToken());
        assertEquals(id, first.mappings().getFirst().baselineIdentity().baselineId());
        assertError("InvalidNextToken", () -> stranger.describePatchGroups(request -> request
                .maxResults(1).nextToken(first.nextToken())
                .filters(filter -> filter.key("NAME_PREFIX").values(prefix + "*"))));
        Set<String> seen = new HashSet<>();
        String token = null;
        do {
            String next = token;
            DescribePatchGroupsResponse page = client.describePatchGroups(request -> request.maxResults(1)
                    .nextToken(next).filters(filter -> filter.key("NAME_PREFIX").values(prefix + "*")));
            assertEquals(1, page.mappings().size());
            assertTrue(seen.add(page.mappings().getFirst().patchGroup()));
            token = page.nextToken();
        } while (token != null);
        assertEquals(new HashSet<>(groups), seen);
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-east-1", "us-gov-west-1"})
    void customerArnsResolveOnlyWithinTheirAccountRegionAndPartition(String region) {
        SsmClient client = account.client(SsmClient.builder(), Region.of(region));
        SsmClient stranger = other.client(SsmClient.builder(), Region.of(region));
        String id = client.createPatchBaseline(request -> request.name(name())).baselineId();
        String partition = region.equals("us-east-1") ? "aws" : "aws-us-gov";
        String arn = "arn:" + partition + ":ssm:" + region + ":" + account.id() + ":patchbaseline/" + id;
        assertEquals(id, client.getPatchBaseline(request -> request.baselineId(arn)).baselineId());
        assertError("DoesNotExistException",
                () -> stranger.getPatchBaseline(request -> request.baselineId(arn)));
        assertError("DoesNotExistException", () -> client.getPatchBaseline(request -> request
                .baselineId(arn.replace(":ssm:", ":ec2:"))));
        String wrongPartition = partition.equals("aws") ? "aws-us-gov" : "aws";
        assertError("DoesNotExistException", () -> client.getPatchBaseline(request -> request
                .baselineId(arn.replace("arn:" + partition + ":", "arn:" + wrongPartition + ":"))));
    }

    private static void assertError(String code, Runnable operation) {
        SsmException error = assertThrows(SsmException.class, operation::run);
        assertEquals(code, error.awsErrorDetails().errorCode(), error.getMessage());
    }

    /** A new baseline for Amazon Linux 2. */
    private String create() {
        return client.createPatchBaseline(request -> request.name(name()).operatingSystem("AMAZON_LINUX_2"))
                .baselineId();
    }

    private String baselineOf(String group) {
        return client.getPatchBaselineForPatchGroup(
                request -> request.patchGroup(group).operatingSystem("AMAZON_LINUX_2")).baselineId();
    }

    private static String defaultOf(SsmClient client) {
        return client.getDefaultPatchBaseline(request -> request.operatingSystem("AMAZON_LINUX_2")).baselineId();
    }

    private static String name() {
        return "baseline-" + UUID.randomUUID();
    }
}
