package io.floci.aws.services.cloudformation;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.ServiceRoleAuthorizers;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.time.Clock;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.StackSetRequests.ADMINISTRATOR;
import static io.floci.aws.services.cloudformation.StackSetRequests.REGION;
import static io.floci.aws.services.cloudformation.StackSetRequests.SET;
import static io.floci.aws.services.cloudformation.StackSetRequests.TEMPLATE;
import static io.floci.aws.services.cloudformation.StackSetRequests.params;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

/** A stack set takes an administration role only if CloudFormation can assume it for that stack set. */
class StackSetAdministrationRoleTest {

    private static final String ROLE = "arn:aws:iam::" + ADMINISTRATOR + ":role/";
    private static final String TRUST = """
            {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Action": "sts:AssumeRole",
              "Principal": {"Service": "%s.amazonaws.com"}%s}]}""";

    @TempDir
    Path directory;

    private IamService iam;
    private StackSetRequests requests;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = StorageFactories.config(directory, ADMINISTRATOR);
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        iam = new IamService(StorageFactories.open(config, "memory"), config,
                new RegionResolver(REGION, ADMINISTRATOR), Clock.systemUTC());
        requests = new StackSetRequests(new CloudFormationServiceRole(ServiceRoleAuthorizers.over(config, iam)));
        role("other-service", "lambda", "");
    }

    /** The trust policy AWS's page on the roles of a stack set gives names the stack sets of the account. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "*      | true",
            "asked* | true",
            "other* | false"})
    void aRoleThatTrustsStackSetsByTheirArnIsTakenForThose(String name, boolean taken) {
        role("admin", "cloudformation", """
                , "Condition": {"StringEquals": {"aws:SourceAccount": "%1$s"},
                 "StringLike": {"aws:SourceArn": "arn:aws:cloudformation:*:%1$s:stackset/%2$s"}}"""
                .formatted(ADMINISTRATOR, name));
        requests.answer("CreateStackSet", params("StackSetName", "plain", "TemplateBody", TEMPLATE));

        if (taken) {
            requests.answer("CreateStackSet", params("TemplateBody", TEMPLATE, "AdministrationRoleARN",
                    ROLE + "admin"));
            assertEquals(ROLE + "admin", requests.service.describeStackSet(SET).getAdministrationRoleArn());
        } else {
            assertRefused("CreateStackSet", SET, "admin");
            assertThrows(RuntimeException.class, () -> requests.service.describeStackSet(SET));
        }
        assertRefused("UpdateStackSet", "plain", taken && name.startsWith("*") ? "other-service" : "admin");
    }

    /** What a stack set has already stops no update of the stack it is in; another such role does. */
    @Test
    void aStacksUpdateMayRepeatTheRoleTheStackSetHas() {
        role("admin", "cloudformation", "");
        role("second", "lambda", "");
        requests.answer("CreateStackSet", params("TemplateBody", TEMPLATE, "AdministrationRoleARN", ROLE + "admin"));
        iam.updateAssumeRolePolicy("admin", TRUST.formatted("lambda", ""));

        updateResource("admin");
        assertThrows(RuntimeException.class, () -> updateResource("second"));

        assertEquals(ROLE + "admin", requests.service.describeStackSet(SET).getAdministrationRoleArn());
        assertRefused("UpdateStackSet", SET, "admin");
    }

    private void updateResource(String role) {
        requests.service.updateStackSetResource(SET, TEMPLATE, Map.of(), List.of(), Map.of(), null, null, null, null,
                ROLE + role, null);
    }

    private void assertRefused(String action, String stackSet, String role) {
        requests.assertRefused(action, params("StackSetName", stackSet, "TemplateBody", TEMPLATE,
                "AdministrationRoleARN", ROLE + role), "ValidationError",
                "Role " + ROLE + role + " is invalid or cannot be assumed");
    }

    private void role(String name, String service, String condition) {
        iam.createRole(name, "/", TRUST.formatted(service, condition), null, 3600, Map.of());
    }
}
