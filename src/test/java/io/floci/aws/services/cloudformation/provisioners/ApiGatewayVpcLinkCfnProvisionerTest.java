package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.TlsCertificateManager;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.apigateway.ApiGatewayClientCertificateService;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.model.VpcLink;
import io.floci.aws.services.apigatewayv2.ApiGatewayV2Service;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.AwsRefusals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.time.Clock;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;

/** {@code AWS::ApiGateway::VpcLink} against an in-memory API Gateway, so what a stack leaves is read back from it. */
class ApiGatewayVpcLinkCfnProvisionerTest {

    private static final String TYPE = "AWS::ApiGateway::VpcLink";
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String OLD = """
            {"Name":"old","Description":"first","TargetArns":["arn:one"],
             "Tags":[{"Key":"team","Value":"a"},{"Key":"floci:note","Value":"kept"}]}""";
    private static final String NEW = """
            {"Name":"new","TargetArns":["arn:one"],
             "Tags":[{"Key":"stage","Value":"b"},{"Key":"floci:note","Value":"kept"}]}""";

    private ApiGatewayService apiGateway;
    private ApiGatewayVpcLinkCfnProvisioner provisioner;

    @BeforeEach
    void setUp() {
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.create(anyString(), anyString(), any()))
                .thenAnswer(call -> AccountAwareStorageBackend.inMemory(ACCOUNT));
        apiGateway = spy(new ApiGatewayService(factory, mock(EmulatorConfig.class), mock(TlsCertificateManager.class),
                new RegionResolver(REGION, ACCOUNT), mock(ApiGatewayV2Service.class),
                mock(ApiGatewayClientCertificateService.class), Clock.systemUTC()));
        provisioner = new ApiGatewayVpcLinkCfnProvisioner(apiGateway);
    }

    /** A reserved tag that the link has from its creation is not sent again, as tagging would refuse it. */
    @Test
    void anUpdateLeavesWhatTheTemplateDoesNotOwnAndItsRollbackPutsTheRestBack() {
        StackResource created = provisioned(OLD);
        String id = created.getPhysicalId();
        apiGateway.tagVpcLink(REGION, id, Map.of("hand", "made"));

        StackResource updated = updated(created, NEW);

        assertEquals(id, updated.getPhysicalId());
        assertLink(id, "new", "first", Map.of("stage", "b", "floci:note", "kept", "hand", "made"));

        provisioner.rollbackUpdate(updated);

        assertLink(id, "old", "first", Map.of("team", "a", "floci:note", "kept", "hand", "made"));
        assertEquals(created.getAttributes(), updated.getAttributes());
    }

    @Test
    void anUpdateThatFailsHalfwayPutsTheLinkBack() {
        StackResource created = provisioned(OLD);
        doThrow(new AwsException("TooManyRequestsException", "later", 429)).doCallRealMethod()
                .when(apiGateway).tagVpcLink(any(), any(), any());

        assertEquals("CREATE_FAILED", updated(created, NEW).getStatus());

        assertLink(created.getPhysicalId(), "old", "first", Map.of("team", "a", "floci:note", "kept"));
    }

    /** The rollback of the later update runs over the resource as the committed one left it. */
    @Test
    void aLaterUpdateThatFailsLeavesWhatACommittedOneWrote() {
        StackResource committed = updated(provisioned(OLD), NEW);
        provisioner.completeUpdate(committed);

        assertEquals("CREATE_FAILED", updated(committed, "{\"TargetArns\":[\"arn:one\"]}").getStatus());
        provisioner.rollbackUpdate(committed);

        assertLink(committed.getPhysicalId(), "new", "first", Map.of("stage", "b", "floci:note", "kept"));
    }

    @Test
    void otherTargetsMakeAnotherLinkAndTheOldOneStaysUntilTheUpdateCommits() {
        StackResource created = provisioned(OLD);

        StackResource replaced = updated(created, OLD.replace("arn:one", "arn:two"));

        assertNotEquals(created.getPhysicalId(), replaced.getPhysicalId());
        assertEquals(List.of("arn:two"), apiGateway.getVpcLink(REGION, replaced.getPhysicalId()).getTargetArns());
        assertEquals(2, apiGateway.getVpcLinks(REGION).size());
        provisioner.completeUpdate(replaced);
        assertEquals(List.of(replaced.getPhysicalId()),
                apiGateway.getVpcLinks(REGION).stream().map(VpcLink::getId).toList());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {"TargetArns":["arn:one"]} | Model validation failed (#: required key [Name] not found)
            {"Name":"link"} | Model validation failed (#: required key [TargetArns] not found)
            """)
    void aTemplateTheTypeDoesNotTakeMakesNoLink(String properties, String message) {
        AwsRefusals.assertRefused("InvalidRequest", message, () -> provisioned(properties));

        assertEquals(List.of(), apiGateway.getVpcLinks(REGION));
    }

    @Test
    void aTemplatesReadOnlyIdGivesWayToTheLinksOwn() {
        StackResource created = provisioned(OLD.replaceFirst("\\{", "{\"VpcLinkId\":\"mine\","));
        String id = apiGateway.getVpcLinks(REGION).getFirst().getId();
        assertEquals(List.of(id, id), List.of(created.getPhysicalId(), created.getAttributes().get("VpcLinkId")));

        StackResource updated = updated(created, NEW.replaceFirst("\\{", "{\"VpcLinkId\":\"yours\","));

        assertEquals(List.of(id, id), List.of(updated.getPhysicalId(), updated.getAttributes().get("VpcLinkId")));
    }

    /** A stack from before the type had a provisioner names no link. */
    @Test
    void aStubGetsALinkAndLeavesNothingToDelete() {
        StackResource stub = link(Map.of("Arn", "arn:aws:stub:::Link"));
        stub.setPhysicalId("Link-0123abcd");
        provisioner.delete(stub, REGION);

        StackResource created = updated(stub, OLD);

        assertLink(created.getPhysicalId(), "old", "first", Map.of("team", "a", "floci:note", "kept"));
        provisioner.delete(created, REGION);
        provisioner.delete(created, REGION);
        assertEquals(List.of(), apiGateway.getVpcLinks(REGION));
    }

    private void assertLink(String id, String name, String description, Map<String, String> tags) {
        VpcLink link = apiGateway.getVpcLink(REGION, id);
        assertEquals(List.of(name, description), List.of(link.getName(), link.getDescription()));
        assertEquals(tags, link.getTags());
    }

    private static StackResource link(Map<String, String> attributes) {
        StackResource r = new StackResource();
        r.setLogicalId("Link");
        r.setResourceType(TYPE);
        r.setAttributes(new HashMap<>(attributes));
        return r;
    }

    private StackResource provisioned(String properties) {
        StackResource r = link(Map.of());
        provisioner.provision(r, ProvisionContexts.json(properties), ProvisionContexts.standalone(null, null));
        return r;
    }

    private StackResource updated(StackResource current, String properties) {
        return ProvisionContexts.provisionUpdate(provisioner, current, ProvisionContexts.json(properties),
                ProvisionContexts.standalone(current.getPhysicalId(), ProvisionContexts.json(OLD)));
    }
}
