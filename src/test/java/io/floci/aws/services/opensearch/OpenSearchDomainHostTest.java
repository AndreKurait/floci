package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.VpcOptions;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class OpenSearchDomainHostTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "eu-west-1";

    @Test
    void aDomainKeepsAHostOfItsOwnInAwssForm() {
        String host = OpenSearchDomainHost.of(domain("my-logs", ACCOUNT, REGION));

        assertTrue(host.matches("search-my-logs-00[0-9a-v]{24}\\.eu-west-1\\.es\\.amazonaws\\.com"), host);
        assertEquals(host, OpenSearchDomainHost.of(domain("my-logs", ACCOUNT, REGION)), "after a restart");
        assertNotEquals(host, OpenSearchDomainHost.of(domain("my-logs", "111111111111", REGION)),
                "another account's domain of that name");
    }

    @Test
    void theHostFollowsTheVpcAndThePartition() {
        Domain inVpc = domain("my-logs", ACCOUNT, REGION);
        inVpc.setVpcOptions(new VpcOptions());

        assertTrue(OpenSearchDomainHost.of(inVpc).startsWith("vpc-my-logs-"));
        assertTrue(OpenSearchDomainHost.of(domain("my-logs", ACCOUNT, "cn-north-1"))
                .endsWith(".cn-north-1.es.amazonaws.com.cn"));
    }

    @Test
    void aRequestsHostNamesADomainWhateverItsCaseAndPort() {
        Domain domain = domain("my-logs", ACCOUNT, REGION);
        String host = OpenSearchDomainHost.of(domain);

        for (String sent : List.of(host, host + ":4566", host.toUpperCase(Locale.ROOT), "vpc-" + host.substring(7))) {
            OpenSearchDomainHost named = OpenSearchDomainHost.parse(sent).orElseThrow();
            assertTrue(named.namesOneLike(domain), sent);
            assertTrue(named.hasIdOf(domain), sent);
        }
        OpenSearchDomainHost named = OpenSearchDomainHost.parse(host).orElseThrow();
        assertFalse(named.namesOneLike(domain("logs", ACCOUNT, REGION)));
        assertFalse(named.namesOneLike(domain("my-logs", ACCOUNT, "eu-west-2")));
        assertFalse(named.hasIdOf(domain("my-logs", "111111111111", REGION)));
        assertTrue(named.hasOwnId());
        assertFalse(OpenSearchDomainHost.parse("search-my-logs-u7ly3ifw6cq2367bzbf4cdly64.eu-west-1.es.amazonaws.com")
                .orElseThrow().hasOwnId(), "an id of AWS's");
    }

    @Test
    void anotherServicesHostNamesNoDomain() {
        for (String elsewhere : List.of("localhost:4566", "es.eu-west-1.amazonaws.com",
                "search-my-logs.eu-west-1.es.amazonaws.com", "search-bucket.s3.eu-west-1.amazonaws.com")) {
            assertEquals(Optional.empty(), OpenSearchDomainHost.parse(elsewhere), elsewhere);
        }
    }

    private static Domain domain(String name, String accountId, String region) {
        Domain domain = new Domain();
        domain.setDomainName(name);
        domain.setArn(AwsArnUtils.Arn.of("es", region, accountId, "domain/" + name).toString());
        return domain;
    }
}
