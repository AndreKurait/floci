package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The shape CloudFormation asks of a template before it creates or changes anything: its sections, how many members
 * they have and how those are named, the members of a parameter, a mapping, a condition, a resource and an output, and
 * the arguments of the intrinsic functions. The refusals are worded as AWS's evaluation suite records them.
 *
 * <p>A template with a macro is held to the rules of its parameters alone, as its other sections are the macro's to
 * write.
 *
 * @see <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/template-anatomy.html">Template sections</a>
 * @see <a href="https://docs.aws.amazon.com/AWSCloudFormation/latest/UserGuide/cloudformation-limits.html">Quotas</a>
 * @see <a href="https://github.com/aws/aws-emulator-evaluation-suite/tree/main/wire/cloudformation">The recorded refusals</a>
 */
final class CloudFormationTemplateRules {

    private static final Set<String> SECTIONS = Set.of("AWSTemplateFormatVersion", "Description", "Metadata",
            "Parameters", "Rules", "Mappings", "Conditions", "Transform", "Hooks", "Resources", "Outputs");
    /** {@code Description} and {@code Version} are none on AWS's page, but no source says that AWS refuses them. */
    private static final Set<String> RESOURCE_ATTRIBUTES = Set.of("Type", "Properties", "Condition", "DependsOn",
            "Metadata", "DeletionPolicy", "UpdateReplacePolicy", "CreationPolicy", "UpdatePolicy", "Description",
            "Version");
    private static final Map<String, Set<String>> RESOURCE_POLICIES = Map.of(
            "DeletionPolicy", Set.of("Delete", "Retain", "RetainExceptOnCreate", "Snapshot"),
            "UpdateReplacePolicy", Set.of("Delete", "Retain", "Snapshot"));
    private static final Set<String> CONDITION_FUNCTIONS =
            Set.of("Fn::And", "Fn::Or", "Fn::Not", "Fn::Equals", "Condition");
    private static final Set<String> PARAMETER_TYPES = Set.of("String", "Number", "CommaDelimitedList");
    private static final String FORMAT_VERSION = "2010-09-09";
    private static final int MAX_MEMBERS = 200;
    private static final int MAX_RESOURCES = 500;
    private static final int MAX_DESCRIPTION = 1024;
    private static final int MAX_NAME = 255;
    private static final int MAX_EXPORT_NAME = 256;
    private static final Pattern ALPHANUMERIC = Pattern.compile("[A-Za-z0-9]+");
    private static final Pattern EXPORT_NAME = Pattern.compile("[A-Za-z0-9:-]+");
    private static final Pattern SUB_VARIABLE = Pattern.compile("\\$\\{([^}]*)}");
    private static final Pattern SUB_VARIABLE_NAME = Pattern.compile("[A-Za-z0-9_.:]+");
    private static final String NO_DEPENDENCY = "must not depend on any resources, imported values, or Fn::GetAZs";

    private final JsonNode template;
    private final Set<String> parameters;
    private final Set<String> conditions;
    private final Set<String> resources;

    private CloudFormationTemplateRules(JsonNode template) {
        this.template = template;
        this.parameters = names("Parameters");
        this.conditions = names("Conditions");
        this.resources = names("Resources");
    }

    /** Refuses what ValidateTemplate and every operation that is given a template refuse. */
    static void require(JsonNode template) {
        new CloudFormationTemplateRules(template).requireShape();
    }

    /** Refuses what ValidateTemplate leaves to the operation that creates or updates a stack. */
    static void requireDeployable(JsonNode template) {
        CloudFormationTemplateRules rules = new CloudFormationTemplateRules(template);
        if (!rules.isTransformed()) {
            rules.requireEvaluableConditions();
            rules.requireNoCycle();
            rules.requireDefinedConditions();
            rules.requireExportNames();
        }
    }

    static void requireNoConditionCycle(JsonNode template) {
        new CloudFormationTemplateRules(template).requireNoCycle();
    }

    private Set<String> names(String section) {
        return new LinkedHashSet<>(template.path(section).propertyNames());
    }

    private boolean isTransformed() {
        return template.has("Transform") || !template.findValues("Fn::Transform").isEmpty();
    }

