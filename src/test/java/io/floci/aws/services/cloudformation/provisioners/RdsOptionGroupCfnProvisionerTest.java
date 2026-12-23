package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.OptionGroup;
import io.floci.aws.services.rds.model.OptionGroupOption;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::RDS::OptionGroup} in isolation, with only {@link RdsService} mocked. */
class RdsOptionGroupCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String NAME = "options";
    private static final String ROLE = "arn:aws:iam::000000000000:role/backups";
    private static final String BACKUPS = """
            {"OptionName":"SQLSERVER_BACKUP_RESTORE","OptionSettings":[{"Name":"IAM_ROLE_ARN","Value":"%s"}]}"""
            .formatted(ROLE);
    private static final String AUDIT = "{\"OptionName\":\"AUDIT\",\"Port\":%s,\"VpcSecurityGroupMemberships\":[%s]}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RdsService rds = mock(RdsService.class);
    private final RdsOptionGroupCfnProvisioner provisioner = new RdsOptionGroupCfnProvisioner(rds);
    private final OptionGroup group = new OptionGroup(NAME, "sqlserver-se", "15.00", "d");

    @BeforeEach
    void setUp() {
        group.setOptionGroupArn("arn:aws:rds:us-east-1:000000000000:og:options");
        when(rds.getOptionGroup(NAME, REGION)).thenReturn(group);
        when(rds.replaceOptionGroupOptions(eq(NAME), any(), eq(REGION))).thenReturn(group);
    }

    @Test
    void createsTheGroupUnderItsNameInLowerCaseWithItsOptions() {
        StackResource created = provision(properties("Options", AUDIT.formatted("\"1433\"", "\"sg-2\",\"sg-1\"")), null);

        assertEquals(NAME, created.getPhysicalId());
        verify(rds).createOptionGroup(NAME, "sqlserver-se", "15.00", "d", Map.of(), REGION);
        OptionGroupOption option = modified(List.of()).getFirst();
        assertEquals(1433, option.getPort());
        assertEquals(List.of("sg-1", "sg-2"), option.getVpcSecurityGroupMemberships());
        assertFalse(created.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    @Test
    void aGroupWhoseOptionsAreRefusedIsRemovedAgain() {
        when(rds.modifyOptionGroup(anyString(), any(), any(), anyString())).thenThrow(new IllegalStateException("full"));

        assertThrows(IllegalStateException.class, () -> provision(properties(NAME, BACKUPS), null));

        verify(rds).deleteOptionGroup(NAME, REGION);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{\"MajorEngineVersion\":\"15.00\",\"OptionGroupDescription\":\"d\"}",
            "{\"EngineName\":\"mysql\",\"OptionGroupDescription\":\"d\"}",
            "{\"EngineName\":\"mysql\",\"MajorEngineVersion\":\"8.0\"}",
            "{\"EngineName\":\"mysql\",\"MajorEngineVersion\":\"8.0\",\"OptionGroupDescription\":\"d\","
                    + "\"OptionConfigurations\":[{\"Port\":1}]}",
            "{\"EngineName\":\"mysql\",\"MajorEngineVersion\":\"8.0\",\"OptionGroupDescription\":\"d\","
                    + "\"OptionConfigurations\":[{\"OptionName\":\"A\",\"Port\":\"x\"}]}",
            "{\"EngineName\":\"mysql\",\"MajorEngineVersion\":\"8.0\",\"OptionGroupDescription\":\"d\","
                    + "\"OptionConfigurations\":[{\"OptionName\":\"A\",\"OptionSettings\":"
                    + "{\"first\":{\"Name\":\"IAM_ROLE_ARN\",\"Value\":\"role\"}}}]}"})
    void aTemplateThatCannotBeReadCreatesNothing(String properties) {
        assertThrows(AwsException.class, () -> provision(properties, null));

        verifyNoInteractions(rds);
    }

    @Test
    void anUpdateSendsOnlyTheOptionsThatChanged() {
        String before = properties(NAME, BACKUPS, AUDIT.formatted("1", "\"sg-1\",\"sg-2\""), "{\"OptionName\":\"OLD\"}");

        provision(properties(NAME, BACKUPS, AUDIT.formatted("2", "\"sg-2\",\"sg-1\"")), before);

        List<OptionGroupOption> sent = modified(List.of("OLD"));
        assertEquals(List.of("AUDIT"), sent.stream().map(OptionGroupOption::getOptionName).toList());
    }

    @Test
    void anUpdateThatChangesNoOptionSendsNone() {
        String before = properties(NAME, AUDIT.formatted("1", "\"sg-1\",\"sg-2\""));

        provision(properties(NAME, AUDIT.formatted("1", "\"sg-2\",\"sg-1\"")), before);

        verify(rds, never()).modifyOptionGroup(anyString(), any(), any(), anyString());
    }

    @Test
    void aRollbackPutsBackTheOptionsAndTheStacksTags() {
        OptionGroupOption outside = new OptionGroupOption("OUTSIDE");
        outside.setPort(7);
        group.setOptions(new ArrayList<>(List.of(outside)));
        group.setTags(new HashMap<>(Map.of("env", "dev", "owner", "ops")));
        StackResource updated = provision(properties(NAME, AUDIT.formatted("2", "")).replace("}]}", """
                }],"Tags":[{"Key":"env","Value":"prod"},{"Key":"new","Value":"1"}]}"""), properties(NAME));
        verify(rds).replaceTags(group.getOptionGroupArn(), Map.of("env", "prod", "new", "1"), List.of());

        assertTrue(provisioner.rollbackUpdate(updated));

        ArgumentCaptor<List<OptionGroupOption>> options = ArgumentCaptor.captor();
        verify(rds).replaceOptionGroupOptions(eq(NAME), options.capture(), eq(REGION));
        assertEquals((JsonNode) mapper.valueToTree(List.of(outside)), mapper.valueToTree(options.getValue()));
        verify(rds).replaceTags(group.getOptionGroupArn(), Map.of("env", "dev"), List.of("new"));
        assertFalse(updated.getAttributes().containsKey(RdsOptionGroupCfnProvisioner.SNAPSHOT_ATTR));
    }

    @Test
    void anUpdateThatFailsAfterTheOptionsPutsThemBack() {
        when(rds.replaceTags(anyString(), eq(Map.of("env", "prod")), any())).thenThrow(new IllegalStateException("tags"));

        assertThrows(IllegalStateException.class, () -> provision(properties(NAME, AUDIT.formatted("2", ""))
                .replace("}]}", "}],\"Tags\":[{\"Key\":\"env\",\"Value\":\"prod\"}]}"), properties(NAME)));

        verify(rds).replaceOptionGroupOptions(NAME, List.of(), REGION);
    }

    private static String properties(String name, String... options) {
        return """
                {"OptionGroupName":"%s","EngineName":"sqlserver-se","MajorEngineVersion":"15.00",
                 "OptionGroupDescription":"d","OptionConfigurations":[%s]}""".formatted(name, String.join(",", options));
    }

    private List<OptionGroupOption> modified(List<String> removed) {
        ArgumentCaptor<List<OptionGroupOption>> options = ArgumentCaptor.captor();
        verify(rds).modifyOptionGroup(eq(NAME), options.capture(), eq(removed), eq(REGION));
        return options.getValue();
    }

    private StackResource provision(String properties, String before) {
        StackResource resource = new StackResource();
        resource.setLogicalId("Options");
        resource.setResourceType("AWS::RDS::OptionGroup");
        resource.setPhysicalId(before == null ? null : NAME);
        resource.setAttributes(new HashMap<>());
        provisioner.provision(resource, mapper.readTree(properties), new ProvisionContext(
                ProvisionContexts.passthroughEngine(), REGION, "000000000000", "my-stack",
                before == null ? null : NAME, event -> { }, before == null ? null : mapper.readTree(before)));
        return resource;
    }
}
