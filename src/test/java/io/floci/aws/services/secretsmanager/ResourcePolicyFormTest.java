package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.PolicyDocument;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ResourcePolicyFormTest {

    private static final String SECRET = "arn:aws:secretsmanager:us-east-1:000000000000:secret:app-AbCdEf";

    /** What decides a request is what GetResourcePolicy returns, also for a policy stored by an earlier version. */
    @ParameterizedTest
    @CsvSource({"deny,Deny", "DENY,Deny", "allow,Allow", "Allow,Allow"})
    void aRequestIsDecidedByTheEffectAsItIsReturned(String effect, String decided) {
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        when(secrets.storedManagedPolicy(SECRET)).thenReturn(Optional.empty());
        when(secrets.storedResourcePolicy(SECRET)).thenReturn(Optional.of("""
                {"Version":"2012-10-17","Statement":{"Effect":"%s","Principal":"*","Action":"*","Resource":"*"}}"""
                .formatted(effect)));

        List<ResourcePolicy> policies = new SecretsManagerResourcePolicyProvider(secrets, JacksonConfig.jsonMapper())
                .getResourcePolicies("secretsmanager", SECRET);

        assertEquals(1, policies.size());
        JsonNode document = JacksonConfig.jsonMapper().readTree(policies.getFirst().policyDocument());
        assertEquals(decided, PolicyDocument.statementsOf(document).getFirst().get("Effect").asString());
    }

    @Test
    void valuesAndElementsItDoesNotKnowStayAsTheyWerePut() {
        assertEquals("""
                {
                  "Id" : "one",
                  "Statement" : [ {
                    "Effect" : "Audit",
                    "Principal" : {
                      "AWS" : [ "000000000000" ]
                    },
                    "Condition" : {
                      "NumericLessThan" : {
                        "aws:MultiFactorAuthAge" : 1.50
                      }
                    },
                    "Note" : null
                  }, "text" ],
                  "Extra" : [ ]
                }""", ResourcePolicyForm.of("""
                {"Extra":[],"Statement":[{"Note":null,"Condition":{"NumericLessThan":{"aws:MultiFactorAuthAge":1.50}},
                "Principal":{"AWS":["000000000000"]},"Effect":"Audit"},"text"],"Id":"one"}"""));
    }

    @ParameterizedTest
    @ValueSource(strings = {"no JSON", "", "[]", "\"text\""})
    void aPolicyThatIsNoObjectStaysAsItIs(String policy) {
        assertEquals(policy, ResourcePolicyForm.of(policy));
        assertNull(ResourcePolicyForm.of(null));
    }
}
