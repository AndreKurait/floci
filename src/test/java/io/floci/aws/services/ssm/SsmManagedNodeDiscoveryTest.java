package io.floci.aws.services.ssm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.InstanceState;
import io.floci.aws.services.ssm.model.InstanceInformation;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SsmManagedNodeDiscoveryTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "123456789012";
    private static final String ID = "i-0123456789abcdef0";
    private final SsmCommandService managed = mock(SsmCommandService.class);
    private final Ec2Service ec2 = mock(Ec2Service.class);
    private final RegionResolver regions = mock(RegionResolver.class);
    private final SsmManagedNodeDiscovery service = new SsmManagedNodeDiscovery(managed, ec2, regions);

    @BeforeEach
    void registeredLinuxNode() {
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        when(managed.describeInstanceInformation(anyString())).thenReturn(List.of(node(ID)));
        when(ec2.findInstanceForAccount(anyString(), anyString(), anyString())).thenReturn(Optional.empty());
    }

    @Test
    void recognizedUnavailableAttributesSelectNoManagedNodes() {
        for (String key : List.of("IamRole", "ActivationIds", "AssociationStatus", "SourceIds", "SourceTypes",
                "tag-key", "tag:Team")) {
            String value = switch (key) {
                case "ActivationIds" -> "123e4567-e89b-12d3-a456-426614174000";
                case "AssociationStatus" -> "Success";
                default -> "x";
            };
            ObjectNode request = JacksonConfig.jsonMapper().createObjectNode();
            request.putArray("Filters").addObject().put("Key", key).putArray("Values").add(value);
            assertTrue(service.describe(request, REGION).items().isEmpty(), key);
        }
    }

    @Test
    void modernAndLegacyFiltersKeepTheirSelections() throws Exception {
        assertEquals(List.of(ID), ids(service.describe(json("""
                {"Filters":[{"Key":"PlatformTypes","Values":["Linux"]}]}
                """), REGION)));
        assertEquals(List.of(ID), ids(service.describe(json("""
                {"InstanceInformationFilterList":[{"key":"PlatformTypes","valueSet":["Linux"]}]}
                """), REGION)));
        assertTrue(service.describe(json("""
                {"Filters":[{"Key":"PlatformTypes","Values":["Windows"]}]}
                """), REGION).items().isEmpty());
    }

    @Test
    void filterValidationRetainsTheForksErrorCodesAndMessages() throws Exception {
        refused("{\"Filters\":[{\"Key\":\"Typo\",\"Values\":[\"x\"]}]}",
                "ValidationException", "Typo filter Key is invalid.");
        refused("{\"Filters\":[{\"Values\":[\"x\"]}]}", "ValidationException", "Member must not be null");
        refused("{\"Filters\":[{\"Key\":\"PingStatus\"}]}", "ValidationException", "Member must not be null");
        refused("""
                {"Filters":[{"Key":"PingStatus","Values":["Online"]},
                            {"Key":"PingStatus","Values":["ConnectionLost"]}]}
                """, "ValidationException", "Cannot specify duplicate filter PingStatus");
        refused("""
                {"Filters":[{"Key":"PingStatus","Values":["Online"]}],
                 "InstanceInformationFilterList":[{"key":"PingStatus","valueSet":["Online"]}]}
                """, "ValidationException", "Cannot use both legacy and new filter simultaneously.");
        refused("""
                {"Filters":[{"Key":"tag:Team","Values":["x"]},{"Key":"PingStatus","Values":["Online"]}]}
                """, "ValidationException", "Cannot mix tag or inventory filter with any other filter.");
        refused("{\"Filters\":[{\"Key\":\"ActivationIds\",\"Values\":[\"bad\"]}]}",
                "InvalidActivationId", "Invalid Activation Ids bad");
        refused("{\"MaxResults\":4}", "ValidationException", "Member must have value greater than or equal to 5");
        refused("{\"MaxResults\":51}", "ValidationException", "Member must have value less than or equal to 50");
    }

    @Test
    void everyRequestedNodeStillRequiresRegistrationInTheCallerScope() throws Exception {
        doThrow(new AwsException("InvalidInstanceId", "not registered", 400))
                .when(managed).requireManagedInstance(ID, REGION);
        refused("{\"Filters\":[{\"Key\":\"InstanceIds\",\"Values\":[\"" + ID + "\"]}]}",
                "InvalidInstanceId", "not registered");
        verify(managed).requireManagedInstance(ID, REGION);
    }

    @Test
    void stoppedEc2NodesStillDisappearFromDiscovery() throws Exception {
        Instance instance = new Instance();
        instance.setState(InstanceState.stopped());
        when(ec2.findInstanceForAccount(ACCOUNT, REGION, ID)).thenReturn(Optional.of(instance));
        assertTrue(service.describe(json("{}"), REGION).items().isEmpty());
        instance.setState(InstanceState.running());
        assertEquals(List.of(ID), ids(service.describe(json("{}"), REGION)));
        verify(ec2, times(2)).findInstanceForAccount(ACCOUNT, REGION, ID);
    }

    @Test
    void paginationKeepsDefaultTenAndOwnerRegionAndSelectionFencing() throws Exception {
        List<InstanceInformation> nodes = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            nodes.add(node("i-%017d".formatted(i)));
        }
        when(managed.describeInstanceInformation(anyString())).thenReturn(nodes);
        ObjectNode request = (ObjectNode) json("{\"Filters\":[{\"Key\":\"PlatformTypes\",\"Values\":[\"Linux\"]}]}");
        PaginatedResult<InstanceInformation> first = service.describe(request, REGION);
        assertEquals(10, first.items().size());
        request.put("NextToken", first.nextToken());
        assertEquals(2, service.describe(request, REGION).items().size());
        when(regions.getAccountId()).thenReturn("999999999999");
        assertEquals("InvalidNextToken", assertThrows(AwsException.class,
                () -> service.describe(request, REGION)).getErrorCode());
        when(regions.getAccountId()).thenReturn(ACCOUNT);
        assertEquals("InvalidNextToken", assertThrows(AwsException.class,
                () -> service.describe(request, "us-west-2")).getErrorCode());
        request.putArray("Filters").addObject().put("Key", "PlatformTypes").putArray("Values").add("Windows");
        assertEquals("InvalidNextToken", assertThrows(AwsException.class,
                () -> service.describe(request, REGION)).getErrorCode());
    }

    private void refused(String request, String code, String message) throws Exception {
        AwsException error = assertThrows(AwsException.class, () -> service.describe(json(request), REGION));
        assertEquals(code, error.getErrorCode());
        assertEquals(400, error.getHttpStatus());
        assertTrue(error.getMessage().contains(message), error.getMessage());
    }

    private static JsonNode json(String text) throws Exception {
        return JacksonConfig.jsonMapper().readTree(text);
    }

    private static InstanceInformation node(String id) {
        InstanceInformation node = new InstanceInformation();
        node.setInstanceId(id);
        node.setPlatformType("Linux");
        return node;
    }

    private static List<String> ids(PaginatedResult<InstanceInformation> page) {
        return page.items().stream().map(InstanceInformation::getInstanceId).toList();
    }
}
