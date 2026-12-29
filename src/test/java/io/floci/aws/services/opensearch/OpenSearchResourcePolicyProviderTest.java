package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.RequestPrincipal;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.VpcOptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision.ALLOW;
import static io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision.EXPLICIT_DENY;
import static io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision.NEUTRAL;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A domain's access policy, as the evaluator reads what is supplied for the domain's subresources. */
class OpenSearchResourcePolicyProviderTest {

    private static final String ACCOUNT = "123456789012";
    private static final String DOMAIN = "arn:aws:es:us-east-1:" + ACCOUNT + ":domain/logs";
    private static final String SEARCH = DOMAIN + "/orders/_search";
    private static final Map<String, List<String>> CONTEXT = Map.of("aws:SourceIp", List.of("10.0.0.5"),
            "aws:PrincipalTag/team", List.of("search"));

    private final OpenSearchService domains = mock(OpenSearchService.class);
    private final OpenSearchResourcePolicyProvider provider = new OpenSearchResourcePolicyProvider(domains,
            JacksonConfig.jsonMapper());
    private final Domain domain = new Domain();

    @BeforeEach
    void setUp() {
        domain.setArn(DOMAIN);
        when(domains.findDomainForAccount(any(), any())).thenReturn(Optional.empty());
        when(domains.findDomainForAccount(ACCOUNT, DOMAIN)).thenReturn(Optional.of(domain));
        when(domains.policyOf(domain)).thenAnswer(call -> domain.getAccessPolicies());
    }

    @Test
    void theDomainItselfAndWhatIsNoDomainHoldNoPolicy() {
        domain.setAccessPolicies(policy("Allow", "\"Principal\":\"*\""));

        for (String other : List.of(DOMAIN, "arn:aws:es:us-east-1:" + ACCOUNT + ":other/logs/x",
                "arn:aws:aoss:us-east-1:" + ACCOUNT + ":domain/logs/x", "*")) {
            assertEquals(List.of(), provider.getResourcePolicies("es", other), other);
        }
    }

    @Test
    void aSubresourceIsTheDomainsAccountsWhetherOrNotTheDomainHasAPolicy() {
        for (String none : new String[] {null, "", " "}) {
            domain.setAccessPolicies(none);
            assertEquals(List.of(new ResourcePolicy(null, ACCOUNT)), provider.getResourcePolicies("es", SEARCH));
        }
        assertEquals(List.of(new ResourcePolicy(null, ACCOUNT)),
                provider.getResourcePolicies("es", DOMAIN + "-gone/orders"), "a domain that is gone");
        domain.setAccessPolicies(policy("Allow", "\"Principal\":\"*\""));
        assertEquals(ACCOUNT, provider.getResourcePolicies("es", DOMAIN + "/").getFirst().ownerAccountId());
        assertEquals(ALLOW, decided(DOMAIN + "/"));
    }

    @Test
    void anAllowOnWhatTheServiceDoesNotReadGrantsNothingAndADenyOnItStands() {
        String nobody = "\"NotPrincipal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":user/bob\"}";
        String tagged = "\"Principal\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:principalTag/team\":\"search\"}}";
        for (String unread : List.of(nobody, tagged)) {
            domain.setAccessPolicies(policy("Allow", unread));
            assertEquals(NEUTRAL, decided(SEARCH), unread);
            domain.setAccessPolicies(policy("Deny", unread));
            assertEquals(EXPLICIT_DENY, decided(SEARCH), unread);
        }
    }

    @Test
    void anIpBasedAllowGrantsNothingOnADomainInAVpc() {
        String near = "\"Principal\":\"*\",\"Condition\":{\"IpAddress\":{\"aws:SourceIp\":\"10.0.0.0/8\"}}";
        String elsewhere = "\"Principal\":\"*\",\"Condition\":{\"NotIpAddress\":{\"aws:SourceIp\":\"192.0.2.0/24\"}}";
        for (String byAddress : List.of(near, elsewhere)) {
            domain.setVpcOptions(null);
            domain.setAccessPolicies(policy("Allow", byAddress));
            assertEquals(ALLOW, decided(SEARCH), byAddress);
            domain.setVpcOptions(new VpcOptions());
            assertEquals(NEUTRAL, decided(SEARCH), byAddress);
            domain.setAccessPolicies(policy("Deny", byAddress));
            assertEquals(EXPLICIT_DENY, decided(SEARCH), byAddress);
        }
        domain.setAccessPolicies(policy("Allow", "\"Principal\":\"*\""));
        assertEquals(ALLOW, decided(SEARCH), "an open policy on a domain in a VPC");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"Statement\":", "[]", "\"*\"", "null"})
    void aPolicyThatCannotBeReadIsNotTakenForNone(String document) {
        domain.setAccessPolicies(document);

        assertThrows(IllegalStateException.class, () -> provider.getResourcePolicies("es", SEARCH));
    }

    private static String policy(String effect, String rest) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":{\"Effect\":\"" + effect
                + "\",\"Action\":\"es:*\",\"Resource\":\"" + DOMAIN + "/*\"," + rest + "}}";
    }

    private ResourcePolicyDecision decided(String resource) {
        return new IamPolicyEvaluator(JacksonConfig.jsonMapper()).evaluateResourcePolicyFor(
                provider.getResourcePolicies("es", resource).stream().map(ResourcePolicy::policyDocument).toList(),
                RequestPrincipal.anonymous(), "es:ESHttpGet", resource, CONTEXT);
    }
}
