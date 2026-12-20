package io.floci.aws.services.eks;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The endpoint name every caller may be given ({@code floci.services.eks.report-endpoint-name}) is for callers alone.
 * Resolved from Floci's own process it is the name of an endpoint of EKS itself, so Floci never connects to it: what
 * reads it is what answers a caller, the EKS API's cluster responses and a stack's {@code Endpoint} attribute. Floci's
 * own clients of a cluster read its stored endpoint, or its API server's address in the cluster's VPC. A new reader
 * fails here, to be given the stored endpoint or added on purpose.
 */
class EksReportedEndpointNameReadersTest {

    private static final Path MAIN = Path.of("src/main/java");

    @Test
    void onlyAnswersToCallersReadTheEndpointNameEveryCallerIsGiven() throws IOException {
        // The manager decides the name; the controller and the service's stack endpoint read it.
        assertEquals(Set.of("EksClusterManager.java", "EksController.java", "EksService.java"),
                sourcesNaming("endpointNameForEveryCaller("));
        // The service decides a stack's endpoint; the CloudFormation provisioner publishes it as an attribute.
        assertEquals(Set.of("EksCfnProvisioner.java", "EksService.java"), sourcesNaming("stackEndpoint("));
        // The setting is read where the name is decided, and declared in the configuration.
        assertEquals(Set.of("EksClusterManager.java", "EmulatorConfig.java"), sourcesNaming("reportEndpointName()"));
    }

    private static Set<String> sourcesNaming(String call) throws IOException {
        Set<String> sources = new TreeSet<>();
        try (Stream<Path> files = Files.walk(MAIN)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                if (Files.readString(file).contains(call)) {
                    sources.add(file.getFileName().toString());
                }
            }
        }
        return sources;
    }
}
