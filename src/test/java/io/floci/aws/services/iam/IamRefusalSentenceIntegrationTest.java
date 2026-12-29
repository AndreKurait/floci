package io.floci.aws.services.iam;

import io.floci.aws.core.common.tls.TlsCertificateGenerator.GeneratedCertificate;
import io.floci.aws.services.acm.CertificateGenerator;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.testing.SamlMetadata;
import io.floci.aws.testing.UniqueNames;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/**
 * The sentence IAM answers when what a request names is not there, is there already, or can't be read, as AWS's
 * evaluation suite records each: {@code wire/iam} and {@code behavioral/iam} of
 * {@code https://github.com/aws/aws-emulator-evaluation-suite}.
 */
@QuarkusTest
class IamRefusalSentenceIntegrationTest {

    /** An account of this class's own, as the federation switch and the password policy are one per account. */
    private static final String ACCOUNT = "481516234201";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ec2.amazonaws.com"},\
            "Action":"sts:AssumeRole"}]}""";
    private static final String POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*"}]}""";

    @Test
    void aBoundaryOfAUserThatIsNotThereIsToldInItsOwnSentence() {
        String absent = name("absent");

        for (String policy : List.of("ReadOnlyAccess", "absent-policy")) {
            refused(404, "NoSuchEntity", "User " + absent + " was not found.", "PutUserPermissionsBoundary",
                    "UserName", absent, "PermissionsBoundary", "arn:aws:iam::aws:policy/" + policy);
        }
        refused(404, "NoSuchEntity", "User " + absent + " was not found.", "DeleteUserPermissionsBoundary",
                "UserName", absent);
    }

    /** The user is named by its ID, as AWS's evaluation suite records it, and so is a role. */
    @Test
    void aBoundaryThatIsNotSetCannotBeRemoved() {
        String user = name("unbounded");
        String userId = sent("CreateUser", "UserName", user).statusCode(200).extract().xmlPath()
                .getString("CreateUserResponse.CreateUserResult.User.UserId");
        String role = name("unbounded");
        String roleId = sent("CreateRole", "RoleName", role, "AssumeRolePolicyDocument", TRUST).statusCode(200)
                .extract().xmlPath().getString("CreateRoleResponse.CreateRoleResult.Role.RoleId");

        refused(404, "NoSuchEntity", "Principal " + userId + " does not have scope", "DeleteUserPermissionsBoundary",
                "UserName", user);
        refused(404, "NoSuchEntity", "Principal " + roleId + " does not have scope", "DeleteRolePermissionsBoundary",
                "RoleName", role);
    }

