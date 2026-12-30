package io.floci.aws.services.iam;

import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.core.JacksonException;
import tools.jackson.core.JsonParser;
import tools.jackson.core.JsonToken;
import tools.jackson.core.TokenStreamContext;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Whether a policy document a write was handed is a policy document, and the sentence IAM refuses
 * one that is not with.
 *
 * <p>Every operation here models {@code MalformedPolicyDocument}, "the request was rejected because
 * the policy document was malformed", and nothing in this package answered it: a document that was
 * no policy at all was stored and only told apart later, when something tried to decide with it. A
 * trust policy that is not a policy is the sharpest case, since the evaluator reads one it cannot
 * parse as matching nothing, so a role written that way can no longer be assumed.
 *
 * <p>Two readings are applied, and which of them an operation asks for follows what the document
 * is rather than which operation writes it:
 *
 * <ul>
 *   <li>the <em>grammar</em>, which every policy document is held to: it has to parse as a JSON
 *       object and carry {@code Statement}, "the main element for a policy. This element is
 *       required.";</li>
 *   <li>the <em>values</em> the elements declare, which an identity-based document is held to: the
 *       version it declares has to be one the language defines, a statement's {@code Effect} has to
 *       be {@code Allow} or {@code Deny} compared literally, an action it names has to be prefaced
 *       by a vendor or be the bare wildcard, and a resource it names has to be named by ARN or by
 *       the wildcard.</li>
 * </ul>
 *
 * <p>A managed policy's document is held to its statements' own elements as well, each statement
 * naming the actions it is about and the resources those apply to, to the elements the language has
 * and to the statement IDs and the version AWS records for one. A trust policy is held to the
 * grammar, in its own wording of it, and to naming principals: IAM validates a role's trust policy with a validator
 * that tells a document which does not parse from one that parses and describes no statement, where
 * the identity validator answers one sentence for both.
 *
 * <p>The wordings are AWS's own, taken from its emulator's implementation rather than from a
 * capture or a published sentence, which {@code docs/services/iam.md} records. What is already
 * stored is not re-read: this answers what a request supplies.
 *
 * <p>A null document is nothing to judge and passes: a required member the request leaves out is
 * what the constraints ahead of the operation answer, and they answer it as absent. Every write
 * here reaches this through {@link IamService}, so a caller that never touches the Query front
 * door, a CloudFormation provisioner among them, is held to the same reading, and each write asks
 * for it where AWS answers it: before the name clash on a create, before the entity is resolved on
 * {@code UpdateAssumeRolePolicy} and {@code CreatePolicyVersion}, and after the holder is resolved
 * on the three inline writes, which answer {@code NoSuchEntity} for a principal that is not there
 * whatever document the request carried.
 */
final class IamPolicyDocuments {

    /** The two effects a statement may declare, compared as written. */
    private static final List<String> EFFECTS = List.of("Allow", "Deny");

    /** What every supplied document that is no policy document is refused with. */
    private static final String SYNTAX_ERRORS_IN_POLICY = "Syntax errors in policy.";

    /** The same for a role's trust policy, whose validator words the two cases apart. */
    private static final String TRUST_POLICY_INVALID_JSON = "This policy contains invalid Json";

    /** A trust policy that parses and describes no statement. */
    private static final String TRUST_POLICY_NO_STATEMENTS = "Policy has no statements";

    private static final String STATEMENT_WITHOUT_ACTIONS = "Policy statement must contain actions.";

    private static final String STATEMENT_WITHOUT_RESOURCES = "Policy statement must contain resources.";

    /**
     * What an INLINE write refuses a statement with whose effect is a case variant or no string
     * ("allow", true). The managed validator words that clause {@link #SYNTAX_ERRORS_IN_POLICY},
     * the one clause of an identity-based document the two validators still do not word alike, so
     * each passes the sentence its own callers are owed. A string no effect spells in any case
     * ("Maybe") is {@link #SYNTAX_ERRORS_IN_POLICY} on both.
     */
    private static final String POLICY_PARSE_FAILED = "The policy failed legacy parsing";

    /**
     * What a statement naming an action that no vendor prefaces is refused with. AWS words the
     * clause for actions and condition keys together, and only the actions are read here, a
     * condition key being a value neither validator reads yet.
     */
    private static final String ACTION_WITHOUT_VENDOR =
            "Actions/Conditions must be prefaced by a vendor, e.g., iam, sdb, ec2, etc.";

