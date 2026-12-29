package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.ResolvedServiceCatalog;
import io.floci.aws.testing.RestControllers;
import jakarta.ws.rs.core.MultivaluedHashMap;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.function.BiPredicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.util.Map.entry;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/**
 * An operation whose action the Service Reference authorizes on a resource type is checked on {@code *} while
 * {@code iam-request-resources.json} reads no resource from its request, so a policy written for one resource never
 * decides it. Each such operation Floci serves is listed here once somebody has looked at it, and leaves the list when
 * a rule of {@code regen_iam_request_resources.py} reads its resource.
 */
class OperationsCheckedOnEveryResourceTest {

    /**
     * DAX's management actions, its tag calls among them, "can't scope API actions to a specific resource. The
     * {@code Resource} element must be set to {@code "*"}"
     * (<a href="https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/DAX.cluster-management.html">DynamoDB
     * Developer Guide</a>).
     */
    private static final String DAX_MANAGEMENT = "AWS checks DAX's management actions on * alone";

    /**
     * Amplify's backend actions list several types each, {@code backend} and {@code environment} for GetBackend, and
     * the ARN of every one of them takes the app's id alone. Which of them AWS requires is not in the vendored
     * reference, so no rule chooses one.
     */
    private static final String AMPLIFY_BACKEND = "its types all take the app's id, the required ones are not vendored";

    /**
     * An outbound connection names two domains, the local one and the remote one. The Service Reference requires the
     * type {@code domain} for it and does not say which of the two, nor does the OpenSearch Service Developer Guide,
     * so no rule chooses one.
     */
    private static final String OUTBOUND_CONNECTION = "names two domains, AWS does not say which of them it checks";

    private static final Map<String, String> REVIEWED = Map.ofEntries(
            entry("amplify:GetArtifactUrl", "names a test artifact by its id alone, and no job of Floci's has one"),
            entry("amplifybackend:CreateBackendAPI", AMPLIFY_BACKEND),
            entry("amplifybackend:CreateBackendAuth", AMPLIFY_BACKEND),
            entry("amplifybackend:CreateBackendStorage", AMPLIFY_BACKEND),
            entry("amplifybackend:CreateToken", AMPLIFY_BACKEND),
            entry("amplifybackend:DeleteBackend", AMPLIFY_BACKEND),
            entry("amplifybackend:DeleteBackendAPI", AMPLIFY_BACKEND),
            entry("amplifybackend:DeleteBackendAuth", AMPLIFY_BACKEND),
            entry("amplifybackend:DeleteBackendStorage", AMPLIFY_BACKEND),
            entry("amplifybackend:DeleteToken", AMPLIFY_BACKEND),
            entry("amplifybackend:GenerateBackendAPIModels", AMPLIFY_BACKEND),
            entry("amplifybackend:GetBackend", AMPLIFY_BACKEND),
            entry("amplifybackend:GetBackendAPI", AMPLIFY_BACKEND),
            entry("amplifybackend:GetBackendAPIModels", AMPLIFY_BACKEND),
            entry("amplifybackend:GetBackendAuth", AMPLIFY_BACKEND),
            entry("amplifybackend:GetBackendJob", AMPLIFY_BACKEND),
            entry("amplifybackend:GetBackendStorage", AMPLIFY_BACKEND),
            entry("amplifybackend:GetToken", AMPLIFY_BACKEND),
            entry("amplifybackend:ImportBackendAuth", AMPLIFY_BACKEND),
            entry("amplifybackend:ImportBackendStorage", AMPLIFY_BACKEND),
            entry("amplifybackend:ListBackendJobs", AMPLIFY_BACKEND),
            entry("amplifybackend:RemoveAllBackends", AMPLIFY_BACKEND),
            entry("amplifybackend:UpdateBackendAPI", AMPLIFY_BACKEND),
            entry("amplifybackend:UpdateBackendAuth", AMPLIFY_BACKEND),
            entry("amplifybackend:UpdateBackendJob", AMPLIFY_BACKEND),
            entry("amplifybackend:UpdateBackendStorage", AMPLIFY_BACKEND),
            entry("cloudtrail:StartQuery", "not served: the handler naming it is CloudWatch Logs'"),
            entry("cloudwatch:GetMetricData", "AWS does not require its type, dataset, and a request names none"),
            entry("cloudwatch:ListAlarmMuteRules", "not served: answered as an unknown operation"),
            entry("cloudwatch:ListMetrics", "AWS does not require its type, dataset, and a request names none"),
            entry("continuum:ListEnvironments", "not served: the route is MWAA's, signed for airflow"),
            entry("dax:ListTags", DAX_MANAGEMENT),
            entry("dax:TagResource", DAX_MANAGEMENT),
            entry("dax:UntagResource", DAX_MANAGEMENT),
            entry("es:CreateOutboundConnection", OUTBOUND_CONNECTION),
            entry("es:CreateOutboundCrossClusterSearchConnection", OUTBOUND_CONNECTION),
            entry("iotsitewise:DescribeAction", "not served: the route is FIS's, signed for fis"),
            entry("network-firewall:ListFirewallPolicies", "a list, its service's required types are not vendored yet"),
            entry("network-firewall:ListFirewalls", "a list, its service's required types are not vendored yet"),
            entry("route53:ListTagsForResources", "its ids are a list in the XML body, which no rule reads yet"),
            entry("sdb:Select", "not served: the handler naming it is DynamoDB's, whose Select is a member"),
            entry("ses:ListReputationEntities", "lists resources of any type, AWS requires a tenant, which none names"),
            entry("sso-oauth:CreateToken", "answered without credentials, so no policy decides it"));

