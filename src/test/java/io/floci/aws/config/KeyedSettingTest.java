package io.floci.aws.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class KeyedSettingTest {

    private static final String FORM = "ACCOUNT/REGION/TABLE";

    @Test
    void eachEntryGivesItsKeyAValue() {
        assertEquals(Map.of("111111111111/eu-west-1/orders", "2024-01-04T12:39:11.252", "111111111111/eu-west-1/users", "a=b"),
                KeyedSetting.parse("floci.example", FORM, List.of("111111111111/eu-west-1/orders=2024-01-04T12:39:11.252",
                        " 111111111111/eu-west-1/users=a=b ")));
        assertEquals(Map.of(), KeyedSetting.parse("floci.example", FORM, List.of()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "111111111111/eu-west-1/orders", "111111111111/eu-west-1/orders=", "eu-west-1/orders=label",
            "111111111111//orders=label", "111111111111/eu-west-1/orders/more=label"})
    void anEntryOfAnotherFormIsRefusedByName(String entry) {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> KeyedSetting.parse("floci.example", FORM, List.of(entry)));
        assertEquals("floci.example takes ACCOUNT/REGION/TABLE=VALUE entries, not '" + entry + "'", refused.getMessage());
    }
}
