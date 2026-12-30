package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.opensearch.OpenSearchService;
import io.floci.aws.services.opensearch.OpenSearchService.DomainOptions;
import io.floci.aws.services.opensearch.model.ClusterConfig;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.EbsOptions;
import io.floci.aws.services.opensearch.model.VpcOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::OpenSearchService::Domain} in isolation, with the OpenSearch service mocked. */
class OpenSearchCfnProvisionerTest {

    private static final String TYPE = OpenSearchCfnProvisioner.TYPE;
    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:es:us-east-1:000000000000:domain/logs";
    private static final String TEMPLATE = """
            {"DomainName": "logs", "EngineVersion": "OpenSearch_2.17",
             "ClusterConfig": {"InstanceType": "r7g.large.search", "InstanceCount": "3", "DedicatedMasterEnabled": "true",
                               "DedicatedMasterCount": 3, "ZoneAwarenessConfig": {"AvailabilityZoneCount": 3}},
             "EBSOptions": {"EBSEnabled": true, "VolumeSize": 100, "VolumeType": "gp3"},
             "AccessPolicies": {"Version": "2012-10-17", "Statement": []},
             "AdvancedSecurityOptions": {"Enabled": true, "MasterUserOptions": {"MasterUserARN": "arn:aws:iam::000000000000:role/admin"}},
             "Tags": [{"Key": "team", "Value": "data"}, {"Key": "cost", "Value": "7"}]}
            """;
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Caller CALLER = Caller.role("arn:aws:iam::000000000000:role/stacks");

    private final OpenSearchService openSearch = mock(OpenSearchService.class);
    private final CfnOperationCaller operationCaller = mock(CfnOperationCaller.class);
    private final OpenSearchCfnProvisioner provisioner = new OpenSearchCfnProvisioner(openSearch, operationCaller);

    private static ProvisionContext ctx(String priorPhysicalId, JsonNode priorProperties) {
        return ctx(priorPhysicalId, priorProperties, null);
    }

    private static ProvisionContext ctx(String priorPhysicalId, JsonNode priorProperties, JsonNode updatePolicy) {
        return new ProvisionContext(CloudFormationTemplateEngine.standalone("000000000000", REGION, "My-Stack", MAPPER, null),
                REGION, "000000000000", "My-Stack", priorPhysicalId, event -> { }, priorProperties, updatePolicy, null);
    }

