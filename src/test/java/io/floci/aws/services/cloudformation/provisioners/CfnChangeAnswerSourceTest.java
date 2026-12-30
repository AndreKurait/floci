package io.floci.aws.services.cloudformation.provisioners;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The engine answers, once, whether a property of an update changed, including a value that moved
 * under the same template text (a resource the update replaced, an export, a dynamic reference). A
 * provisioner that skips a write on that answer is right for every such value. One that builds its own
 * answer, or compares the two templates' raw property nodes, is right only for what it checked, and
 * leaves an old role, policy or key in place while the stack says UPDATE_COMPLETE.
 *
 * <p>Scans every provisioner source, with no list of names, so a new provisioner is held to it too.
 * It is lexical, a guard on the common ways to go wrong: a value copied into a local first before it is
 * compared is not seen, and review has to catch that.
 */
class CfnChangeAnswerSourceTest {

    private static final Path PROVISIONERS = Path.of("src/main/java/io/floci/aws/services/cloudformation/provisioners");

    /**
     * Where an answer is made: the type that holds it, the context that derives one when the engine gave none, and the
     * dispatcher for an update of Cloud Control, which no stack's engine runs.
     */
    private static final List<String> ANSWER_MAKERS = List.of("PropertyChanges.java", "ProvisionContext.java",
            "CfnResourceDispatcher.java");

    private static final Pattern EQUALS_CALL = Pattern.compile("\\bequals\\(");

    /** The raw previous properties, read through simple calls, as the receiver the {@code equals} is called on. */
    private static final Pattern PRIOR_RECEIVER = Pattern.compile(
            "priorProperties\\(\\)(?:\\s*\\.\\s*\\w+\\((?:[^()]|\\([^()]*\\))*\\))*\\s*\\.\\s*$");

    private static final int RECEIVER_REACH = 160;

    @Test
    void noProvisionerBuildsItsOwnAnswerToWhatChanged() throws IOException {
        List<String> offenders = new ArrayList<>();
        for (Path source : provisionerSources()) {
            if (!ANSWER_MAKERS.contains(source.getFileName().toString()) && !ownAnswers(read(source)).isEmpty()) {
                offenders.add(source.getFileName().toString());
            }
        }
        assertEquals(List.of(), offenders, "ask ctx.changes(...) or ctx.writes(...) instead of building the answer");
    }

    @Test
    void noProvisionerComparesTheRawPriorPropertiesWithoutResolvingThem() throws IOException {
        List<String> offenders = new ArrayList<>();
        for (Path source : provisionerSources()) {
            for (String statement : rawPriorComparisons(read(source))) {
                offenders.add(source.getFileName() + ": " + statement);
            }
        }
        assertEquals(List.of(), offenders,
                "ask ctx.changes(...) whether a property changed, or resolve both sides: the prior with ctx.priorEngine(), "
                        + "or ctx.replacementEngine() where another value replaces the resource or is refused");
    }

    @Test
    void theScanSeesAnOwnAnswerAndAComparisonOfTheRawPriorNodes() {
        String own = "PropertyChanges changes = PropertyChanges.between(TYPE, true, prior, props);";
        String made = "return new PropertyChanges(Map.of());";
        String raw = "if (!Objects.equals(props.get(\"Key\"), ctx.priorProperties().get(\"Key\"))) { skip(); }";
        String split = "boolean same = props.get(\"A\")\n        .equals(ctx.priorProperties()\n        .get(\"A\"));";

        assertEquals(1, ownAnswers(own).size());
        assertEquals(1, ownAnswers(made).size());
        assertEquals(1, rawPriorComparisons(raw).size());
        assertEquals(1, rawPriorComparisons(split).size());
        assertEquals(1, rawPriorComparisons("if (ctx.priorProperties().get(\"A\").equals(props.get(\"A\"))) { skip(); }").size());
    }

