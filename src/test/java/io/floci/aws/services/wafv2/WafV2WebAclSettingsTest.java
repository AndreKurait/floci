package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.wafv2.model.RuleGroup;
import io.floci.aws.services.wafv2.model.WebAcl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The settings a web ACL carries that WAF validates: stored with it, replaced by an update, refused when invalid. */
class WafV2WebAclSettingsTest {

    private static final String ANALYTICS = "{\"Mode\":\"DISABLED\"}";
    private static final String APPLICATION = "{\"Attributes\":[{\"Name\":\"app\",\"Values\":[\"one\",\"two\"]}]}";
    private static final String MONETIZATION = "{\"CurrencyMode\":\"TEST\"}";
    private static final String ON_SOURCE = "{\"ALBLowReputationMode\":\"ACTIVE_UNDER_DDOS\"}";

    private WafV2Service service;

    @BeforeEach
    void setUp() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.create(anyString(), anyString(), any()))
                .thenAnswer(invocation -> AccountAwareStorageBackend.inMemory("000000000000"));
        service = new WafV2Service(storageFactory, new RegionResolver("us-east-1", "000000000000"),
                JacksonConfig.jsonMapper());
    }

    @Test
    void settingsAreStoredOnCreateAndReplacedByAnUpdate() {
        WebAcl created = service.createWebAcl(settings(ANALYTICS, APPLICATION, MONETIZATION, ON_SOURCE),
                "REGIONAL", "web", "us-east-1");

        WebAcl stored = service.getWebAcl("REGIONAL", created.getId(), "web");
        assertEquals(ANALYTICS, stored.getAnalyticsConfig());
        assertEquals(APPLICATION, stored.getApplicationConfig());
        assertEquals(MONETIZATION, stored.getMonetizationConfig());
        assertEquals(ON_SOURCE, stored.getOnSourceDDoSProtectionConfig());

        service.updateWebAcl(settings("{\"Mode\":\"CROSS_REGION\"}", null, "{\"CurrencyMode\":\"REAL\"}",
                "{\"ALBLowReputationMode\":\"ALWAYS_ON\"}"), "REGIONAL", created.getId(), "web",
                created.getLockToken());

        WebAcl updated = service.getWebAcl("REGIONAL", created.getId(), "web");
        assertEquals("{\"Mode\":\"CROSS_REGION\"}", updated.getAnalyticsConfig());
        // "If you omit ApplicationConfig from the request, all existing entries in the web ACL are retained."
        assertEquals(APPLICATION, updated.getApplicationConfig());
        assertEquals("{\"CurrencyMode\":\"REAL\"}", updated.getMonetizationConfig());
        assertEquals("{\"ALBLowReputationMode\":\"ALWAYS_ON\"}", updated.getOnSourceDDoSProtectionConfig());
    }

    @Test
    void settingsThatAreNotGivenAreNotStored() {
        WebAcl created = service.createWebAcl(new WebAcl(), "REGIONAL", "web", "us-east-1");

        assertNull(created.getAnalyticsConfig());
        assertNull(created.getApplicationConfig());
        assertNull(created.getMonetizationConfig());
        assertNull(created.getOnSourceDDoSProtectionConfig());
    }

    @Test
    void aRuleGroupKeepsItsMonetizationAndRefusesAnInvalidOne() {
        RuleGroup created = service.createRuleGroup(monetized(MONETIZATION), "REGIONAL", "group", "us-east-1");
        assertEquals(MONETIZATION, service.getRuleGroup("REGIONAL", created.getId(), "group").getMonetizationConfig());

        String invalid = "{\"CurrencyMode\":\"COINS\"}";
        assertThrows(AwsException.class,
                () -> service.createRuleGroup(monetized(invalid), "REGIONAL", "other", "us-east-1"));
        assertThrows(AwsException.class, () -> service.updateRuleGroup(monetized(invalid), "REGIONAL",
                created.getId(), "group", created.getLockToken()));
        assertEquals(MONETIZATION, service.getRuleGroup("REGIONAL", created.getId(), "group").getMonetizationConfig());

        service.updateRuleGroup(monetized(null), "REGIONAL", created.getId(), "group", created.getLockToken());
        assertNull(service.getRuleGroup("REGIONAL", created.getId(), "group").getMonetizationConfig());
    }

    private static RuleGroup monetized(String config) {
        RuleGroup group = new RuleGroup();
        group.setMonetizationConfig(config);
        return group;
    }

    @ParameterizedTest
    @MethodSource("invalidSettings")
    void invalidSettingsAreRefusedOnCreateAndNothingIsStored(WebAcl invalid) {
        AwsException error = assertThrows(AwsException.class,
                () -> service.createWebAcl(invalid, "REGIONAL", "web", "us-east-1"));

        assertEquals("WAFInvalidParameterException", error.getErrorCode());
        assertEquals(0, service.listWebAcls("REGIONAL").size());
    }

    @ParameterizedTest
    @MethodSource("invalidSettings")
    void invalidSettingsAreRefusedOnUpdateAndTheStoredOnesStay(WebAcl invalid) {
        WebAcl created = service.createWebAcl(settings(ANALYTICS, APPLICATION, MONETIZATION, ON_SOURCE),
                "REGIONAL", "web", "us-east-1");

        AwsException error = assertThrows(AwsException.class, () -> service.updateWebAcl(invalid, "REGIONAL",
                created.getId(), "web", created.getLockToken()));

        assertEquals("WAFInvalidParameterException", error.getErrorCode());
        WebAcl stored = service.getWebAcl("REGIONAL", created.getId(), "web");
        assertEquals(ANALYTICS, stored.getAnalyticsConfig());
        assertEquals(APPLICATION, stored.getApplicationConfig());
        assertEquals(created.getLockToken(), stored.getLockToken());
    }

    static Stream<Arguments> invalidSettings() {
        return Stream.of(
                Arguments.of(settings("{\"Mode\":\"SOMETIMES\"}", null, null, null)),
                Arguments.of(settings("{\"Mode\":5}", null, null, null)),
                Arguments.of(settings("not json", null, null, null)),
                Arguments.of(settings(null, null, null, "{\"ALBLowReputationMode\":\"NEVER\"}")),
                Arguments.of(settings(null, null, "{\"CurrencyMode\":\"GOLD\"}", null)),
                Arguments.of(settings(null, "{\"Attributes\":[]}", null, null)),
                Arguments.of(settings(null, "{}", null, null)),
                Arguments.of(settings(null, "{\"Attributes\":[{\"Name\":\"app\",\"Values\":[]}]}", null, null)),
                Arguments.of(settings(null, "{\"Attributes\":[{\"Name\":\"bad name\",\"Values\":[\"x\"]}]}",
                        null, null)),
                Arguments.of(settings(null, "{\"Attributes\":[{\"Name\":\"app\",\"Values\":[\"a b\"]}]}",
                        null, null)),
                Arguments.of(settings(null, "{\"Attributes\":[{\"Name\":\"" + "n".repeat(65)
                        + "\",\"Values\":[\"x\"]}]}", null, null)),
                Arguments.of(settings(null, "{\"Attributes\":[" + "{\"Name\":\"a\",\"Values\":[\"x\"]},".repeat(10)
                        + "{\"Name\":\"b\",\"Values\":[\"x\"]}]}", null, null)));
    }

    private static WebAcl settings(String analytics, String application, String monetization, String onSource) {
        WebAcl acl = new WebAcl();
        acl.setAnalyticsConfig(analytics);
        acl.setApplicationConfig(application);
        acl.setMonetizationConfig(monetization);
        acl.setOnSourceDDoSProtectionConfig(onSource);
        return acl;
    }
}