    private void requireShape() {
        boolean isTransformed = isTransformed();
        List<String> unknown = template.propertyNames().stream().filter(name -> !SECTIONS.contains(name)).toList();
        if (!isTransformed && !unknown.isEmpty()) {
            throw refusal("Invalid template property or properties [" + String.join(", ", unknown) + "]");
        }
        String version = JsonNodes.asText(template.path("AWSTemplateFormatVersion"), FORMAT_VERSION);
        if (!FORMAT_VERSION.equals(version)) {
            throw formatError(version + " is not a supported value forAWSTemplateFormatVersion.");
        }
        if (JsonNodes.asText(template.path("Description"), "").length() > MAX_DESCRIPTION) {
            throw formatError("'Description' length is greater than " + MAX_DESCRIPTION + ".");
        }
        requireParameters(template.path("Parameters"));
        if (!isTransformed) {
            requireMappings(template.path("Mappings"));
            requireConditions(template.path("Conditions"));
            requireResources(template.path("Resources"));
            requireOutputs(template.path("Outputs"));
            template.path("Resources").forEach(resource -> requireFunctions(resource.path("Properties")));
            template.path("Outputs").forEach(this::requireFunctions);
        }
    }

    private void requireParameters(JsonNode declarations) {
        if (declarations.has("Fn::Transform")) {
            return;
        }
        requireCount("Parameter count ", declarations);
        for (Map.Entry<String, JsonNode> declared : declarations.properties()) {
            requireName("Parameter name ", declared.getKey());
            JsonNode declaration = declared.getValue();
            String type = JsonNodes.asText(declaration.path("Type"), "String");
            if (!PARAMETER_TYPES.contains(type) && !type.startsWith("AWS::") && !type.startsWith("List<")) {
                throw formatError("Unrecognized parameter type: " + type);
            }
            if (declaration.has("AllowedValues") && !declaration.get("AllowedValues").isArray()
                    && !declaration.get("AllowedValues").has("Fn::Transform")) {
                throw formatError("Every AllowedValues member must be a list.");
            }
            if (declaration.path("Default").isContainer() && !declaration.get("Default").has("Fn::Transform")) {
                throw formatError("Every Default member must be a string.");
            }
        }
    }

    private static void requireMappings(JsonNode mappings) {
        requireCount("Mappings count ", mappings);
        for (Map.Entry<String, JsonNode> mapping : mappings.properties()) {
            if (!ALPHANUMERIC.matcher(mapping.getKey()).matches()) {
                throw formatError("Mappings name '" + mapping.getKey() + "' is non alphanumeric.");
            }
            for (Map.Entry<String, JsonNode> key : mapping.getValue().properties()) {
                if (!key.getValue().isObject()) {
                    throw formatError("Every Mappings member " + key.getKey() + " must be a map");
                }
                requireCount("Mappings attribute count ", key.getValue());
                if (key.getValue().valueStream().anyMatch(JsonNode::isObject)) {
                    throw formatError("Every Mappings attribute must be a String or a List.");
                }
            }
        }
    }

    private void requireConditions(JsonNode expressions) {
        Set<String> undefined = new LinkedHashSet<>();
        Set<String> unresolved = new LinkedHashSet<>();
        for (JsonNode expression : expressions) {
            visitFunctions(expression, (function, argument) -> {
                switch (function) {
                    case "Fn::And", "Fn::Or" -> requireThat(argument.isArray() && argument.size() >= 2
                            && argument.size() <= 10, "every " + function
                            + " object requires a list of at least 2 and at most 10 boolean parameters.");
                    case "Fn::Not" -> requireThat(isList(argument, 1),
                            "Fn::Not requires a list argument with one element");
                    case "Fn::Equals" -> requireThat(isList(argument, 2),
                            "every Fn::Equals object requires a list of 2 string parameters.");
                    case "Condition" -> addUnless(conditions, argument, undefined);
                    case "Ref" -> {
                        if (!CloudFormationTemplateEngine.isPseudoParameter(JsonNodes.asText(argument))) {
                            addUnless(parameters, argument, unresolved);
                        }
                    }
                    default -> requireArguments(function, argument);
                }
            });
        }
        if (!undefined.isEmpty()) {
            throw formatError("Unresolved condition dependencies [" + String.join(", ", undefined)
                    + "] in the Conditions block of the template");
        }
        if (!unresolved.isEmpty()) {
            throw formatError("Unresolved dependencies [" + String.join(", ", unresolved)
                    + "]. Cannot reference resources in the Conditions block of the template");
        }
    }