    private static StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Search");
        r.setResourceType(TYPE);
        r.setAttributes(new HashMap<>());
        return r;
    }

    /** The resource as the create that made the domain {@code logs} left it. */
    private static StackResource provisioned() {
        StackResource r = resource();
        r.setPhysicalId("logs");
        r.getAttributes().put("Arn", ARN);
        r.getAttributes().put(OpenSearchCfnProvisioner.MANAGED_TAGS_ATTR, "[\"team\",\"cost\"]");
        return r;
    }

    private static Domain domain(boolean processing) {
        Domain domain = new Domain();
        domain.setDomainName("logs");
        domain.setDomainId("000000000000/logs");
        domain.setArn(ARN);
        domain.setEngineVersion("OpenSearch_2.17");
        domain.setAccessPolicies("{\"Version\":\"2012-10-17\"}");
        domain.getClusterConfig().setInstanceCount(3);
        domain.setProcessing(processing);
        domain.setTags(new HashMap<>(Map.of("team", "data", "cost", "7", "outside", "kept")));
        return domain;
    }

    private static ObjectNode template() {
        return (ObjectNode) MAPPER.readTree(TEMPLATE);
    }

    private void live(Domain first, Domain... then) {
        Optional<Domain>[] rest = new Optional[then.length];
        for (int i = 0; i < then.length; i++) {
            rest[i] = Optional.ofNullable(then[i]);
        }
        when(openSearch.findDomain("logs", REGION)).thenReturn(Optional.ofNullable(first), rest);
        when(openSearch.policyOf(any())).thenAnswer(call -> call.<Domain>getArgument(0).getAccessPolicies());
    }

    @Test
    void aCreateSendsTheTemplateAndWaitsUntilTheDomainAnswers() {
        when(operationCaller.caller(REGION)).thenReturn(CALLER);
        live(null, domain(true), domain(false));
        when(openSearch.createDomain(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(domain(true));
        when(openSearch.endpointHost(any())).thenReturn("", "search-logs-1.us-east-1.es.amazonaws.com");
        StackResource r = resource();

        provisioner.provision(r, template(), ctx(null, null));

        ArgumentCaptor<ClusterConfig> cluster = ArgumentCaptor.forClass(ClusterConfig.class);
        ArgumentCaptor<EbsOptions> ebs = ArgumentCaptor.forClass(EbsOptions.class);
        ArgumentCaptor<DomainOptions> options = ArgumentCaptor.forClass(DomainOptions.class);
        verify(openSearch).createDomain(eq("logs"), eq("OpenSearch_2.17"), cluster.capture(), ebs.capture(),
                eq(Map.of("team", "data", "cost", "7")), eq("{\"Version\":\"2012-10-17\",\"Statement\":[]}"),
                options.capture(), eq(REGION), same(CALLER));
        assertEquals(3, cluster.getValue().getInstanceCount());
        assertTrue(cluster.getValue().isDedicatedMasterEnabled());
        assertEquals(3, cluster.getValue().getAvailabilityZoneCount());
        assertEquals(100, ebs.getValue().getVolumeSize());
        assertEquals("arn:aws:iam::000000000000:role/admin",
                options.getValue().advancedSecurityOptions().getMasterUserOptions().getMasterUserArn());
        assertEquals("logs", r.getPhysicalId());
        assertEquals("000000000000/logs", r.getAttributes().get("Id"));
        assertEquals(ARN, r.getAttributes().get("Arn"));
        assertEquals(ARN, r.getAttributes().get("DomainArn"));
        assertEquals("search-logs-1.us-east-1.es.amazonaws.com", r.getAttributes().get("DomainEndpoint"));
        assertFalse(r.getAttributes().containsKey("DomainEndpoints"));
        verify(openSearch, times(3)).findDomain("logs", REGION);
    }

    @Test
    void aDomainInAVpcReportsItsAddressAsTheVpcEndpointToo() {
        Domain domain = domain(false);
        domain.setVpcOptions(new VpcOptions());
        live(null, domain);
        when(openSearch.createDomain(any(), any(), any(), any(), any(), any(), any(), any(), any())).thenReturn(domain);
        when(openSearch.endpointHost(any())).thenReturn("vpc-logs-1.us-east-1.es.amazonaws.com");
        StackResource r = resource();

        provisioner.provision(r, template(), ctx(null, null));

        assertEquals("vpc-logs-1.us-east-1.es.amazonaws.com", r.getAttributes().get("DomainEndpoint"));
        assertEquals("{\"vpc\":\"vpc-logs-1.us-east-1.es.amazonaws.com\"}", r.getAttributes().get("DomainEndpoints"));
    }

    // The service removes a domain whose container does not start, so there is none to find.
    @Test
    void aCreateWhoseContainerDoesNotStartFails() {
        live(null, domain(true), null);
        when(openSearch.createDomain(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(domain(true));
        when(openSearch.endpointHost(any())).thenReturn("");
        when(openSearch.hasGone(any(), eq(REGION))).thenReturn(true);

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), template(), ctx(null, null)));

        assertEquals("NotStabilized", failure.getErrorCode());
        verify(openSearch).deleteCreated(any(), eq(REGION));
    }

    @Test
    void aTakenNameIsRefusedAndItsDomainKept() {
        live(domain(false));

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), template(), ctx(null, null)));

        assertEquals("AlreadyExists", failure.getErrorCode());
        verify(openSearch, never()).createDomain(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(openSearch, never()).deleteDomain(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Arn", "DomainEndpoint", "Id"})
    void aReadOnlyPropertyIsRefused(String property) {
        assertThrows(AwsException.class, () -> provisioner.provision(resource(), template().put(property, "x"), ctx(null, null)));
        verifyNoInteractions(openSearch);
    }

    @Test
    void aDomainWithoutANameGetsOneTheServiceTakes() {
        when(openSearch.findDomain(anyString(), eq(REGION))).thenReturn(Optional.empty(), Optional.of(domain(false)));
        when(openSearch.createDomain(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(domain(false));
        when(openSearch.endpointHost(any())).thenReturn("host");

        provisioner.provision(resource(), MAPPER.createObjectNode(), ctx(null, null));

        ArgumentCaptor<String> name = ArgumentCaptor.forClass(String.class);
        verify(openSearch).createDomain(name.capture(), isNull(), isNull(), isNull(), eq(Map.of()), isNull(), any(),
                eq(REGION), any());
        assertTrue(name.getValue().matches("my-stack-[a-z0-9-]{3,19}"), name.getValue());
    }

    @Test
    void anUpdateSendsTheTemplateAndKeepsTagsSetOutsideTheStack() {
        when(operationCaller.caller(REGION)).thenReturn(CALLER);
        live(domain(false));
        when(openSearch.endpointHost(any())).thenReturn("host");
        ObjectNode changed = template();
        changed.putObject("ClusterConfig").put("InstanceCount", 5);
        changed.putArray("Tags").addObject().put("Key", "team").put("Value", "ml");
        StackResource r = provisioned();

        provisioner.provision(r, changed, ctx("logs", template()));

        ArgumentCaptor<ClusterConfig> cluster = ArgumentCaptor.forClass(ClusterConfig.class);
        verify(openSearch).updateDomainConfig(eq("logs"), isNull(), cluster.capture(), any(), any(), any(), eq(REGION),
                eq(false), same(CALLER));
        assertEquals(5, cluster.getValue().getInstanceCount());
        verify(openSearch).removeTags(ARN, List.of("cost"));
        verify(openSearch).addTags(ARN, Map.of("team", "ml"));
        verify(openSearch, never()).upgradeDomain(any(), any(), any());
        assertEquals("[\"team\"]", r.getAttributes().get(OpenSearchCfnProvisioner.MANAGED_TAGS_ATTR));
    }

    @Test
    void anUpdateThatFailsPutsTheSettingsBack() {
        live(domain(false));
        when(openSearch.endpointHost(any())).thenReturn("host");
        doThrow(new AwsException("ValidationException", "Too many tags", 400)).doNothing().when(openSearch).addTags(any(), any());
        ObjectNode changed = template();
        changed.putObject("ClusterConfig").put("InstanceCount", 5);
        changed.putArray("Tags").addObject().put("Key", "stage").put("Value", "new");
        StackResource r = provisioned();

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, changed, ctx("logs", template())));

        assertEquals("Too many tags", failure.getMessage());
        ArgumentCaptor<ClusterConfig> cluster = ArgumentCaptor.forClass(ClusterConfig.class);
        verify(openSearch).restoreDomainConfig(eq("logs"), eq("OpenSearch_2.17"), cluster.capture(), any(),
                eq("{\"Version\":\"2012-10-17\"}"), any(), eq(REGION));
        assertEquals(3, cluster.getValue().getInstanceCount());
        verify(openSearch).removeTags(ARN, List.of("stage"));
        verify(openSearch).addTags(ARN, Map.of("team", "data", "cost", "7"));
        assertFalse(r.getAttributes().containsKey(OpenSearchCfnProvisioner.SNAPSHOT_ATTR));
    }

    /** The domain had no access policy, so it has none again, by ContinueUpdateRollback where the first undo fails. */
    @Test
    void aPolicyThatAFailedUpdateGaveADomainIsTakenAway() {
        live(domainWithoutAPolicy());
        when(openSearch.endpointHost(any())).thenReturn("host");
        doThrow(new AwsException("ValidationException", "Too many tags", 400)).doNothing()
                .when(openSearch).addTags(any(), any());
        when(openSearch.restoreDomainConfig(any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new AwsException("InternalException", "busy", 500)).thenReturn(domainWithoutAPolicy());
        ObjectNode prior = template();
        prior.remove("AccessPolicies");
        ObjectNode changed = template();
        changed.putArray("Tags").addObject().put("Key", "stage").put("Value", "new");
        StackResource attempted = provisioned();

        assertThrows(AwsException.class, () -> provisioner.provision(attempted, changed, ctx("logs", prior)));

        assertTrue(attempted.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        StackResource previous = provisioned();
        provisioner.mergeFailedUpdateResourceTracking(previous, attempted);
        assertTrue(provisioner.rollbackUpdate(previous));
        verify(openSearch, times(2)).restoreDomainConfig(eq("logs"), eq("OpenSearch_2.17"), any(), any(), isNull(),
                any(), eq(REGION));
        assertFalse(previous.getAttributes().containsKey(OpenSearchCfnProvisioner.SNAPSHOT_ATTR));
    }

    @Test
    void aPolicyItsCallerMayNotTakeAwayIsLeftToTheStack() {
        live(domainWithoutAPolicy());
        when(openSearch.endpointHost(any())).thenReturn("host");
        doThrow(new AwsException("ValidationException", "Too many tags", 400)).doNothing()
                .when(openSearch).addTags(any(), any());
        ObjectNode prior = template();
        prior.remove("AccessPolicies");
        ObjectNode changed = template();
        changed.putArray("Tags").addObject().put("Key", "stage").put("Value", "new");

        ProvisionContexts.assertUndoIsLeftToTheStack(provisioner, provisioned(), changed, ctx("logs", prior),
                calls -> verify(openSearch, calls).restoreDomainConfig(eq("logs"), any(), any(), any(), isNull(),
                        any(), eq(REGION)));
    }

    private static Domain domainWithoutAPolicy() {
        Domain domain = domain(false);
        domain.setAccessPolicies(null);
        return domain;
    }

    @Test
    void theUpdatePolicyLetsANewVersionUpgradeTheDomain() {
        live(domain(false));
        when(openSearch.endpointHost(any())).thenReturn("host");

        provisioner.provision(provisioned(), template().put("EngineVersion", "OpenSearch_2.19"),
                ctx("logs", template(), MAPPER.createObjectNode().put("EnableVersionUpgrade", true)));

        verify(openSearch).upgradeDomain("logs", "OpenSearch_2.19", REGION);
        verify(openSearch, never()).createDomain(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    /** The domain runs another version than either template names, as after an UpgradeDomain of its owner's. */
    @ParameterizedTest
    @CsvSource({"true, false", "false, false", "true, true"})
    void aDomainUpgradedThroughTheApiKeepsItsEngineWhileTheTemplatesVersionStays(boolean named, boolean policy) {
        Domain upgraded = domain(false);
        upgraded.setEngineVersion("OpenSearch_2.19");
        live(upgraded);
        when(openSearch.endpointHost(any())).thenReturn("host");
        ObjectNode prior = template();
        if (!named) {
            prior.remove("DomainName");
        }
        ObjectNode retagged = prior.deepCopy();
        retagged.set("Tags", MAPPER.readTree("[{\"Key\": \"team\", \"Value\": \"search\"}]"));
        StackResource r = provisioned();

        provisioner.provision(r, retagged, ctx("logs", prior,
                policy ? MAPPER.createObjectNode().put("EnableVersionUpgrade", true) : null));

        assertEquals("logs", r.getPhysicalId());
        verify(openSearch).addTags(ARN, Map.of("team", "search"));
        verify(openSearch, never()).createDomain(any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(openSearch, never()).upgradeDomain(any(), any(), any());
    }

    @Test
    void withoutThatPolicyANewVersionReplacesTheDomainWhichANameOfItsOwnPrevents() {
        live(domain(false));

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(provisioned(),
                template().put("EngineVersion", "OpenSearch_2.19"), ctx("logs", template())));

        assertTrue(failure.getMessage().contains("custom-named resource"), failure.getMessage());
        verify(openSearch, never()).upgradeDomain(any(), any(), any());

        Domain replacement = domain(false);
        replacement.setDomainName("my-stack-search-1");
        when(openSearch.findDomain(startsWith("my-stack"), eq(REGION)))
                .thenReturn(Optional.empty(), Optional.of(replacement));
        when(openSearch.createDomain(any(), any(), any(), any(), any(), any(), any(), any(), any()))
                .thenReturn(replacement);
        when(openSearch.endpointHost(any())).thenReturn("host");
        ObjectNode unnamed = template();
        unnamed.remove("DomainName");
        StackResource r = provisioned();

        provisioner.provision(r, unnamed.deepCopy().put("EngineVersion", "OpenSearch_2.19"), ctx("logs", unnamed));

        assertNotEquals("logs", r.getPhysicalId());
        verify(openSearch, never()).deleteDomain(any(), any());
    }

    @Test
    void aDeleteTakesADomainThatIsGoneAsDeleted() {
        doThrow(new AwsException("ResourceNotFoundException", "Domain not found: logs", 409)).when(openSearch).deleteDomain("logs", REGION);

        provisioner.delete(TYPE, "logs", REGION);

        verify(openSearch).deleteDomain("logs", REGION);
    }
}
