package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.RdsService.EventSubscriptionPage;
import io.floci.aws.services.rds.model.EventSubscription;
import io.floci.aws.testing.AwsRefusals;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::RDS::EventSubscription} in isolation, with only {@link RdsService} mocked. */
class RdsEventSubscriptionCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String NAME = "Alerts";
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000000:alerts";

    private final RdsService rds = mock(RdsService.class);
    private final RdsEventSubscriptionCfnProvisioner provisioner = new RdsEventSubscriptionCfnProvisioner(rds);
    private final EventSubscription subscription = new EventSubscription();

    @BeforeEach
    void setUp() {
        subscription.setEventSubscriptionArn("arn:aws:rds:us-east-1:000000000000:es:Alerts");
        subscription.setSourceType("db-instance");
        subscription.setSourceIdsList(List.of("a", "outside"));
        subscription.setEventCategoriesList(List.of("failover"));
        subscription.setTags(new HashMap<>(Map.of("env", "dev", "owner", "ops")));
        when(rds.describeEventSubscriptions(REGION, NAME, null, null))
                .thenReturn(new EventSubscriptionPage(List.of(subscription), null));
        when(rds.replaceEventSubscriptionSettings(anyString(), anyString(), any(), any(), any(),
                anyBoolean())).thenReturn(subscription);
    }

    @Test
    void createsTheSubscriptionActiveUnderTheNameTheTemplateGives() {
        StackResource created = provision(properties("""
                "SourceType":"db-instance","SourceIds":["a","b"],"EventCategories":["failure"],
                "Tags":[{"Key":"env","Value":"dev"}]"""), null);

        assertEquals(NAME, created.getPhysicalId());
        verify(rds).createEventSubscription(REGION, NAME, TOPIC, "db-instance", List.of("a", "b"), List.of("failure"),
                true, Map.of("env", "dev"));
    }

    @Test
    void aSubscriptionWithoutATopicCreatesNothing() {
        AwsRefusals.assertRefused("InvalidRequest", "Model validation failed (#: required key [SnsTopicArn] not found)",
                () -> provision("{\"SubscriptionName\":\"Alerts\"}", null));

        verifyNoInteractions(rds);
    }

    @Test
    void aNameThatIsTakenIsAnsweredAsCloudFormationDoes() {
        when(rds.createEventSubscription(any(), any(), any(), any(), any(), any(), any(), any()))
                .thenThrow(new AwsException("SubscriptionAlreadyExist", "taken", 400));

        AwsRefusals.assertRefused("AlreadyExists", "Resource of type 'AWS::RDS::EventSubscription' with identifier '"
                + NAME + "' already exists.", () -> provision(properties("\"Enabled\":true"), null));
    }

    @Test
    void anUpdateAddsAndRemovesOnlyTheTemplatesOwnSourcesAndTurnsADroppedEnabledOnAgain() {
        when(rds.removeSourceIdentifierFromSubscription(REGION, NAME, "gone"))
                .thenThrow(new AwsException("SourceNotFound", "no", 404));

        provision(properties("\"SourceIds\":[\"a\",\"new\"]"),
                properties("\"SourceType\":\"db-instance\",\"SourceIds\":[\"a\",\"old\",\"gone\"],\"Enabled\":false"));

        verify(rds).modifyEventSubscription(REGION, NAME, TOPIC, null, List.of(), true);
        verify(rds).addSourceIdentifierToSubscription(REGION, NAME, "new");
        verify(rds).removeSourceIdentifierFromSubscription(REGION, NAME, "old");
        verify(rds, never()).addSourceIdentifierToSubscription(REGION, NAME, "a");
        verify(rds, never()).removeSourceIdentifierFromSubscription(REGION, NAME, "outside");
        verify(rds, never()).createEventSubscription(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aRollbackPutsBackTheSettingsAndTheStacksTags() {
        StackResource updated = provision(properties("""
                "SourceType":"db-cluster","SourceIds":["b"],"Enabled":true,
                "Tags":[{"Key":"env","Value":"prod"},{"Key":"new","Value":"1"}]"""),
                properties("\"SourceIds\":[\"a\"]"));

        assertTrue(provisioner.rollbackUpdate(updated));

        verify(rds).replaceEventSubscriptionSettings(REGION, NAME, "db-instance", List.of("a", "outside"),
                List.of("failover"), false);
        verify(rds).removeTagsFromResource(subscription.getEventSubscriptionArn(), List.of("new"), REGION);
        verify(rds).addTagsToResource(subscription.getEventSubscriptionArn(), Map.of("env", "dev"), REGION);
        assertFalse(updated.getAttributes().containsKey(RdsCfnLifecycle.SNAPSHOT_ATTR));
    }

    @Test
    void anUpdateThatFailsPartWayPutsTheSettingsBack() {
        when(rds.addSourceIdentifierToSubscription(REGION, NAME, "b")).thenThrow(new IllegalStateException("no"));

        assertThrows(IllegalStateException.class, () -> provision(properties("\"SourceIds\":[\"b\"]"),
                properties("\"SourceIds\":[\"a\"]")));

        verify(rds).replaceEventSubscriptionSettings(eq(REGION), eq(NAME), eq("db-instance"),
                eq(List.of("a", "outside")), eq(List.of("failover")), eq(false));
    }

    private static String properties(String more) {
        return "{\"SubscriptionName\":\"%s\",\"SnsTopicArn\":\"%s\",%s}".formatted(NAME, TOPIC, more);
    }

    private StackResource provision(String properties, String before) {
        return ProvisionContexts.provisioned(provisioner, NAME, properties, before);
    }
}
