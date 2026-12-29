package io.floci.aws.tools;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static java.util.Map.entry;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Keeps a missing authorizer from turning its check off. A class that is given an authorizer, or another bean that
 * decides access, requires it ({@code Objects.requireNonNull}) and never asks whether it has one: where a null, an
 * empty {@code Optional} or an unresolvable {@code Instance} stands for "not checked", one constructor that leaves the
 * authorizer out allows everything.
 *
 * <p>The deciding types are found by name, so a new one is covered as it is added. {@link #REFUSES_OR_DECIDES_NOTHING}
 * lists the reviewed exceptions, each with what happens without the bean. A new match fails: require the bean, and give
 * a test that is about something else {@link io.floci.aws.testing.AllowingAuthorizers}. Add an entry only for a branch
 * that refuses, or that decides no access.
 */
class AuthorizerNullGuardTest {

    private static final Path SOURCES = Path.of("src/main/java");

    /** Each main source file with its text, read once for the class: the checks would otherwise read the tree again. */
    private static Map<Path, String> mainFiles;

    @BeforeAll
    static void readSources() throws IOException {
        mainFiles = new TreeMap<>();
        try (Stream<Path> walked = Files.walk(SOURCES)) {
            for (Path file : walked.filter(path -> path.toString().endsWith(".java")).toList()) {
                mainFiles.put(file, Files.readString(file));
            }
        }
    }

    @AfterAll
    static void forgetSources() {
        mainFiles = null;
    }

    /** A type that decides access whatever it is annotated with. */
    private static final Pattern DECIDES =
            Pattern.compile("\\w*(?:Authorizer|EnforcementFilter|PolicyEvaluator|PassedRoleLookups)");
    /** A type that decides access where it is a bean; a record or model of such a name is data. */
    private static final Pattern DECIDES_AS_BEAN =
            Pattern.compile("\\w*(?:Access|Trust|ResourcePolicy|DeliveryRole|ExecutionRole|Verifier)");
    private static final Pattern BEAN = Pattern.compile("@(?:ApplicationScoped|Singleton|RequestScoped|Dependent)\\b");

    private static final String SECOND_LAYER = "a further check, over the required integrationAuthorizer's";
    private static final String REFUSES = "refuses under IAM enforcement";

    /** The fields and parameters compared with null, by class and name, and what happens where one is missing. */
    private static final Map<String, String> REFUSES_OR_DECIDES_NOTHING = Map.ofEntries(
            entry("ApiGatewayExecuteController.serviceCallAuthorizer", SECOND_LAYER),
            entry("ApiGatewayExecuteController.serviceRoleCallAuthorizer", SECOND_LAYER),
            entry("ApiGatewayExecuteController.callerCallAuthorizer", SECOND_LAYER),
            entry("WebSocketAuthorizerService.serviceCallAuthorizer", SECOND_LAYER),
            entry("WebSocketAuthorizerService.serviceRoleCallAuthorizer", SECOND_LAYER),
            entry("WebSocketIntegrationInvoker.serviceCallAuthorizer", SECOND_LAYER),
            entry("WebSocketIntegrationInvoker.serviceRoleCallAuthorizer", SECOND_LAYER),
            entry("WebSocketIntegrationInvoker.callerCallAuthorizer", SECOND_LAYER),
            entry("ApiGatewayIntegrationAuthorizer.roleAccess", REFUSES),
            entry("ApiGatewayIntegrationAuthorizer.roleCalls", "roleAccess decides by the role's stored policies"),
            entry("ExecuteApiResourcePolicy.callers", "refuses the legacy key"),
            entry("WebSocketHandler.sigV4Authorizer", "every signature counts as missing"),
            entry("WebSocketHandler.resourcePolicy", REFUSES),
            entry("ApsController.enforcement", "throws"),
            entry("AthenaService.enforcement", "marks credentials that are no forward access session"),
            entry("CognitoSesIdentityAccess.authorizer", "the injected constructor passes it; one built in a test checks no "
                    + "identity policy"),
            entry("EcsContainerManager.roleTrust", REFUSES),
            entry("EcsService.roleAuthorizer", "names a role's ARN here; the iam:PassRole check decides by it"),
            entry("Ec2Service.ebsKeys", "fails under IAM enforcement, and checks no key with it off"),
            entry("LambdaService.environmentKeys", "the injected constructor passes it; one built in a test checks no key"),
            entry("LambdaService.packageAccess", "refuses code in S3"),
            entry("EventBridgeV2DeliveryRole.queueKeys", REFUSES),
            entry("EventBridgeV2DeliveryRole.topicKeys", REFUSES),
            entry("NeptuneConnectionGate.dataAccess", "refuses the connection"),
            entry("S3Service.serviceCallAuthorizers", REFUSES),
            entry("S3Service.sqsKeyAuthorizers", REFUSES),
            entry("S3Service.snsKeyAuthorizers", REFUSES),
            entry("SchedulerExecutionRole.serviceRoles", REFUSES),
            entry("SchedulerExecutionRole.roleAccess", REFUSES),
            entry("SchedulerExecutionRole.deliveryStreamKeys", REFUSES),
            entry("SchedulerExecutionRole.queueKeys", REFUSES),
            entry("SchedulerExecutionRole.topicKeys", REFUSES),
            entry("AslExecutor.lambdaTaskAuthorizer", "names condition keys here; the check itself needs it"),
            entry("LambdaTaskAuthorizer.access", "names condition keys here; the check itself needs it"),
            entry("LambdaTaskAuthorizer.roleSessions", "the role's stored policies decide"));

    @Test
    void noAuthorizerIsComparedWithNull() {
        Map<String, Set<String>> sources = sources(path -> true);
        Set<String> types = decidingTypes();
        assertTrue(types.contains("ServiceCallAuthorizer") && types.contains("LambdaExecutionRoleTrust"),
                () -> "The deciding types are not found: " + types);

        Map<String, String> found = new TreeMap<>();
        for (Map.Entry<String, Set<String>> source : sources.entrySet()) {
            for (String text : source.getValue()) {
                comparedWithNull(text, types).forEach((name, line) -> found.put(source.getKey() + "." + name, line));
            }
        }

        Map<String, String> unexpected = new TreeMap<>(found);
        unexpected.keySet().removeAll(REFUSES_OR_DECIDES_NOTHING.keySet());
        assertEquals(Map.of(), unexpected, "Require the authorizer instead of asking whether there is one");
        Set<String> stale = new TreeSet<>(REFUSES_OR_DECIDES_NOTHING.keySet());
        stale.removeAll(found.keySet());
        assertEquals(Set.of(), stale, "No longer compared with null: remove the entry");
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "private final KeyAuthorizer keys; boolean may() { return keys == null || keys.allows(); }",
        "private final KeyAuthorizer keys; boolean may() { return this.keys != null; }",
        "private final KeyAuthorizer keys; boolean may() { return null == keys; }",
        "@Inject Instance<KeyAuthorizer> keys; boolean may() { return !keys.isResolvable(); }",
        "@Inject jakarta.enterprise.inject.Instance<KeyAuthorizer> keys; "
                + "boolean may() { return keys.isUnsatisfied(); }",
        "void check(Optional<KeyAuthorizer> keys) { keys.ifPresent(KeyAuthorizer::require); }",
        "void check(String key, KeyAuthorizer keys) { Optional.ofNullable(keys).ifPresent(KeyAuthorizer::require); }",
        "KeyAuthorizer keys;\n// keys are optional\nboolean may() { return keys\n        == null; }"})
    void findsEachWayToAskForAMissingAuthorizer(String source) {
        assertEquals(Set.of("keys"), comparedWithNull(source, Set.of("KeyAuthorizer")).keySet());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "KeyAuthorizer keys; boolean may() { return Objects.requireNonNull(keys).allows(); }",
        "KeyAuthorizer keys; boolean may(Request request) { return request.keys == null; }",
        "KeyAuthorizer keys; // keys == null checks nothing\n",
        "KeyAuthorizer keys; String text = \"keys == null\";",
        "KeyAuthorizerSettings keys; boolean may() { return keys == null; }"})
    void leavesOtherComparisonsAlone(String source) {
        assertEquals(Map.of(), comparedWithNull(source, Set.of("KeyAuthorizer")));
    }

    /** Each variable of a deciding type {@code source} asks for the absence of, with the line that asks first. */
    private static Map<String, String> comparedWithNull(String source, Set<String> types) {
        Map<String, String> compared = new TreeMap<>();
        // A declaration names one of the types, and stripping comments and literals never makes a name out of two
        // pieces, so a source that names none of them has nothing to find.
        if (types.stream().noneMatch(source::contains)) {
            return compared;
        }
        String code = withoutCommentsAndStrings(source);
        String type = "(?:" + alternatives(types) + ")";
        Matcher declared = Pattern.compile("\\b" + type + ">?\\s+(\\w+)\\s*[;,)=]").matcher(code);
        Set<String> names = declared.results().map(match -> match.group(1)).collect(Collectors.toSet());
        if (names.isEmpty()) {
            return compared;
        }
        String name = "(?<![\\w.])(?:this\\s*\\.\\s*)?(" + alternatives(names) + ")";
        Matcher asked = Pattern.compile(name + "\\s*[=!]=\\s*null\\b"
                + "|\\bnull\\s*[=!]=\\s*(?:this\\s*\\.\\s*)?(" + alternatives(names) + ")\\b(?!\\s*[.(])"
                + "|" + name + "\\s*\\.\\s*(?:isResolvable|isUnsatisfied|isPresent|isEmpty|ifPresent|ifPresentOrElse"
                + "|map|orElse|orElseGet)\\s*\\("
                + "|\\b(?:ofNullable|isNull|nonNull|requireNonNullElse|requireNonNullElseGet)\\(\\s*("
                + alternatives(names) + ")\\s*[,)]").matcher(code);
        while (asked.find()) {
            String found = Stream.of(1, 2, 3, 4).map(asked::group).filter(group -> group != null).findFirst()
                    .orElseThrow();
            int start = code.lastIndexOf('\n', asked.start()) + 1;
            int end = code.indexOf('\n', asked.end());
            compared.putIfAbsent(found, code.substring(start, end < 0 ? code.length() : end).strip());
        }
        return compared;
    }

    /** The code of {@code source} without its comments, and with its string and character literals emptied. */
    private static String withoutCommentsAndStrings(String source) {
        return Pattern.compile("(?s)/\\*.*?\\*/|//[^\\n]*"
                + "|\"\"\".*?\"\"\"|\"(?:\\\\.|[^\"\\\\\\n])*\"|'(?:\\\\.|[^'\\\\\\n])+'")
                .matcher(source).replaceAll(match -> match.group().startsWith("/") ? " " : "\"\"");
    }

    private static String alternatives(Set<String> names) {
        return names.stream().sorted(Comparator.comparing(String::length).reversed()).map(Pattern::quote)
                .collect(Collectors.joining("|"));
    }

    private static Set<String> decidingTypes() {
        Set<String> types = new TreeSet<>();
        for (Map.Entry<String, Set<String>> source : sources(path -> !path.toString().contains("/model/")).entrySet()) {
            if (DECIDES.matcher(source.getKey()).matches() || DECIDES_AS_BEAN.matcher(source.getKey()).matches()
                    && source.getValue().stream().anyMatch(text -> BEAN.matcher(text).find())) {
                types.add(source.getKey());
            }
        }
        return types;
    }

    /** The text of each source by its class; classes of one name in several packages are kept together. */
    private static Map<String, Set<String>> sources(Predicate<Path> wanted) {
        Map<String, Set<String>> sources = new TreeMap<>();
        mainFiles.forEach((file, text) -> {
            if (wanted.test(file)) {
                String name = file.getFileName().toString().replace(".java", "");
                sources.computeIfAbsent(name, key -> new TreeSet<>()).add(text);
            }
        });
        return sources;
    }
}