    /** The user is asked for first, and a key of another user's is no key of this one. */
    @Test
    void anAccessKeyIsLookedForAfterItsUser() {
        String owner = user();
        String other = user();
        String key = sent("CreateAccessKey", "UserName", owner).statusCode(200).extract()
                .path("CreateAccessKeyResponse.CreateAccessKeyResult.AccessKey.AccessKeyId");
        String absent = name("absent");

        refused(404, "NoSuchEntity", "The user with name " + absent + " cannot be found.", "UpdateAccessKey",
                "UserName", absent, "AccessKeyId", key, "Status", "Inactive");
        for (String user : List.of(other, owner)) {
            String asked = user.equals(other) ? key : "AKIAABSENTABSENTABSE";
            refused(404, "NoSuchEntity", "The Access Key with id " + asked + " cannot be found.", "DeleteAccessKey",
                    "UserName", user, "AccessKeyId", asked);
        }
        sent("DeleteAccessKey", "UserName", owner, "AccessKeyId", key).statusCode(200);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            DeleteSigningCertificate | CertificateId | TA7SMP42TDN5Z26OBPJE7EXAMPLE | Certificate
            DeleteSSHPublicKey | SSHPublicKeyId | APKAABSENTABSENTABSE | Public Key
            """)
    void aCredentialThatIsNotThereIsNamedByWhatItIs(String action, String member, String id, String kind) {
        refused(404, "NoSuchEntity", "The " + kind + " with id " + id + " cannot be found.", action,
                "UserName", user(), member, id);
    }

    @Test
    void aSecondLoginProfileIsRefused() {
        String user = user();
        sent("CreateLoginProfile", "UserName", user, "Password", "Correct-Horse-9").statusCode(200);

        refused(409, "EntityAlreadyExists", "Login Profile for user " + user + " already exists.",
                "CreateLoginProfile", "UserName", user, "Password", "Correct-Horse-9");
    }

    @Test
    void aSixthVersionOfAPolicyNeedsOneDeletedFirst() {
        String arn = policy();
        for (int version = 2; version <= 5; version++) {
            sent("CreatePolicyVersion", "PolicyArn", arn, "PolicyDocument", POLICY).statusCode(200);
        }

        refused(409, "LimitExceeded", "A managed policy can have up to 5 versions. Before you create a new version, "
                + "you must delete an existing version.", "CreatePolicyVersion", "PolicyArn", arn,
                "PolicyDocument", POLICY);
    }

    /** A group is asked for its inline policies first, and a user who isn't there is told before the group. */
    @Test
    void aGroupIsAskedForWhatItHoldsInAwssOrder() {
        String group = name("group");
        sent("CreateGroup", "GroupName", group).statusCode(200);
        sent("AttachGroupPolicy", "GroupName", group, "PolicyArn", policy()).statusCode(200);
        sent("PutGroupPolicy", "GroupName", group, "PolicyName", "inline", "PolicyDocument", POLICY).statusCode(200);

        refused(409, "DeleteConflict", "Cannot delete entity, must delete policies first.", "DeleteGroup",
                "GroupName", group);
        sent("DeleteGroupPolicy", "GroupName", group, "PolicyName", "inline").statusCode(200);
        refused(409, "DeleteConflict", "Cannot delete entity, must detach all policies first.", "DeleteGroup",
                "GroupName", group);

        String absent = name("absent");
        refused(404, "NoSuchEntity", "The user with name " + absent + " cannot be found.", "RemoveUserFromGroup",
                "GroupName", name("absent-group"), "UserName", absent);
    }

    @Test
    void aJobAndADeletionStatusThatAreNotThereAreToldApart() {
        String job = UUID.randomUUID().toString();

        refused(404, "NoSuchEntity", "Job " + job + " does not exist.", "GetServiceLastAccessedDetails",
                "JobId", job);
        refused(404, "NoSuchEntity", "Cannot find deletion status for given id.",
                "GetServiceLinkedRoleDeletionStatus", "DeletionTaskId", "task/aws-service-role/example/absent");
    }

    /** The two operations on an account's password policy each have their own sentence. */
    @Test
    void anAccountWithoutAPasswordPolicyIsToldSo() {
        sent("DeleteAccountPasswordPolicy");

        refused(404, "NoSuchEntity", "The Password Policy with domain name " + ACCOUNT + " cannot be found.",
                "GetAccountPasswordPolicy");
        refused(404, "NoSuchEntity", "The account policy with name PasswordPolicy cannot be found.",
                "DeleteAccountPasswordPolicy");
    }

    @Test
    void theFederationSwitchNamesTheAccount() {
        sent("DisableOutboundWebIdentityFederation");

        String subject = "Outbound identity federation is ";
        refused(404, "FeatureDisabled", subject + "disabled for account " + ACCOUNT,
                "GetOutboundWebIdentityFederationInfo");
        refused(404, "FeatureDisabled", subject + "already disabled for account " + ACCOUNT,
                "DisableOutboundWebIdentityFederation");
        sent("EnableOutboundWebIdentityFederation").statusCode(200);
        refused(409, "FeatureEnabled", subject + "already enabled for account " + ACCOUNT,
                "EnableOutboundWebIdentityFederation");
        sent("DisableOutboundWebIdentityFederation").statusCode(200);
    }

    @Test
    void aSamlProviderThatIsThereOrIsNot() {
        String name = name("saml");
        String metadata = SamlMetadata.forEntity("https://idp.example.com/saml");
        String arn = sent("CreateSAMLProvider", "Name", name, "SAMLMetadataDocument", metadata).statusCode(200)
                .extract().path("CreateSAMLProviderResponse.CreateSAMLProviderResult.SAMLProviderArn");

        refused(409, "EntityAlreadyExists", "Provider with name " + name + " already exists.", "CreateSAMLProvider",
                "Name", name, "SAMLMetadataDocument", metadata);
        sent("DeleteSAMLProvider", "SAMLProviderArn", arn).statusCode(200);
        for (String action : List.of("GetSAMLProvider", "DeleteSAMLProvider")) {
            refused(404, "NoSuchEntity", "Manifest not found for arn " + arn, action, "SAMLProviderArn", arn);
        }
        refused(400, "ValidationError", "Invalid resource type in ARN", "DeleteSAMLProvider",
                "SAMLProviderArn", "arn:aws:iam:::bad-arn");
    }

    @Test
    void anOpenIdProviderThatIsNotThereIsToldByWhatTheRequestDoes() {
        String arn = "arn:aws:iam::" + ACCOUNT + ":oidc-provider/" + name("absent") + ".example.com";

        refused(404, "NoSuchEntity", "OpenIDConnect Provider not found for arn " + arn, "GetOpenIDConnectProvider",
                "OpenIDConnectProviderArn", arn);
        refused(404, "NoSuchEntity", "OpenId connect Provider " + arn + " cannot be found.",
                "UntagOpenIDConnectProvider", "OpenIDConnectProviderArn", arn, "TagKeys.member.1", "team");
    }

    @Test
    void whatAnUntagOfAnMfaDeviceIsRefusedFor() {
        String serial = sent("CreateVirtualMFADevice", "VirtualMFADeviceName", name("mfa")).statusCode(200).extract()
                .path("CreateVirtualMFADeviceResponse.CreateVirtualMFADeviceResult.VirtualMFADevice.SerialNumber");
        String missing = "arn:aws:iam::" + ACCOUNT + ":mfa/" + name("absent");
        String bare = name("bare");

        refused(404, "NoSuchEntity", "MFA Device with serial number " + missing + " does not exist.",
                "UntagMFADevice", "SerialNumber", missing, "TagKeys.member.1", "stage");
        refused(404, "NoSuchEntity", "Invalid ARN: " + bare + ".", "UntagMFADevice", "SerialNumber", bare,
                "TagKeys.member.1", "stage");
        refused(400, "InvalidInput", "The provided tag keys must not be null/empty.", "UntagMFADevice",
                "SerialNumber", serial, "TagKeys", "");
        refused(400, "InvalidInput", "The provided tag keys must not start with any case of \"aws:\", e.g. "
                + "\"AWS:\", \"Aws:\", etc. since they are reserved AWS system tag keys.", "UntagMFADevice",
                "SerialNumber", serial, "TagKeys.member.1", "AWS:Stage");
    }

    @Test
    void whatAnUntagOfAPolicyIsRefusedFor() {
        refused(400, "InvalidInput", "The provided tag keys must not be null/empty.", "UntagPolicy",
                "PolicyArn", policy(), "TagKeys", "");
        refused(400, "InvalidInput", "Tags not supported for policies in this domain", "UntagPolicy",
                "PolicyArn", "arn:aws:iam::aws:policy/ReadOnlyAccess", "TagKeys.member.1", "stage");
    }

    /** An operation that reads or accepts a request spells it otherwise than those that move it on. */
    @ParameterizedTest
    @CsvSource({
            "GetDelegationRequest, DelegationRequest", "AcceptDelegationRequest, DelegationRequest",
            "AssociateDelegationRequest, Delegation request", "RejectDelegationRequest, Delegation request",
            "UpdateDelegationRequest, Delegation request", "SendDelegationToken, Delegation request"})
    void aDelegationRequestThatIsNotThere(String action, String subject) {
        String id = "sim-absent-delegation-request-0001";

        refused(404, "NoSuchEntity", subject + " not found: " + id, action, "DelegationRequestId", id);
    }

    @Test
    void aSummaryIsOfADelegationRequestAlone() {
        String id = "sim-absent-delegation-request-0002";

        refused(404, "NoSuchEntity", "DelegationRequest not found: " + id, "GetHumanReadableSummary",
                "EntityArn", "arn:aws:iam::" + ACCOUNT + ":delegation-request/" + id);
        refused(400, "ValidationError", "Invalid resource type in ARN", "GetHumanReadableSummary",
                "EntityArn", policy());
    }

    @ParameterizedTest
    @ValueSource(strings = {"role/absent-role", "user/absent-user", "group/absent-group", "policy/absent-policy"})
    void aReportOnAnEntityThatIsNotThere(String resource) {
        String arn = "arn:aws:iam::" + ACCOUNT + ":" + resource;

        refused(404, "NoSuchEntity", "ARN " + arn + " does not exist.", "GenerateServiceLastAccessedDetails",
                "Arn", arn);
        if (!resource.startsWith("policy/")) {
            refused(404, "NoSuchEntity", "ARN " + arn + " does not exist.", "ListPoliciesGrantingServiceAccess",
                    "Arn", arn, "ServiceNamespaces.member.1", "s3");
        }
    }

    @Test
    void thePoliciesGrantingAccessAreNotListedForAPolicy() {
        String arn = policy();

        refused(400, "InvalidInput", "Invalid Entity Arn: " + arn + " is not supported.",
                "ListPoliciesGrantingServiceAccess", "Arn", arn, "ServiceNamespaces.member.1", "s3");
    }

    @Test
    void aCertificateThatCannotBeUsedIsRefusedByTheOperationItIsUploadedWith() {
        GeneratedCertificate certificate = certificate();

        refused(400, "MalformedCertificate", "Certificate not-a-certificate is malformed.",
                "UploadSigningCertificate", "UserName", user(), "CertificateBody", "not-a-certificate");
        refused(400, "MalformedCertificate",
                "Unable to parse certificate. Please ensure the certificate is in PEM format.",
                "UploadServerCertificate", "ServerCertificateName", name("cert"), "CertificateBody",
                "not-a-certificate", "PrivateKey", certificate.privateKeyPem());
        refused(400, "KeyPairMismatch", "The private key did not match the public key provided. Please verify the key "
                + "material and try again.", "UploadServerCertificate", "ServerCertificateName", name("cert"),
                "CertificateBody", certificate.certificatePem(), "PrivateKey", certificate().privateKeyPem());
    }

    /** The changes AWS is recorded refusing on a service-linked role, the detach and the boundary among them. */
    @Test
    void aServiceLinkedRoleRefusesADetachAndABoundary() {
        String role = sent("CreateServiceLinkedRole", "AWSServiceName", "autoscaling.amazonaws.com",
                "CustomSuffix", name("slr")).statusCode(200).extract()
                .path("CreateServiceLinkedRoleResponse.CreateServiceLinkedRoleResult.Role.RoleName");
        String sentence = "Cannot perform the operation on the protected role '" + role
                + "' - this role is only modifiable by AWS";

        refused(400, "UnmodifiableEntity", sentence, "DetachRolePolicy", "RoleName", role, "PolicyArn",
                "arn:aws:iam::aws:policy/aws-service-role/AutoScalingServiceRolePolicy");
        refused(400, "UnmodifiableEntity", sentence, "PutRolePermissionsBoundary", "RoleName", role,
                "PermissionsBoundary", "arn:aws:iam::aws:policy/ReadOnlyAccess");
        refused(400, "UnmodifiableEntity",
                role + " is an AWS service linked role, max session duration cannot be changed.", "UpdateRole",
                "RoleName", role, "MaxSessionDuration", "7200");
    }

    private static String user() {
        String name = name("user");
        sent("CreateUser", "UserName", name).statusCode(200);
        return name;
    }

    private static String policy() {
        return sent("CreatePolicy", "PolicyName", name("policy"), "PolicyDocument", POLICY).statusCode(200).extract()
                .path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
    }

    private static GeneratedCertificate certificate() {
        return new CertificateGenerator().generateSelfSignedCertificate("refusal.example", List.of(),
                KeyAlgorithm.EC_prime256v1);
    }

    private static String name(String kind) {
        return "refusal-" + kind + "-" + UniqueNames.Hex8.suffix();
    }

    private static void refused(int status, String code, String message, String action, String... members) {
        sent(action, members).statusCode(status)
                .body("ErrorResponse.Error.Code", equalTo(code))
                .body("ErrorResponse.Error.Message", equalTo(message));
    }

    private static ValidatableResponse sent(String action, String... members) {
        RequestSpecification request = given()
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + ACCOUNT
                        + "/20261229/us-east-1/iam/aws4_request")
                .formParam("Action", action);
        for (int i = 0; i < members.length; i += 2) {
            request.formParam(members[i], members[i + 1]);
        }
        return request.when().post("/").then();
    }
}
