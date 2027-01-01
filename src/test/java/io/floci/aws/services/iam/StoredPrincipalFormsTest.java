package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.sns.model.Topic;
import io.floci.aws.testing.KeptPrincipalFixture;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The form in which a stored record keeps whom its policy names by unique id. A state directory holds records in it
 * already, so each member keeps its name and its shape, read and written.
 */
class StoredPrincipalFormsTest {

    private static final String DEV = "arn:aws:iam::000000000000:user/dev";
    private static final String DEV_ID = "AIDACKCEVSQ6C2EXAMPLE";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();

    @Test
    void aFunctionKeepsTheIdsByTheStatementThatNamesThem() {
        String member = "{\"read\":{\"" + DEV + "\":\"" + DEV_ID + "\"}}";
        LambdaFunction stored = JSON.readValue("""
                {"functionName":"kept","accountId":"000000000000","policyPrincipalIds":%s}""".formatted(member),
                LambdaFunction.class);

        assertEquals(Map.of("read", Map.of(DEV, DEV_ID)), stored.getPolicyPrincipalIds());
        assertEquals(JSON.readTree(member), written(stored, "policyPrincipalIds"));
    }

    @Test
    void aSecretKeepsTheIdsByTheArn() {
        String member = "{\"" + DEV + "\":\"" + DEV_ID + "\"}";
        Secret stored = JSON.readValue("""
                {"name":"kept","resourcePolicy":"{}","policyPrincipalIds":%s}""".formatted(member), Secret.class);

        assertEquals(Map.of(DEV, DEV_ID), stored.getPolicyPrincipalIds());
        assertEquals(JSON.readTree(member), written(stored, "policyPrincipalIds"));
    }

    @Test
    void aTopicKeepsTheIdsInAMemberThatBeginsWithACapital() {
        String member = "{\"" + DEV + "\":\"" + DEV_ID + "\"}";
        Topic stored = JSON.readValue("""
                {"Name":"kept","PolicyPrincipalIds":%s}""".formatted(member), Topic.class);

        assertEquals(Map.of(DEV, DEV_ID), stored.getPolicyPrincipalIds());
        assertEquals(JSON.readTree(member), written(stored, "PolicyPrincipalIds"));
    }

    /** A role's trust policy is stored with the ids in the place of the ARNs, and shown with the ARNs. */
    @Test
    void aRolesTrustPolicyIsStoredWithTheIdsInIt(@TempDir Path dir) {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        String given = trusting(KeptPrincipalFixture.ROLE_ARN);
        IamRole stored = JSON.readValue("""
                {"roleId":"AROACKCEVSQ6C2EXAMPLE","roleName":"truster","path":"/",
                 "arn":"arn:aws:iam::000000000000:role/truster","assumeRolePolicyDocument":%s}"""
                .formatted(JSON.writeValueAsString(trusting(fixture.roleId()))), IamRole.class);

        assertEquals(JSON.readTree(given), JSON.readTree(fixture.iam()
                .renderAssumeRolePolicy(stored.getAssumeRolePolicyDocument())));
        assertEquals(trusting(fixture.roleId()), written(stored, "assumeRolePolicyDocument").stringValue());

        fixture.recreateRole(given);
        assertEquals(JSON.readTree(trusting(fixture.roleId())), JSON.readTree(fixture.iam()
                .renderAssumeRolePolicy(stored.getAssumeRolePolicyDocument())));
    }

    private static JsonNode written(Object stored, String member) {
        return JSON.valueToTree(stored).path(member);
    }

    private static String trusting(String principal) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},\
                "Action":"sts:AssumeRole"}]}""".formatted(principal);
    }
}
