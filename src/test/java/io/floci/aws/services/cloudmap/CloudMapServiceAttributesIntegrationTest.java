package io.floci.aws.services.cloudmap;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.servicediscovery.ServiceDiscoveryClient;
import software.amazon.awssdk.services.servicediscovery.model.GetServiceAttributesResponse;
import software.amazon.awssdk.services.servicediscovery.model.OperationTargetType;
import software.amazon.awssdk.services.servicediscovery.model.ServiceAttributesLimitExceededException;
import software.amazon.awssdk.services.servicediscovery.model.ServiceNotFoundException;

import java.net.URI;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The attributes of a Cloud Map service through the SDK, and through a stack whose
 * {@code AWS::ServiceDiscovery::Service} declares {@code ServiceAttributes}.
 */
@QuarkusTest
class CloudMapServiceAttributesIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @TestHTTPResource("/")
    URI endpoint;

    @Test
    void attributesAreAddedReplacedReadAndDeleted() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        try (ServiceDiscoveryClient cloudMap = AwsTestClients.create(ServiceDiscoveryClient.builder(), ACCOUNT,
                Region.US_EAST_1, endpoint)) {
            String namespaceId = cloudMap.getOperation(request -> request.operationId(cloudMap
                    .createHttpNamespace(create -> create.name("sa-" + suffix)).operationId()))
                    .operation().targets().get(OperationTargetType.NAMESPACE);
            String serviceId = cloudMap.createService(request -> request.name("svc").namespaceId(namespaceId))
                    .service().id();

            GetServiceAttributesResponse empty = cloudMap.getServiceAttributes(request -> request.serviceId(serviceId));
            assertEquals(Map.of(), empty.serviceAttributes().attributes());

            cloudMap.updateServiceAttributes(request -> request.serviceId(serviceId)
                    .attributes(Map.of("first", "1", "second", "2")));
            cloudMap.updateServiceAttributes(request -> request.serviceId(serviceId)
                    .attributes(Map.of("second", "two", "third", "3")));

            GetServiceAttributesResponse read = cloudMap.getServiceAttributes(request -> request.serviceId(serviceId));
            assertEquals(Map.of("first", "1", "second", "two", "third", "3"), read.serviceAttributes().attributes());
            assertEquals(cloudMap.getService(request -> request.id(serviceId)).service().arn(),
                    read.serviceAttributes().serviceArn());

            cloudMap.deleteServiceAttributes(request -> request.serviceId(serviceId)
                    .attributes(List.of("first", "absent")));

            assertEquals(Map.of("second", "two", "third", "3"), cloudMap
                    .getServiceAttributes(request -> request.serviceId(serviceId)).serviceAttributes().attributes());
        }
    }

    @Test
    void aThirtyFirstAttributeIsRefusedAndNothingIsStoredFromTheRequest() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        try (ServiceDiscoveryClient cloudMap = AwsTestClients.create(ServiceDiscoveryClient.builder(), ACCOUNT,
                Region.US_EAST_1, endpoint)) {
            String namespaceId = cloudMap.getOperation(request -> request.operationId(cloudMap
                    .createHttpNamespace(create -> create.name("sl-" + suffix)).operationId()))
                    .operation().targets().get(OperationTargetType.NAMESPACE);
            String serviceId = cloudMap.createService(request -> request.name("svc").namespaceId(namespaceId))
                    .service().id();
            Map<String, String> thirty = new HashMap<>();
            for (int i = 0; i < 30; i++) {
                thirty.put("key" + i, "value");
            }
            cloudMap.updateServiceAttributes(request -> request.serviceId(serviceId).attributes(thirty));

            assertThrows(ServiceAttributesLimitExceededException.class, () -> cloudMap.updateServiceAttributes(
                    request -> request.serviceId(serviceId).attributes(Map.of("one-more", "x"))));

            assertEquals(thirty, cloudMap.getServiceAttributes(request -> request.serviceId(serviceId))
                    .serviceAttributes().attributes());
        }
    }

    @Test
    void aMissingServiceIsNotFound() {
        try (ServiceDiscoveryClient cloudMap = AwsTestClients.create(ServiceDiscoveryClient.builder(), ACCOUNT,
                Region.US_EAST_1, endpoint)) {
            assertThrows(ServiceNotFoundException.class,
                    () -> cloudMap.getServiceAttributes(request -> request.serviceId("srv-missing")));
            assertThrows(ServiceNotFoundException.class, () -> cloudMap.updateServiceAttributes(
                    request -> request.serviceId("srv-missing").attributes(Map.of("a", "b"))));
            assertThrows(ServiceNotFoundException.class, () -> cloudMap.deleteServiceAttributes(
                    request -> request.serviceId("srv-missing").attributes(List.of("a"))));
        }
    }

    @Test
    void aStackSetsTheAttributesAndAnUpdateReplacesThem() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String stackName = "service-attributes-" + suffix;
        try (ServiceDiscoveryClient cloudMap = AwsTestClients.create(ServiceDiscoveryClient.builder(), ACCOUNT,
                Region.US_EAST_1, endpoint);
             CloudFormationClient cloudFormation = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                     Region.US_EAST_1, endpoint)) {
            Stack created = CfnStackWaits.createStack(cloudFormation, stackName, template(suffix,
                    "{\"kept\": \"1\", \"changed\": \"old\", \"dropped\": \"x\"}"), "CREATE_COMPLETE");
            String serviceId = CfnStackWaits.output(created, "ServiceId");

            assertEquals(Map.of("kept", "1", "changed", "old", "dropped", "x"), cloudMap
                    .getServiceAttributes(request -> request.serviceId(serviceId)).serviceAttributes().attributes());

            CfnStackWaits.updateStack(cloudFormation, stackName, template(suffix,
                    "{\"kept\": \"1\", \"changed\": \"new\", \"added\": \"y\"}"), "UPDATE_COMPLETE");

            assertEquals(Map.of("kept", "1", "changed", "new", "added", "y"), cloudMap
                    .getServiceAttributes(request -> request.serviceId(serviceId)).serviceAttributes().attributes());

            CfnStackWaits.deleteStack(cloudFormation, stackName);

            assertThrows(ServiceNotFoundException.class,
                    () -> cloudMap.getServiceAttributes(request -> request.serviceId(serviceId)));
        }
    }

    /** An HTTP namespace and a service of it whose {@code ServiceAttributes} are {@code attributes}. */
    private static String template(String suffix, String attributes) {
        return """
                {"Resources": {
                  "Ns": {"Type": "AWS::ServiceDiscovery::HttpNamespace", "Properties": {"Name": "sa-%s"}},
                  "Svc": {"Type": "AWS::ServiceDiscovery::Service", "Properties": {
                    "Name": "svc", "NamespaceId": {"Fn::GetAtt": ["Ns", "Id"]},
                    "ServiceAttributes": %s}}},
                 "Outputs": {"ServiceId": {"Value": {"Ref": "Svc"}}}}
                """.formatted(suffix, attributes);
    }
}