    private static void addUnless(Set<String> known, JsonNode name, Set<String> missing) {
        if (name.isString() && !known.contains(name.stringValue())) {
            missing.add(name.stringValue());
        }
    }

    private void requireResources(JsonNode definitions) {
        if (definitions.isEmpty()) {
            throw formatError("At least one Resources member must be defined.");
        }
        if (definitions.size() > MAX_RESOURCES) {
            throw formatError("Number of resources, " + definitions.size() + ", is greater than maximum allowed, "
                    + MAX_RESOURCES);
        }
        for (Map.Entry<String, JsonNode> resource : definitions.properties()) {
            String name = resource.getKey();
            JsonNode definition = resource.getValue();
            if (!definition.isObject()) {
                throw formatError("[/Resources/" + name + "] resource definition is malformed");
            }
            requireName("Resource name ", name);
            if (!definition.has("Type")) {
                throw formatError("[/Resources/" + name + "] Every Resources object must contain a Type member.");
            }
            definition.propertyNames().stream().filter(attribute -> !RESOURCE_ATTRIBUTES.contains(attribute))
                    .findFirst().ifPresent(attribute -> {
                        throw refusal("Invalid template resource property '" + attribute + "'");
                    });
            requireCondition(definition);
            JsonNode dependsOn = definition.path("DependsOn");
            if (definition.has("DependsOn") && !dependsOn.isString()
                    && !(dependsOn.isArray() && dependsOn.valueStream().allMatch(JsonNode::isString))) {
                throw formatError("DependsOn must be a string or list of strings.");
            }
            RESOURCE_POLICIES.forEach((policy, values) -> {
                JsonNode value = definition.path(policy);
                if (value.isString() && !values.contains(value.stringValue())) {
                    throw formatError("Unrecognized " + policy + " " + value.stringValue() + " for resource " + name);
                }
            });
        }
    }

    private void requireCondition(JsonNode member) {
        JsonNode condition = member.path("Condition");
        if (member.has("Condition") && !condition.isString()) {
            throw formatError("Every Condition member must be a string.");
        }
        if (condition.isString() && !conditions.contains(condition.stringValue())) {
            throw formatError("Condition " + condition.stringValue() + " is not defined.");
        }
    }

    private void requireOutputs(JsonNode outputs) {
        requireCount("Outputs count ", outputs);
        for (Map.Entry<String, JsonNode> entry : outputs.properties()) {
            JsonNode output = entry.getValue();
            if (!ALPHANUMERIC.matcher(entry.getKey()).matches()) {
                throw formatError("Outputs name '" + entry.getKey() + "' is non alphanumeric.");
            }
            if (!output.has("Value")) {
                throw formatError("Every Outputs member must contain a Value object");
            }
            requireCondition(output);
            if (output.get("Value").has("Fn::GetAZs")) {
                throw formatError("The Value field of every Outputs member must evaluate to a String.");
            }
            if (output.has("Export")) {
                String malformed = "Output " + entry.getKey() + " is malformed. ";
                JsonNode name = output.get("Export").path("Name");
                if (name.isMissingNode()) {
                    throw formatError(malformed + "The Name field of every Export member is required.");
                }
                if (dependsOnResources(name)) {
                    throw formatError(malformed + " The Name field of Export " + NO_DEPENDENCY + ".");
                }
            }
        }
    }

    private void requireFunctions(JsonNode value) {
        visitFunctions(value, this::requireArguments);
    }

