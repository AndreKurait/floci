package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationService;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.StackSetService;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.model.StackSet;
import io.floci.aws.services.cognito.CognitoService;
import io.floci.aws.services.scheduler.SchedulerService;
import io.floci.aws.services.scheduler.model.Schedule;
import io.floci.aws.services.ses.SesConfigurationSetService;
import io.floci.aws.services.ses.SesIdentityService;
import io.floci.aws.services.ses.SesReceiptRuleService;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ssm.SsmPatchBaselineService;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.refusalOf;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The types that finish the undo of an earlier update before they go on with the next do so only for who may. */
class CfnEarlierUndoTest {
    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String QUEUE = "https://sqs.us-east-1.amazonaws.com/" + ACCOUNT + "/one";
    private static final String TAGGED = "{\"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SesService ses = mock(SesService.class);
    private final SesIdentityService identities = mock(SesIdentityService.class);
    private final SesConfigurationSetService configurationSets = mock(SesConfigurationSetService.class);
    private final SesReceiptRuleService receiptRules = mock(SesReceiptRuleService.class);
    private final SchedulerService schedules = mock(SchedulerService.class);
    private final CognitoService cognito = mock(CognitoService.class);
    private final SsmPatchBaselineService baselines = mock(SsmPatchBaselineService.class);
    private final StackSetService stackSets = mock(StackSetService.class);

