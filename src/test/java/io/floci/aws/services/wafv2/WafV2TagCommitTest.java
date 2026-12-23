package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.wafv2.model.IpSet;
import io.floci.aws.services.wafv2.model.RegexPatternSet;
import io.floci.aws.services.wafv2.model.RuleGroup;
import io.floci.aws.services.wafv2.model.WebAcl;
import io.floci.aws.testing.ParkingStore;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/**
 * The tags of a web ACL, IP set, regex pattern set and rule group are authorization inputs IAM reads from the stored
 * resource: a store that refuses a tag write must leave the tags it reads unchanged, and the tag writers take the one
 * lock the resources' other writers take, so a failed store's restore never overwrites a committed change.
 */
class WafV2TagCommitTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";

    @Test
    void aRefusedTagOrUntagWriteLeavesTheTagsIamReadsOnEveryKindOfResource() {
        AccountAwareStorageBackend<WebAcl> acls = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        AccountAwareStorageBackend<IpSet> ipSets = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        AccountAwareStorageBackend<RegexPatternSet> regexes = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        AccountAwareStorageBackend<RuleGroup> groups = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        WafV2Service service = service(acls, ipSets, regexes, groups);
        String aclArn = seedAcl(acls, "us-east-1::REGIONAL:acl-id");
        String ipArn = seedIpSet(ipSets, "us-east-1::REGIONAL:ip-id");
        String regexArn = seedRegex(regexes, "us-east-1::REGIONAL:regex-id");
        String groupArn = seedGroup(groups, "us-east-1::REGIONAL:group-id");
        for (AccountAwareStorageBackend<?> store : List.of(acls, ipSets, regexes, groups)) {
            doThrow(new IllegalStateException("the store refused the write")).when(store).put(any(), any());
        }

        for (String arn : List.of(aclArn, ipArn, regexArn, groupArn)) {
            assertThrows(IllegalStateException.class,
                    () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x")), arn);
            assertEquals(tags(), service.storedTags(arn), arn);
            assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("owner", "env")), arn);
            assertEquals(tags(), service.storedTags(arn), arn);
        }

        for (AccountAwareStorageBackend<?> store : List.of(acls, ipSets, regexes, groups)) {
            doCallRealMethod().when(store).put(any(), any());
        }
        service.untagResource(ipArn, List.of("owner"));
        assertEquals(Map.of("env", "prod"), service.storedTags(ipArn));
    }

    @Test
    void anUntagWaitsForATagWriteInFlight() throws Exception {
        ParkingStore<IpSet> ipSets = new ParkingStore<>();
        WafV2Service service = service(AccountAwareStorageBackend.inMemory(ACCOUNT),
                new AccountAwareStorageBackend<>(ipSets, null, ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT));
        IpSet created = new IpSet();
        created.setIpAddressVersion("IPV4");
        created.setAddresses(List.of("10.0.0.0/24"));
        created.setTags(tags());
        IpSet ipSet = service.createIpSet(created, "REGIONAL", "ips", REGION);
        ipSets.parkNextWrite();

        assertOperationWaitsForParkedStore(ipSets,
                () -> service.tagResource(ipSet.getArn(), Map.of("env", "dev")),
                () -> service.untagResource(ipSet.getArn(), List.of("owner")));

        assertEquals(Map.of("env", "dev"), service.storedTags(ipSet.getArn()));
    }

    @Test
    void anIpSetUpdateWaitsForATagWriteInFlightAndKeepsItsTags() throws Exception {
        ParkingStore<IpSet> ipSets = new ParkingStore<>();
        WafV2Service service = service(AccountAwareStorageBackend.inMemory(ACCOUNT),
                new AccountAwareStorageBackend<>(ipSets, null, ACCOUNT), AccountAwareStorageBackend.inMemory(ACCOUNT),
                AccountAwareStorageBackend.inMemory(ACCOUNT));
        IpSet created = new IpSet();
        created.setIpAddressVersion("IPV4");
        created.setAddresses(List.of("10.0.0.0/24"));
        created.setTags(tags());
        IpSet ipSet = service.createIpSet(created, "REGIONAL", "ips", REGION);
        ipSets.parkNextWrite();

        assertOperationWaitsForParkedStore(ipSets,
                () -> service.tagResource(ipSet.getArn(), Map.of("env", "dev")),
                () -> service.updateIpSet("REGIONAL", ipSet.getId(), "described", List.of("10.0.1.0/24"), "ips",
                        ipSet.getLockToken()));

        assertEquals(Map.of("owner", "platform", "env", "dev"), service.storedTags(ipSet.getArn()));
        assertEquals(List.of("10.0.1.0/24"), service.getIpSet("REGIONAL", ipSet.getId(), "ips").getAddresses());
    }

    private static WafV2Service service(AccountAwareStorageBackend<WebAcl> acls,
                                        AccountAwareStorageBackend<IpSet> ipSets,
                                        AccountAwareStorageBackend<RegexPatternSet> regexes,
                                        AccountAwareStorageBackend<RuleGroup> groups) {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any())).thenAnswer(invocation ->
                switch (invocation.getArgument(1, String.class)) {
                    case "wafv2-webacls.json" -> acls;
                    case "wafv2-ipsets.json" -> ipSets;
                    case "wafv2-regex-sets.json" -> regexes;
                    case "wafv2-rule-groups.json" -> groups;
                    default -> AccountAwareStorageBackend.inMemory(ACCOUNT);
                });
        return new WafV2Service(storageFactory, new RegionResolver(REGION, ACCOUNT), JacksonConfig.jsonMapper());
    }

    private static String seedAcl(AccountAwareStorageBackend<WebAcl> store, String key) {
        WebAcl acl = new WebAcl();
        acl.setId("acl-id");
        acl.setScope("REGIONAL");
        acl.setArn("arn:aws:wafv2:us-east-1:" + ACCOUNT + ":regional/webacl/edge/acl-id");
        acl.setTags(tags());
        store.put(key, acl);
        return acl.getArn();
    }

    private static String seedIpSet(AccountAwareStorageBackend<IpSet> store, String key) {
        IpSet ipSet = new IpSet();
        ipSet.setId("ip-id");
        ipSet.setScope("REGIONAL");
        ipSet.setArn("arn:aws:wafv2:us-east-1:" + ACCOUNT + ":regional/ipset/ips/ip-id");
        ipSet.setTags(tags());
        store.put(key, ipSet);
        return ipSet.getArn();
    }

    private static String seedRegex(AccountAwareStorageBackend<RegexPatternSet> store, String key) {
        RegexPatternSet regex = new RegexPatternSet();
        regex.setId("regex-id");
        regex.setScope("REGIONAL");
        regex.setArn("arn:aws:wafv2:us-east-1:" + ACCOUNT + ":regional/regexpatternset/regex/regex-id");
        regex.setTags(tags());
        store.put(key, regex);
        return regex.getArn();
    }

    private static String seedGroup(AccountAwareStorageBackend<RuleGroup> store, String key) {
        RuleGroup group = new RuleGroup();
        group.setId("group-id");
        group.setScope("REGIONAL");
        group.setArn("arn:aws:wafv2:us-east-1:" + ACCOUNT + ":regional/rulegroup/rules/group-id");
        group.setTags(tags());
        store.put(key, group);
        return group.getArn();
    }

    private static Map<String, String> tags() {
        Map<String, String> tags = new LinkedHashMap<>();
        tags.put("owner", "platform");
        tags.put("env", "prod");
        return tags;
    }
}
