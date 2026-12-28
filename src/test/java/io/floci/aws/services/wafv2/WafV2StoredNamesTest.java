package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.wafv2.model.IpSet;
import io.floci.aws.services.wafv2.model.RegexPatternSet;
import io.floci.aws.services.wafv2.model.RuleGroup;
import io.floci.aws.services.wafv2.model.WafV2Resource;
import io.floci.aws.services.wafv2.model.WebAcl;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A resource stored under a name AWS WAF does not take, before Floci checked names, stays usable. */
class WafV2StoredNamesTest {

    private static final String REGION = "us-east-1";
    private static final String STORED = "my acl";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private WafV2Service service;
    private WafV2Handler handler;

    @BeforeEach
    void setUp() {
        StorageFactory storage = mock(StorageFactory.class);
        when(storage.create(anyString(), anyString(), any()))
                .thenAnswer(_ -> AccountAwareStorageBackend.inMemory("000000000000"));
        service = new WafV2Service(storage, new RegionResolver(REGION, "000000000000"), mapper);
        handler = new WafV2Handler(service, mock(WafV2ApiKeyService.class), mapper);
    }

    @ParameterizedTest
    @EnumSource(WafV2ResourceType.class)
    void aResourceStoredUnderSuchANameIsReadUpdatedAndDeleted(WafV2ResourceType type) {
        WafV2Resource stored = stored(type);

        assertEquals(200, call("Get", type, STORED, stored).getStatus());
        assertEquals(200, call("Update", type, STORED, stored).getStatus());
        assertEquals(200, call("Delete", type, STORED, stored).getStatus());
        assertFalse(service.holds(type, "REGIONAL", stored.getId(), STORED));
    }

    @ParameterizedTest
    @EnumSource(WafV2ResourceType.class)
    void anotherSuchNameIsRefusedAndNothingIsCreatedUnderOne(WafV2ResourceType type) {
        WafV2Resource stored = stored(type);

        for (String verb : List.of("Get", "Update", "Delete")) {
            assertRefused(call(verb, type, "my other", stored));
        }
        assertRefused(call("Create", type, STORED, stored));
        assertTrue(service.holds(type, "REGIONAL", stored.getId(), STORED));
    }

    private static void assertRefused(Response response) {
        assertEquals(400, response.getStatus());
        assertTrue(String.valueOf(response.getEntity()).contains("WAFInvalidParameterException"),
                () -> String.valueOf(response.getEntity()));
    }

    private Response call(String verb, WafV2ResourceType type, String name, WafV2Resource stored) {
        ObjectNode request = mapper.createObjectNode().put("Scope", "REGIONAL").put("Id", stored.getId())
                .put("Name", name).put("LockToken", stored.getLockToken());
        request.putArray("Addresses").add("192.0.2.0/24");
        request.putArray("RegularExpressionList").addObject().put("RegexString", "a+");
        request.putObject("DefaultAction").putObject("Allow");
        return handler.handle(verb + switch (type) {
            case WEB_ACL -> "WebACL";
            case IP_SET -> "IPSet";
            case REGEX_PATTERN_SET -> "RegexPatternSet";
            case RULE_GROUP -> "RuleGroup";
        }, request, REGION);
    }

    /** The in-memory store keeps the object itself, so naming it anew is what an earlier version stored. */
    private WafV2Resource stored(WafV2ResourceType type) {
        return switch (type) {
            case WEB_ACL -> {
                WebAcl acl = service.createWebAcl(new WebAcl(), "REGIONAL", "legal", REGION);
                acl.setName(STORED);
                yield acl;
            }
            case IP_SET -> {
                IpSet set = new IpSet();
                set.setAddresses(List.of("192.0.2.0/24"));
                set.setIpAddressVersion("IPV4");
                service.createIpSet(set, "REGIONAL", "legal", REGION);
                set.setName(STORED);
                yield set;
            }
            case REGEX_PATTERN_SET -> {
                RegexPatternSet set = service.createRegexPatternSet(new RegexPatternSet(), "REGIONAL", "legal", REGION);
                set.setName(STORED);
                yield set;
            }
            case RULE_GROUP -> {
                RuleGroup group = service.createRuleGroup(new RuleGroup(), "REGIONAL", "legal", REGION);
                group.setName(STORED);
                yield group;
            }
        };
    }
}
