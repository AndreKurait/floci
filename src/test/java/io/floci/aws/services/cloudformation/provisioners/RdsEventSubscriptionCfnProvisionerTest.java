package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.rds.RdsService;
import io.floci.aws.services.rds.RdsService.EventSubscriptionPage;
import io.floci.aws.services.rds.model.EventSubscription;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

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
import static org.mockito.Mockito.times;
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

    @ParameterizedTest
    @ValueSource(strings = {"{\"SubscriptionName\":\"Alerts\"}",
            "{\"SnsTopicArn\":\"arn:aws:sns:us-east-1:000000000000:alerts\",\"Enabled\":\"maybe\"}"})
    void aTemplateThatCannotBeReadCreatesNothing(String properties) {
        assertThrows(AwsException.class, () -> provision(properties, null));

        verifyNoInteractions(rds);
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

    /** RDS checks the categories a request names. Those the stack had before it did stay as they are. */
    @Test
    void anUpdateHasTheCategoriesItChangesCheckedAndKeepsTheOthers() {
        provision(properties("\"EventCategories\":[\"odd\"],\"Enabled\":true"),
                properties("\"EventCategories\":[\"odd\"],\"Enabled\":false"));

        verify(rds).modifyEventSubscription(REGION, NAME, TOPIC, null, List.of(), true);
        verify(rds).replaceEventSubscriptionSettings(REGION, NAME, "db-instance", List.of("a", "outside"),
                List.of("odd"), false);

        provision(properties("\"EventCategories\":[\"other\"],\"Enabled\":true"),
                properties("\"EventCategories\":[\"odd\"],\"Enabled\":true"));

        verify(rds).modifyEventSubscription(REGION, NAME, TOPIC, null, List.of("other"), true);
        verify(rds, never()).replaceEventSubscriptionSettings(any(), any(), any(), any(), eq(List.of("other")),
                anyBoolean());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aStackThatGoesBackTakesItsFormerCategories(boolean created) {
        JsonNode before = ProvisionContexts.json(properties("\"EventCategories\":[\"failure\"]"));
        JsonNode after = ProvisionContexts.json(properties("\"EventCategories\":[\"odd\"]"));
        StackResource resource = ProvisionContexts.resource("AWS::RDS::EventSubscription", "Alerts");
        resource.setPhysicalId(created ? null : NAME);

        provisioner.provision(resource, after, ProvisionContexts.goingBack("AWS::RDS::EventSubscription",
                resource.getPhysicalId(), created ? null : before, after));

        verify(rds, created ? times(1) : never()).createEventSubscription(REGION, NAME, TOPIC, null, List.of(),
                List.of(), true, Map.of());
        verify(rds).replaceEventSubscriptionSettings(REGION, NAME, "db-instance", List.of("a", "outside"),
                List.of("odd"), false);
    }

    @Test
    void aRollbackPutsBackTheSettingsAndTheStacksTags() {
        StackResource updated = provision(properties("""
                "SourceType":"db-cluster","SourceIds":["b"],"Enabled":true,
                "Tags":[{"Key":"env","Value":"prod"},{"Key":"new","Value":"1"}]"""), properties("\"SourceIds\":[\"a\"]"));

        assertTrue(provisioner.rollbackUpdate(updated));

        verify(rds).replaceEventSubscriptionSettings(REGION, NAME, "db-instance", List.of("a", "outside"),
                List.of("failover"), false);
        verify(rds).replaceTags(subscription.getEventSubscriptionArn(), Map.of("env", "dev"), List.of("new"));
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
        StackResource resource = ProvisionContexts.resource("AWS::RDS::EventSubscription", "Alerts");
        resource.setPhysicalId(before == null ? null : NAME);
        provisioner.provision(resource, ProvisionContexts.json(properties), ProvisionContexts.standalone(
                resource.getPhysicalId(), before == null ? null : ProvisionContexts.json(before)));
        return resource;
    }
}