    /** Recorded for an identity policy carrying a {@code Principal}, wholly fixed text. */
    private static final String IDENTITY_WITH_PRINCIPAL = "Policy document should not specify a principal.";

    /** Recorded for a trust policy naming no principal. AWS writes it without a full stop. */
    private static final String TRUST_WITHOUT_PRINCIPAL = "Missing required field Principal";

    /** What AWS records for a role in a stack whose statement leaves the element out. */
    private static final String TRUST_WITHOUT_EFFECT = "Missing required field Effect";

    /** What AWS records for a role in a stack whose statement leaves the element out. */
    private static final String TRUST_WITHOUT_ACTION = "Missing required field Action";

    /** Recorded for a trust policy granting an action outside the STS namespace. */
    private static final String TRUST_WITH_FOREIGN_ACTION =
            "AssumeRole policy may only specify STS AssumeRole actions.";

    /** Recorded for a trust policy naming resources, which are the role itself. AWS writes it without a full stop. */
    private static final String TRUST_WITH_RESOURCE = "Has prohibited field Resource";

    /** Recorded for a trust policy that allows everybody but those it names, and the next for one that denies them. */
    private static final String TRUST_ALLOWING_NOT_PRINCIPAL = "Allow with NotPrincipal is not allowed.";

    private static final String TRUST_WITH_NOT_PRINCIPAL = "AssumeRole policy must not contain NotPrincipal field.";

    private static final String VERSION_BEFORE_2012 = "Policy document must be version 2012-10-17 or greater.";

    private static final String SAME_SID_TWICE = "Statement IDs (SID) in a single policy must be unique.";

    private static final Pattern SID = Pattern.compile("[0-9A-Za-z]*");

    private static final String SID_OF_OTHER_CHARACTERS = "Statement IDs (SID) must be alpha-numeric. Check that your "
            + "input satisfies the regular expression " + SID.pattern();

    /** The version a managed policy has to declare, where it declares one. */
    private static final String CURRENT_VERSION = "2012-10-17";

    /** The namespace a trust policy's actions belong to. */
    private static final String STS_NAMESPACE = "sts:";

    private static final String ANY_ACTION = "*";

    private static final String ANY_RESOURCE = "*";

    private static final String ANYBODY = "*";

    /** Parsing is a pure function of the text, and this reader holds no state of its own. */
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .build();

    /**
     * Why a document is no policy document, which is what lets each caller word it as IAM does: a
     * text that is no JSON object failed to parse, where an object without {@code Statement}
     * parsed and described nothing.
     */
    private enum Grammar { SYNTAX, NO_STATEMENTS, NO_ACTIONS, NO_RESOURCES }

    private IamPolicyDocuments() {
    }

    /**
     * Holds {@code document} to what a role's trust policy must be. A trust
     * policy names a principal and the actions it may take rather than resources, so the elements
     * an identity-based statement must carry are not asked of it, and neither are the values an
     * identity-based document declares.
     */
    static void checkTrustPolicy(String document) {
        if (document == null) {
            return;
        }
        Grammar defect = grammarDefect(document);
        if (defect == Grammar.SYNTAX) {
            throw malformed(TRUST_POLICY_INVALID_JSON);
        }
        if (defect == Grammar.NO_STATEMENTS) {
            throw malformed(TRUST_POLICY_NO_STATEMENTS);
        }
        checkPrincipalTypes(document);
        checkTrustValues(document);
    }

