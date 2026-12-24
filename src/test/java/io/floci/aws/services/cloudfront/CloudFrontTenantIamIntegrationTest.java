package io.floci.aws.services.cloudfront;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.ConnectionGroup;
import software.amazon.awssdk.services.cloudfront.model.CreateConnectionGroupResponse;
import software.amazon.awssdk.services.cloudfront.model.CreateDistributionResponse;
import software.amazon.awssdk.services.cloudfront.model.CreateDistributionTenantResponse;
import software.amazon.awssdk.services.cloudfront.model.DistributionResourceId;
import software.amazon.awssdk.services.cloudfront.model.DistributionTenant;

import java.net.URI;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * A distribution tenant or a connection group is checked on its own ARN, which ends in the id CloudFront gave it,
 * whichever way a request names it: by its id, name or ARN, a tenant by a domain, a group by its routing endpoint.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFrontTenantIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String user = "tenants-" + suffix;
    private CloudFrontClient admin;
    private CloudFrontClient caller;
    private CreateDistributionResponse distribution;
    private CreateConnectionGroupResponse ownGroup;
    private CreateConnectionGroupResponse otherGroup;
    private CreateDistributionTenantResponse own;
    private CreateDistributionTenantResponse other;

    @BeforeEach
    void createTwoTenantsWithAGroupEach() {
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, endpoint.getPort(), auth(ACCOUNT, "iam"), user);
        admin = client(ACCOUNT, "test");
        caller = client(credentials.accessKeyId(), credentials.secretAccessKey());
        distribution = admin.createDistribution(r -> r.distributionConfig(c -> c.callerReference(user).comment("")
                .enabled(true).connectionMode("tenant-only")
                .origins(o -> o.quantity(1).items(i -> i.id("site").domainName("site.s3.us-east-1.amazonaws.com")
                        .s3OriginConfig(s -> s.originAccessIdentity(""))))
                .defaultCacheBehavior(b -> b.targetOriginId("site").viewerProtocolPolicy("redirect-to-https"))
                .viewerCertificate(v -> v.cloudFrontDefaultCertificate(true))));
        ownGroup = admin.createConnectionGroup(r -> r.name("own-" + suffix).enabled(false));
        otherGroup = admin.createConnectionGroup(r -> r.name("other-" + suffix).enabled(false));
        own = tenant("own-" + suffix, ownGroup);
        other = tenant("other-" + suffix, otherGroup);
    }

    @AfterEach
    void deleteThem() {
        for (CreateDistributionTenantResponse tenant : List.of(own, other)) {
            admin.deleteDistributionTenant(r -> r.id(tenant.distributionTenant().id()).ifMatch(tenant.eTag()));
        }
        for (CreateConnectionGroupResponse group : List.of(ownGroup, otherGroup)) {
            admin.deleteConnectionGroup(r -> r.id(group.connectionGroup().id()).ifMatch(group.eTag()));
        }
        String id = distribution.distribution().id();
        String disabled = admin.updateDistribution(r -> r.id(id).ifMatch(distribution.eTag()).distributionConfig(
                distribution.distribution().distributionConfig().toBuilder().enabled(false).build())).eTag();
        admin.deleteDistribution(r -> r.id(id).ifMatch(disabled));
        admin.close();
        caller.close();
    }

    @Test
    void aTenantIsCheckedOnItsArnByItsIdNameArnOrDomain() {
        DistributionTenant mine = own.distributionTenant();
        DistributionTenant theirs = other.distributionTenant();
        allow("GetDistributionTenant*\",\"cloudfront:GetManagedCertificateDetails"
                + "\",\"cloudfront:VerifyDnsConfiguration", mine.arn());

        for (String identifier : List.of(mine.id(), mine.name(), mine.arn())) {
            assertEquals(mine.id(), caller.getDistributionTenant(r -> r.identifier(identifier)).distributionTenant().id());
            caller.getManagedCertificateDetails(r -> r.identifier(identifier));
            caller.verifyDnsConfiguration(r -> r.identifier(identifier));
        }
        assertEquals(mine.id(), caller.getDistributionTenantByDomain(r -> r.domain(mine.name() + ".EXAMPLE.com"))
                .distributionTenant().id());
        for (String identifier : List.of(theirs.id(), theirs.name(), theirs.arn())) {
            assertDenied(() -> caller.getDistributionTenant(r -> r.identifier(identifier)));
            assertDenied(() -> caller.getManagedCertificateDetails(r -> r.identifier(identifier)));
            assertDenied(() -> caller.verifyDnsConfiguration(r -> r.identifier(identifier)));
        }
        assertDenied(() -> caller.getDistributionTenantByDomain(r -> r.domain(theirs.name() + ".example.com")));
    }

    @Test
    void aConnectionGroupIsCheckedOnItsArnByItsIdNameArnOrRoutingEndpoint() {
        ConnectionGroup mine = ownGroup.connectionGroup();
        ConnectionGroup theirs = otherGroup.connectionGroup();
        allow("GetConnectionGroup*", mine.arn());

        for (String identifier : List.of(mine.id(), mine.name(), mine.arn())) {
            assertEquals(mine.id(), caller.getConnectionGroup(r -> r.identifier(identifier)).connectionGroup().id());
        }
        assertEquals(mine.id(), caller.getConnectionGroupByRoutingEndpoint(r -> r.routingEndpoint(mine.routingEndpoint()))
                .connectionGroup().id());
        for (String identifier : List.of(theirs.id(), theirs.name(), theirs.arn())) {
            assertDenied(() -> caller.getConnectionGroup(r -> r.identifier(identifier)));
        }
        assertDenied(() -> caller.getConnectionGroupByRoutingEndpoint(r -> r.routingEndpoint(theirs.routingEndpoint())));
    }

    /** Neither has a certificate, which CloudFront says once it has let the caller in. */
    @Test
    void domainConflictsAreListedForTheDistributionOrTenantTheRequestNames() {
        DistributionTenant mine = own.distributionTenant();
        String distributionId = distribution.distribution().id();

        allow("ListDomainConflicts", mine.arn());
        for (String identifier : List.of(mine.id(), mine.name(), mine.arn())) {
            assertAwsError("InvalidArgument", 400, () -> conflicts(r -> r.distributionTenantId(identifier)));
        }
        assertDenied(() -> conflicts(r -> r.distributionTenantId(other.distributionTenant().id())));
        assertDenied(() -> conflicts(r -> r.distributionId(distributionId)));

        allow("ListDomainConflicts", distribution.distribution().arn());
        assertAwsError("InvalidArgument", 400, () -> conflicts(r -> r.distributionId(distributionId)));
        assertDenied(() -> conflicts(r -> r.distributionTenantId(mine.id())));
    }

    private void conflicts(Consumer<DistributionResourceId.Builder> named) {
        caller.listDomainConflicts(r -> r.domain("www.example.com").domainControlValidationResource(named));
    }

    private void allow(String actions, String arn) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), user, "own",
                IamTestPolicies.allow("[\"cloudfront:" + actions + "\"]", arn));
    }

    private CreateDistributionTenantResponse tenant(String name, CreateConnectionGroupResponse group) {
        return admin.createDistributionTenant(r -> r.distributionId(distribution.distribution().id()).name(name)
                .connectionGroupId(group.connectionGroup().id()).enabled(false)
                .domains(d -> d.domain(name + ".example.com")));
    }

    private CloudFrontClient client(String accessKey, String secretKey) {
        return AwsTestClients.create(CloudFrontClient.builder(), accessKey, secretKey, Region.US_EAST_1, endpoint);
    }

    private static void assertDenied(Runnable call) {
        assertAwsError("AccessDenied", 403, call::run);
    }
}
