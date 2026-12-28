package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.integration.RdsIntegrationService;
import io.floci.aws.services.rds.integration.RdsIntegrationService.CreateRequest;
import io.floci.aws.services.rds.model.Integration;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::RDS::Integration} in isolation, with the RDS services mocked. */
class RdsIntegrationCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String ARN = "arn:aws:rds:us-east-1:000000000000:integration:one";
    private static final String BEFORE = """
            {"IntegrationName":"orders","SourceArn":"source","TargetArn":"target","DataFilter":"include: a.*.*",
             "Tags":[{"Key":"env","Value":"dev"}]}""";
    private static final String AFTER = """
            {"IntegrationName":"renamed","SourceArn":"source","TargetArn":"target","DataFilter":"include: b.*.*",
             "Description":"d","Tags":[{"Key":"env","Value":"prod"}]}""";

    private final RdsService rds = mock(RdsService.class);
    private final RdsIntegrationService integrations = mock(RdsIntegrationService.class);
    private final RdsIntegrationCfnProvisioner provisioner = new RdsIntegrationCfnProvisioner(rds, integrations);
    private final Integration integration = integration(ARN);

    @BeforeEach
    void setUp() {
        integration.setIntegrationName("orders");
        integration.setDataFilter("include: a.*.*");
        integration.setTags(Map.of("env", "dev", "owner", "ops"));
        when(integrations.describeIntegrations(ARN, Map.of(), REGION)).thenReturn(List.of(integration));
        when(integrations.replaceIntegrationSettings(eq(ARN), any(), any(), any(), eq(REGION))).thenReturn(integration);
        when(integrations.createIntegration(any(), eq(REGION))).thenReturn(integration(ARN + "-new"));
    }

    @Test
    void createsTheIntegrationWithEverythingTheTemplateDeclares() {
        StackResource created = provision("""
                {"IntegrationName":"orders","SourceArn":"source","TargetArn":"target","DataFilter":"f",
                 "Description":"d","KMSKeyId":"key","AdditionalEncryptionContext":{"purpose":"analytics"},
                 "Tags":[{"Key":"env","Value":"dev"}]}""", null);

        verify(integrations).createIntegration(new CreateRequest("orders", "source", "target", "key",
                Map.of("purpose", "analytics"), Map.of("env", "dev"), "f", "d"), REGION);
        assertEquals(ARN + "-new", created.getPhysicalId());
        assertEquals(ARN + "-new", created.getAttributes().get("IntegrationArn"));
        assertEquals("2026-12-23T01:02:03.000000Z", created.getAttributes().get("CreateTime"));
    }

    @Test
    void anIntegrationWithoutANameGetsOneFromTheStackAndKeepsIt() {
        String unnamed = BEFORE.replace("\"IntegrationName\":\"orders\",", "");

        provision(unnamed, null);
        provision(unnamed, unnamed);

        ArgumentCaptor<CreateRequest> request = ArgumentCaptor.captor();
        verify(integrations).createIntegration(request.capture(), eq(REGION));
        String name = request.getValue().integrationName();
        assertTrue(name.contains("-Zero-") && name.length() <= 63, name);
        verify(integrations, never()).modifyIntegration(any(), any(), any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"a-stack-name-long-enough-to-force-truncation", "two--hyphens"})
    void aGeneratedNameHasNoTwoHyphensInARow(String stack) {
        StackResource resource = ProvisionContexts.resource("AWS::RDS::Integration", "IntegrationOfTheWholeFleet");

        provisioner.provision(resource, ProvisionContexts.json(BEFORE.replace("\"IntegrationName\":\"orders\",", "")),
                new ProvisionContext(CloudFormationTemplateEngine.standalone("000000000000", REGION, stack,
                        JacksonConfig.jsonMapper(), null), REGION, "000000000000", stack));

        ArgumentCaptor<CreateRequest> request = ArgumentCaptor.captor();
        verify(integrations).createIntegration(request.capture(), eq(REGION));
        String name = request.getValue().integrationName();
        assertTrue(name.matches("[a-z](-?[a-zA-Z0-9]+)*") && name.length() <= 63, name);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"SourceArn\":\"source\"}", "{\"TargetArn\":\"target\"}"})
    void anIntegrationWithoutASourceOrATargetCreatesNothing(String properties) {
        assertThrows(AwsException.class, () -> provision(properties, null));

        verifyNoInteractions(integrations, rds);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"SourceArn\":\"other\",\"TargetArn\":\"target\"",
            "\"SourceArn\":\"source\",\"TargetArn\":\"other\"",
            "\"SourceArn\":\"source\",\"TargetArn\":\"target\",\"KMSKeyId\":\"key\""})
    void anotherSourceTargetOrKeyMakesANewIntegration(String moved) {
        StackResource replaced = provision(
                BEFORE.replace("\"SourceArn\":\"source\",\"TargetArn\":\"target\"", moved), BEFORE);

        assertEquals(ARN + "-new", replaced.getPhysicalId());
        verify(integrations, never()).modifyIntegration(any(), any(), any(), any(), any());
        verify(integrations, never()).deleteIntegration(any(), any());
    }

    @Test
    void anUpdateSendsOnlyWhatChangedAndKeepsWhatTheTemplateDrops() {
        provision("{\"SourceArn\":\"source\",\"TargetArn\":\"target\",\"DataFilter\":\"include: b.*.*\"}", BEFORE);

        verify(integrations).modifyIntegration(ARN, null, "include: b.*.*", null, REGION);
        verify(rds).replaceTags(ARN, Map.of(), List.of("env"));
    }

    @Test
    void aRollbackPutsBackTheSettingsAndTheStacksTags() {
        StackResource updated = provision(AFTER, BEFORE);
        verify(integrations).modifyIntegration(ARN, "renamed", "include: b.*.*", "d", REGION);
        verify(rds).replaceTags(ARN, Map.of("env", "prod"), List.of());

        assertTrue(provisioner.rollbackUpdate(updated));

        verify(integrations).replaceIntegrationSettings(ARN, "orders", "include: a.*.*", null, REGION);
        verify(rds).replaceTags(ARN, Map.of("env", "dev"), List.of());
        assertFalse(updated.getAttributes().containsKey(RdsCfnLifecycle.SNAPSHOT_ATTR));
    }

    @Test
    void anUpdateWhoseTagsAreRefusedPutsTheSettingsBack() {
        when(rds.replaceTags(ARN, Map.of("env", "prod"), List.of())).thenThrow(new IllegalStateException());

        assertThrows(IllegalStateException.class, () -> provision(AFTER, BEFORE));

        verify(integrations).replaceIntegrationSettings(ARN, "orders", "include: a.*.*", null, REGION);
    }

    private static Integration integration(String arn) {
        Integration integration = new Integration();
        integration.setIntegrationArn(arn);
        integration.setCreateTime(Instant.parse("2026-12-23T01:02:03Z"));
        return integration;
    }

    private StackResource provision(String properties, String before) {
        StackResource resource = ProvisionContexts.resource("AWS::RDS::Integration", "Zero");
        resource.setPhysicalId(before == null ? null : ARN);
        provisioner.provision(resource, ProvisionContexts.json(properties), ProvisionContexts.standalone(
                resource.getPhysicalId(), before == null ? null : ProvisionContexts.json(before)));
        return resource;
    }
}