    /**
     * The rules a trust policy's statements are held to beyond the grammar, each recorded
     * against a real account as 400 {@code MalformedPolicyDocument} and applied
     * on {@code CreateRole} and {@code UpdateAssumeRolePolicy}, which AWS validates alike.
     *
     * <p>A statement has to name a principal, since a trust policy that names none can be assumed
     * by nobody and AWS refuses to store it. It has to name one rather than merely carry the
     * element, so a {@code Principal} that is null or an empty list is the element absent as far
     * as this rule reads it, which is how {@link #namesSomething} reads every element and what the
     * evaluator makes of such a value anyway. {@code NotPrincipal} is refused before that: the IAM
     * reference says "You cannot use the {@code NotPrincipal} element in an IAM identity-based
     * policy nor in an IAM role trust policy", and AWS records one sentence for a statement that
     * allows with it and another for one that denies. {@code Resource} is refused as well, the role
     * being what a trust policy is about.
     *
     * <p>A principal it names has to be one, read by {@link #checkPrincipals}.
     *
     * <p>A statement says what it does and which actions it is about, {@code Effect} and either {@code Action} or
     * {@code NotAction}. AWS records each left out with every other element there, so a statement that leaves out
     * more than one is answered for the first in the order of this method. An empty list of actions is taken, as no
     * recording of a role tells what AWS answers one.
     *
     * <p>And the actions it grants have to be STS's. The rule is read on the namespace, which is
     * what the recording tested, a document granting an action of another service: an
     * {@code sts:} action this emulator does not model still passes, because which actions AWS
     * refuses inside that namespace is not recorded, and {@code *} passes as the wildcard that
     * includes the assume actions. The namespace is read whatever its case, as AWS reads an action
     * at all: "The prefix and the action name are case insensitive." It is read on {@code Action}
     * alone, since a statement naming {@code NotAction} grants every action but the ones it names,
     * the assume actions among them, and no recording says what AWS makes of that. Refusing either
     * would be a refusal of this emulator's own invention, where the cost of being narrow is only
     * that a document AWS would refuse is stored.
     *
     * <p>A statement that lets a shared OpenID Connect provider's users assume the role has to say whose they are, as
     * {@link IdentityProviderControls} reads it.
     */
    private static void checkTrustValues(String document) {
        JsonNode root = parse(document);
        if (root == null || !root.isObject()) {
            return;
        }
        for (JsonNode statement : statements(root)) {
            if (statement.has("NotPrincipal")) {
                throw malformed("Deny".equals(JsonNodes.asText(statement.path("Effect")))
                        ? TRUST_WITH_NOT_PRINCIPAL : TRUST_ALLOWING_NOT_PRINCIPAL);
            }
            if (!statement.hasNonNull("Effect")) {
                throw malformed(TRUST_WITHOUT_EFFECT);
            }
            if (!namesSomething(statement, "Principal")) {
                throw malformed(TRUST_WITHOUT_PRINCIPAL);
            }
            if (!statement.hasNonNull("Action") && !statement.hasNonNull("NotAction")) {
                throw malformed(TRUST_WITHOUT_ACTION);
            }
            if (statement.has("Resource")) {
                throw malformed(TRUST_WITH_RESOURCE);
            }
            checkPrincipals(statement.path("Principal"));
            for (String action : elementValues(statement, "Action")) {
                if (!ANY_ACTION.equals(action) && !namesStsNamespace(action)) {
                    throw malformed(TRUST_WITH_FOREIGN_ACTION);
                }
            }
            if (!TrustPolicyStatements.denies(statement) && WebIdentityTrustPolicyEvaluator.aboutAssuming(statement)) {
                IdentityProviderControls.refusal(statement, elementValues(statement.path("Principal"), "Federated"))
                        .ifPresent(refusal -> {
                            throw malformed(refusal);
                        });
            }
        }
    }

    /**
     * Refuses a principal that is none of its type's forms, as AWS records it on CreateRole: an AWS principal that is
     * "not a 12-digit account id or an ARN", in the words of the case, nor everybody nor the unique ID of a role or
     * user, and a service principal that is not the host name a service has. Whether the role or user an ARN names
     * exists is asked when the document is stored.
     */
    private static void checkPrincipals(JsonNode principals) {
        for (String principal : elementValues(principals, "AWS")) {
            if (!ANYBODY.equals(principal) && !AccountResolver.isAccountId(principal)
                    && !AwsArnUtils.looksLikeArn(principal) && !TrustPolicyPrincipalIds.isIdentityId(principal)) {
                throw invalidPrincipal("AWS", principal);
            }
        }
        for (String principal : elementValues(principals, "Service")) {
            if (!ANYBODY.equals(principal) && principal.indexOf('.') < 0) {
                throw invalidPrincipal("SERVICE", principal);
            }
        }
    }

    /** AWS's refusal of a principal, naming its type as AWS writes it there. */
    static AwsException invalidPrincipal(String type, String principal) {
        return malformed("Invalid principal in policy: \"" + type + "\":\"" + principal + "\"");
    }

