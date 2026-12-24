package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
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
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static java.util.Map.entry;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An operation whose action the Service Reference authorizes on a resource type is checked on {@code *} while
 * {@code iam-request-resources.json} reads no resource from its request, so a policy written for one resource never
 * decides it. Each such operation Floci serves is listed here once somebody has looked at it, and leaves the list when
 * a rule of {@code regen_iam_request_resources.py} reads its resource.
 */
class OperationsCheckedOnEveryResourceTest {

    private static final Map<String, String> REVIEWED = Map.ofEntries(
            entry("cloudfront:ListDomainConflicts", "names its distribution or tenant in a structure of an XML body, "
                    + "which the table does not read"),
            entry("cloudtrail:StartQuery", "not served: the handler naming it is CloudWatch Logs'"),
            entry("cloudwatch:GetMetricData", "AWS does not require its type, dataset, and a request names none"),
            entry("cloudwatch:ListAlarmMuteRules", "not served: answered as an unknown operation"),
            entry("cloudwatch:ListMetrics", "AWS does not require its type, dataset, and a request names none"),
            entry("network-firewall:ListFirewallPolicies", "a list, its service's required types are not vendored yet"),
            entry("network-firewall:ListFirewalls", "a list, its service's required types are not vendored yet"),
            entry("ses:ListReputationEntities", "lists resources of any type, AWS requires a tenant, which none names"),
            entry("sso-oauth:CreateToken", "answered without credentials, so no policy decides it"));

    /** An operation's name as a handler that dispatches by it spells it. */
    private static final Pattern NAME = Pattern.compile("\"([A-Z]\\w+)\"");

    @Test
    void everyServedOperationCheckedOnEveryResourceIsReviewed() throws Exception {
        Set<String> scopes = RestControllerCatalogTest.scopes();
        Set<String> routed = new HashSet<>();
        read("rest-routes.json").path("models").forEach(model -> {
            String scope = IamAuthorizedActions.namespaceOf(model.path("credentialScope").asString());
            if (scopes.contains(scope)) {
                model.path("operations").propertyNames().forEach(name -> routed.add(scope + ":" + name));
            }
        });
        Set<String> served = servedRoutes(scopes);
        Set<String> names = namesInHandlers();

        Set<String> unread = new TreeSet<>();
        read("iam-request-resources.json").path("operations").properties().forEach(operation -> {
            JsonNode row = operation.getValue();
            if (row.path("types").isEmpty() || !row.path("resources").isEmpty() || row.has("targets")) {
                return;
            }
            String name = operation.getKey();
            if (routed.contains(name) ? served.contains(name)
                    : names.contains(name.substring(name.indexOf(':') + 1))) {
                unread.add(name);
            }
        });

        assertEquals(new TreeSet<>(REVIEWED.keySet()), unread, "read the resource these name with a rule of "
                + "regen_iam_request_resources.py, or list them with the reason; remove those the table reads now");
    }

    /** The operations of the scopes' models whose route a controller serves. */
    private static Set<String> servedRoutes(Set<String> scopes) throws Exception {
        Set<String> served = new HashSet<>();
        for (Class<?> controller : RestControllerCatalogTest.controllers()) {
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
