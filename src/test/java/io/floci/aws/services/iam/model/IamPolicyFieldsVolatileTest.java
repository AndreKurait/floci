package io.floci.aws.services.iam.model;

import org.junit.jupiter.api.Test;

import java.lang.reflect.Modifier;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * IAM publishes a changed policy field by replacing the whole value on the stored record, and the authorization path
 * reads that record without a lock. The fields it replaces must be volatile, or a reader may keep the old value.
 */
class IamPolicyFieldsVolatileTest {

    private static void assertVolatile(Class<?> type, List<String> fields) throws NoSuchFieldException {
        for (String name : fields) {
            assertTrue(Modifier.isVolatile(type.getDeclaredField(name).getModifiers()),
                    type.getSimpleName() + "." + name + " must be volatile");
        }
    }

    @Test
    void aUsersPolicyFieldsAreVolatile() throws NoSuchFieldException {
        assertVolatile(IamUser.class, List.of("attachedPolicyArns", "inlinePolicies", "permissionsBoundaryArn"));
    }

    @Test
    void aGroupsPolicyFieldsAreVolatile() throws NoSuchFieldException {
        assertVolatile(IamGroup.class, List.of("attachedPolicyArns", "inlinePolicies"));
    }

    @Test
    void aRolesPolicyFieldsAreVolatile() throws NoSuchFieldException {
        assertVolatile(IamRole.class, List.of("assumeRolePolicyDocument", "attachedPolicyArns", "inlinePolicies",
                "permissionsBoundaryArn"));
    }

    @Test
    void aManagedPolicysVersionFieldsAreVolatile() throws NoSuchFieldException {
        assertVolatile(IamPolicy.class, List.of("versions", "defaultVersionId"));
    }
}