    @Test
    void theScanLeavesTheQuestionToTheEngineAndAComparisonOfResolvedValues() {
        String asks = "if (ctx.changes(TYPE, props).kindOf(\"Key\") == Kind.UNCHANGED) { return; }";
        String resolved = "if (!Set.copyOf(declared).equals(Set.copyOf(resolveList(ctx.priorProperties(), \"K\", "
                + "ctx.priorEngine())))) { fail(); }";
        String replaces = "boolean moves = !zone.equals(resolve(ctx.priorProperties(), \"K\", "
                + "ctx.replacementEngine()));";
        String commented = "// PropertyChanges.between(TYPE, true, prior, props) is the engine's\n"
                + "/* Objects.equals(a, ctx.priorProperties()) */";
        String reads = "JsonNode prior = ctx.priorProperties(); return prior != null;";
        String other = "if (!ctx.priorPhysicalId().equals(arn) || !literal(ctx.priorProperties())) { skip(); }";

        assertEquals(0, ownAnswers(asks).size());
        assertEquals(0, rawPriorComparisons(asks).size());
        assertEquals(0, rawPriorComparisons(resolved).size());
        assertEquals(0, rawPriorComparisons(replaces).size());
        assertEquals(0, ownAnswers(commented).size());
        assertEquals(0, rawPriorComparisons(commented).size());
        assertEquals(0, rawPriorComparisons(reads).size());
        assertEquals(0, rawPriorComparisons(other).size());
    }

    /** The places the source builds an answer to what changed, instead of asking for the engine's. */
    static List<String> ownAnswers(String source) {
        String code = withoutComments(source);
        List<String> found = new ArrayList<>();
        for (String pattern : List.of("PropertyChanges.between(", "new PropertyChanges(", "new PropertyChange(")) {
            if (code.contains(pattern)) {
                found.add(pattern);
            }
        }
        return found;
    }

    /**
     * The {@code equals} calls that have the previous template's raw properties on either side, and do not
     * resolve that side with its own deployment's engine, or the one for what only another resource can have.
     */
    static List<String> rawPriorComparisons(String source) {
        String code = withoutComments(source);
        List<String> found = new ArrayList<>();
        Matcher call = EQUALS_CALL.matcher(code);
        while (call.find()) {
            int open = call.end() - 1;
            int close = closing(code, open);
            String arguments = code.substring(open, close + 1);
            String receiver = code.substring(Math.max(0, call.start() - RECEIVER_REACH), call.start());
            boolean readsRawPrior = arguments.contains("priorProperties()") || PRIOR_RECEIVER.matcher(receiver).find();
            if (readsRawPrior && !arguments.contains("priorEngine()") && !arguments.contains("replacementEngine()")) {
                found.add(code.substring(Math.max(0, call.start() - RECEIVER_REACH / 2), close + 1)
                        .strip().replaceAll("\\s+", " "));
            }
        }
        return found;
    }

    /** The index of the parenthesis that closes the one at {@code open}, skipping string literals. */
    private static int closing(String code, int open) {
        int depth = 0;
        boolean inString = false;
        for (int i = open; i < code.length(); i++) {
            char c = code.charAt(i);
            if (inString) {
                if (c == '\\') {
                    i++;
                } else if (c == '"') {
                    inString = false;
                }
            } else if (c == '"') {
                inString = true;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                return i;
            }
        }
        return code.length() - 1;
    }

    private static String withoutComments(String source) {
        return source.replaceAll("(?s)/\\*.*?\\*/", " ").replaceAll("//[^\\n]*", " ");
    }

    private static List<Path> provisionerSources() throws IOException {
        try (Stream<Path> sources = Files.list(PROVISIONERS)) {
            return sources.filter(source -> source.toString().endsWith(".java")).sorted().toList();
        }
    }

    private static String read(Path source) {
        try {
            return Files.readString(source);
        } catch (IOException e) {
            throw new AssertionError(source.toString(), e);
        }
    }
}