    /** @param undo an action that the undo of the earlier update takes, and the next update does not */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::SES::EmailIdentity | __FlociSesUpdateSnapshot | ses:DeleteEmailIdentity | {"EmailIdentity": "example.com"}
            AWS::SES::ConfigurationSet | __FlociSesUpdateSnapshot | ses:DeleteConfigurationSet | {"Name": "one"}
            AWS::SES::ConfigurationSetEventDestination | __FlociSesEventDestinationUpdate | ses:DeleteConfigurationSetEventDestination | {}
            AWS::SES::ReceiptRule | __FlociSesReceiptRuleUpdate | ses:DeleteReceiptRule | {}
            AWS::Scheduler::Schedule | __FlociSchedulerUpdateSnapshot | scheduler:DeleteSchedule | {}
            AWS::Cognito::UserPoolResourceServer | __FlociResourceServerUpdate | cognito-idp:DeleteResourceServer | {"UserPoolId": "us-east-1_one", "Identifier": "one", "Name": "one"}
            AWS::Cognito::UserPoolIdentityProvider | __FlociIdentityProviderUpdate | cognito-idp:DeleteIdentityProvider | {"UserPoolId": "us-east-1_one", "ProviderName": "one", "ProviderType": "OIDC", "ProviderDetails": {"client_id": "one"}}
            AWS::SSM::PatchBaseline | __FlociSsmPatchBaselineUpdate | ssm:DeletePatchBaseline | {"Name": "one"}
            AWS::CloudFormation::StackSet | __FlociStackSetUpdateSnapshot | cloudformation:DeleteStackSet | {"StackSetName": "one", "PermissionModel": "SELF_MANAGED"}
            """)
    void anEarlierUndoThatIsRefusedChangesNothing(String type, String record, String undo, String properties) {
        Map<String, String> before = left(record, true);

        StackResource resource = update(type, properties, properties, before, undo);

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertThat(resource.getStatusReason(), containsString("not authorized to perform: " + undo));
        assertEquals(CfnRollback.WROTE_NOTHING,
                resource.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
        assertEquals(before, resource.getAttributes());
        List.of(ses, identities, configurationSets, receiptRules, schedules, cognito, baselines, stackSets)
                .forEach(Mockito::verifyNoInteractions);
    }

    /** What an update gave whose rollback was skipped stays, and the next one asks for no right to undo it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::SES::EmailIdentity | __FlociSesUpdateSnapshot | ses:DeleteEmailIdentity | "EmailIdentity": "example.com" | "FeedbackAttributes": {"EmailForwardingEnabled": false}
            AWS::SES::ConfigurationSet | __FlociSesUpdateSnapshot | ses:DeleteConfigurationSet | "Name": "one" | "SendingOptions": {"SendingEnabled": false}
            AWS::SES::ConfigurationSetEventDestination | __FlociSesEventDestinationUpdate | ses:DeleteConfigurationSetEventDestination | "ConfigurationSetName": "one" | "EventDestination": {"Name": "one"}
            AWS::SES::ReceiptRule | __FlociSesReceiptRuleUpdate | ses:DeleteReceiptRule | "RuleSetName": "one" | "Rule": {"Enabled": true}
            AWS::Scheduler::Schedule | __FlociSchedulerUpdateSnapshot | scheduler:DeleteSchedule | "Name": "one" | "State": "DISABLED"
            AWS::Cognito::UserPoolResourceServer | __FlociResourceServerUpdate | cognito-idp:DeleteResourceServer | "UserPoolId": "us-east-1_one", "Identifier": "one", "Name": "one" | "Scopes": []
            AWS::Cognito::UserPoolIdentityProvider | __FlociIdentityProviderUpdate | cognito-idp:DeleteIdentityProvider | "UserPoolId": "us-east-1_one", "ProviderName": "one", "ProviderType": "OIDC", "ProviderDetails": {"client_id": "one"} | "IdpIdentifiers": ["two"]
            AWS::SSM::PatchBaseline | __FlociSsmPatchBaselineUpdate | ssm:DeletePatchBaseline | "Name": "one" | "Description": "two"
            AWS::CloudFormation::StackSet | __FlociStackSetUpdateSnapshot | cloudformation:DeleteStackSet | "StackSetName": "one", "PermissionModel": "SELF_MANAGED" | "Description": "two"
            """)
    void anEarlierUndoThatWasSkippedIsNotMadeUpFor(String type, String record, String undo, String properties,
                                                   String more) {
        StackResource resource = update(type, "{" + properties + "}", "{" + properties + ", " + more + "}",
                left(record, false), undo);

        assertThat(String.valueOf(resource.getStatusReason()), not(containsString(undo)));
    }

    /** The rollback of what an update made in place of another deletes it, and leaves the other as it was. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::Scheduler::Schedule | __FlociSchedulerUpdateSnapshot | {"Name": "%s", "ScheduleExpression": "rate(5 minutes)", "FlexibleTimeWindow": {"Mode": "OFF"}, "Target": {"Arn": "one", "RoleArn": "one"}}
            AWS::CloudFormation::StackSet | __FlociStackSetUpdateSnapshot | {"StackSetName": "%s", "PermissionModel": "SELF_MANAGED"}
            """)
    void theRollbackOfAReplacementUndoesNoEarlierUpdate(String type, String record, String properties) {
        Schedule schedule = new Schedule();
        schedule.setName("two");
        schedule.setGroupName("default");
        when(schedules.createSchedule(any(), eq(REGION), any())).thenReturn(schedule);
        when(stackSets.createStackSet(eq("two"), any(), any(), any(), any(), any(), any(), anyBoolean(), anyBoolean(),
                anyBoolean(), any(), any())).thenReturn(stackSet("two"));
        when(stackSets.mutateStackSetResource(any(), any())).thenAnswer(invocation -> {
            Consumer<StackSet> change = invocation.getArgument(1);
            change.accept(stackSet(invocation.getArgument(0)));
            return true;
        });

        StackResource next = update(type, properties.formatted("one"), properties.formatted("two"),
                left(record, false), "sns:Publish");
        assertEquals("CREATE_COMPLETE", next.getStatus(), next.getStatusReason());
        assertEquals("two", next.getPhysicalId());

        assertTrue(dispatcher(provisioner(type), "sns:Publish").rollbackUpdate(next, REGION, event -> { }));
        assertEquals("one", next.getPhysicalId());
        verify(schedules, never()).updateScheduleWithoutRoleCheck(any(), any());
        verify(stackSets, never()).updateStackSetResource(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any());
    }

    private static StackSet stackSet(String name) {
        StackSet stackSet = new StackSet();
        stackSet.setStackSetId(name);
        stackSet.setStackSetName(name);
        stackSet.setPermissionModel("SELF_MANAGED");
        return stackSet;
    }

    /** Part of it may be put back, so the update after a rollback that is skipped then finishes it. */
    @ParameterizedTest
    @CsvSource({"AWS::SES::EmailIdentity, __FlociSesUpdateSnapshot",
            "AWS::SES::ConfigurationSet, __FlociSesUpdateSnapshot",
            "AWS::SES::ConfigurationSetEventDestination, __FlociSesEventDestinationUpdate",
            "AWS::SES::ReceiptRule, __FlociSesReceiptRuleUpdate",
            "AWS::Scheduler::Schedule, __FlociSchedulerUpdateSnapshot",
            "AWS::Cognito::UserPoolResourceServer, __FlociResourceServerUpdate",
            "AWS::Cognito::UserPoolIdentityProvider, __FlociIdentityProviderUpdate",
            "AWS::SSM::PatchBaseline, __FlociSsmPatchBaselineUpdate",
            "AWS::CloudFormation::StackSet, __FlociStackSetUpdateSnapshot"})
    void anUndoThatFailsIsStillOwed(String type, String record) {
        StackResource resource = new StackResource();
        resource.setLogicalId("One");
        resource.setResourceType(type);
        resource.setPhysicalId("one");
        resource.setAttributes(new HashMap<>(left(record, false)));
        resource.getAttributes().put(record, "unreadable");

        assertThrows(RuntimeException.class, () -> provisioner(type).rollbackUpdate(resource));

        assertTrue(CfnHandlerWork.owesUndo(resource));
    }

    /** What the update before left on the resource, with whether it is still to be undone. */
    private static Map<String, String> left(String record, boolean owed) {
        StackResource earlier = new StackResource();
        earlier.setAttributes(new HashMap<>(Map.of("Arn", "one", record, "{}", CfnHandlerWork.WORK_ATTR, "DELETE",
                "__FlociResourceServerPoolId", "us-east-1_one", "__FlociIdentityProviderPoolId", "us-east-1_one")));
        if (owed) {
            CfnHandlerWork.oweUndo(earlier);
        }
        return Map.copyOf(earlier.getAttributes());
    }

    private StackResource update(String type, String prior, String properties, Map<String, String> before,
                                 String denied) {
        return dispatcher(provisioner(type), denied).provision("One", type, mapper.readTree(properties),
                CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, "stack", mapper, value -> value), REGION,
                ACCOUNT, "stack", "one", before, event -> { }, mapper.readTree(prior));
    }

    /**
     * The undo of the update that gives the tag is skipped. The next one keeps a record of its own beside that of the
     * first, adds to it, or drops it, and its rollback undoes what there is a record of.
     */
    @ParameterizedTest
    @CsvSource({"false, true", "true, false"})
    void undoingAnUpdateTakesWhatTheEarlierOneNeedsWhoseRecordItLeft(boolean dropsEarlier, boolean refused) {
        Records owner = new Records(dropsEarlier);
        StackResource tagged = update(owner, "{}", TAGGED, Map.of());
        StackResource next = update(owner, "{}", "{\"VisibilityTimeout\": 40}", tagged.getAttributes());

        assertUndone(owner, next, refused);
    }

    /** The second update failed, and what is left of it is undone on the resource from before it. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anUndoThatIsTriedAgainTakesWhatTheEarlierOneNeedsToo(boolean undoFailed) {
        Records owner = new Records(true);
        StackResource previous = update(owner, "{}", TAGGED, Map.of());
        StackResource next = update(owner, "{}", "{\"VisibilityTimeout\": 40}", previous.getAttributes());
        if (undoFailed) {
            next.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, "Refused by the test");
        }

        dispatcher(owner, "sns:Publish").mergeFailedUpdateResourceTracking(previous, next);

        assertEquals(Set.of("__FlociTagsRecord", "__FlociVisibilityTimeoutRecord"), Records.of(previous));
        assertUndone(owner, previous, true);
    }

    /** What an update that is done needed is asked of nobody again. */
    @Test
    void undoingAnUpdateTakesNothingOfTheOneThatWasDoneBefore() {
        Records owner = new Records(false);
        StackResource done = update(owner, "{}", TAGGED, Map.of());
        dispatcher(owner, "sns:Publish").completeUpdate(done, REGION);
        StackResource next = update(owner, TAGGED, TAGGED.replace("}]}", "}], \"VisibilityTimeout\": 40}"),
                done.getAttributes());

        assertUndone(owner, next, false);
    }

    private StackResource update(Records owner, String prior, String properties, Map<String, String> attributes) {
        StackResource updated = dispatcher(owner, "sns:Publish").provision("One", Records.TYPE,
                mapper.readTree(properties),
                CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, "stack", mapper, value -> value), REGION,
                ACCOUNT, "stack", QUEUE, attributes, event -> { }, mapper.readTree(prior));
        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        return updated;
    }

    /** @param refused whether that is refused to who may not take the tag away */
    private void assertUndone(Records owner, StackResource resource, boolean refused) {
        Set<String> records = Records.of(resource);
        CfnResourceDispatcher mayNotUntag = dispatcher(owner, "sqs:UntagQueue");
        if (refused) {
            assertThat(assertThrows(AwsException.class,
                    () -> mayNotUntag.rollbackUpdate(resource, REGION, event -> { })).getMessage(),
                    containsString(refusalOf("sqs:UntagQueue")));
            assertEquals(records, Records.of(resource));
        }
        assertTrue((refused ? dispatcher(owner, "sns:Publish") : mayNotUntag)
                .rollbackUpdate(resource, REGION, event -> { }));
        assertEquals(Set.of(), Records.of(resource));
        assertNull(resource.getAttributes().get(CfnHandlerWork.EARLIER_ATTR));
        assertNull(resource.getAttributes().get(CfnHandlerWork.RECORDS_ATTR));
    }

    private CfnResourceDispatcher dispatcher(CfnResourceProvisioner owner, String denied) {
        String policy = """
                {"Statement": [{"Effect": "Allow", "Resource": "*", "Action": "*"},
                               {"Effect": "Deny", "Resource": "*", "Action": "%s"}]}""".formatted(denied);
        return new CfnResourceDispatcher(mapper, new CloudFormationResourceRegistry(List.of(owner)),
                mock(CfnDynamicReferences.class), null, CfnResourceAccesses.enforcing(() -> policy));
    }

    /** Keeps a record of each property an update changes, and undoes all that it has a record of. */
    private record Records(boolean dropsEarlier) implements CfnResourceProvisioner {
        static final String TYPE = "AWS::SQS::Queue";

        static Set<String> of(StackResource resource) {
            return resource.getAttributes().keySet().stream().filter(key -> key.endsWith("Record"))
                    .collect(Collectors.toSet());
        }

        @Override
        public Set<String> resourceTypes() {
            return Set.of(TYPE);
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            if (dropsEarlier) {
                clearUpdate(resource);
            }
            ctx.changes(TYPE, properties).written().forEach(name ->
                    resource.getAttributes().put("__Floci" + name + "Record", "of " + properties));
        }

        @Override
        public boolean rollbackUpdate(StackResource resource) {
            clearUpdate(resource);
            return true;
        }

        @Override
        public void clearUpdate(StackResource resource) {
            resource.getAttributes().keySet().removeAll(of(resource));
        }

        @Override
        public UpdateCleanupResult completeUpdate(StackResource resource) {
            clearUpdate(resource);
            return UpdateCleanupResult.notApplicable();
        }

        @Override
        public void mergeFailedUpdateResourceTracking(StackResource previous, StackResource attempted) {
            of(attempted).forEach(key -> previous.getAttributes().put(key, attempted.getAttributes().get(key)));
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
            throw new UnsupportedOperationException();
        }
    }

    @SuppressWarnings("unchecked")
    private CfnResourceProvisioner provisioner(String type) {
        return switch (type) {
            case "AWS::SES::EmailIdentity", "AWS::SES::ConfigurationSet" ->
                    new SesCfnProvisioner(ses, identities, configurationSets);
            case "AWS::SES::ConfigurationSetEventDestination" ->
                    new SesEventDestinationCfnProvisioner(configurationSets);
            case "AWS::SES::ReceiptRule" -> new SesReceiptRuleCfnProvisioner(receiptRules, identities);
            case "AWS::Scheduler::Schedule" -> new SchedulerScheduleCfnProvisioner(schedules,
                    mock(CfnOperationCaller.class));
            case "AWS::Cognito::UserPoolResourceServer" -> new CognitoResourceServerCfnProvisioner(cognito);
            case "AWS::Cognito::UserPoolIdentityProvider" -> new CognitoIdentityProviderCfnProvisioner(cognito);
            case "AWS::SSM::PatchBaseline" ->
                    new SsmPatchBaselineCfnProvisioner(baselines, CfnResourceAccesses.unchecked());
            default -> {
                Instance<StackSetService> service = mock(Instance.class);
                when(service.get()).thenReturn(stackSets);
                Instance<CloudFormationService> stacks = mock(Instance.class);
                when(stacks.get()).thenReturn(mock(CloudFormationService.class));
                yield new StackSetCfnProvisioner(service, stacks, mock(CfnResourceAccess.class));
            }
        };
    }
}
