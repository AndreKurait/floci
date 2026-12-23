package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/** A stack registers an {@code AWS::IAM::OIDCProvider}, as far as the caller of the stack operation may through IAM. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationIamOidcProviderIntegrationTest extends CloudFormationEnforcementFixture {

    private final String host = "idp-" + suffix + ".example.com";
    private final String arn = "arn:aws:iam::" + account + ":oidc-provider/" + host;

    @Test
    void theDocumentedPermissionsMakeChangeAndDeleteAProvider() {
        Map<String, String> caller = caller(STACKS_ONLY, allow("iam:CreateOpenIDConnectProvider",
                "iam:AddClientIDToOpenIDConnectProvider", "iam:RemoveClientIDFromOpenIDConnectProvider",
                "iam:UpdateOpenIDConnectProviderThumbprint", "iam:UpdateOpenIDConnectProvider",
                "iam:TagOpenIDConnectProvider", "iam:UntagOpenIDConnectProvider",
                "iam:DeleteOpenIDConnectProvider"));

        deploy("CreateStack", caller, template("first", "1", "sub"), "CREATE_COMPLETE");
        assertHolds("first", "1", "sub");
        deploy("UpdateStack", caller, template("second", "2", "email"), "UPDATE_COMPLETE");
        assertHolds("second", "2", "email");
        assertThat(provider(), not(containsString("first")));

        deleteStack(caller);
        iam("GetOpenIDConnectProvider", "OpenIDConnectProviderArn", arn).statusCode(404);
    }

    @Test
    void aCallerWithoutTheRightRegistersNoProvider() {
        assertCreateRefused(caller(STACKS_ONLY), template("first", "1", "sub"), "iam:CreateOpenIDConnectProvider",
                ":oidc-provider/" + host);

        iam("GetOpenIDConnectProvider", "OpenIDConnectProviderArn", arn).statusCode(404);
    }

    @Test
    void aStatementOnTheProvidersArnHolds() {
        assertCreateRefused(caller(STACKS_ONLY, allow("iam:*"), statement("Deny", "iam:CreateOpenIDConnectProvider",
                arn)), template("first", "1", "sub"), "iam:CreateOpenIDConnectProvider", ":oidc-provider/" + host);
        deleteStack(root);

        deploy("CreateStack", caller(STACKS_ONLY, statement("Allow", "iam:*OpenIDConnectProvider", arn)),
                template("first", "1", "sub"), "CREATE_COMPLETE");
    }

    /** The audience is what a role's trust in the provider rests on, so adding one needs its own permission. */
    @Test
    void anUpdateWithoutTheRightToAddAClientIdChangesNothing() {
        deploy("CreateStack", root, template("first", "1", "sub"), "CREATE_COMPLETE");

        deploy("UpdateStack", caller(STACKS_ONLY, allow("iam:RemoveClientIDFromOpenIDConnectProvider",
                "iam:UpdateOpenIDConnectProvider*")), template("second", "2", "email"), "UPDATE_ROLLBACK_COMPLETE");

        assertHolds("first", "1", "sub");
        assertThat(provider(), not(containsString("second")));
    }

    @Test
    void aFailedUpdatePutsTheProviderBack() {
        deploy("CreateStack", root, template("first", "1", "sub"), "CREATE_COMPLETE");

        deploy("UpdateStack", root, template("second", "2", "email").replaceFirst("}}$",
                CfnStackWaits.failingResourceAfter("Provider") + "}}"), "UPDATE_ROLLBACK_COMPLETE");

        assertHolds("first", "1", "sub");
        assertThat(provider(), not(containsString("second")));
    }

    private void assertHolds(String clientId, String digit, String subject) {
        assertThat(provider(), containsString("<member>" + clientId + "</member>"));
        assertThat(provider(), containsString("<member>" + digit.repeat(40) + "</member>"));
        assertThat(provider(), containsString("<SubjectSourceKey>" + subject + "</SubjectSourceKey>"));
        assertThat(provider(), containsString("<Value>" + clientId + "</Value>"));
    }

    private String provider() {
        return iam("GetOpenIDConnectProvider", "OpenIDConnectProviderArn", arn).statusCode(200).extract().asString();
    }

    private String template(String clientId, String digit, String subject) {
        return ("{\"Resources\":{\"Provider\":{\"Type\":\"AWS::IAM::OIDCProvider\",\"Properties\":{"
                + "\"Url\":\"https://%s\",\"ClientIdList\":[\"%s\"],\"ThumbprintList\":[\"%s\"],"
                + "\"ContextProvider\":{\"SubjectSourceKey\":\"%s\"},"
                + "\"Tags\":[{\"Key\":\"%s\",\"Value\":\"%s\"}]}}}}")
                .formatted(host, clientId, digit.repeat(40), subject, clientId, clientId);
    }
}
