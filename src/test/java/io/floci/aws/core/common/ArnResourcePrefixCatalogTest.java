package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Shape rules for the category-owned ARN resource-prefix enums.
 *
 * <p>Every enum that {@code implements ArnResourcePrefix} owns the resource kinds of one service
 * category. This catalog does not decide which category owns a kind; it keeps every owner usable
 * by the shared helpers: a prefix is a plain kind word closed by {@code /} or {@code :},
 * {@link ArnResourcePrefix#stem()} names the kind uniquely within its enum, and
 * {@link ArnResourcePrefix#forStem} finds the constant again. Enums are discovered by walking
 * {@code src/main/java}, so a new owner is checked without registering it here.
 *
 * <p>This covers only enums that implement {@code ArnResourcePrefix}. Prefixes carried as data
 * (the generated tables under {@code src/main/resources/aws}), parsed ARNs re-minted by their
 * stored resource, and kinds reached through reflection are outside it.
 */
class ArnResourcePrefixCatalogTest {

    private static final Path MAIN_SOURCE_ROOT = Path.of("src/main/java");
    private static final Pattern OWNER = Pattern.compile(
            "\\benum\\s+(\\w+)\\s+implements\\s+[^{]*\\bArnResourcePrefix\\b");
    private static final Pattern PACKAGE = Pattern.compile("^package\\s+([\\w.]+);", Pattern.MULTILINE);

    /**
     * Kinds that AWS spells without a closing separator. Each entry is deliberate: the IAM
     * account root is the whole resource "root", the WebSocket connections path ends at the
     * {@code @connections} segment, and the proxy target group id is a name stem.
     */
    private static final Set<String> NO_CLOSING_SEPARATOR = Set.of(
            "IamResourceType.ROOT",
            "ExecuteApiResourceType.CONNECTIONS",
            "RdsResourceType.DB_PROXY_TARGET_GROUP");

    /** The walk must find the catalog; a count this low means discovery silently broke. */
    private static final int MINIMUM_OWNERS = 120;

    @Test
    void everyOwnerPrefixIsAPlainKindClosedBySeparator() throws Exception {
        List<String> offenders = new ArrayList<>();
        for (Class<?> owner : owners()) {
            checkShape(owner, offenders);
        }
        assertTrue(offenders.isEmpty(), "ARN prefix shape offenders: " + offenders);
    }

    @Test
    void everyStemIsUniqueWithinItsOwnerAndFoundAgainByForStem() throws Exception {
        List<String> offenders = new ArrayList<>();
        for (Class<?> owner : owners()) {
            checkStems(owner, offenders);
        }
        assertTrue(offenders.isEmpty(), "ARN stem offenders: " + offenders);
    }

    @Test
    void forStemAnswersNullForAnUnknownKind() throws Exception {
        for (Class<?> owner : owners()) {
            assertNull(lookup(owner, "no-such-kind-" + owner.getSimpleName()), owner.getSimpleName());
        }
    }

    @Test
    void discoveryFindsTheWholeCatalog() throws Exception {
        List<Class<?>> owners = owners();
        assertTrue(owners.size() >= MINIMUM_OWNERS,
                "found only " + owners.size() + " ArnResourcePrefix enums; discovery is broken");
        for (Class<?> owner : owners) {
            assertNotNull(owner.getEnumConstants(), owner.getName());
            assertTrue(owner.getEnumConstants().length > 0, owner.getName() + " has no constants");
        }
    }

    private static <E extends Enum<E> & ArnResourcePrefix> void inspectShape(Class<E> owner, List<String> offenders) {
        for (E constant : owner.getEnumConstants()) {
            String name = owner.getSimpleName() + "." + constant.name();
            String prefix = constant.prefix();
            if (prefix == null || prefix.isBlank()) {
                offenders.add(name + " has no prefix");
                continue;
            }
            if (!prefix.equals(prefix.strip()) || prefix.chars().anyMatch(Character::isWhitespace)) {
                offenders.add(name + " contains whitespace: '" + prefix + "'");
            }
            if (prefix.startsWith("arn:") || prefix.contains("::")) {
                offenders.add(name + " looks like a whole ARN or has an empty segment: '" + prefix + "'");
            }
            boolean closed = prefix.endsWith("/") || prefix.endsWith(":");
            if (!closed && !NO_CLOSING_SEPARATOR.contains(name)) {
                offenders.add(name + " is not closed by / or : and is not a listed exception: '" + prefix + "'");
            }
            if (closed && NO_CLOSING_SEPARATOR.contains(name)) {
                offenders.add(name + " is listed as unclosed but is closed; remove it from the exceptions");
            }
        }
    }

    private static <E extends Enum<E> & ArnResourcePrefix> void inspectStems(Class<E> owner, List<String> offenders) {
        Set<String> stems = new HashSet<>();
        for (E constant : owner.getEnumConstants()) {
            String name = owner.getSimpleName() + "." + constant.name();
            String stem = constant.stem();
            if (stem.isEmpty()) {
                offenders.add(name + " has an empty stem");
            } else if (!stems.add(stem)) {
                offenders.add(name + " repeats the stem '" + stem + "' within " + owner.getSimpleName());
            }
            if (ArnResourcePrefix.forStem(owner.getEnumConstants(), stem) != constant) {
                offenders.add(name + " is not found again by forStem('" + stem + "')");
            }
            if (!(constant.prefix() + "id").equals(constant.resource("id"))) {
                offenders.add(name + " resource(id) is not prefix + id");
            }
        }
    }

    private static <E extends Enum<E> & ArnResourcePrefix> E find(Class<E> owner, String stem) {
        return ArnResourcePrefix.forStem(owner.getEnumConstants(), stem);
    }

    // The owners are discovered by name, so the enum type is only known as a raw Class here.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void checkShape(Class<?> owner, List<String> offenders) {
        inspectShape((Class) owner, offenders);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static void checkStems(Class<?> owner, List<String> offenders) {
        inspectStems((Class) owner, offenders);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Object lookup(Class<?> owner, String stem) {
        return find((Class) owner, stem);
    }

    private static List<Class<?>> owners() throws IOException, ClassNotFoundException {
        List<Path> sources;
        try (Stream<Path> walk = Files.walk(MAIN_SOURCE_ROOT)) {
            sources = walk.filter(p -> p.toString().endsWith(".java")).sorted().toList();
        }
        List<Class<?>> owners = new ArrayList<>();
        for (Path source : sources) {
            String text = Files.readString(source);
            Matcher owner = OWNER.matcher(text);
            if (!owner.find()) {
                continue;
            }
            Matcher pkg = PACKAGE.matcher(text);
            assertTrue(pkg.find(), source + " has no package declaration");
            Class<?> type = Class.forName(pkg.group(1) + "." + owner.group(1));
            assertTrue(type.isEnum() && ArnResourcePrefix.class.isAssignableFrom(type), type.getName());
            owners.add(type);
        }
        return owners;
    }
}
