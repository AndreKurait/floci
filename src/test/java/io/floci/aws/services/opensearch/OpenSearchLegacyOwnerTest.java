package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.OpenSearchVpcEndpoint;
import io.floci.aws.testing.LegacyOwnerContract;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** OpenSearch domains and VPC endpoints saved before stores kept accounts apart; an endpoint keeps its owner's ID. */
class OpenSearchLegacyOwnerTest extends LegacyOwnerContract {

    private static final String DOMAINS = "opensearch-domains.json";

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn(DOMAINS, REGION + "::logs", "es", "domain/logs", arn -> domain(arn, null)),
                Saved.byAccountId("opensearch-vpc-endpoints.json", REGION + "::aos-1",
                        OpenSearchLegacyOwnerTest::endpoint));
    }

    @Override
    protected void start(StorageFactory stores) {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().opensearch().mock()).thenReturn(true);
        OpenSearchService domains = new OpenSearchService(stores, config, regions, mock(OpenSearchDomainManager.class));
        domains.init();
        new OpenSearchVpcEndpointService(stores, domains, regions, mock(Ec2Service.class));
    }

    /** Saved before keys had a Region as well: it moves to its account, then onto the key of its Region. */
    @Test
    void aDomainKeyedByItsNameGoesToTheAccountItsArnNamesUnderTheKeyOfItsRegion() {
        raw(DOMAINS).put("logs", domain("arn:aws:es:eu-west-1:" + OWNER + ":domain/logs", OWNER));

        start();

        assertEquals(Set.of(OWNER + "/eu-west-1::logs"), raw(DOMAINS).keys());
    }

    @Test
    void aDomainWithoutAnArnGoesToTheAccountItWasMadeIn() {
        raw(DOMAINS).put(REGION + "::logs", domain(null, OWNER));

        start();

        assertEquals(Set.of(OWNER + "/" + REGION + "::logs"), raw(DOMAINS).keys());
    }

    private static Domain domain(String arn, String accountId) {
        Domain domain = new Domain();
        domain.setDomainName("logs");
        domain.setArn(arn);
        domain.setAccountId(accountId);
        return domain;
    }

    private static OpenSearchVpcEndpoint endpoint(String owner) {
        OpenSearchVpcEndpoint endpoint = new OpenSearchVpcEndpoint();
        endpoint.setVpcEndpointId("aos-1");
        endpoint.setVpcEndpointOwner(owner);
        return endpoint;
    }
}
