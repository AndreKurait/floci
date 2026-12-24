package io.floci.aws.services.cloudmap;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.servicediscovery.ServiceDiscoveryClient;
import software.amazon.awssdk.services.servicediscovery.model.Operation;
import software.amazon.awssdk.services.servicediscovery.model.OperationNotFoundException;
import software.amazon.awssdk.services.servicediscovery.model.OperationTargetType;
import software.amazon.awssdk.services.servicediscovery.model.ServiceDiscoveryException;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * GetOperation, which names an operation alone, is checked on the namespace and the service the operation acts on, as
 * the Service Authorization Reference lists {@code namespace} and {@code service} for it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudMapOperationIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "731000000222";
    private static final String ARN = "arn:aws:servicediscovery:us-east-1:" + ACCOUNT + ":";
    private static final String GET = "servicediscovery:GetOperation";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aDenyOnANamespaceRefusesItsOperationsAndNotAnothers() {
        try (ServiceDiscoveryClient root = client(ACCOUNT)) {
            String deniedOperation = createNamespace(root);
            String allowedOperation = createNamespace(root);
            String denied = namespaceOf(root, deniedOperation);
            String registered = register(root, service(root, denied));
            try (ServiceDiscoveryClient user = userWith(
                    IamTestPolicies.allowAllBut(GET, ARN + "namespace/" + denied))) {
                assertRefusedOn("namespace/" + denied, () -> user.getOperation(r -> r.operationId(deniedOperation)));
                assertRefusedOn("namespace/" + denied, () -> user.getOperation(r -> r.operationId(registered)));
                assertEquals(allowedOperation,
                        user.getOperation(r -> r.operationId(allowedOperation)).operation().id());
                assertThrows(OperationNotFoundException.class,
                        () -> user.getOperation(r -> r.operationId("no-such-operation")));
            }
        }
    }

    @Test
    void aDenyOnAServiceRefusesTheOperationsOfItsInstances() {
        try (ServiceDiscoveryClient root = client(ACCOUNT)) {
            String namespace = namespaceOf(root, createNamespace(root));
            String denied = service(root, namespace);
            String allowed = service(root, namespace);
            String ofDenied = register(root, denied);
            String ofAllowed = register(root, allowed);
            String removed = root.deregisterInstance(r -> r.serviceId(denied).instanceId("i-1")).operationId();
            assertEquals(Map.of(OperationTargetType.SERVICE, denied, OperationTargetType.INSTANCE, "i-1"),
                    root.getOperation(r -> r.operationId(ofDenied)).operation().targets());
            try (ServiceDiscoveryClient user = userWith(
                    IamTestPolicies.allowAllBut(GET, ARN + "service/" + denied))) {
                for (String operation : List.of(ofDenied, removed)) {
                    assertRefusedOn("service/" + denied, () -> user.getOperation(r -> r.operationId(operation)));
                }
                assertEquals(ofAllowed, user.getOperation(r -> r.operationId(ofAllowed)).operation().id());
            }
        }
    }

    @Test
    void aGrantOnANamespaceAndItsServiceGivesTheirOperations() {
        try (ServiceDiscoveryClient root = client(ACCOUNT)) {
            String created = createNamespace(root);
            String namespace = namespaceOf(root, created);
            String service = service(root, namespace);
            String registered = register(root, service);
            String other = createNamespace(root);
            String deleted = root.deleteNamespace(r -> r.id(namespaceOf(root, other))).operationId();
            try (ServiceDiscoveryClient user = userWith(IamTestPolicies.allow("\"" + GET + "\"",
                    ARN + "namespace/" + namespace, ARN + "service/" + service))) {
                assertEquals(created, user.getOperation(r -> r.operationId(created)).operation().id());
                assertEquals(registered, user.getOperation(r -> r.operationId(registered)).operation().id());
                assertRefusedOn("namespace/" + namespaceOf(root, other),
                        () -> user.getOperation(r -> r.operationId(deleted)));
            }
        }
    }

    private ServiceDiscoveryClient userWith(String policy) {
        String userName = "cloudmap-iam-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(ACCOUNT, "iam"), userName);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), userName, "p", policy);
        return client(credentials.accessKeyId());
    }

    private static ServiceDiscoveryClient client(String accessKey) {
        return AwsTestClients.create(ServiceDiscoveryClient.builder(), accessKey, Region.US_EAST_1);
    }

    private static String createNamespace(ServiceDiscoveryClient cloudMap) {
        return cloudMap.createHttpNamespace(r -> r.name("iam-" + UUID.randomUUID())).operationId();
    }

    private static String namespaceOf(ServiceDiscoveryClient cloudMap, String operationId) {
        Operation operation = cloudMap.getOperation(r -> r.operationId(operationId)).operation();
        return operation.targets().get(OperationTargetType.NAMESPACE);
    }

    private static String service(ServiceDiscoveryClient cloudMap, String namespace) {
        return cloudMap.createService(r -> r.name("s-" + UUID.randomUUID()).namespaceId(namespace)).service().id();
    }

    private static String register(ServiceDiscoveryClient cloudMap, String service) {
        return cloudMap.registerInstance(r -> r.serviceId(service).instanceId("i-1")
                .attributes(Map.of("AWS_INSTANCE_IPV4", "10.0.0.1"))).operationId();
    }

    private static void assertRefusedOn(String resource, Executable call) {
        ServiceDiscoveryException error = assertThrows(ServiceDiscoveryException.class, call);
        assertEquals("AccessDeniedException", error.awsErrorDetails().errorCode());
        assertTrue(error.awsErrorDetails().errorMessage().contains(
                "is not authorized to perform: " + GET + " on resource: " + ARN + resource + " "),
                error.awsErrorDetails().errorMessage());
    }
}
