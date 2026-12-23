package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.appsync.AppSyncService;
import io.floci.aws.services.appsync.AppSyncServiceFixture;
import io.floci.aws.services.appsync.model.DomainName;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import tools.jackson.databind.JsonNode;

import java.time.Clock;
import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class AppSyncDomainCfnProvisionerTest {

    private static final String DOMAIN = "api.example.com";

    private final AppSyncService appSync = AppSyncServiceFixture.create(Clock.systemUTC());
    private final AppSyncDomainCfnProvisioner provisioner = new AppSyncDomainCfnProvisioner(appSync);

    @Test
    void anUpdateThatDropsDescriptionAndTagsClearsThemAndARollbackPutsThemBack() {
        // Catches: a dropped property that stays, and a tag added outside the stack that goes with the stack's own.
        JsonNode first = domain("one",
                "\"Description\": \"old\", \"Tags\": [{\"Key\": \"stage\", \"Value\": \"old\"}]");
        StackResource resource = created("AWS::AppSync::DomainName", first);
        String arn = appSync.getDomainName(DOMAIN).getDomainNameArn();
        appSync.tagResource(arn, Map.of("outside", "kept"));

        provisioner.provision(resource, domain("one", null), standalone(DOMAIN, first));

        DomainName updated = appSync.getDomainName(DOMAIN);
        assertNull(updated.getDescription());
        assertEquals(Map.of("outside", "kept"), updated.getTags());

        assertTrue(provisioner.rollbackUpdate(resource));
        DomainName restored = appSync.getDomainName(DOMAIN);
        assertEquals("old", restored.getDescription());
        assertEquals(Map.of("stage", "old", "outside", "kept"), restored.getTags());
        assertEquals(arn, restored.getDomainNameArn());
    }

    @Test
    void anotherCertificateUnderTheSameNameIsRefusedAndTheDomainNameStays() {
        // Catches: a changed certificate that is reported done while the domain name keeps the old one.
        JsonNode first = domain("one", null);
        StackResource resource = created("AWS::AppSync::DomainName", first);

        AwsException refusal = assertThrows(AwsException.class,
                () -> provisioner.provision(resource, domain("two", null), standalone(DOMAIN, first)));

        assertEquals("The domain name you provided already exists.", refusal.getMessage());
        assertFalse(provisioner.rollbackUpdate(resource));
        assertEquals(certificate("one"), appSync.getDomainName(DOMAIN).getCertificateArn());
    }

    @Test
    void aDomainNameMadeAgainByAnUpdateIsDeletedByItsRollback() {
        // Catches: a domain name that no stack owns after the update that made it was rolled back.
        JsonNode first = domain("one", null);
        StackResource resource = created("AWS::AppSync::DomainName", first);
        appSync.deleteDomainName(DOMAIN);

        provisioner.provision(resource, domain("one", "\"Description\": \"new\""), standalone(DOMAIN, first));
        assertEquals("new", appSync.getDomainName(DOMAIN).getDescription());

        assertTrue(provisioner.rollbackUpdate(resource));
        assertThrows(AwsException.class, () -> appSync.getDomainName(DOMAIN));
    }

    @Test
    void anAssociationMovesToAnotherApiInPlace() {
        // Catches: an update refused because the domain name already has an API.
        created("AWS::AppSync::DomainName", domain("one", null));
        String one = api("one");
        String two = api("two");
        StackResource resource = created("AWS::AppSync::DomainNameApiAssociation", association(one));
        assertEquals(DOMAIN, resource.getPhysicalId());

        provisioner.provision(resource, association(two), standalone(DOMAIN, association(one)));
        assertEquals(two, appSync.getApiAssociation(DOMAIN).getApiId());

        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals(one, appSync.getApiAssociation(DOMAIN).getApiId());

        assertThrows(AwsException.class,
                () -> provisioner.provision(resource, association("absent"), standalone(DOMAIN, association(one))));
        assertEquals(one, appSync.getApiAssociation(DOMAIN).getApiId());
        assertNull(resource.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void whatIsAlreadyGoneIsDeleted() {
        // Catches: a stack that can't be deleted since its domain name was deleted by hand.
        provisioner.delete("AWS::AppSync::DomainNameApiAssociation", DOMAIN, "us-east-1");
        provisioner.delete("AWS::AppSync::DomainName", DOMAIN, "us-east-1");
    }

    private StackResource created(String type, JsonNode properties) {
        StackResource resource = ProvisionContexts.resource(type, "Resource");
        provisioner.provision(resource, properties, standalone(null, null));
        return resource;
    }

    private String api(String name) {
        return appSync.createGraphqlApi(Map.of("name", name, "authenticationType", "API_KEY"), "us-east-1").getApiId();
    }

    private static JsonNode association(String apiId) {
        return props("{\"DomainName\": \"%s\", \"ApiId\": \"%s\"}".formatted(DOMAIN, apiId));
    }

    private static JsonNode domain(String certificate, String more) {
        return props("{\"DomainName\": \"%s\", \"CertificateArn\": \"%s\"%s}".formatted(DOMAIN,
                certificate(certificate), more == null ? "" : ", " + more));
    }

    private static String certificate(String name) {
        return "arn:aws:acm:us-east-1:000000000000:certificate/" + name;
    }
}
