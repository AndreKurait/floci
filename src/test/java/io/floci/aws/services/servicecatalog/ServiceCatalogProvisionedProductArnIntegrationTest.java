package io.floci.aws.services.servicecatalog;

import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.VersionedRegionKeys;
import io.floci.aws.core.storage.WriteProfile;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.servicecatalog.ServiceCatalogClient;
import software.amazon.awssdk.services.servicecatalog.model.ProductType;
import software.amazon.awssdk.services.servicecatalog.model.ProvisionedProductDetail;
import software.amazon.awssdk.services.servicecatalog.model.ServiceCatalogException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.node.ObjectNode;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class ServiceCatalogProvisionedProductArnIntegrationTest {
    private static final String ACCOUNT = "810987654321";
    private static final Region REGION = Region.US_EAST_1;

    @Inject
    StorageFactory storageFactory;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void provisionedProductsReturnStackArnsAndCanBeTerminatedByTheirStoredArn(boolean imported) {
        try (ServiceCatalogClient client = AwsTestClients.create(ServiceCatalogClient.builder(), ACCOUNT, REGION)) {
            String name = "stack-arn-" + UUID.randomUUID().toString().substring(0, 8);
            String id = provision(client, name, imported);
            ProvisionedProductDetail detail = describe(client, id);
            String expectedArn = "arn:aws:servicecatalog:us-east-1:" + ACCOUNT + ":stack/" + name + "/" + id;
            assertEquals(expectedArn, detail.arn());
            assertTrue(client.searchProvisionedProducts(request -> {}).provisionedProducts().stream()
                    .anyMatch(product -> id.equals(product.id()) && expectedArn.equals(product.arn())));

            ServiceCatalogException foreign = assertThrows(ServiceCatalogException.class,
                    () -> client.terminateProvisionedProduct(request -> request
                            .provisionedProductName(expectedArn.replace(ACCOUNT, "810987654322"))
                            .terminateToken(UUID.randomUUID().toString())));
            assertEquals("ResourceNotFoundException", foreign.awsErrorDetails().errorCode());
            assertEquals("AVAILABLE", describe(client, id).statusAsString());

            client.terminateProvisionedProduct(request -> request.provisionedProductName(expectedArn)
                    .terminateToken(UUID.randomUUID().toString()));
            assertEquals("TERMINATED", describe(client, id).statusAsString());
            assertEquals(expectedArn, describe(client, id).arn());
        }
    }

    @Test
    void aStoredLegacyArnIsReturnedUnchangedAndStillSelectsItsProductForTermination() {
        try (ServiceCatalogClient client = AwsTestClients.create(ServiceCatalogClient.builder(), ACCOUNT, REGION)) {
            String name = "legacy-arn-" + UUID.randomUUID().toString().substring(0, 8);
            String id = provision(client, name, false);
            String legacyArn = "arn:aws:servicecatalog:us-east-1:" + ACCOUNT + ":provisionedproduct/" + id;
            AccountAwareStorageBackend<ObjectNode> products = storageFactory.createRegional("servicecatalog",
                    "servicecatalog-provisioned-products.json", new TypeReference<Map<String, ObjectNode>>() {},
                    WriteProfile.DEFAULT, REGION.id());
            String key = VersionedRegionKeys.INSTANCE.prefix(REGION.id()) + id;
            ObjectNode stored = products.getForAccount(ACCOUNT, key).orElseThrow().deepCopy();
            stored.put("Arn", legacyArn);
            products.putForAccount(ACCOUNT, key, stored);

            assertEquals(legacyArn, describe(client, id).arn());
            client.terminateProvisionedProduct(request -> request.provisionedProductName(legacyArn)
                    .terminateToken(UUID.randomUUID().toString()));
            assertEquals("TERMINATED", describe(client, id).statusAsString());
            assertEquals(legacyArn, describe(client, id).arn());
        }
    }

    private static ProvisionedProductDetail describe(ServiceCatalogClient client, String id) {
        return client.describeProvisionedProduct(request -> request.id(id)).provisionedProductDetail();
    }

    private static String provision(ServiceCatalogClient client, String name, boolean imported) {
        String product = client.createProduct(request -> request.name(name).owner("arn-contract-test")
                        .productType(ProductType.CLOUD_FORMATION_TEMPLATE)
                        .provisioningArtifactParameters(artifact -> artifact.name("v1")
                                .info(Map.of("LoadTemplateFromURL", "https://example.invalid/template"))))
                .productViewDetail().productViewSummary().id();
        String artifact = client.listProvisioningArtifacts(request -> request.productId(product))
                .provisioningArtifactDetails().getFirst().id();
        if (imported) {
            return client.importAsProvisionedProduct(request -> request.productId(product)
                            .provisioningArtifactId(artifact).provisionedProductName(name).physicalId("physical-" + name)
                            .idempotencyToken(UUID.randomUUID().toString()))
                    .recordDetail().provisionedProductId();
        }
        return client.provisionProduct(request -> request.productId(product).provisioningArtifactId(artifact)
                        .provisionedProductName(name).provisionToken(UUID.randomUUID().toString()))
                .recordDetail().provisionedProductId();
    }
}
