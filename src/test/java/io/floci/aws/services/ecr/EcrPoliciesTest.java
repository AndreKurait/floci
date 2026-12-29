package io.floci.aws.services.ecr;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.IamService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class EcrPoliciesTest {

    private static final String ROOT = "{'AWS':'arn:aws:iam::000000000000:root'}";
    private static final String ROLE = "arn:aws:iam::000000000000:role/puller";
    private static final String ABSENT = "arn:aws:iam::000000000000:role/absent";

    private final IamService iam = mock(IamService.class);
    private final EcrPolicies policies = new EcrPolicies(iam);

    @ParameterizedTest
    @ValueSource(strings = {"'*'", ROOT, "{'AWS':'000000000000'}", "{'AWS':'*'}", "{'AWS':['" + ROLE + "','*']}",
            "{'Service':'ecs-tasks.amazonaws.com'}", "{'Federated':'cognito-identity.amazonaws.com'}"})
    void aRepositoryPolicyNamesWhomItIsAbout(String principal) {
        when(iam.matchHeldPrincipalArn(ROLE)).thenReturn(IamService.PrincipalArnMatch.EXACT);
        String statement = "{'Sid':'EcsPull','Effect':'Allow','Principal':" + principal + ",'Action':['ecr:BatchGetImage']}";
        assertDoesNotThrow(() -> policies.requireOfRepository(document(statement)));
        assertDoesNotThrow(() -> policies.requireOfRepository(json("{'Statement':" + statement + "}")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{'AWS':'" + ABSENT + "'}", "{'AWS':['arn:aws:iam::000000000000:root','" + ABSENT + "']}",
            "{'AWS':'arn:aws:iam::111122223333:user/absent'}"})
    void aRepositoryPolicyNamesNoRoleOrUserThatDoesNotExist(String principal) {
        when(iam.matchHeldPrincipalArn(anyString())).thenReturn(IamService.PrincipalArnMatch.MISSING);
        for (String element : new String[] {"Principal", "NotPrincipal"}) {
            assertRefused("Principal not found", () -> policies.requireOfRepository(document(
                    "{'Effect':'Deny','" + element + "':" + principal + ",'Action':'ecr:*'}")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "{'Effect':'Allow','Principal':'*','Action':'ecr:*','Resource':'*'}",
            "{'Effect':'Deny','Principal':'*','Action':'ecr:*','NotResource':'arn:aws:s3:::a'}",
            "{'Effect':'AllowAndDeny','Principal':'*','Action':'ecr:*'}",
            "{'Effect':'allow','Principal':'*','Action':'ecr:*'}",
            "{'Principal':'*','Action':'ecr:*'}",
            "{'Effect':'Allow','Action':'ecr:*'}",
            "{'Effect':'Allow','Principal':'*','NotPrincipal':'*','Action':'ecr:*'}",
            "{'Effect':'Allow','Principal':'000000000000','Action':'ecr:*'}",
            "{'Effect':'Allow','Principal':{},'Action':'ecr:*'}",
            "{'Effect':'Allow','Principal':'*'}",
            "{'Effect':'Allow','Principal':'*','Action':[]}",
            "{'Effect':'Allow','Principal':'*','Action':'ecr:*','Conditions':{}}",
            "{'Effect':'Allow','Principal':'*','Action':'ecr:*','Condition':'none'}",
            "'Allow'"})
    void aRepositoryPolicyKeepsToTheGrammarAndNamesNoResource(String statement) {
        assertRefused("Invalid repository policy provided", () -> policies.requireOfRepository(document(statement)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"not-json-text", "", "[]", "{}", "{'Version':'2012-10-17'}",
            "{'Version':'2012-10-17','Statement':[]}", "{'Version':'2013-01-01','Statement':" + "STATEMENT}",
            "{'Statment':STATEMENT}", "{'Statement':STATEMENT} x"})
    void aTextThatIsNoPolicyIsRefused(String text) {
        String policy = json(text.replace("STATEMENT", "{'Effect':'Allow','Principal':'*','Action':'ecr:*'}"));
        assertRefused("Invalid repository policy provided", () -> policies.requireOfRepository(policy));
        assertRefused("Invalid registry policy provided", () -> EcrPolicies.requireOfRegistry(policy));
    }

    @Test
    void aRegistryPolicyNamesItsResources() {
        String statement = "{'Effect':'Allow','Principal':" + ROOT + ",'Action':['ecr:ReplicateImage']%s}";
        assertRefused("Invalid registry policy provided",
                () -> EcrPolicies.requireOfRegistry(document(statement.formatted(""))));
        for (String resource : new String[] {"'*'", "['arn:aws:ecr:us-east-1:000000000000:repository/*']"}) {
            assertDoesNotThrow(() -> EcrPolicies.requireOfRegistry(document(statement.formatted(
                    ",'Resource':" + resource + ",'Condition':{'StringEquals':{'aws:ResourceTag/team':'a'}}"))));
        }
    }

    private static void assertRefused(String constraint, Runnable put) {
        AwsException refused = assertThrows(AwsException.class, put::run);
        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals("Invalid parameter at 'PolicyText' failed to satisfy constraint: '" + constraint + "'",
                refused.getMessage());
    }

    private static String document(String statement) {
        return json("{'Version':'2012-10-17','Statement':[" + statement + "]}");
    }

    private static String json(String text) {
        return text.replace('\'', '"');
    }
}
