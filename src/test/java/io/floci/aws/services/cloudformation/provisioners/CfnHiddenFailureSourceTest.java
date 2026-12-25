package io.floci.aws.services.cloudformation.provisioners;

import com.sun.source.tree.CatchTree;
import com.sun.source.tree.CompilationUnitTree;
import com.sun.source.tree.ExpressionStatementTree;
import com.sun.source.tree.IdentifierTree;
import com.sun.source.tree.MemberSelectTree;
import com.sun.source.tree.MethodInvocationTree;
import com.sun.source.tree.MethodTree;
import com.sun.source.tree.StatementTree;
import com.sun.source.tree.Tree;
import com.sun.source.util.JavacTask;
import com.sun.source.util.TreePath;
import com.sun.source.util.TreePathScanner;
import com.sun.source.util.TreeScanner;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.tools.JavaCompiler;
import javax.tools.JavaFileObject;
import javax.tools.SimpleJavaFileObject;
import javax.tools.ToolProvider;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A provisioner that undoes its own failed update, and of which that is refused, has to tell the stack, or the rollback
 * ends in UPDATE_ROLLBACK_COMPLETE with the resource still changed. {@link CfnRollback#leaveUndo} does so. This scans
 * every provisioner for the places that catch a failure and only log it, or only attach it to another one. Those that
 * are right are in {@code hidden-failures.tsv} with the reason.
 *
 * <p>It is lexical, as {@link CfnChangeAnswerSourceTest} is: a failure answered with a return value is the caller's.
 */
class CfnHiddenFailureSourceTest {

    private static final Path PROVISIONERS = Path.of("src/main/java/io/floci/aws/services/cloudformation/provisioners");
    private static final Path KNOWN = Path.of("src/test/resources/cloudformation/hidden-failures.tsv");

    /**
     * What tells the stack: the rollback tries the undo again and reports it, a cleanup deletes what is left, or an
     * event names what stays.
     */
    private static final Set<String> TELLS = Set.of("leaveUndo", "oweUndo", "couldNotUndo", "undoFailed", "report",
            "recordOrphan", "UPDATE_ROLLBACK_FAILURE_ATTR", "ROLLBACK_OWNED_ATTR");

    /** Thrown for a text that is no number or JSON, and never for a request. */
    private static final Set<String> UNREADABLE = Set.of("JacksonException", "NumberFormatException");

    @Test
    void aProvisionerTellsTheStackWhatItCouldNotUndo() throws IOException {
        Set<String> hidden = new TreeSet<>();
        try (Stream<Path> sources = Files.list(PROVISIONERS)) {
            for (Path source : sources.filter(path -> path.toString().endsWith(".java")).toList()) {
                String name = source.getFileName().toString().replace(".java", "");
                hiddenFailures(Files.readString(source)).forEach(method -> hidden.add(name + "." + method));
            }
        }
        Set<String> known = Files.readAllLines(KNOWN).stream().filter(line -> !line.startsWith("#"))
                .map(line -> line.split("\t")[0]).collect(Collectors.toCollection(TreeSet::new));

        assertEquals(known, hidden, "call CfnRollback.leaveUndo, or give the reason in " + KNOWN);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "LOG.warnv(e, \"Could not restore {0}\", id);",
        "failure.addSuppressed(e);",
        "// best effort",
        "if (failure != e) { failure.addSuppressed(e); } LOG.warn(\"no\");"})
    void theScanSeesAFailureThatIsNotTold(String handler) {
        assertEquals(List.of("undo"), hiddenFailures(undo(handler)));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "failure.addSuppressed(e); throw failure;",
        "CfnRollback.leaveUndo(r, failure, e);",
        "failure.addSuppressed(e); ProvisionContext.report(progress, id, \"DELETE_FAILED\", e.getMessage());",
        "failure.addSuppressed(e); r.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, e.getMessage());",
        "LOG.warnv(e, \"Could not restore {0}\", id); return false;"})
    void theScanLeavesAFailureThatIsTold(String handler) {
        assertEquals(List.of(), hiddenFailures(undo(handler)));
    }

    @Test
    void theScanSeesAnAnswerOfAnUndoThatNobodyReads() {
        String call = "CfnRollback.attemptIamCleanup(failure, \"undo\", () -> restore(id))";
        assertEquals(List.of("undo"), hiddenFailures("class A { void undo() { " + call + "; } }"));
        assertEquals(List.of(), hiddenFailures("class A { void undo() { boolean done = " + call + "; } }"));
    }

    private static String undo(String handler) {
        return "class A { boolean undo() { try { restore(id); return true; } catch (RuntimeException e) {\n" + handler
                + "\n} } }";
    }

    /** The methods with a place that hides a failure, each once. */
    private static List<String> hiddenFailures(String source) {
        Set<String> methods = new TreeSet<>();
        new TreePathScanner<Void, Void>() {
            @Override
            public Void visitCatch(CatchTree handler, Void unused) {
                if (hides(handler)) {
                    methods.add(method(getCurrentPath()));
                }
                return super.visitCatch(handler, unused);
            }

            @Override
            public Void visitExpressionStatement(ExpressionStatementTree statement, Void unused) {
                if (statement.getExpression() instanceof MethodInvocationTree call
                        && "attemptIamCleanup".equals(name(call.getMethodSelect()))) {
                    methods.add(method(getCurrentPath()));
                }
                return super.visitExpressionStatement(statement, unused);
            }
        }.scan(parse(source), null);
        return List.copyOf(methods);
    }

    private static boolean hides(CatchTree handler) {
        Set<String> names = new HashSet<>();
        Set<Tree.Kind> kinds = new HashSet<>();
        new TreeScanner<Void, Void>() {
            @Override
            public Void scan(Tree tree, Void unused) {
                if (tree != null) {
                    kinds.add(tree.getKind());
                    names.add(name(tree));
                }
                return super.scan(tree, unused);
            }
        }.scan(handler.getBlock(), null);
        if (kinds.contains(Tree.Kind.THROW) || kinds.contains(Tree.Kind.RETURN)
                || names.stream().anyMatch(TELLS::contains)) {
            return false;
        }
        return names.contains("addSuppressed") || !UNREADABLE.contains(name(handler.getParameter().getType()))
                && handler.getBlock().getStatements().stream().allMatch(CfnHiddenFailureSourceTest::logs);
    }

    private static boolean logs(StatementTree statement) {
        return statement instanceof ExpressionStatementTree expression
                && expression.getExpression() instanceof MethodInvocationTree call
                && call.getMethodSelect() instanceof MemberSelectTree method
                && "LOG".equals(name(method.getExpression()));
    }

    private static String name(Tree tree) {
        return tree instanceof IdentifierTree identifier ? identifier.getName().toString()
                : tree instanceof MemberSelectTree member ? member.getIdentifier().toString() : "";
    }

    private static String method(TreePath path) {
        TreePath at = path;
        while (at != null && !(at.getLeaf() instanceof MethodTree)) {
            at = at.getParentPath();
        }
        return at == null ? "" : ((MethodTree) at.getLeaf()).getName().toString();
    }

    private static CompilationUnitTree parse(String source) {
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        JavaFileObject file = new SimpleJavaFileObject(URI.create("string:///A.java"), JavaFileObject.Kind.SOURCE) {
            @Override
            public CharSequence getCharContent(boolean ignoreEncodingErrors) {
                return source;
            }
        };
        try {
            JavacTask task = (JavacTask) compiler.getTask(null, null, null, null, null, List.of(file));
            return task.parse().iterator().next();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }
}
