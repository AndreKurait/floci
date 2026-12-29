package io.floci.aws.services.codeartifact;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.KeyCaller;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.codeartifact.CodeartifactClient;
import software.amazon.awssdk.services.codeartifact.model.CodeartifactException;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KmsException;

import java.util.List;
import java.util.regex.Pattern;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A domain under a customer managed key is created by who may look at the key and grant it: CodeArtifact does both as
 * its caller.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodeArtifactDomainKeyIamIntegrationTest {

    private static final String VIA_CODEARTIFACT =
            "\"StringEquals\":{\"kms:ViaService\":\"codeartifact.us-east-1.amazonaws.com\"}";
    private static final String DESCRIBE = "kms:DescribeKey";
    private static final String GRANT = "kms:CreateGrant";

    @RegisterExtension
    final KeyCaller user = new KeyCaller("codeartifact:*");

    private CodeartifactClient codeArtifact;
    private CodeartifactClient caller;
    private KmsClient kms;
    private String key;

    @BeforeEach
    void open() {
        codeArtifact = user.admin(CodeartifactClient.builder());
        caller = user.client(CodeartifactClient.builder());
        kms = user.admin(KmsClient.builder());
        key = user.key();
    }

    // Catches: a domain created under a key by a caller who may not look at it, or not grant it.
    @Test
    void aDomainUnderAKeyNeedsBothPermissionsOnTheKey() {
        refusedByKms("keyed", " because no identity-based policy allows the kms:DescribeKey action");
        user.allow(on(GRANT, ""));
        refusedByKms("keyed", " because no identity-based policy allows the kms:DescribeKey action");
        user.allow(on(DESCRIBE, ""));
        refusedTheGrant("keyed");
        assertEquals(List.of(), codeArtifact.listDomains(request -> { }).domains());
        assertEquals(0, grants());

        user.allow(on(DESCRIBE, ""), on(GRANT, ""));
        assertEquals(key, create("keyed", key));
        assertEquals(1, grants());

        // The AWS managed key of CodeArtifact needs no permission of the caller.
        user.allow();
        create("unkeyed", null);
        // Nor does CodeArtifact need one to retire its own grant.
        caller.deleteDomain(request -> request.domain("keyed"));
        assertEquals(0, grants());
    }

    // Catches: a permission limited to CodeArtifact's request, or to one domain, that isn't met by it or is met by
    // another.
    @Test
    void aPermissionOnTheKeyIsReadWithTheServiceAndWhatTheGrantHolds() {
        String describe = on(DESCRIBE, VIA_CODEARTIFACT);
        user.allow(describe, on(GRANT, VIA_CODEARTIFACT
                + ",\"Bool\":{\"kms:GrantIsForAWSResource\":\"true\"},\"ForAllValues:StringEquals\":{"
                + "\"kms:GrantOperations\":[\"Decrypt\",\"Encrypt\"]}"));
        refusedTheGrant("keyed");

        String narrow = on(GRANT, VIA_CODEARTIFACT.replace("}", ",\"kms:GranteePrincipal\":"
                + "\"codeartifact.us-east-1.amazonaws.com\",\"kms:EncryptionContext:aws:codeartifact:domain\":"
                + "\"arn:aws:codeartifact:us-east-1:" + user.account() + ":domain/keyed\"}")
                + ",\"Bool\":{\"kms:GrantIsForAWSResource\":\"true\"},\"ForAllValues:StringEquals\":{"
                + "\"kms:GrantOperations\":[\"Decrypt\",\"Encrypt\",\"GenerateDataKey\",\"ReEncryptTo\","
                + "\"RetireGrant\"]}");
        user.allow(describe, narrow);
        refusedTheGrant("other");
        assertEquals(key, create("keyed", key));

        try (KmsClient direct = user.client(KmsClient.builder())) {
            assertEquals("AccessDeniedException", assertThrows(KmsException.class, () -> direct.createGrant(request ->
                    request.keyId(key).granteePrincipal("codeartifact.us-east-1.amazonaws.com")
                            .operationsWithStrings("Decrypt"))).awsErrorDetails().errorCode());
        }
        assertEquals(1, grants());
    }

    // Catches: a key policy that refuses what CodeArtifact asks, passed over for a caller with every permission.
    @Test
    void aKeyPolicyThatRefusesCodeArtifactsRequestsIsHeard() {
        user.allow(statement("Allow", "kms:*", "*"));
        denyInTheKeyPolicy(DESCRIBE);
        refusedByKms("keyed", " with an explicit deny in a resource-based policy");
        denyInTheKeyPolicy(GRANT);
        refusedTheGrant("keyed");
        denyInTheKeyPolicy("kms:Encrypt");
        assertEquals(key, create("keyed", key));
    }

    private void refusedByKms(String domain, String reason) {
        CodeartifactException refused = assertThrows(CodeartifactException.class, () -> create(domain, key));
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        String message = refused.awsErrorDetails().errorMessage();
        assertTrue(Pattern.matches(Pattern.quote("User: " + user.userArn() + " is not authorized to perform: "
                + DESCRIBE + " on resource: " + key + reason) + " \\(Service: AWSKMS; Status Code: 400; Error Code: "
                + "AccessDeniedException; Request ID: [0-9a-f-]{36}; Proxy: null\\)", message), message);
    }

    private void refusedTheGrant(String domain) {
        CodeartifactException refused = assertThrows(CodeartifactException.class, () -> create(domain, key));
        assertEquals(List.of("ValidationException", "KMS key does not have permission to create a grant."),
                List.of(refused.awsErrorDetails().errorCode(), refused.awsErrorDetails().errorMessage()));
    }

    private void denyInTheKeyPolicy(String action) {
        user.setKeyPolicy(key, """
                {"Effect":"Deny","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"%s","Resource":"*",
                 "Condition":{%s}}""".formatted(user.account(), action, VIA_CODEARTIFACT));
    }

    private int grants() {
        return kms.listGrants(request -> request.keyId(key)).grants().size();
    }

    private String create(String domain, String key) {
        return caller.createDomain(request -> request.domain(domain).encryptionKey(key)).domain().encryptionKey();
    }

    private String on(String action, String conditions) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + key + "\""
                + (conditions.isEmpty() ? "" : ",\"Condition\":{" + conditions + "}") + "}";
    }
}
