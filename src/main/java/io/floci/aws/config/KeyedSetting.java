package io.floci.aws.config;

import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** A setting that gives single resources a value of their own, as a list of {@code KEY=VALUE} entries. */
public final class KeyedSetting {

    private KeyedSetting() {
    }

    /**
     * The values by key.
     *
     * @param keyForm what a key consists of, such as {@code ACCOUNT/REGION/TABLE}
     */
    public static Map<String, String> parse(String setting, String keyForm, List<String> entries) {
        int parts = keyForm.split("/").length;
        Map<String, String> values = new HashMap<>();
        for (String entry : entries) {
            String[] sides = entry.strip().split("=", 2);
            String[] key = sides[0].split("/", -1);
            if (sides.length < 2 || sides[1].isBlank() || key.length != parts || Arrays.stream(key).anyMatch(String::isBlank)) {
                throw new IllegalArgumentException(setting + " takes " + keyForm + "=VALUE entries, not '" + entry + "'");
            }
            values.put(sides[0], sides[1]);
        }
        return Map.copyOf(values);
    }
}