    /**
     * Refuses a trust policy with a principal of a type the language has none of, such as {@code {"Lambda": ...}}, with
     * the line and the column its value begins at, as AWS records it. A type in other letters is not refused, as no
     * recording tells what AWS answers one.
     */
    private static void checkPrincipalTypes(String document) {
        try (JsonParser parser = MAPPER.createParser(document)) {
            for (JsonToken token = parser.nextToken(); token != null; token = parser.nextToken()) {
                if (token == JsonToken.PROPERTY_NAME && inPrincipal(parser.streamReadContext()) && StoredPolicyForm
                        .principalTypes().stream().noneMatch(parser.currentName()::equalsIgnoreCase)) {
                    parser.nextToken();
                    TokenStreamLocation value = parser.currentLocation();
                    throw malformed("Syntax error at position (" + value.getLineNr() + "," + value.getColumnNr() + ")");
                }
            }
        }
    }

    /** Whether {@code context} is the object a statement of the document has under {@code Principal}. */
    private static boolean inPrincipal(TokenStreamContext context) {
        TokenStreamContext statement = context.getParent();
        if (statement == null || !"Principal".equals(statement.currentName())) {
            return false;
        }
        TokenStreamContext holder = statement.getParent();
        if (holder != null && holder.inArray()) {
            holder = holder.getParent();
        }
        return holder != null && "Statement".equals(holder.currentName())
                && holder.getParent() != null && holder.getParent().inRoot();
    }

    /**
     * Whether an action value belongs to the namespace a trust policy's actions must come from,
     * read however the document spells it: AWS reads an action's prefix and name case
     * insensitively, so {@code STS:AssumeRole} is the action {@code sts:AssumeRole} is.
     */
    private static boolean namesStsNamespace(String action) {
        return action.regionMatches(true, 0, STS_NAMESPACE, 0, STS_NAMESPACE.length());
    }

    /**
     * Holds {@code document} to what an inline identity policy must be: the grammar, worded as the
     * identity validator words it, and the values the language defines.
     */
    static void checkInlinePolicy(String document) {
        if (document == null) {
            return;
        }
        checkIdentityGrammar(document, false);
        checkIdentityValues(document, POLICY_PARSE_FAILED);
    }

    /**
     * Holds {@code document} to what a managed policy must be, which is an inline policy's reading
     * and its statements' own elements besides: every statement of an identity-based policy names
     * the actions it is about and the resources they apply to. AWS's recordings of CreatePolicy add
     * the elements it has and no others, its statement IDs and the version it declares, which are not
     * asked of an inline policy: AWS records one of version 2008-10-17 taken there, and nothing on the
     * rest.
     */
    static void checkManagedPolicy(String document) {
        if (document == null) {
            return;
        }
        checkIdentityGrammar(document, true);
        checkIdentityValues(document, SYNTAX_ERRORS_IN_POLICY);
        checkManagedValues(parse(document));
    }

    /** A document that declares no version is taken, as no recording tells what AWS answers one. */
    private static void checkManagedValues(JsonNode root) {
        JsonNode version = root.path("Version");
        if (version.isValueNode() && !version.isNull() && !CURRENT_VERSION.equals(JsonNodes.asText(version))) {
            throw malformed(VERSION_BEFORE_2012);
        }
        Set<String> sids = new HashSet<>();
        for (JsonNode statement : statements(root)) {
            for (String sid : elementValues(statement, "Sid")) {
                if (!SID.matcher(sid).matches()) {
                    throw malformed(SID_OF_OTHER_CHARACTERS);
                }
                if (!sid.isEmpty() && !sids.add(sid)) {
                    throw malformed(SAME_SID_TWICE);
                }
            }
        }
    }

    /**
     * Whether {@code document} reads as a policy document at all, which is the grammar above
     * answered as a boolean for a caller that needs no sentence of its own.
     * {@link IamPolicyEvaluator} asks this of a document a request supplied, the four operations
     * taking one answering the input rather than deciding from a text they cannot read, so the
     * writes here and that gate hold a document to the same top-level shape.
     */
    static boolean readsAsPolicyDocument(String document) {
        return document != null && grammarDefect(document) == null;
    }

    private static void checkIdentityGrammar(String document, boolean statementElements) {
        Grammar defect = grammarDefect(document);
        if (defect == null) {
            defect = statementElementDefect(document, statementElements);
        }
        if (defect == null) {
            return;
        }
        throw malformed(switch (defect) {
            case SYNTAX, NO_STATEMENTS -> SYNTAX_ERRORS_IN_POLICY;
            case NO_ACTIONS -> STATEMENT_WITHOUT_ACTIONS;
            case NO_RESOURCES -> STATEMENT_WITHOUT_RESOURCES;
        });
    }

