package io.floci.aws.services.ecr;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class EcrResourcePolicyProviderTest {
    private static final String ARN = "arn:aws:ecr:us-east-1:111111111111:repository/image";
    private final ObjectMapper mapper = new ObjectMapper();

    private List<ResourcePolicy> policiesFor(String policyText) {
        EcrService service = mock(EcrService.class);
        Repository repository = new Repository();
        repository.setRepositoryPolicyText(policyText);
        when(service.registryRepository("image", "111111111111", "us-east-1")).thenReturn(Optional.of(repository));
        return new EcrResourcePolicyProvider(service, mapper).getResourcePolicies("ecr", ARN);
    }

    @Test
    void repositoryPolicyStatementsWithoutResourceApplyToTheRepository() throws Exception {
        List<ResourcePolicy> policies = policiesFor("""
                {"Statement":[{"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::222222222222:root"},
                "Action":"ecr:BatchGetImage"}]}""");
        assertEquals(ARN, mapper.readTree(policies.get(0).policyDocument()).path("Statement").get(0)
                .path("Resource").asText());
    }

    @Test
    void namedResourceIsLeftAsWritten() throws Exception {
        List<ResourcePolicy> policies = policiesFor("""
                {"Statement":{"Effect":"Allow","Principal":"*","Action":"ecr:BatchGetImage","Resource":"*"}}""");
        assertEquals("*", mapper.readTree(policies.get(0).policyDocument()).path("Statement").path("Resource").asText());
    }

    @Test
    void repositoryWithoutPolicyHasNone() {
        assertNull(policiesFor(null).get(0).policyDocument());
    }
}