    /**
     * The types an action requires that no row of its operation reads, by the operation. Glue's list what a catalog or
     * a database holds. AWS's policy for Athena allows {@code glue:GetDatabases} on one database alone
     * (<a href="https://docs.aws.amazon.com/athena/latest/ug/fine-grained-access-to-glue-resources.html">Athena User
     * Guide</a>), so a check on every one could refuse what AWS allows. Bedrock's lists the tags of the resource its
     * ARN gives, and Floci keeps none of the types left out.
     */
    private static final Map<String, String> PARTLY_READ = Map.of(
            "bedrock:ListTagsForResource", "advanced-prompt-optimization-job, model-copy-job, smart-router",
            "glue:GetConnections", "connection",
            "glue:GetDatabases", "database",
            "glue:GetTables", "table",
            "glue:GetUserDefinedFunctions", "userdefinedfunction",
            "glue:SearchTables", "database, table");

    /**
     * The namespaces Floci serves no request of, though another service's handlers spell the names of their operations:
     * S3 Object Lambda's are S3's, asked through an Object Lambda access point, and Floci stores none. CodeConnections'
     * ListConnections is EventBridge's.
     */
    private static final Set<String> NOT_SERVED = Set.of("codeconnections", "s3-object-lambda");

    /** An operation's name as a handler that dispatches by it spells it. */
    private static final Pattern NAME = Pattern.compile("\"([A-Z]\\w+)\"");

    @Test
    void everyServedOperationCheckedOnEveryResourceIsReviewed() throws Exception {
        assertEquals(new TreeSet<>(REVIEWED.keySet()), served((operation, row) -> !row.path("types").isEmpty()
                        && row.path("resources").isEmpty() && !row.has("targets")),
                "read the resource these name with a rule of regen_iam_request_resources.py, or list them with the "
                        + "reason; remove those the table reads now");
    }

