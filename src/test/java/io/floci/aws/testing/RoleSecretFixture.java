package io.floci.aws.testing;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.ssm.SsmService;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

/**
 * Creates, in a real emulator's services, what a test of a service reading a secret as a customer's role needs: the
 * roles, the secrets and the parameters, each deleted after the test through its {@link PartitionCleanup}.
 */
public final class RoleSecretFixture {

    public static final String REGION = "us-east-1";
    public static final String ACCOUNT = "111122223333";
    public static final String OTHER_ACCOUNT = "444455556666";

    private final PartitionCleanup cleanup;
    private final IamService iam;
    private final SecretsManagerService secrets;
    private final SsmService ssm;

    public RoleSecretFixture(PartitionCleanup cleanup, IamService iam, SecretsManagerService secrets, SsmService ssm) {
        this.cleanup = cleanup;
        this.iam = iam;
        this.secrets = secrets;
        this.ssm = ssm;
    }

    /**
     * A role of {@link #ACCOUNT} that {@code servicePrincipal} may assume, with {@code statements}, each as
     * {@link EnforcementFixtures#statement} gives one, as its only policy; its ARN.
     */
    public String role(String servicePrincipal, String... statements) {
        String name = EnforcementFixtures.uniqueName("reader-");
        String trust = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                  "Principal":{"Service":"%s"},"Action":"sts:AssumeRole"}]}""".formatted(servicePrincipal);
        return RequestScopes.callAs(ACCOUNT, REGION, () -> {
            String arn = iam.createRole(name, "/", trust, null, 3600, null).getArn();
            cleanup.register(() -> RequestScopes.runAs(ACCOUNT, REGION, () -> {
                if (statements.length > 0) {
                    iam.deleteRolePolicy(name, "p");
                }
                iam.deleteRole(name);
            }));
            if (statements.length > 0) {
                iam.putRolePolicy(name, "p", EnforcementFixtures.policyOf(String.join(",", statements)));
            }
            return arn;
        });
    }

    /** A secret of {@code account} holding {@code value} under the AWS managed key; its full ARN. */
    public String secret(String account, String value) {
        return secret(account, value, null);
    }

    /** A secret of {@code account} holding {@code value} under {@code key}; its full ARN. */
    public String secret(String account, String value, String key) {
        String name = EnforcementFixtures.uniqueName("secret-");
        return RequestScopes.callAs(account, REGION, () -> {
            String arn = secrets.createSecret(name, value, null, null, key, List.of(), REGION).getArn();
            cleanup.register(() -> RequestScopes.runAs(account, REGION,
                    () -> secrets.deleteSecret(arn, null, true, REGION)));
            return arn;
        });
    }

    /** Puts {@code statement} as the only one of the resource policy of the secret {@code arn} of {@code account}. */
    public void secretPolicy(String account, String arn, String statement) {
        RequestScopes.runAs(account, REGION,
                () -> secrets.putResourcePolicy(arn, EnforcementFixtures.policyOf(statement), REGION));
    }

    /**
     * A customer managed key of {@link #OTHER_ACCOUNT}, as a secret or parameter another account reads has to be under,
     * whose policy lets {@code principalArn} decrypt with it; its ARN.
     */
    public static String sharedKey(KmsService kms, String principalArn) {
        return RequestScopes.callAs(OTHER_ACCOUNT, REGION, () -> {
            String key = kms.createKey("shared", REGION).getArn();
            kms.putKeyPolicy(key, EnforcementFixtures.policyOf(principalStatement("Allow", principalArn,
                    "kms:Decrypt")), REGION);
            return key;
        });
    }

    /** An advanced parameter, which another account can be given access to, of {@code account}; its ARN. */
    public String parameter(String account, String name, String value) {
        return parameter(account, name, value, "String", null);
    }

    /** As {@link #parameter}, but a {@code SecureString} encrypted under {@code key}. */
    public String secureParameter(String account, String name, String value, String key) {
        return parameter(account, name, value, "SecureString", key);
    }

    private String parameter(String account, String name, String value, String type, String key) {
        return RequestScopes.callAs(account, REGION, () -> {
            ssm.putParameter(name, value, type, null, false, null, key, null, "Advanced", null, REGION);
            cleanup.register(() -> RequestScopes.runAs(account, REGION, () -> ssm.deleteParameter(name, REGION)));
            return ssm.getParameter(name, REGION).getArn();
        });
    }

    /** Puts {@code statement} as the only one of the resource policy of the parameter {@code arn}. */
    public void parameterPolicy(String account, String arn, String statement) {
        RequestScopes.runAs(account, REGION,
                () -> ssm.putResourcePolicy(arn, EnforcementFixtures.policyOf(statement), null, null, REGION));
    }

    /** A resource policy statement about {@code principalArn}, ready for {@link #secretPolicy}. */
    public static String principalStatement(String effect, String principalArn, String... actions) {
        ObjectNode statement = JsonNodeFactory.instance.objectNode().put("Effect", effect).put("Resource", "*");
        statement.putObject("Principal").put("AWS", principalArn);
        ArrayNode list = statement.putArray("Action");
        for (String action : actions) {
            list.add(action);
        }
        return statement.toString();
    }
}
