package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamActionRegistry;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A service may accept more than one signing scope (S3 also answers requests signed for
 * {@code s3express}), but IAM action rules, ARN building and condition keys are keyed by the
 * namespace the generated table gives. A signing scope that is an IAM namespace keeps it;
 * the route serving the request still selects its authorizing action before enforcement runs.
 */
@QuarkusTest
class CredentialScopeAliasTest {

    @Inject
    ResolvedServiceCatalog catalog;

    @Inject
    IamActionRegistry actionRegistry;

    @Test
    void s3ExpressKeepsItsOwnAuthorizationNamespace() {
        assertEquals("s3express", catalog.canonicalCredentialScope("s3express"));
    }

    @Test
    void iotJobsDataUsesItsGeneratedDataPlaneNamespace() {
        // Commands authorized under iot are selected per operation; the data plane keeps its own namespace.
        assertEquals("iotjobsdata", catalog.canonicalCredentialScope("iot-jobs-data"));
    }


    @Test
    void eventBridgeV2NormalisesToEvents() {
        // EventBridge V2 signs as events and its actions are events:CreateSubscriber and peers, but it
        // cannot claim the events scope, which routes to EventBridge, so its catalog key is aliased.
        assertEquals("events", catalog.canonicalCredentialScope("eventsv2"));
    }

    @Test
    void ssoPortalAliasNormalisesToSso() {
        assertEquals("sso", catalog.canonicalCredentialScope("awsssoportal"));
    }

    @Test
    void paymentCryptographyDataAliasNormalisesToPaymentCryptography() {
        // The Payment Cryptography data plane signs as payment-cryptography-data, but its actions
        // live under the payment-cryptography: namespace (payment-cryptography:EncryptData and
        // peers in the Service Authorization Reference), so enforcement has to resolve it there
        // rather than invent payment-cryptography-data:.
        assertEquals("payment-cryptography", catalog.canonicalCredentialScope("payment-cryptography-data"));
    }

    @Test
    void canonicalScopeIsUnchanged() {
        assertEquals("s3", catalog.canonicalCredentialScope("s3"));
        assertEquals("dynamodb", catalog.canonicalCredentialScope("dynamodb"));
    }

    @Test
    void unknownScopeIsLeftAlone() {
        assertEquals("securityhub", catalog.canonicalCredentialScope("securityhub"));
    }

    @Test
    void scopeWhoseExternalKeyIsNotItsIamNamespaceIsLeftAlone() {
        // These are the traps: the catalog routes SES under "email" and Bedrock Runtime under
        // "bedrock-runtime", but their IAM namespaces are "ses:" and "bedrock:". Deriving the
        // canonical scope from the external key would rewrite valid scopes onto prefixes AWS
        // never issues, so every action would resolve to null and enforcement would be skipped.
        assertEquals("ses", catalog.canonicalCredentialScope("ses"));
        assertEquals("bedrock", catalog.canonicalCredentialScope("bedrock"));
        assertEquals("logs", catalog.canonicalCredentialScope("logs"));
    }

    @Test
    void onlyExplicitlyAliasedScopesAreRewritten() {
        // Sweep every scope the catalog declares. Anything that changes is a service whose
        // IAM namespace we just moved, so it must be a deliberate alias, not a derivation.
        Map<String, String> rewritten = catalog.all().stream()
                .flatMap(descriptor -> descriptor.credentialScopes().stream())
                .distinct()
                .filter(scope -> !scope.equals(catalog.canonicalCredentialScope(scope)))
                .collect(Collectors.toMap(scope -> scope, catalog::canonicalCredentialScope));

        assertEquals(Map.ofEntries(
                Map.entry("api.pricing", "pricing"),
                Map.entry("appconfigdata", "appconfig"),
                Map.entry("awsssoportal", "sso"),
                Map.entry("bedrock-runtime", "bedrock"),
                Map.entry("cloudcontrolapi", "cloudformation"),
                Map.entry("docdb", "rds"),
                Map.entry("email", "ses"),
                Map.entry("iot-jobs-data", "iotjobsdata"),
                Map.entry("iotdata", "iot"),
                Map.entry("monitoring", "cloudwatch"),
                Map.entry("mwaa", "airflow"),
                Map.entry("neptune", "rds"),
                Map.entry("payment-cryptography-data", "payment-cryptography"),
                Map.entry("runtime.sagemaker", "sagemaker"),
                Map.entry("tagging", "tag")), rewritten);
    }

    @Test
    void everyServiceHasANameToSignFor() {
        // With signature validation a service without one would refuse every request. One that shares its name
        // declares no scope, so the name has to be another descriptor's.
        for (ServiceDescriptor service : catalog.all()) {
            assertFalse(catalog.signingNames(service).isEmpty(), service.externalKey());
            for (String name : catalog.signingNames(service)) {
                assertTrue(catalog.byCredentialScope(name).isPresent(), service.externalKey() + " signs as " + name);
            }
        }
        assertEquals(Set.of("appconfig", "appconfigdata"),
                catalog.signingNames(catalog.byExternalKey("appconfigdata").orElseThrow()));
    }

    @Test
    void normalisedAliasResolvesTheSameS3ActionAsTheCanonicalScope() {
        ContainerRequestContext ctx = getObjectRequest();
        String viaAlias = actionRegistry.resolve(catalog.canonicalCredentialScope("s3express"), ctx);
        String viaCanonical = actionRegistry.resolve("s3", ctx);

        assertEquals(viaCanonical, viaAlias);
        assertEquals("s3:GetObject", viaAlias);
    }

    @Test
    void directoryBucketSigningScopeStillResolvesTheServedS3Action() {
        assertEquals("s3:GetObject", actionRegistry.resolve("s3express", getObjectRequest()));
    }

    private static ContainerRequestContext getObjectRequest() {
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getPath()).thenReturn("/my-bucket/my-key");
        when(uriInfo.getRequestUri()).thenReturn(URI.create("http://localhost:4566/my-bucket/my-key"));
        when(uriInfo.getBaseUri()).thenReturn(URI.create("http://localhost:4566/"));
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());

        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        when(ctx.getMethod()).thenReturn("GET");
        when(ctx.getUriInfo()).thenReturn(uriInfo);
        when(ctx.getHeaderString("X-Amz-Target")).thenReturn(null);
        return ctx;
    }
}