    /**
     * The values an identity-based document declares, read after the grammar and only for a
     * document the grammar accepted, so a text that is no policy is answered as one rather than
     * through whichever value it happens to carry.
     */
    private static void checkIdentityValues(String document, String unreadableEffect) {
        JsonNode root = parse(document);
        if (root == null || !root.isObject()) {
            return;
        }
        JsonNode version = root.get("Version");
        if (version != null && !version.isNull() && !StoredPolicyForm.VERSIONS.contains(JsonNodes.asText(version))) {
            throw malformed(SYNTAX_ERRORS_IN_POLICY);
        }
        for (JsonNode statement : statements(root)) {
            JsonNode effect = statement.get("Effect");
            if (effect != null && !EFFECTS.contains(JsonNodes.asText(effect))) {
                // Recorded against AWS: a string no effect spells ("Maybe") is a syntax error on every
                // write; any other miss (a case variant, a non-string) takes the caller's sentence.
                boolean undefinedName = effect.isTextual()
                        && EFFECTS.stream().noneMatch(JsonNodes.asText(effect)::equalsIgnoreCase);
                throw malformed(undefinedName ? SYNTAX_ERRORS_IN_POLICY : unreadableEffect);
            }
            // Recorded on CreatePolicy and on the inline writes: an identity policy says who it
            // is attached to by being attached, so a principal inside it is a document AWS
            // refuses. Either spelling of the element is one: the IAM reference puts them in one
            // sentence, "You cannot use the NotPrincipal element in an IAM identity-based policy
            // nor in an IAM role trust policy", and the recorded sentence is this package's answer
            // to both, the one AWS gives for the element it was recorded on. Of either, an empty object
            // is taken, also recorded on CreatePolicy, and {"AWS": []} is refused as one with an entry.
            if (namesPrincipal(statement, "Principal") || namesPrincipal(statement, "NotPrincipal")) {
                throw malformed(IDENTITY_WITH_PRINCIPAL);
            }
            for (String action : elementValues(statement, "Action", "NotAction")) {
                if (!prefacedByVendor(action)) {
                    throw malformed(ACTION_WITHOUT_VENDOR);
                }
            }
            for (String resource : elementValues(statement, "Resource", "NotResource")) {
                if (!AwsArnUtils.looksLikeArn(resource) && !ANY_RESOURCE.equals(resource)) {
                    throw malformed("Resource " + resource + " must be in ARN format or \""
                            + ANY_RESOURCE + "\".");
                }
            }
        }
    }

    /**
     * Why {@code document} is no policy document at all, or null when it is one. The one place the
     * top-level grammar is read, so every operation taking a document refuses the same texts.
     */
    private static Grammar grammarDefect(String document) {
        JsonNode root = parse(document);
        if (root == null || !root.isObject()) {
            return Grammar.SYNTAX;
        }
        return root.has("Statement") ? null : Grammar.NO_STATEMENTS;
    }

    /**
     * The element a statement of an identity-based policy names nothing for, or null when every
     * statement names both. A statement that is not an object is no statement, which is the syntax
     * defect rather than a missing element.
     */
    private static Grammar statementElementDefect(String document, boolean managed) {
        JsonNode root = parse(document);
        JsonNode declared = root == null ? null : root.get("Statement");
        if (declared == null) {
            return null;
        }
        // Statement is one statement object or a list of them: a string, a number or null is no
        // statement, for an inline policy as much as a managed one.
        if (!declared.isObject() && !declared.isArray()) {
            return Grammar.SYNTAX;
        }
        // A managed policy with no statement at all is refused; an inline one pinned as accepted.
        if (managed && (declared.isArray() && declared.isEmpty()
                || !StoredPolicyForm.DOCUMENT_ELEMENTS.containsAll(root.propertyNames()))) {
            return Grammar.SYNTAX;
        }
        for (JsonNode statement : declared.isArray() ? declared : List.of(declared)) {
            if (!statement.isObject()) {
                return Grammar.SYNTAX;
            }
            if (!managed) {
                continue;
            }
            if (!StoredPolicyForm.STATEMENT_ELEMENTS.containsAll(statement.propertyNames())
                    || statement.has("Action") && statement.has("NotAction")
                    || statement.has("Resource") && statement.has("NotResource")
                    || !readsAsCondition(statement.path("Condition"))) {
                return Grammar.SYNTAX;
            }
            if (!namesSomething(statement, "Action", "NotAction")) {
                return Grammar.NO_ACTIONS;
            }
            if (!namesSomething(statement, "Resource", "NotResource")) {
                return Grammar.NO_RESOURCES;
            }
        }
        return null;
    }