    /**
     * A policy for one of several resources an action requires decides an operation only while the table reads that one
     * too. The types come from the vendored Service Authorization Reference, for the namespaces it is granted.
     */
    @Test
    void everyServedOperationCheckedOnPartOfWhatItsActionRequiresIsReviewed() throws Exception {
        JsonNode required = JacksonConfig.jsonMapper().readTree(Files.readString(
                Path.of("tools/aws/sources/required-resource-types.json"))).path("namespaces");
        Map<String, String> missing = new TreeMap<>();
        Set<String> served = served((operation, row) -> {
            String[] action = row.path("action").asString().split(":", 2);
            Set<String> types = new TreeSet<>();
            required.path(action[0]).path("actions").path(action[1]).forEach(type -> {
                if (type.asString().endsWith("*")) {
                    types.add(type.asString().substring(0, type.asString().length() - 1));
                }
            });
            // The things an operation's targets name are checked beside what its rows read (StartInstances' instances).
            row.path("targets").path("prefixes").propertyNames().forEach(types::remove);
            for (String part : new String[]{"resources", "makes"}) {
                row.path(part).forEach(resource -> {
                    types.remove(resource.path("type").asString(""));
                    resource.path("types").forEach(type -> types.remove(type.asString()));
                });
            }
            missing.put(operation, String.join(", ", types));
            return !types.isEmpty() && !row.path("resources").isEmpty();
        });
        missing.keySet().retainAll(served);

        assertEquals(new TreeMap<>(PARTLY_READ), missing, "read the types these leave out with a rule of "
                + "regen_iam_request_resources.py, or list them with the reason; remove those the table reads now");
    }

    /** The operations Floci serves of those {@code asked} takes, by their name and their row of the table. */
    private static Set<String> served(BiPredicate<String, JsonNode> asked) throws Exception {
        Set<String> scopes = RestControllerCatalogTest.scopes();
        ResolvedServiceCatalog catalog =
                new ResolvedServiceCatalog(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
        NOT_SERVED.forEach(namespace -> assertTrue(
                !scopes.contains(namespace) && catalog.byCredentialScope(namespace).isEmpty(),
                namespace + " is served now, so its operations must be reviewed"));
        Set<String> routed = new HashSet<>();
        read("rest-routes.json").path("models").forEach(model -> {
            String scope = IamAuthorizedActions.namespaceOf(model.path("credentialScope").asString());
            if (scopes.contains(scope)) {
                model.path("operations").propertyNames().forEach(name -> routed.add(scope + ":" + name));
            }
        });
        Set<String> routes = servedRoutes(scopes);
        Set<String> names = namesInHandlers();

        Set<String> served = new TreeSet<>();
        read("iam-request-resources.json").path("operations").properties().forEach(operation -> {
            String name = operation.getKey();
            if (NOT_SERVED.contains(name.substring(0, name.indexOf(':')))) {
                return;
            }
            if (asked.test(name, operation.getValue()) && (routed.contains(name) ? routes.contains(name)
                    : names.contains(name.substring(name.indexOf(':') + 1)))) {
                served.add(name);
            }
        });
        return served;
    }

    /** The operations of the scopes' models whose route a controller serves. */
    private static Set<String> servedRoutes(Set<String> scopes) throws Exception {
        Set<String> served = new HashSet<>();
        for (Class<?> controller : RestControllers.all()) {
            for (Method method : controller.getDeclaredMethods()) {
                String httpMethod = RestControllerCatalogTest.httpMethod(method);
                if (httpMethod == null) {
                    continue;
                }
                String path = RestControllerCatalogTest.modelPath(controller, method);
                for (String scope : scopes) {
                    IamRestRoutes.vendored().match(scope, httpMethod, path, new MultivaluedHashMap<>())
                            .ifPresent(match -> served.add(scope + ":" + match.operation()));
                }
            }
        }
        assertTrue(served.size() > 1000, "the scan found only " + served.size() + " served routes");
        return served;
    }

    /** Every operation name the sources spell, whichever service's: any other operation is served by its name. */
    private static Set<String> namesInHandlers() throws IOException {
        Set<String> names = new HashSet<>();
        try (Stream<Path> sources = Files.walk(Path.of("src/main/java"))) {
            for (Path source : sources.filter(file -> file.toString().endsWith(".java")).toList()) {
                Matcher name = NAME.matcher(Files.readString(source));
                while (name.find()) {
                    names.add(name.group(1));
                }
            }
        }
        return names;
    }

    private static JsonNode read(String table) throws IOException {
        try (InputStream in = IamAuthorizedActions.class.getResourceAsStream("/aws/" + table)) {
            return JacksonConfig.jsonMapper().readTree(in);
        }
    }
}