    private void requireArguments(String function, JsonNode argument) {
        switch (function) {
            case "Fn::Join" -> requireThat(isList(argument, 2), "every Fn::Join object requires two parameters, "
                    + "(1) a string delimiter and (2) a list of strings to be joined or a function that returns a list "
                    + "of strings (such as Fn::GetAZs) to be joined.");
            case "Fn::Split" -> requireThat(isList(argument, 2), "every Fn::Split object requires two parameters, "
                    + "(1) a string delimiter and (2) a string to be split or a function that returns a string to be "
                    + "split.");
            case "Fn::Select" -> requireThat(isList(argument, 2),
                    "Fn::Select requires a list argument with two elements: an integer index and a list");
            case "Fn::Cidr" -> requireThat(isList(argument, 3), "every Fn::Cidr object requires two parameters, "
                    + "(1) a string of CIDR Block, (2) a number of Count of subnets and (3 Optional) a number of Size "
                    + "of subnet");
            case "Fn::Base64", "Fn::GetAZs" -> requireThat(!argument.isArray(),
                    "every " + function + " object must have a String-typed value.");
            // AWS takes the fourth argument, a DefaultValue, only with the transform AWS::LanguageExtensions.
            case "Fn::FindInMap" -> requireThat(isList(argument, 3)
                    || isList(argument, 4) && argument.get(3).has("DefaultValue"), "every Fn::FindInMap object "
                    + "requires three parameters, the map name, map key and the attribute for return value");
            case "Fn::If" -> requireThat(isList(argument, 3), "Fn::If requires a list argument with three elements");
            case "Fn::ImportValue" -> requireThat(!dependsOnResources(argument),
                    "the attribute in Fn::ImportValue " + NO_DEPENDENCY);
            case "Fn::Sub" -> requireThat(subVariables(argument).stream()
                    .allMatch(name -> SUB_VARIABLE_NAME.matcher(name).matches()), "variable names in Fn::Sub syntax "
                    + "must contain only alphanumeric characters, underscores, periods, and colons");
            default -> {
                // A Ref or a Fn::GetAtt is checked by what it names, and other names are no functions.
            }
        }
    }

    /** Whether the value of an export or an import reads what is known only once the stack is made. */
    private boolean dependsOnResources(JsonNode value) {
        boolean[] depends = {false};
        visitFunctions(value, (function, argument) -> depends[0] |= switch (function) {
            case "Fn::GetAtt", "Fn::ImportValue", "Fn::GetAZs" -> true;
            case "Ref" -> resources.contains(JsonNodes.asText(argument));
            case "Fn::Sub" -> subVariables(argument).stream().map(name -> name.split("\\.", 2)[0])
                    .anyMatch(name -> resources.contains(name) && !argument.path(1).has(name));
            default -> false;
        });
        return depends[0];
    }

    /** The variables a {@code Fn::Sub} replaces; <code>${!Name}</code> stands for the text <code>${Name}</code>. */
    private static List<String> subVariables(JsonNode argument) {
        JsonNode text = argument.isArray() ? argument.path(0) : argument;
        Matcher variables = SUB_VARIABLE.matcher(JsonNodes.asText(text, ""));
        return variables.results().map(variable -> CloudFormationTemplateEngine.subVariable(variable.group(1)))
                .filter(name -> !name.startsWith("!")).toList();
    }

    private void requireEvaluableConditions() {
        for (JsonNode expression : template.path("Conditions")) {
            requireThat(!expression.has("Fn::If"), "Fn::If cannot be preprocessed");
            if (expression.size() != 1 || !CONDITION_FUNCTIONS.contains(firstName(expression))) {
                throw formatError("Conditions can only be boolean operations on parameters and other conditions");
            }
        }
    }

    /** Goes from condition to condition without recursion, as their chain can be as long as the template. */
    private void requireNoCycle() {
        Set<String> ended = new HashSet<>();
        for (String condition : conditions) {
            LinkedHashMap<String, Iterator<String>> path = new LinkedHashMap<>();
            path.put(condition, conditionsReadBy(condition));
            while (!path.isEmpty()) {
                Map.Entry<String, Iterator<String>> last = path.lastEntry();
                if (ended.contains(last.getKey()) || !last.getValue().hasNext()) {
                    ended.add(path.pollLastEntry().getKey());
                    continue;
                }
                String read = last.getValue().next();
                if (path.containsKey(read)) {
                    throw formatError("Found circular condition dependency between " + last.getKey() + " and " + read);
                }
                path.put(read, conditionsReadBy(read));
            }
        }
    }

