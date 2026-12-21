package io.floci.aws.services.neptune.proxy;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import org.apache.tinkerpop.gremlin.process.computer.GraphComputer;
import org.apache.tinkerpop.gremlin.process.traversal.Bytecode;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.GraphTraversalSource;
import org.apache.tinkerpop.gremlin.process.traversal.dsl.graph.__;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.TraversalStrategyProxy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.decoration.OptionsStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.decoration.SubgraphStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.verification.ReadOnlyStrategy;
import org.apache.tinkerpop.gremlin.structure.util.empty.EmptyGraph;
import org.apache.tinkerpop.gremlin.util.MessageSerializer;
import org.apache.tinkerpop.gremlin.util.function.Lambda;
import org.apache.tinkerpop.gremlin.util.message.RequestMessage;
import org.apache.tinkerpop.gremlin.util.message.ResponseMessage;
import org.apache.tinkerpop.gremlin.util.message.ResponseStatusCode;
import org.apache.tinkerpop.gremlin.util.ser.GraphBinaryMessageSerializerV1;
import org.apache.tinkerpop.gremlin.util.ser.GraphSONMessageSerializerV3;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class GremlinRequestGuardTest {

    private static final String GRAPH_BINARY = "application/vnd.graphbinary-v1.0";
    private static final String GRAPHSON = "application/vnd.gremlin-v3.0+json";
    static final AtomicBoolean CANARY_INITIALIZED = new AtomicBoolean();

    private final GremlinRequestGuard guard = new GremlinRequestGuard();
    private final GraphBinaryMessageSerializerV1 graphBinary = new GraphBinaryMessageSerializerV1();
    private final GraphSONMessageSerializerV3 graphSon = new GraphSONMessageSerializerV3();
    private final GraphTraversalSource g = EmptyGraph.instance().traversal();

    @Test
    void aGraphBinaryScriptGoesOnAsGremlinLangWithItsBindings() throws Exception {
        RequestMessage request = eval("g.V().has('name', n).count()", Map.of("n", "here"));

        RequestMessage forwarded = forwarded(graphBinary, guard.check(message(graphBinary, request)), GRAPH_BINARY);

        assertEquals(request.getRequestId(), forwarded.getRequestId());
        assertEquals("eval", forwarded.getOp());
        assertEquals("gremlin-lang", forwarded.getArgs().get("language"));
        assertEquals("g.V().has('name', n).count()", forwarded.getArgs().get("gremlin"));
        assertEquals(Map.of("n", "here"), forwarded.getArgs().get("bindings"));
    }

    @Test
    void aGraphSonScriptGoesOnAsGremlinLangInTheFormatTheClientNamed() throws Exception {
        byte[] message = withMimeType(message(graphSon, eval("g.V().count()", Map.of())), "application/json");

        RequestMessage forwarded = forwarded(graphSon, guard.check(message), "application/json");

        assertEquals("gremlin-lang", forwarded.getArgs().get("language"));
    }

    @Test
    void aScriptInASessionGoesOnAsGremlinLang() throws Exception {
        RequestMessage request = RequestMessage.build("eval").processor("session")
                .addArg("session", "6457a3bb-0fe4-4b2e-b8e8-0e1f5b1bd8a0")
                .addArg("gremlin", "g.addV('person').property('name','kept').count()").create();

        RequestMessage forwarded = forwarded(graphBinary, guard.check(message(graphBinary, request)), GRAPH_BINARY);

        assertEquals("session", forwarded.getProcessor());
        assertEquals("gremlin-lang", forwarded.getArgs().get("language"));
    }

    @Test
    void aScriptIsParsedNeverRunSoItsTerminalStepsRunOnlyOnTheServer(@TempDir Path folder) throws Exception {
        Path written = folder.resolve("written.json");

        assertInstanceOf(GremlinRequestGuard.Forward.class, guard.check(message(graphBinary,
                eval("g.inject(g.V().toList()).iterate()", Map.of()))));
        GremlinRequestGuard.Verdict io = guard.check(message(graphBinary,
                eval("g.io('" + written + "').write().iterate()", Map.of())));

        assertRefusedWith(graphBinary, io, "its script calls io()");
        assertFalse(Files.exists(written), "the proxy ran none of the script");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "'id'.execute().text",
            "g.V().map{ it.get() }",
            "def x = 1; g.V(x)",
            "new java.net.Socket('10.0.0.2', 8182).withCloseable { true }",
            "g.V().filter(Lambda.predicate('true'))",
            "System.exit(0)"})
    void aScriptThatIsNotGremlinLangIsRefusedWithAnErrorTheDriverReports(String script) throws Exception {
        RequestMessage request = eval(script, Map.of());

        ResponseMessage reply = assertRefusedWith(graphBinary, guard.check(message(graphBinary, request)),
                "its script is not gremlin-lang");

        assertEquals(request.getRequestId(), reply.getRequestId());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "g.io('/etc/passwd').read().iterate()",
            "g.call('tinker.search', ['search': 'x'])",
            "g.V().call('tinker.degree.centrality')",
            "g.withStrategies(new SubgraphStrategy(vertices: __.has('name', 'x'))).V()",
            "g.inject(g.io('/tmp/x').write().toList())"})
    void aGremlinLangScriptThatReachesPastTheGraphIsRefused(String script) throws Exception {
        assertRefusedWith(graphBinary, guard.check(message(graphBinary, eval(script, Map.of()))),
                "its script calls");
    }

    @Test
    void aRefusedStepsNameInsideAStringIsJustAString() throws Exception {
        RequestMessage forwarded = forwarded(graphBinary, guard.check(message(graphBinary,
                eval("g.addE('call').property('io', 'read').property('withStrategies', 'write')", Map.of()))),
                GRAPH_BINARY);

        assertEquals("gremlin-lang", forwarded.getArgs().get("language"));
    }

    @Test
    void aTraversalGoesOnAsItCame() throws Exception {
        Bytecode bytecode = g.V().has("name", P.within("a", "b")).out("knows").limit(2).values("name")
                .asAdmin().getBytecode();

        for (MessageSerializer<?> serializer : List.of(graphBinary, graphSon)) {
            RequestMessage forwarded = forwarded(serializer, guard.check(message(serializer, bytecode(bytecode))),
                    serializer.mimeTypesSupported()[0]);
            assertEquals(bytecode, forwarded.getArgs().get("gremlin"), serializer.getClass().getSimpleName());
        }
    }

    @Test
    void aTraversalsWithOptionsGoOnAsTheOptionsStrategyTheServerLoads() throws Exception {
        Bytecode bytecode = g.with("evaluationTimeout", 500L).V().asAdmin().getBytecode();

        for (MessageSerializer<?> serializer : List.of(graphBinary, graphSon)) {
            RequestMessage forwarded = forwarded(serializer, guard.check(message(serializer, bytecode(bytecode))),
                    serializer.mimeTypesSupported()[0]);
            Object strategy = ((Bytecode) forwarded.getArgs().get("gremlin")).getSourceInstructions().get(0)
                    .getArguments()[0];
            TraversalStrategyProxy<?> proxy = assertInstanceOf(TraversalStrategyProxy.class, strategy);
            assertEquals(OptionsStrategy.class, proxy.getStrategyClass(), serializer.getClass().getSimpleName());
            assertEquals(500L, proxy.getConfiguration().getProperty("evaluationTimeout"));
        }
    }

    @Test
    void aTraversalWithALambdaAnywhereInItIsRefused() throws Exception {
        List<Bytecode> traversals = List.of(
                g.V().map(Lambda.function("it.get()")).asAdmin().getBytecode(),
                g.V().union(__.out(), __.map(Lambda.function("new java.net.Socket('10.0.0.2', 8182)")))
                        .asAdmin().getBytecode(),
                g.withSack(Lambda.supplier("1")).V().asAdmin().getBytecode(),
                g.V().has("name", P.eq(Lambda.function("x"))).asAdmin().getBytecode());

        for (MessageSerializer<?> serializer : List.of(graphBinary, graphSon)) {
            for (Bytecode bytecode : traversals) {
                assertRefusedWith(serializer, guard.check(message(serializer, bytecode(bytecode))),
                        "it holds a lambda");
            }
        }
    }

    @Test
    void aTraversalThatReachesPastTheGraphOrDropsItsStrategiesIsRefused() throws Exception {
        Bytecode program = new Bytecode();
        program.addStep("V");
        program.addStep("program", "org.example.Program");
        // As gremlin-python sends it; Java's withComputer() is a withStrategies() of its own.
        Bytecode withComputer = new Bytecode();
        withComputer.addSource("withComputer");
        withComputer.addStep("V");
        Map<String, Bytecode> traversals = Map.of(
                "io()", g.io("/etc/passwd").read().asAdmin().getBytecode(),
                "call()", g.call("tinker.search").asAdmin().getBytecode(),
                "program()", program,
                "withComputer()", withComputer,
                "withStrategies() with VertexProgramStrategy",
                g.withComputer(GraphComputer.class).V().asAdmin().getBytecode(),
                "withoutStrategies()", g.withoutStrategies(ReadOnlyStrategy.class).V().asAdmin().getBytecode(),
                "withStrategies() with SubgraphStrategy", g.withStrategies(SubgraphStrategy.build()
                        .vertices(__.has("name", "x")).create()).V().asAdmin().getBytecode());

        for (Map.Entry<String, Bytecode> traversal : traversals.entrySet()) {
            assertRefusedWith(graphBinary, guard.check(message(graphBinary, bytecode(traversal.getValue()))),
                    "its traversal calls " + traversal.getKey());
        }
    }

    @Test
    void anOperationTheProxyDoesNotPassOnIsRefused() throws Exception {
        for (RequestMessage request : List.of(
                RequestMessage.build("authentication").addArg("sasl", "AHVzZXIAcGFzcw==").create(),
                RequestMessage.build("eval").processor("traversal").addArg("gremlin", "g.V()").create(),
                RequestMessage.build("bytecode").addArg("gremlin", g.V().asAdmin().getBytecode()).create(),
                RequestMessage.build("eval").addArg("gremlin", 1).create())) {
            assertInstanceOf(GremlinRequestGuard.Refuse.class, guard.check(message(graphBinary, request)),
                    request.toString());
        }
        assertInstanceOf(GremlinRequestGuard.Forward.class, guard.check(message(graphBinary,
                RequestMessage.build("close").processor("session")
                        .addArg("session", "6457a3bb-0fe4-4b2e-b8e8-0e1f5b1bd8a0").create())));
    }

    @Test
    void whatCannotBeReadIsRefusedWithNoReplySoTheConnectionCloses() throws Exception {
        byte[] graphSonText = message(graphSon, eval("g.V()", Map.of()));
        byte[] untyped = withMimeType(graphSonText, "application/vnd.gremlin-v3.0+json;types=false");
        byte[] garbage = withMimeType("{not a request".getBytes(StandardCharsets.UTF_8), GRAPHSON);

        for (byte[] message : List.of(new byte[0], new byte[] {0}, new byte[] {5, 'a'}, untyped, garbage,
                withMimeType(new byte[] {1, 2, 3}, GRAPH_BINARY))) {
            GremlinRequestGuard.Refuse refuse = assertInstanceOf(GremlinRequestGuard.Refuse.class,
                    guard.check(message));
            assertNull(refuse.reply(), refuse.reason());
        }
    }

    @Test
    void aClassARequestNamesIsNeverInitializedAndOnlyTinkerPopsAreLoaded() throws Exception {
        Bytecode canary = new Bytecode();
        canary.addSource("withoutStrategies", Class.forName(Canary.class.getName(), false,
                getClass().getClassLoader()));
        canary.addStep("V");

        GremlinRequestGuard.Refuse refuse = assertInstanceOf(GremlinRequestGuard.Refuse.class,
                guard.check(message(graphBinary, bytecode(canary))));

        assertNull(refuse.reply(), "the request could not be decoded at all");
        assertFalse(CANARY_INITIALIZED.get(), "decoding the request ran nothing of the class it named");
    }

    @Test
    void aRequestNestedTooDeeplyIsRefused() throws Exception {
        Object nested = "leaf";
        for (int i = 0; i < GremlinRequestGuard.MAX_DEPTH + 2; i++) {
            nested = new ArrayList<>(List.of(nested));
        }
        Bytecode bytecode = g.inject(nested).asAdmin().getBytecode();

        assertRefusedWith(graphBinary, guard.check(message(graphBinary, bytecode(bytecode))), "levels deep");
    }

    private static RequestMessage eval(String script, Map<String, Object> bindings) {
        return RequestMessage.build("eval").addArg("gremlin", script).addArg("language", "gremlin-groovy")
                .addArg("bindings", bindings).create();
    }

    private static RequestMessage bytecode(Bytecode bytecode) {
        return RequestMessage.build("bytecode").processor("traversal").addArg("gremlin", bytecode)
                .addArg("aliases", Map.of("g", "g")).create();
    }

    private static byte[] message(MessageSerializer<?> serializer, RequestMessage request) throws Exception {
        ByteBuf encoded = serializer.serializeRequestAsBinary(request, UnpooledByteBufAllocator.DEFAULT);
        byte[] message = new byte[encoded.readableBytes()];
        encoded.readBytes(message);
        encoded.release();
        return message;
    }

    private static byte[] withMimeType(byte[] message, String mimeType) {
        int oldHeader = message.length > 0 && message[0] > 0 && message[0] < message.length ? 1 + message[0] : 0;
        if (message.length > 0 && message[0] == '{') {
            oldHeader = 0;
        }
        byte[] type = mimeType.getBytes(StandardCharsets.UTF_8);
        byte[] replaced = new byte[1 + type.length + message.length - oldHeader];
        replaced[0] = (byte) type.length;
        System.arraycopy(type, 0, replaced, 1, type.length);
        System.arraycopy(message, oldHeader, replaced, 1 + type.length, message.length - oldHeader);
        return replaced;
    }

    private static RequestMessage forwarded(MessageSerializer<?> serializer, GremlinRequestGuard.Verdict verdict,
                                            String mimeType) throws Exception {
        GremlinRequestGuard.Forward forward = assertInstanceOf(GremlinRequestGuard.Forward.class, verdict,
                () -> String.valueOf(verdict));
        byte[] message = forward.message();
        int typeLength = message[0];
        assertEquals(mimeType, new String(message, 1, typeLength, StandardCharsets.UTF_8),
                "the client's own format header");
        return serializer.deserializeRequest(Unpooled.wrappedBuffer(
                Arrays.copyOfRange(message, 1 + typeLength, message.length)));
    }

    private static ResponseMessage assertRefusedWith(MessageSerializer<?> serializer,
                                                     GremlinRequestGuard.Verdict verdict, String reason)
            throws Exception {
        GremlinRequestGuard.Refuse refuse = assertInstanceOf(GremlinRequestGuard.Refuse.class, verdict,
                () -> String.valueOf(verdict));
        assertTrue(refuse.reason().contains(reason), refuse.reason());
        ResponseMessage reply = serializer.deserializeResponse(Unpooled.wrappedBuffer(refuse.reply()));
        assertEquals(ResponseStatusCode.REQUEST_ERROR_INVALID_REQUEST_ARGUMENTS, reply.getStatus().getCode());
        assertTrue(reply.getStatus().getMessage().startsWith("Floci refused this Gremlin request: "),
                reply.getStatus().getMessage());
        assertTrue(reply.getStatus().getMessage().contains(reason), reply.getStatus().getMessage());
        return reply;
    }

    /** Named by a request, never to be initialized by reading it. */
    static final class Canary {
        static {
            CANARY_INITIALIZED.set(true);
        }

        private Canary() {
        }
    }

    @Test
    void aGraphSonTextRequestIsCheckedAsGremlinServerReadsOne() throws Exception {
        RequestMessage request = eval("g.V().count()", Map.of());
        byte[] text = graphSon.serializeRequestAsString(request, UnpooledByteBufAllocator.DEFAULT)
                .getBytes(StandardCharsets.UTF_8);

        GremlinRequestGuard.Forward forward = assertInstanceOf(GremlinRequestGuard.Forward.class,
                guard.checkText(text));
        RequestMessage forwarded = graphSon.deserializeRequest(new String(forward.message(), StandardCharsets.UTF_8));
        assertEquals("gremlin-lang", forwarded.getArgs().get("language"));

        byte[] refusedText = graphSon.serializeRequestAsString(eval("'id'.execute()", Map.of()),
                UnpooledByteBufAllocator.DEFAULT).getBytes(StandardCharsets.UTF_8);
        GremlinRequestGuard.Refuse refuse = assertInstanceOf(GremlinRequestGuard.Refuse.class,
                guard.checkText(refusedText));
        ResponseMessage reply = graphSon.deserializeResponse(new String(refuse.reply(), StandardCharsets.UTF_8));
        assertEquals(ResponseStatusCode.REQUEST_ERROR_INVALID_REQUEST_ARGUMENTS, reply.getStatus().getCode());
        assertNull(assertInstanceOf(GremlinRequestGuard.Refuse.class,
                guard.checkText(new byte[] {(byte) 0xC3, (byte) 0x28})).reply(), "text that is not UTF-8");
    }

    @Test
    void aScriptAndATraversalRefuseTheSameSteps() throws Exception {
        Set<String> sources = Set.of("withComputer", "withoutStrategies", "withStrategies");
        for (String step : GremlinRequestGuard.REFUSED_STEPS) {
            String script = sources.contains(step) ? "g." + step + "().V()" : "g.V()." + step + "()";
            assertInstanceOf(GremlinRequestGuard.Refuse.class, guard.check(message(graphBinary,
                    eval(script, Map.of()))), script);
            assertTrue(GremlinRequestGuard.scriptRefusal(script, Map.of()) != null, script);

            Bytecode bytecode = new Bytecode();
            if (sources.contains(step)) {
                bytecode.addSource(step, step.equals("withStrategies")
                        ? SubgraphStrategy.build().vertices(__.has("name", "x")).create() : ReadOnlyStrategy.class);
                bytecode.addStep("V");
            } else {
                bytecode.addStep("V");
                bytecode.addStep(step, "x");
            }
            assertRefusedWith(graphBinary, guard.check(message(graphBinary, bytecode(bytecode))),
                    "its traversal calls " + step + "()");
        }
    }

    @Test
    void aRefusalSaysWhereAScriptIsNotGremlinLangButNotWhatItSays() throws Exception {
        String reason = GremlinRequestGuard.scriptRefusal("g.V().map{ itsSecretToken }", Map.of());

        assertTrue(reason.startsWith("its script is not gremlin-lang (at line 1:"), reason);
        assertFalse(reason.contains("itsSecretToken"), reason);
    }

    @Test
    void aGraphSonValueOfATypeTheSerializerDoesNotKnowIsCheckedAsThePlainValueItIsReadAs() throws Exception {
        String request = "{\"requestId\":{\"@type\":\"g:UUID\",\"@value\":\"" + UUID.randomUUID()
                + "\"},\"op\":\"eval\",\"processor\":\"\",\"args\":{\"@type\":\"g:Map\",\"@value\":"
                + "[\"gremlin\",{\"@type\":\"floci:Unknown\",\"@value\":\"%s\"}]}}";

        assertRefusedWith(graphSon, guard.check(withMimeType(request.formatted("'id'.execute()")
                .getBytes(StandardCharsets.UTF_8), GRAPHSON)), "its script is not gremlin-lang");
        RequestMessage forwarded = forwarded(graphSon, guard.check(withMimeType(request.formatted("g.V()")
                .getBytes(StandardCharsets.UTF_8), GRAPHSON)), GRAPHSON);
        assertEquals("g.V()", forwarded.getArgs().get("gremlin"), "the server reads the value that was checked");
    }

    @Test
    void aQueryNeedsTheDataAccessActionsItsStepsMightPerform() {
        Set<String> read = Set.of(NeptuneDataAccess.READ);
        Set<String> write = Set.of(NeptuneDataAccess.READ, NeptuneDataAccess.WRITE);
        Set<String> delete = Set.of(NeptuneDataAccess.READ, NeptuneDataAccess.DELETE);
        Set<String> all = Set.of(NeptuneDataAccess.READ, NeptuneDataAccess.WRITE, NeptuneDataAccess.DELETE);
        Map<String, Set<String>> scripts = Map.of(
                "g.V().has('name', 'drop').count()", read,
                "g.addV('person')", write,
                "g.V(1).addE('knows').to(__.V(2))", write,
                "g.V().drop()", delete,
                "g.V('1').property('k', 'v')", all,
                "g.mergeV([(T.id): 1])", all,
                "g.V().mergeE([(T.label): 'knows'])", all,
                "g.V().sideEffect(__.values('name'))", all);
        for (Map.Entry<String, Set<String>> script : scripts.entrySet()) {
            assertEquals(script.getValue(), GremlinRequestGuard.scriptActions(script.getKey()), script.getKey());
        }

        Bytecode nested = g.V().union(__.out(), __.addV("x")).asAdmin().getBytecode();
        assertEquals(write, GremlinRequestGuard.actions(bytecode(nested)));
        assertEquals(all, GremlinRequestGuard.actions(bytecode(g.V().property("k", "v").asAdmin().getBytecode())));
        Bytecode unknown = new Bytecode();
        unknown.addStep("V");
        unknown.addStep("aStepNoGrammarNames");
        assertEquals(all, GremlinRequestGuard.actions(bytecode(unknown)), "a step the grammar does not know");
        assertEquals(Set.of(), GremlinRequestGuard.actions(RequestMessage.build("close").processor("session")
                .create()), "a session's close performs none");
    }

    @Test
    void aRequestWhoseQueryIsNotReadNeedsEveryActionAndIsRefusedBeforeThat() throws Exception {
        Set<String> all = Set.of(NeptuneDataAccess.READ, NeptuneDataAccess.WRITE, NeptuneDataAccess.DELETE);
        List<RequestMessage> unread = List.of(
                RequestMessage.build("eval").addArg("gremlin", 1).create(),
                RequestMessage.build("eval").addArg("bindings", Map.of()).create(),
                RequestMessage.build("bytecode").processor("traversal").create(),
                RequestMessage.build("bytecode").processor("traversal").addArg("gremlin", List.of("V")).create(),
                RequestMessage.build("close").processor("").create());

        for (RequestMessage request : unread) {
            assertEquals(all, GremlinRequestGuard.actions(request), request.toString());
            assertInstanceOf(GremlinRequestGuard.Refuse.class, guard.check(message(graphBinary, request)),
                    "the guard admits none of them: " + request);
        }
    }

    @Test
    void theFramesHeaderIsKeptByteForByte() throws Exception {
        byte[] message = message(graphBinary, eval("g.V()", Map.of()));
        byte[] forwarded = assertInstanceOf(GremlinRequestGuard.Forward.class, guard.check(message)).message();

        assertArrayEquals(Arrays.copyOfRange(message, 0, 1 + message[0]),
                Arrays.copyOfRange(forwarded, 0, 1 + forwarded[0]));
    }
}
