package io.floci.aws.services.kms;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/** Internal condition names for cryptographic KMS grant constraints. */
public final class KmsGrantConditions {
    /**
     * Holds {@code true} when the request's encryption context gives one key, letter case aside, more than one pair.
     * An {@code EncryptionContextEquals} constraint is then not met: its keys match the request's without regard to
     * case, so the request has a pair more than the constraint.
     */
    public static final String REPEATED_KEY = "floci:kms:EncryptionContextKeyRepeated";

    private KmsGrantConditions() {
    }

    public static String encryptionContextKey(String key) {
        // Cryptographic grant constraint keys ignore case; values remain literal.
        return "floci:kms:EncryptionContext:" + HexFormat.of().formatHex(key.toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
    }

    /**
     * Puts the case-folded keys grant constraints are matched with ({@link #encryptionContextKey}) for the encryption
     * context pairs named {@code names}, each holding {@code valueOf} its name, null for a pair holding no string. A key
     * the request spells more than one way holds every spelling's value, in the request's order, so a constraint is
     * checked on each of them, not on whichever pair came last; such a request also holds {@link #REPEATED_KEY}.
     */
    public static void putEncryptionContext(Map<String, List<String>> conditions, Iterable<String> names,
                                            Function<String, String> valueOf) {
        Map<String, List<String>> folded = new LinkedHashMap<>();
        Set<String> seen = new HashSet<>();
        boolean repeated = false;
        for (String name : names) {
            String key = encryptionContextKey(name);
            repeated |= !seen.add(key);
            String value = valueOf.apply(name);
            if (value != null) {
                folded.computeIfAbsent(key, ignored -> new ArrayList<>()).add(value);
            }
        }
        folded.forEach((key, values) -> conditions.put(key, List.copyOf(values)));
        if (repeated) {
            conditions.put(REPEATED_KEY, List.of("true"));
        }
    }

    /**
     * Whether the encryption context {@code requested} meets the constraints {@code equals} and {@code subset}, either
     * null when the grant has none: it gives every constrained key, letter case aside, with the constrained value
     * ({@link #everySpellingHolds}), and for {@code equals} no other pair. "In a grant constraint, the key in each
     * key-value pair is not case sensitive, but the value is case sensitive" (the KMS API reference's
     * GrantConstraints), where the developer guide's "Using grant constraints" calls both an "exact, case-sensitive
     * match". The API reference is followed, as it sets the constraint apart from the case-sensitive match a decryption
     * needs.
     */
    static boolean met(Map<String, String> equals, Map<String, String> subset, Map<String, String> requested) {
        Set<String> given = foldedKeys(requested);
        return (subset == null || given.containsAll(foldedKeys(subset)) && everySpellingHolds(subset, requested))
                && (equals == null || equals.size() == requested.size() && given.equals(foldedKeys(equals))
                        && everySpellingHolds(equals, requested));
    }

    private static Set<String> foldedKeys(Map<String, String> pairs) {
        Set<String> keys = new HashSet<>();
        pairs.keySet().forEach(key -> keys.add(key.toLowerCase(Locale.ROOT)));
        return keys;
    }

    /**
     * Whether each pair of {@code requested} whose key is one of {@code constraint}'s, letter case aside, holds that
     * key's value: a constraint's keys match without regard to case, so a request spelling a constrained key a second
     * way with another value does not meet it, whichever spelling the constraint uses and in whatever order the pairs
     * come. A constraint whose own keys give one key two values is met by no request.
     */
    public static boolean everySpellingHolds(Map<?, ?> constraint, Map<String, String> requested) {
        for (Map.Entry<?, ?> pair : constraint.entrySet()) {
            String key = String.valueOf(pair.getKey()).toLowerCase(Locale.ROOT);
            String value = pair.getValue() == null ? null : String.valueOf(pair.getValue());
            for (Map.Entry<String, String> sent : requested.entrySet()) {
                if (sent.getKey() != null && key.equals(sent.getKey().toLowerCase(Locale.ROOT))
                        && !Objects.equals(value, sent.getValue())) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Whether the encryption context constraints {@code equals} and {@code subset}, either null when the grant has none,
     * give each key, letter case aside, one value. A grant constraint's keys match without regard to case ("in a grant
     * constraint, the key in each key-value pair is not case sensitive, but the value is case sensitive", the KMS API
     * reference's GrantConstraints), so constraints giving one key two values are met by no request
     * ({@link #everySpellingHolds}).
     */
    public static boolean foldsConsistently(Map<?, ?> equals, Map<?, ?> subset) {
        Map<String, String> folded = new HashMap<>();
        for (Map<?, ?> pairs : new Map<?, ?>[]{equals, subset}) {
            if (pairs == null) {
                continue;
            }
            for (Map.Entry<?, ?> pair : pairs.entrySet()) {
                String key = String.valueOf(pair.getKey()).toLowerCase(Locale.ROOT);
                String value = pair.getValue() == null ? null : String.valueOf(pair.getValue());
                if (folded.containsKey(key) && !Objects.equals(folded.get(key), value)) {
                    return false;
                }
                folded.put(key, value);
            }
        }
        return true;
    }
}
