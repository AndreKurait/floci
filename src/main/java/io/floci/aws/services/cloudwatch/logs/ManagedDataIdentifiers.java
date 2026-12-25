package io.floci.aws.services.cloudwatch.logs;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * The managed data identifiers a data protection policy may name, by ID, with the forms of the data Floci detects:
 * none for one it accepts and detects nothing for. AWS publishes the identifiers and their keywords, but not how it
 * recognizes the data ("by using machine learning and pattern matching"), so the forms are Floci's own.
 */
final class ManagedDataIdentifiers {

    private static final String RESOURCE_NAME = "cloudwatchlogs/data-identifiers.tsv";
    private static final String NONE = "-";
    private static final BigInteger IBAN_MODULUS = BigInteger.valueOf(97);

    /** The numbers that start a card of one of the brands the CloudWatch Logs User Guide lists. */
    private static final Pattern CARD_PREFIX = Pattern.compile("(?:4|5[1-5]|5019|222[1-9]|22[3-9]|2[3-6]|27[01]|2720"
            + "|3[47]|30[0-59]|3[689]|352[89]|35[3-8]|6011|62|64[4-9]|65)\\d*");

    /** "CloudWatch Logs doesn't report occurrences of the following sequences, ... reserved for public testing". */
    private static final Set<String> TEST_CARDS = Set.of("122000000000003", "2222405343248877", "2222990905257051",
            "2223007648726984", "2223577120017656", "30569309025904", "34343434343434", "3528000700000000",
            "3530111333300000", "3566002020360505", "36148900647913", "36700102000000", "371449635398431",
            "378282246310005", "378734493671000", "38520000023237", "4012888888881881", "4111111111111111",
            "4222222222222", "4444333322221111", "4462030000000000", "4484070000000000", "4911830000000",
            "4917300800000000", "4917610000000000", "4917610000000000003", "5019717010103742", "5105105105105100",
            "5111010030175156", "5185540810000019", "5200828282828210", "5204230080000017", "5204740009900014",
            "5420923878724339", "5454545454545454", "5455330760000018", "5506900490000436", "5506900490000444",
            "5506900510000234", "5506920809243667", "5506922400634930", "5506927427317625", "5553042241984105",
            "5555553753048194", "5555555555554444", "5610591081018250", "6011000990139424", "6011000400000000",
            "6011111111111117", "630490017740292441", "630495060000000000", "6331101999990016", "6759649826438453",
            "6799990100000000019", "76009244561");

    private static final Map<String, List<SensitiveDataPattern>> IDENTIFIERS = load();

    private ManagedDataIdentifiers() {
    }

    static boolean contains(String id) {
        return IDENTIFIERS.containsKey(id);
    }

    /** The forms detected of the identifier's data, none for one Floci only accepts. */
    static List<SensitiveDataPattern> patterns(String id) {
        return IDENTIFIERS.getOrDefault(id, List.of());
    }

    private static Map<String, List<SensitiveDataPattern>> load() {
        Map<String, List<SensitiveDataPattern>> identifiers = new LinkedHashMap<>();
        for (String line : text().lines().toList()) {
            if (line.isBlank() || line.startsWith("#")) {
                continue;
            }
            String[] columns = line.split("\t");
            List<SensitiveDataPattern> patterns = identifiers.computeIfAbsent(columns[0], id -> new ArrayList<>());
            if (columns.length > 1) {
                if (columns.length != 4) {
                    throw new IllegalStateException(RESOURCE_NAME + " has a malformed row for " + columns[0]);
                }
                patterns.add(SensitiveDataPattern.managed(columns[2],
                        NONE.equals(columns[3]) ? List.of() : List.of(columns[3].split(";")), check(columns[1])));
            }
        }
        identifiers.replaceAll((id, patterns) -> List.copyOf(patterns));
        return Map.copyOf(identifiers);
    }

    private static String text() {
        try (InputStream in = Thread.currentThread().getContextClassLoader().getResourceAsStream(RESOURCE_NAME)) {
            if (in == null) {
                throw new IllegalStateException(RESOURCE_NAME + " is not on the classpath");
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static Predicate<String> check(String name) {
        return switch (name) {
            case NONE -> value -> true;
            case "card" -> ManagedDataIdentifiers::isCard;
            case "iban" -> ManagedDataIdentifiers::isIban;
            default -> throw new IllegalStateException(RESOURCE_NAME + " names the unknown check " + name);
        };
    }

    /** "a 13–19 digit sequence that adheres to the Luhn check formula, and uses a standard card number prefix". */
    private static boolean isCard(String value) {
        String digits = value.replace(" ", "").replace("-", "");
        int sum = 0;
        for (int i = 0; i < digits.length(); i++) {
            int digit = digits.charAt(digits.length() - 1 - i) - '0';
            int doubled = i % 2 == 0 ? digit : 2 * digit;
            sum += doubled > 9 ? doubled - 9 : doubled;
        }
        return digits.length() >= 13 && digits.length() <= 19 && sum % 10 == 0 && CARD_PREFIX.matcher(digits).matches()
                && !TEST_CARDS.contains(digits);
    }

    /** The check digits of ISO 13616: with its first four characters last and letters as numbers, 1 modulo 97. */
    private static boolean isIban(String value) {
        String compact = value.replace(" ", "");
        StringBuilder digits = new StringBuilder();
        for (char c : (compact.substring(4) + compact.substring(0, 4)).toCharArray()) {
            digits.append(Character.digit(c, 36));
        }
        return new BigInteger(digits.toString()).mod(IBAN_MODULUS).equals(BigInteger.ONE);
    }
}