    /**
     * Whether a statement's Condition is the map from an operator to the condition keys it compares that the
     * language has there, each key with a value or a list of them. AWS records the refusal of a text for the map and
     * of an object for a key's value. A statement without one passes, and so does a null.
     */
    private static boolean readsAsCondition(JsonNode condition) {
        if (condition.isMissingNode() || condition.isNull()) {
            return true;
        }
        return condition.isObject() && condition.valueStream().allMatch(keys ->
                keys.isObject() && keys.valueStream().noneMatch(JsonNode::isObject));
    }

    /** The statements of a document the grammar accepted, a lone statement object included. */
    private static List<JsonNode> statements(JsonNode root) {
        JsonNode declared = root.get("Statement");
        if (declared == null) {
            return List.of();
        }
        List<JsonNode> statements = new ArrayList<>();
        for (JsonNode statement : declared.isArray() ? declared : List.of(declared)) {
            if (statement.isObject()) {
                statements.add(statement);
            }
        }
        return statements;
    }

    /**
     * Whether a statement names anything under any of {@code spellings}. An element that is absent,
     * null or an empty list names nothing, so it satisfies no requirement of the grammar.
     */
    private static boolean namesPrincipal(JsonNode statement, String spelling) {
        JsonNode element = statement.get(spelling);
        return element != null && !(element.isObject() && element.isEmpty());
    }

    private static boolean namesSomething(JsonNode statement, String... spellings) {
        for (String spelling : spellings) {
            JsonNode element = statement.get(spelling);
            if (element == null || element.isNull()) {
                continue;
            }
            if (element.isArray() && element.isEmpty()) {
                continue;
            }
            return true;
        }
        return false;
    }

    /**
     * Every value a statement names under {@code spellings}, in the order the document carries
     * them, which is how both pattern elements are read: the actions a statement is about and the
     * resources they apply to. A value that is no string names the text of that value, which is
     * how the {@code Version} and the {@code Effect} above are already read: a number or a boolean
     * is held to naming a value of its element rather than passed over, so {@code 123} and
     * {@code "123"} are refused alike. A null names nothing, as {@link #namesSomething} reads it,
     * and a list or an object is no value of these elements at all.
     */
    private static List<String> elementValues(JsonNode statement, String... spellings) {
        List<String> values = new ArrayList<>();
        for (String spelling : spellings) {
            JsonNode element = statement.get(spelling);
            if (element == null) {
                continue;
            }
            for (JsonNode value : element.isArray() ? element : List.of(element)) {
                if (value.isValueNode() && !value.isNull()) {
                    values.add(JsonNodes.asText(value));
                }
            }
        }
        return values;
    }

    /**
     * Whether an action value names the vendor the language asks for. The grammar writes an action
     * as "a service namespace, a colon, and the name of an action", and an action element may name
     * the bare wildcard instead, which stands for every action there is. So a value is prefaced
     * when it carries a namespace before a colon, whatever the name after it spells, the wildcards
     * the reference admits in an action name included ({@code s3:*} and {@code iam:*AccessKey*} are
     * its own examples). The namespace is asked for rather than looked up: no sentence says AWS
     * refuses an action whose vendor it does not publish, and refusing one here would turn a
     * service this emulator has yet to model into a document nobody can store.
     */
    private static boolean prefacedByVendor(String action) {
        return ANY_ACTION.equals(action) || action.indexOf(':') > 0;
    }

    private static JsonNode parse(String document) {
        if (document == null) {
            return null;
        }
        try {
            // The WHOLE text has to be the document: a member taking one takes "the complete,
            // valid JSON text of an IAM policy", so an object with anything after it is no policy
            // document, which is what FAIL_ON_TRAILING_TOKENS answers here.
            return MAPPER.readTree(document);
        } catch (JacksonException unreadable) {
            // Not JSON, so no policy document either, and the caller's sentence says so.
            return null;
        }
    }

    private static AwsException malformed(String message) {
        return new AwsException("MalformedPolicyDocument", message, 400);
    }
}