    private Iterator<String> conditionsReadBy(String condition) {
        List<String> read = new ArrayList<>();
        visitFunctions(template.path("Conditions").path(condition), (function, argument) -> {
            if ("Condition".equals(function) && argument.isString()) {
                read.add(argument.stringValue());
            }
        });
        return read.iterator();
    }

    private void requireDefinedConditions() {
        ConditionReads reads = new ConditionReads();
        template.path("Resources").forEach(resource -> visitFunctions(resource.path("Properties"), reads));
        template.path("Outputs").forEach(output -> visitFunctions(output, reads));
    }

    /** Refuses a {@code Fn::If} by a condition that the template does not have. */
    private final class ConditionReads implements FunctionVisitor {
        @Override
        public void visit(String function, JsonNode argument) {
            if ("Fn::If".equals(function) && argument.path(0).isString()) {
                String condition = argument.get(0).stringValue();
                requireThat(conditions.contains(condition),
                        "unresolved condition dependency " + condition + " in Fn::If");
            }
        }
    }

    /** Of the names that are written out. The outputs of a condition may share one, as only one of them may be made. */
    private void requireExportNames() {
        Set<String> given = new HashSet<>();
        Set<String> repeated = new LinkedHashSet<>();
        for (Map.Entry<String, JsonNode> output : template.path("Outputs").properties()) {
            JsonNode name = output.getValue().path("Export").path("Name");
            if (!name.isString()) {
                continue;
            }
            String malformed = "Output " + output.getKey()
                    + " is malformed. The Name field of every Export member must ";
            if (name.stringValue().length() > MAX_EXPORT_NAME) {
                throw formatError(malformed + "not be longer than " + MAX_EXPORT_NAME + " characters.");
            }
            if (!EXPORT_NAME.matcher(name.stringValue()).matches()) {
                throw formatError(malformed
                        + "be specified and consist only of alphanumeric characters, colons, or hyphens.");
            }
            if (!output.getValue().has("Condition") && !given.add(name.stringValue())) {
                repeated.add(name.stringValue());
            }
        }
        if (!repeated.isEmpty()) {
            throw formatError("The Outputs section contains duplicate Export names: [" + String.join(", ", repeated)
                    + "]. Specify a unique name for each export.");
        }
    }

    private interface FunctionVisitor {
        void visit(String function, JsonNode argument);
    }

    /** Gives {@code visitor} each object of one member in {@code value}, in the order of the template. */
    private static void visitFunctions(JsonNode value, FunctionVisitor visitor) {
        Deque<JsonNode> pending = new ArrayDeque<>(List.of(value));
        while (!pending.isEmpty()) {
            JsonNode node = pending.removeFirst();
            if (node.isObject() && node.size() == 1) {
                visitor.visit(firstName(node), node.iterator().next());
            }
            pushAll(node, pending::addFirst);
        }
    }

    private static void pushAll(JsonNode node, Consumer<JsonNode> push) {
        node.valueStream().toList().reversed().forEach(push);
    }

    private static String firstName(JsonNode node) {
        return node.isObject() ? node.propertyNames().iterator().next() : "";
    }

    private static boolean isList(JsonNode argument, int size) {
        return argument.isArray() && argument.size() == size;
    }

    private static void requireCount(String what, JsonNode members) {
        if (members.size() > MAX_MEMBERS) {
            throw formatError(what + members.size() + " is greater than max allowed " + MAX_MEMBERS);
        }
    }

    private static void requireName(String what, String name) {
        if (!ALPHANUMERIC.matcher(name).matches()) {
            throw formatError(what + name + " is non alphanumeric.");
        }
        if (name.length() > MAX_NAME) {
            throw formatError(what + "'" + name + "' length is greater than " + MAX_NAME + ".");
        }
    }

    private static void requireThat(boolean isMet, String message) {
        if (!isMet) {
            throw refusal("Template error: " + message);
        }
    }

    private static AwsException formatError(String message) {
        return refusal("Template format error: " + message);
    }

    private static AwsException refusal(String message) {
        return new AwsException("ValidationError", message, 400);
    }
}
