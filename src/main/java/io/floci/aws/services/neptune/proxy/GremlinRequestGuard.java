package io.floci.aws.services.neptune.proxy;

import io.netty.buffer.ByteBuf;
import io.netty.buffer.ByteBufAllocator;
import io.netty.buffer.Unpooled;
import io.netty.buffer.UnpooledByteBufAllocator;
import org.antlr.v4.runtime.BaseErrorListener;
import org.antlr.v4.runtime.CharStreams;
import org.antlr.v4.runtime.CommonTokenStream;
import org.antlr.v4.runtime.RecognitionException;
import org.antlr.v4.runtime.Recognizer;
import org.antlr.v4.runtime.Token;
import org.antlr.v4.runtime.Vocabulary;
import org.antlr.v4.runtime.atn.PredictionMode;
import org.antlr.v4.runtime.misc.ParseCancellationException;
import org.apache.commons.configuration2.Configuration;
import org.apache.tinkerpop.gremlin.language.grammar.GremlinLexer;
import org.apache.tinkerpop.gremlin.language.grammar.GremlinParser;
import org.apache.tinkerpop.gremlin.process.traversal.Bytecode;
import org.apache.tinkerpop.gremlin.process.traversal.P;
import org.apache.tinkerpop.gremlin.process.traversal.Traversal;
import org.apache.tinkerpop.gremlin.process.traversal.TraversalStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.TraversalStrategyProxy;
import org.apache.tinkerpop.gremlin.process.traversal.strategy.decoration.OptionsStrategy;
import org.apache.tinkerpop.gremlin.process.traversal.util.ConnectiveP;
import org.apache.tinkerpop.gremlin.structure.io.Buffer;
import org.apache.tinkerpop.gremlin.structure.io.binary.DataType;
import org.apache.tinkerpop.gremlin.structure.io.binary.GraphBinaryReader;
import org.apache.tinkerpop.gremlin.structure.io.binary.GraphBinaryWriter;
import org.apache.tinkerpop.gremlin.structure.io.binary.TypeSerializerRegistry;
import org.apache.tinkerpop.gremlin.structure.io.binary.types.SimpleTypeSerializer;
import org.apache.tinkerpop.gremlin.util.MessageSerializer;
import org.apache.tinkerpop.gremlin.util.function.Lambda;
import org.apache.tinkerpop.gremlin.util.message.RequestMessage;
import org.apache.tinkerpop.gremlin.util.message.ResponseMessage;
import org.apache.tinkerpop.gremlin.util.message.ResponseStatusCode;
import org.apache.tinkerpop.gremlin.util.ser.GraphBinaryMessageSerializerV1;
import org.apache.tinkerpop.gremlin.util.ser.GraphSONMessageSerializerV3;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Decides whether one Gremlin request a client sends a cluster reaches the cluster's Gremlin Server, which
 * authenticates no one and runs a {@code gremlin-groovy} script, or a lambda in a traversal, as code: Groovy that
 * could open a connection to another cluster's backend, read the container's files or start a process.
 *
 * <p>Each request, a binary message in GraphBinary 1 or GraphSON 3 or a text one in GraphSON 3, is decoded with
 * TinkerPop's own serializers, those Gremlin Server reads it with, and goes on re-encoded, so the server reads the
 * request that was checked. What is not decoded, or not recognised, is refused:
 * <ul>
 *   <li>{@code eval}, on the standard or the session processor: its script must be {@code gremlin-lang}, Gremlin's
 *       own grammar, in which nothing runs as code, and it is sent on as that language whatever it named. A step
 *       of {@link #REFUSED_STEPS} is refused.
 *       The script is only parsed here, never evaluated: a traversal ending in {@code iterate()} would run.</li>
 *   <li>{@code bytecode}, on the traversal processor: no lambda anywhere in it, and no step of
 *       {@link #REFUSED_STEPS} but a {@code withStrategies} of the options {@code with()} sets.</li>
 *   <li>{@code close}, on the session processor.</li>
 * </ul>
 * A request it can read is refused with an error reply the client's driver reports; one it cannot is answered with
 * nothing, and its connection is closed.
 */
final class GremlinRequestGuard {

    /** The language every admitted script runs as. */
    static final String SCRIPT_LANGUAGE = "gremlin-lang";

    /** How deeply a request's values may nest; Gremlin Server's own decoders bound none. */
    static final int MAX_DEPTH = 64;

    private static final String NOT_SUPPORTED = "Floci runs Gremlin scripts as gremlin-lang and refuses lambdas, "
            + "io(), call(), program(), withComputer(), withoutStrategies() and any withStrategies() but the "
            + "options with() sets, none of which Neptune supports either";

    /**
     * The steps no request may call, a script or a traversal alike: those that reach past the graph (files, services,
     * vertex programs) or change the strategies a traversal runs under. A traversal may still call
     * {@code withStrategies()} with the options {@code with()} sets, which is how {@code with()} is sent.
     */
    static final Set<String> REFUSED_STEPS = Set.of("io", "read", "write", "call", "program", "withComputer",
            "withoutStrategies", "withStrategies");

    /**
     * The grammar's token for each refused step it has a keyword for. A step it has none for cannot be written in a
     * script that parses.
     */
    private static final Map<Integer, String> REFUSED_SCRIPT_TOKENS = scriptTokens(REFUSED_STEPS);

    /** Every name the grammar has a keyword for: a step a traversal names otherwise is one it does not know. */
    private static final Set<String> GRAMMAR_KEYWORDS = grammarKeywords();
    private static final Set<String> ALL_ACTIONS = Set.of(NeptuneDataAccess.READ, NeptuneDataAccess.WRITE,
            NeptuneDataAccess.DELETE);
    /**
     * The operations, as {@code op/processor}, that carry no query and touch no data, so need no action: a session's
     * close alone. Every other request needs what its query might do, all three actions where it cannot be read.
     */
    private static final Set<String> NON_DATA_OPERATIONS = Set.of("close/session");
    /** The steps that need more than {@code ReadDataViaQuery}, with what they need besides. */
    private static final Map<String, Set<String>> STEP_ACTIONS = Map.of(
            "addV", Set.of(NeptuneDataAccess.WRITE),
            "addE", Set.of(NeptuneDataAccess.WRITE),
            "drop", Set.of(NeptuneDataAccess.DELETE),
            "property", ALL_ACTIONS,
            "mergeV", ALL_ACTIONS,
            "mergeE", ALL_ACTIONS,
            "sideEffect", ALL_ACTIONS,
            "io", ALL_ACTIONS,
            "call", ALL_ACTIONS);

    private static final BaseErrorListener FAIL_ON_ERROR = new BaseErrorListener() {
        @Override
        public void syntaxError(Recognizer<?, ?> recognizer, Object offendingSymbol, int line, int position,
                                String message, RecognitionException cause) {
            // Where, but not what: the reason goes back to the client and into Floci's log, without the script.
            throw new ParseCancellationException("at line " + line + ":" + position, cause);
        }
    };

    private final ByteBufAllocator allocator = UnpooledByteBufAllocator.DEFAULT;
    private final Map<String, MessageSerializer<?>> serializers;
    /** What Gremlin Server reads a text frame as: the serializer it has for {@code application/json}. */
    private final GraphSONMessageSerializerV3 textSerializer = new GraphSONMessageSerializerV3();

    GremlinRequestGuard() {
        // GraphBinary's own class decoder loads, and initializes, any class a request names: this one resolves
        // only TinkerPop's, and initializes none.
        MessageSerializer<?> graphBinary = new GraphBinaryMessageSerializerV1(
                TypeSerializerRegistry.build().add(Class.class, new TinkerPopClassSerializer()).create());
        MessageSerializer<?> graphSon = new GraphSONMessageSerializerV3();
        Map<String, MessageSerializer<?>> byMimeType = new HashMap<>();
        byMimeType.put("application/vnd.graphbinary-v1.0", graphBinary);
        byMimeType.put("application/vnd.graphbinary-v1.0-stringd", graphBinary);
        for (String mimeType : graphSon.mimeTypesSupported()) {
            byMimeType.put(mimeType, graphSon);
        }
        serializers = Map.copyOf(byMimeType);
    }

    /** What the check makes of one request. */
    sealed interface Verdict permits Forward, Refuse {
    }

    /**
     * Admitted: {@code message} is the request to send on, in the client's format. {@code actions} are the data-access
     * actions it may perform ({@link #actions}), and {@code denial} the reply refusing it in their name, for a cluster
     * that authorizes each query.
     */
    record Forward(byte[] message, Set<String> actions, Denial denial) implements Verdict {
    }

    /** The reply to a request a policy refuses, saying why, in the request's own format. */
    @FunctionalInterface
    interface Denial {
        byte[] reply(String reason);
    }

    /**
     * Refused, for {@code reason}. {@code reply}, when the request could be read far enough to answer it, is the
     * error to send the client in its place; without one the connection is closed.
     */
    record Refuse(String reason, byte[] reply) implements Verdict {
    }

    /**
     * Checks one WebSocket message from a client: a byte giving the length of a MIME type, the type, then a request
     * in it.
     */
    Verdict check(byte[] message) {
        int typeLength = message.length == 0 ? 0 : message[0] & 0xFF;
        if (typeLength == 0 || message.length <= typeLength) {
            return new Refuse("it names no format", null);
        }
        String mimeType = new String(message, 1, typeLength, StandardCharsets.UTF_8);
        MessageSerializer<?> serializer = serializers.get(mimeType);
        if (serializer == null) {
            return new Refuse("it is in " + printable(mimeType) + ", a format Floci does not read", null);
        }
        RequestMessage request;
        try {
            request = serializer.deserializeRequest(
                    Unpooled.wrappedBuffer(message, 1 + typeLength, message.length - 1 - typeLength));
        } catch (Exception | StackOverflowError e) {
            return new Refuse("its format's serializer could not read it", null);
        }
        byte[] header = Arrays.copyOfRange(message, 0, 1 + typeLength);
        return checked(request, admitted -> encode(serializer, admitted, header),
                response -> bytes(serializer.serializeResponseAsBinary(response, allocator)));
    }

    /**
     * Checks one WebSocket text frame from a client, a GraphSON 3 request in UTF-8, as Gremlin Server reads one; what
     * goes on, and any reply, is text again.
     */
    Verdict checkText(byte[] text) {
        RequestMessage request;
        try {
            request = textSerializer.deserializeRequest(StandardCharsets.UTF_8.newDecoder()
                    .decode(ByteBuffer.wrap(text)).toString());
        } catch (Exception | StackOverflowError e) {
            return new Refuse("its text is not a GraphSON 3 request", null);
        }
        return checked(request,
                admitted -> textSerializer.serializeRequestAsString(admitted, allocator)
                        .getBytes(StandardCharsets.UTF_8),
                response -> textSerializer.serializeResponseAsString(response, allocator)
                        .getBytes(StandardCharsets.UTF_8));
    }

    private Verdict checked(RequestMessage request, Encoder<RequestMessage> encoder, Encoder<ResponseMessage> replies) {
        RequestMessage admitted;
        try {
            admitted = admit(request);
        } catch (Refused refused) {
            return new Refuse(refused.getMessage(), reply(replies, request.getRequestId(), refused.getMessage()));
        } catch (RuntimeException | StackOverflowError e) {
            return new Refuse("it could not be checked", null);
        }
        try {
            UUID requestId = request.getRequestId();
            return new Forward(encoder.encode(admitted), actions(admitted), reason -> accessDenied(replies, requestId,
                    reason));
        } catch (Exception e) {
            String reason = "it could not be encoded again once checked";
            return new Refuse(reason, reply(replies, request.getRequestId(), reason));
        }
    }

    /** One way a message is written: in binary or as text. */
    @FunctionalInterface
    private interface Encoder<T> {
        byte[] encode(T message) throws Exception;
    }

    private static RequestMessage admit(RequestMessage request) throws Refused {
        for (Object argument : request.getArgs().values()) {
            check(argument, 0);
        }
        String op = request.getOp();
        String processor = request.getProcessor();
        if ("eval".equals(op) && ("".equals(processor) || "session".equals(processor))) {
            if (!(request.getArgs().get("gremlin") instanceof String script)) {
                throw new Refused("it is an eval request with no script");
            }
            checkScript(script);
            return RequestMessage.from(request).addArg("language", SCRIPT_LANGUAGE).create();
        }
        if ("bytecode".equals(op) && "traversal".equals(processor)) {
            if (!(request.getArgs().get("gremlin") instanceof Bytecode bytecode)) {
                throw new Refused("it is a bytecode request with no traversal");
            }
            return RequestMessage.from(request).addArg("gremlin", withOptionsResolved(bytecode)).create();
        }
        if ("close".equals(op) && "session".equals(processor)) {
            return request;
        }
        throw new Refused("it asks for the " + printable(op) + " operation" + (processor.isEmpty() ? "" : " of the "
                + printable(processor) + " processor") + ", which Floci does not pass on");
    }

    /**
     * Why {@code script}, with {@code bindings}, may not run, or {@code null} where it may: the check an eval request
     * gets, for a script that comes another way, as over HTTP.
     */
    static String scriptRefusal(String script, Map<String, Object> bindings) {
        try {
            checkScript(script);
            check(bindings, 0);
            return null;
        } catch (Refused refused) {
            return refused.getMessage();
        } catch (RuntimeException | StackOverflowError e) {
            return "it could not be checked";
        }
    }

    /** What a client is told of a refusal. */
    static String refusalMessage(String reason) {
        return "Floci refused this Gremlin request: " + reason + ". " + NOT_SUPPORTED + ".";
    }

    /**
     * Refuses a script that is not {@code gremlin-lang}, or that names a refused step. A refused step is found by
     * its keyword's token, which every parse of the script that uses the step holds; the parse, as Gremlin Server's
     * {@code gremlin-lang} engine makes it, then tells a script in the language from one that is not.
     */
    private static void checkScript(String script) throws Refused {
        GremlinLexer lexer = new GremlinLexer(CharStreams.fromString(script));
        lexer.removeErrorListeners();
        lexer.addErrorListener(FAIL_ON_ERROR);
        CommonTokenStream tokens = new CommonTokenStream(lexer);
        try {
            tokens.fill();
        } catch (ParseCancellationException e) {
            throw new Refused("its script is not gremlin-lang (" + e.getMessage() + ")");
        }
        for (Token token : tokens.getTokens()) {
            String step = REFUSED_SCRIPT_TOKENS.get(token.getType());
            if (step != null) {
                throw new Refused("its script calls " + step + "()");
            }
        }
        GremlinParser parser = new GremlinParser(tokens);
        parser.removeErrorListeners();
        parser.addErrorListener(FAIL_ON_ERROR);
        parser.getInterpreter().setPredictionMode(PredictionMode.SLL);
        try {
            parser.queryList();
        } catch (ParseCancellationException fast) {
            // As Gremlin Server's parse does: the faster prediction can fail on a script the full one parses.
            tokens.seek(0);
            parser.reset();
            parser.getInterpreter().setPredictionMode(PredictionMode.LL);
            try {
                parser.queryList();
            } catch (ParseCancellationException e) {
                throw new Refused("its script is not gremlin-lang (" + e.getMessage() + ")");
            }
        }
    }

    /** Refuses {@code value} if it, or anything in it, may run code or reach past the graph. */
    private static void check(Object value, int depth) throws Refused {
        if (depth > MAX_DEPTH) {
            throw new Refused("it nests more than " + MAX_DEPTH + " levels deep");
        }
        if (value instanceof Lambda) {
            throw new Refused("it holds a lambda");
        } else if (value instanceof Class<?>) {
            throw new Refused("it holds a class");
        } else if (value instanceof Bytecode bytecode) {
            checkBytecode(bytecode, depth + 1);
        } else if (value instanceof Traversal<?, ?> traversal) {
            checkBytecode(traversal.asAdmin().getBytecode(), depth + 1);
        } else if (value instanceof Bytecode.Binding<?> binding) {
            check(binding.value(), depth + 1);
        } else if (value instanceof TraversalStrategy<?>) {
            throw new Refused("it holds a traversal strategy outside withStrategies()");
        } else if (value instanceof ConnectiveP<?> connective) {
            for (P<?> predicate : connective.getPredicates()) {
                check(predicate, depth + 1);
            }
        } else if (value instanceof P<?> predicate) {
            check(predicate.getValue(), depth + 1);
        } else if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                check(entry.getKey(), depth + 1);
                check(entry.getValue(), depth + 1);
            }
        } else if (value instanceof Collection<?> collection) {
            for (Object element : collection) {
                check(element, depth + 1);
            }
        } else if (value instanceof Object[] array) {
            for (Object element : array) {
                check(element, depth + 1);
            }
        } else if (value instanceof Iterable<?> iterable) {
            for (Object element : iterable) {
                check(element, depth + 1);
            }
        }
    }

    private static void checkBytecode(Bytecode bytecode, int depth) throws Refused {
        for (Bytecode.Instruction instruction : bytecode.getSourceInstructions()) {
            String operator = instruction.getOperator();
            if ("withStrategies".equals(operator)) {
                for (Object strategy : instruction.getArguments()) {
                    checkConfiguration(options(strategy), depth + 1);
                }
                continue;
            }
            if (REFUSED_STEPS.contains(operator)) {
                throw new Refused("its traversal calls " + operator + "()");
            }
            checkArguments(instruction, depth);
        }
        for (Bytecode.Instruction instruction : bytecode.getStepInstructions()) {
            if (REFUSED_STEPS.contains(instruction.getOperator())) {
                throw new Refused("its traversal calls " + instruction.getOperator() + "()");
            }
            checkArguments(instruction, depth);
        }
    }

    private static void checkArguments(Bytecode.Instruction instruction, int depth) throws Refused {
        for (Object argument : instruction.getArguments()) {
            check(argument, depth + 1);
        }
    }

    /** The configuration of {@code strategy} when it is the options {@code with()} sets; refuses any other. */
    private static Configuration options(Object strategy) throws Refused {
        if (strategy instanceof TraversalStrategyProxy<?> proxy && proxy.getStrategyClass() == OptionsStrategy.class) {
            return proxy.getConfiguration();
        }
        if (strategy instanceof OptionsStrategy options) {
            return options.getConfiguration();
        }
        throw new Refused("its traversal calls withStrategies() with " + strategy
                + ", where only the options with() sets are accepted");
    }

    private static void checkConfiguration(Configuration configuration, int depth) throws Refused {
        for (Iterator<String> keys = configuration.getKeys(); keys.hasNext(); ) {
            check(configuration.getProperty(keys.next()), depth);
        }
    }

    /**
     * {@code bytecode}, its {@code with()} options made an options strategy again where they were decoded as a
     * proxy for one: a proxy encodes as itself, which no server can load.
     */
    private static Bytecode withOptionsResolved(Bytecode bytecode) {
        boolean proxied = bytecode.getSourceInstructions().stream()
                .flatMap(instruction -> Arrays.stream(instruction.getArguments()))
                .anyMatch(TraversalStrategyProxy.class::isInstance);
        if (!proxied) {
            return bytecode;
        }
        Bytecode resolved = new Bytecode();
        for (Bytecode.Instruction instruction : bytecode.getSourceInstructions()) {
            resolved.addSource(instruction.getOperator(), Arrays.stream(instruction.getArguments())
                    .map(argument -> argument instanceof TraversalStrategyProxy<?> proxy
                            ? OptionsStrategy.create(proxy.getConfiguration())
                            : argument)
                    .toArray());
        }
        for (Bytecode.Instruction instruction : bytecode.getStepInstructions()) {
            resolved.addStep(instruction.getOperator(), instruction.getArguments());
        }
        return resolved;
    }

    /** {@code request} encoded by {@code serializer}, after the client's own format header. */
    private byte[] encode(MessageSerializer<?> serializer, RequestMessage request, byte[] header) throws Exception {
        ByteBuf encoded = serializer.serializeRequestAsBinary(request, allocator);
        try {
            // The serializer writes its own header: its name for the format, which need not be the client's.
            encoded.skipBytes(encoded.readUnsignedByte());
            byte[] message = new byte[header.length + encoded.readableBytes()];
            System.arraycopy(header, 0, message, 0, header.length);
            encoded.readBytes(message, header.length, encoded.readableBytes());
            return message;
        } finally {
            encoded.release();
        }
    }

    /**
     * The data-access actions an admitted request may perform, as Neptune requires them of a query that might: every
     * query reads; {@code addV} and {@code addE} write; {@code drop} deletes; {@code property()}, {@code mergeV} and
     * {@code mergeE} may write or replace, so need all three, as do {@code sideEffect} and a step the grammar does not
     * name. A session's close performs none.
     */
    static Set<String> actions(RequestMessage request) {
        if (NON_DATA_OPERATIONS.contains(request.getOp() + "/" + request.getProcessor())) {
            return Set.of();
        }
        Object gremlin = request.getArgs().get("gremlin");
        if (gremlin instanceof String script) {
            return scriptActions(script);
        }
        if (gremlin instanceof Bytecode bytecode) {
            Set<String> actions = new HashSet<>(Set.of(NeptuneDataAccess.READ));
            bytecodeActions(bytecode, actions, 0);
            return Set.copyOf(actions);
        }
        // Not read as a query, so taken for one that might do anything; the guard admits none such today.
        return ALL_ACTIONS;
    }

    /** {@link #actions} of a script, already checked, by the steps its tokens name. */
    static Set<String> scriptActions(String script) {
        Set<String> actions = new HashSet<>(Set.of(NeptuneDataAccess.READ));
        GremlinLexer lexer = new GremlinLexer(CharStreams.fromString(script));
        lexer.removeErrorListeners();
        CommonTokenStream tokens = new CommonTokenStream(lexer);
        tokens.fill();
        for (Token token : tokens.getTokens()) {
            String literal = GremlinLexer.VOCABULARY.getLiteralName(token.getType());
            if (literal != null && literal.length() > 2) {
                actions.addAll(STEP_ACTIONS.getOrDefault(literal.substring(1, literal.length() - 1), Set.of()));
            }
        }
        return Set.copyOf(actions);
    }

    private static void bytecodeActions(Object value, Set<String> actions, int depth) {
        if (depth > MAX_DEPTH) {
            actions.addAll(ALL_ACTIONS);
        } else if (value instanceof Bytecode bytecode) {
            for (List<Bytecode.Instruction> instructions : List.of(bytecode.getSourceInstructions(),
                    bytecode.getStepInstructions())) {
                for (Bytecode.Instruction instruction : instructions) {
                    String operator = instruction.getOperator();
                    actions.addAll(GRAMMAR_KEYWORDS.contains(operator)
                            ? STEP_ACTIONS.getOrDefault(operator, Set.of()) : ALL_ACTIONS);
                    for (Object argument : instruction.getArguments()) {
                        bytecodeActions(argument, actions, depth + 1);
                    }
                }
            }
        } else if (value instanceof Traversal<?, ?> traversal) {
            bytecodeActions(traversal.asAdmin().getBytecode(), actions, depth + 1);
        } else if (value instanceof Bytecode.Binding<?> binding) {
            bytecodeActions(binding.value(), actions, depth + 1);
        } else if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                bytecodeActions(entry.getKey(), actions, depth + 1);
                bytecodeActions(entry.getValue(), actions, depth + 1);
            }
        } else if (value instanceof Iterable<?> iterable) {
            for (Object element : iterable) {
                bytecodeActions(element, actions, depth + 1);
            }
        }
    }

    /** A refusal of a request by policy: Gremlin's {@code 403}, naming {@code AccessDeniedException}, as Neptune does. */
    private static byte[] accessDenied(Encoder<ResponseMessage> replies, UUID requestId, String reason) {
        if (requestId == null) {
            return null;
        }
        try {
            return replies.encode(ResponseMessage.build(requestId).code(ResponseStatusCode.FORBIDDEN)
                    .statusMessage(reason).statusAttribute("exceptions", List.of("AccessDeniedException")).create());
        } catch (Exception e) {
            return null;
        }
    }

    /** The error reply to a refused request, or {@code null} where none could be made. */
    private static byte[] reply(Encoder<ResponseMessage> replies, UUID requestId, String reason) {
        if (requestId == null) {
            return null;
        }
        ResponseMessage response = ResponseMessage.build(requestId)
                .code(ResponseStatusCode.REQUEST_ERROR_INVALID_REQUEST_ARGUMENTS)
                .statusMessage(refusalMessage(reason))
                .create();
        try {
            return replies.encode(response);
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] bytes(ByteBuf encoded) {
        try {
            byte[] bytes = new byte[encoded.readableBytes()];
            encoded.readBytes(bytes);
            return bytes;
        } finally {
            encoded.release();
        }
    }

    /** A client's name for something, as a reason may quote it: short, and with nothing that could break a log line. */
    private static String printable(String name) {
        String shown = String.valueOf(name).replaceAll("[^A-Za-z0-9._+/;=-]", "?");
        return shown.length() > 64 ? shown.substring(0, 64) + "..." : shown;
    }

    private static Set<String> grammarKeywords() {
        Vocabulary vocabulary = GremlinLexer.VOCABULARY;
        Set<String> keywords = new HashSet<>();
        for (int type = 0; type <= vocabulary.getMaxTokenType(); type++) {
            String literal = vocabulary.getLiteralName(type);
            if (literal != null && literal.length() > 2) {
                keywords.add(literal.substring(1, literal.length() - 1));
            }
        }
        return Set.copyOf(keywords);
    }

    private static Map<Integer, String> scriptTokens(Set<String> steps) {
        Vocabulary vocabulary = GremlinLexer.VOCABULARY;
        Map<Integer, String> tokens = new HashMap<>();
        for (int type = 0; type <= vocabulary.getMaxTokenType(); type++) {
            String literal = vocabulary.getLiteralName(type);
            if (literal != null && literal.length() > 2 && steps.contains(literal.substring(1, literal.length() - 1))) {
                tokens.put(type, literal.substring(1, literal.length() - 1));
            }
        }
        if (!tokens.containsValue("io")) {
            throw new IllegalStateException("The Gremlin grammar has no io keyword: its tokens are not the ones read");
        }
        return Map.copyOf(tokens);
    }

    /** Why a request is refused. */
    private static final class Refused extends Exception {
        Refused(String reason) {
            super(reason, null, false, false);
        }
    }

    /**
     * GraphBinary's class values, resolved without initializing them, and only among TinkerPop's own classes: the
     * strategy classes {@code withStrategies()} and {@code withoutStrategies()} name.
     */
    static final class TinkerPopClassSerializer extends SimpleTypeSerializer<Class> {
        private static final String TINKERPOP_PACKAGE = "org.apache.tinkerpop.gremlin.";

        TinkerPopClassSerializer() {
            super(DataType.CLASS);
        }

        @Override
        protected Class readValue(Buffer buffer, GraphBinaryReader context) throws IOException {
            String name = context.readValue(buffer, String.class, false);
            if (name == null || !name.startsWith(TINKERPOP_PACKAGE)) {
                throw new IOException("Refused the class " + name + ": only TinkerPop's are read");
            }
            try {
                return Class.forName(name, false, TinkerPopClassSerializer.class.getClassLoader());
            } catch (ClassNotFoundException e) {
                throw new IOException("No class " + name, e);
            }
        }

        @Override
        protected void writeValue(Class value, Buffer buffer, GraphBinaryWriter context) throws IOException {
            context.writeValue(value.getName(), buffer, false);
        }
    }
}
