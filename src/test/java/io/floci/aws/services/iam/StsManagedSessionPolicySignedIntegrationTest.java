package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.PolicyDescriptorType;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class StsManagedSessionPolicySignedIntegrationTest {
    private static final String DESCRIBES = IamTestPolicies.allow("\"ssm:DescribeParameters\"", "*");

    @RegisterExtension
    final TestAccount account = new TestAccount();
    private final IamClient admin = account.client(IamClient.builder());

    @ParameterizedTest
    @CsvSource({"role,true", "role,false", "federation,true", "federation,false"})
    void managedPolicyRestrictsSignedDownstreamRequests(String operation, boolean allowed) {
        SsmClient session = session(operation,
                policy(allowed ? DESCRIBES : IamTestPolicies.allow("\"ssm:GetParameter\"", "*")));
        if (allowed) {
            session.describeParameters();
        } else {
            assertDenied(session::describeParameters);
        }
    }

    @ParameterizedTest
    @CsvSource({"role,revoke", "role,grant", "role,delete",
            "federation,revoke", "federation,grant", "federation,delete"})
    void existingSessionTracksManagedPolicyLifecycle(String operation, String change) {
        String policy = policy(DESCRIBES);
        SsmClient session = session(operation, policy);
        session.describeParameters();
        assertDenied(session::listDocuments);
        if ("delete".equals(change)) {
            admin.deletePolicy(request -> request.policyArn(policy));
        } else {
            admin.createPolicyVersion(request -> request.policyArn(policy).setAsDefault(true)
                    .policyDocument(IamTestPolicies.allow("\"ssm:ListDocuments\"", "*")));
        }
        if ("grant".equals(change)) {
            session.listDocuments();
        }
        assertDenied(session::describeParameters);
        if (!"delete".equals(change)) {
            session.listDocuments();
        }
    }

    /** The ARN of a new managed policy. */
    private String policy(String document) {
        return admin.createPolicy(request -> request.policyName("session").policyDocument(document)).policy().arn();
    }

    /** A client with a session that the managed policy {@code arn} restricts. */
    private SsmClient session(String operation, String arn) {
        StsClient sts = account.client(StsClient.builder());
        PolicyDescriptorType policy = PolicyDescriptorType.builder().arn(arn).build();
        if ("federation".equals(operation)) {
            return account.client(SsmClient.builder(), sts.getFederationToken(request -> request.name("managed")
                    .policyArns(policy)).credentials());
        }
        String role = account.role(IamTestPolicies.trust(account.id(), "\"sts:AssumeRole\""),
                IamTestPolicies.allow("\"ssm:*\"", "*")).arn();
        return account.client(SsmClient.builder(), sts.assumeRole(request -> request.roleArn(role)
                .roleSessionName("managed").policyArns(policy)).credentials());
    }

    private static void assertDenied(Executable call) {
        AwsSdkErrors.assertAwsError("AccessDeniedException", 400, call);
    }
}
