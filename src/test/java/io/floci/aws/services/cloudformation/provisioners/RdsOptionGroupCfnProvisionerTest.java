package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.model.OptionGroup;
import io.floci.aws.services.rds.model.OptionGroupOption;
import io.floci.aws.testing.AwsRefusals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::RDS::OptionGroup} in isolation, with only {@link RdsService} mocked. */
class RdsOptionGroupCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String NAME = "options";
    private static final String BACKUPS = """
            {"OptionName":"SQLSERVER_BACKUP_RESTORE","OptionSettings":[{"Name":"IAM_ROLE_ARN","Value":"role"}]}""";
    private static final String AUDIT = "{\"OptionName\":\"AUDIT\",\"Port\":%s,\"VpcSecurityGroupMemberships\":[%s]}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final RdsService rds = mock(RdsService.class);
    private final RdsOptionGroupCfnProvisioner provisioner = new RdsOptionGroupCfnProvisioner(rds);
    private final OptionGroup group = new OptionGroup(NAME, "sqlserver-se", "15.00", "d");

    @BeforeEach
    void setUp() {
        group.setOptionGroupArn("arn:options");
        group.setTags(Map.of("env", "dev", "owner", "ops"));
        when(rds.getOptionGroup(NAME, REGION)).thenReturn(group);
        when(rds.replaceOptionGroupOptions(eq(NAME), any(), eq(REGION))).thenReturn(group);
    }

    @Test
    void createsTheGroupUnderItsNameInLowerCaseWithItsOptions() {
        StackResource created = provision(properties("Options", "dev", AUDIT.formatted("\"1433\"", "\"sg-2\",\"sg-1\""),
                BACKUPS), null);

        assertEquals(NAME, created.getPhysicalId());
        verify(rds).createOptionGroup(NAME, "sqlserver-se", "15.00", "d", Map.of("env", "dev"), REGION);
        List<OptionGroupOption> options = modified(List.of());
        assertEquals(1433, options.getFirst().getPort());
        assertEquals(List.of("sg-1", "sg-2"), options.getFirst().getVpcSecurityGroupMemberships());
        assertEquals(Map.of("IAM_ROLE_ARN", "role"), options.getLast().getOptionSettings());
    }

    @Test
    void aGroupWhoseOptionsAreRefusedIsRemovedAgain() {
        when(rds.modifyOptionGroup(any(), any(), any(), any())).thenThrow(new IllegalStateException("full"));

        assertThrows(IllegalStateException.class, () -> provision(properties(NAME, "dev", BACKUPS), null));

        verify(rds).deleteOptionGroup(NAME, REGION);
    }

    @Test
    void aNameThatIsTakenIsAnsweredAsCloudFormationDoes() {
        when(rds.createOptionGroup(any(), any(), any(), any(), any(), any()))
                .thenThrow(new AwsException("OptionGroupAlreadyExistsFault", "taken", 400));

        AwsRefusals.assertRefused("AlreadyExists", "Resource of type 'AWS::RDS::OptionGroup' with identifier '" + NAME
                + "' already exists.", () -> provision(properties(NAME, "dev", BACKUPS), null));
        verify(rds, never()).deleteOptionGroup(any(), any());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"EngineName\":\"sqlserver-se\", | '' | InvalidRequest"
                    + " | Model validation failed (#: required key [EngineName] not found)",
            "\"OptionName\":\"AUDIT\", | '' | InvalidRequest"
                    + " | Model validation failed (#/OptionConfigurations/0: required key [OptionName] not found)",
            "\"Port\":1 | \"Port\":\"x\" | ValidationError"
                    + " | Property [Port] expected type: Integer, found: String"})
    void aTemplateTheSchemaRefusesCreatesNothing(String given, String instead, String code, String message) {
        String properties = properties(NAME, "dev", AUDIT.formatted("1", "")).replace(given, instead);

        AwsRefusals.assertRefused(code, message, () -> provision(properties, null));

        verifyNoInteractions(rds);
    }

    @Test
    void anUpdateSendsOnlyTheOptionsThatChanged() {
        String before = properties(NAME, "dev", BACKUPS, AUDIT.formatted("1", "\"sg-1\",\"sg-2\""),
                "{\"OptionName\":\"OLD\"}");

        provision(properties(NAME, "dev", BACKUPS, AUDIT.formatted("2", "\"sg-2\",\"sg-1\"")), before);

        assertEquals(List.of("AUDIT"),
                modified(List.of("OLD")).stream().map(OptionGroupOption::getOptionName).toList());
    }

    @Test
    void anUpdateThatChangesNoOptionSendsNone() {
        provision(properties(NAME, "prod", AUDIT.formatted("1", "\"sg-2\",\"sg-1\"")),
                properties(NAME, "dev", AUDIT.formatted("1", "\"sg-1\",\"sg-2\"")));

        verify(rds, never()).modifyOptionGroup(any(), any(), any(), any());
        verify(rds).addTagsToResource("arn:options", Map.of("env", "prod"), REGION);
    }

    @Test
    void aRollbackPutsBackTheOptionsAndTheStacksTags() {
        OptionGroupOption outside = new OptionGroupOption("OUTSIDE");
        outside.setPort(7);
        group.setOptions(new ArrayList<>(List.of(outside)));
        StackResource updated = provision(properties(NAME, "prod", AUDIT.formatted("2", "")), properties(NAME, "dev"));
        verify(rds).addTagsToResource("arn:options", Map.of("env", "prod"), REGION);

        assertTrue(provisioner.rollbackUpdate(updated));

        ArgumentCaptor<List<OptionGroupOption>> options = ArgumentCaptor.captor();
        verify(rds).replaceOptionGroupOptions(eq(NAME), options.capture(), eq(REGION));
        assertEquals((JsonNode) mapper.valueToTree(List.of(outside)), mapper.valueToTree(options.getValue()));
        verify(rds).addTagsToResource("arn:options", Map.of("env", "dev"), REGION);
        assertFalse(updated.getAttributes().containsKey(RdsCfnLifecycle.SNAPSHOT_ATTR));
    }

    @Test
    void anUpdateWhoseTagsAreRefusedPutsTheOptionsBack() {
        doThrow(new IllegalStateException()).when(rds).addTagsToResource("arn:options", Map.of("env", "prod"), REGION);

        assertThrows(IllegalStateException.class, () -> provision(
                properties(NAME, "prod", AUDIT.formatted("2", "")), properties(NAME, "dev")));

        verify(rds).replaceOptionGroupOptions(NAME, List.of(), REGION);
    }

    private static String properties(String name, String env, String... options) {
        return """
                {"OptionGroupName":"%s","EngineName":"sqlserver-se","MajorEngineVersion":"15.00",
                 "OptionGroupDescription":"d","OptionConfigurations":[%s],"Tags":[{"Key":"env","Value":"%s"}]}"""
                .formatted(name, String.join(",", options), env);
    }

    private List<OptionGroupOption> modified(List<String> removed) {
        ArgumentCaptor<List<OptionGroupOption>> options = ArgumentCaptor.captor();
        verify(rds).modifyOptionGroup(eq(NAME), options.capture(), eq(removed), eq(REGION));
        return options.getValue();
    }

    private StackResource provision(String properties, String before) {
        return ProvisionContexts.provisioned(provisioner, NAME, properties, before);
    }
}
