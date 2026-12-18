package io.floci.aws.services.iam.model;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;

/** A copy of a role carries every field and shares none of its collections with the role it was taken from. */
class IamRoleCopyTest {
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private static IamRole role() {
        IamRole role = new IamRole("AROAEXAMPLE", "worker", "/svc/", "arn:aws:iam::000000000000:role/svc/worker",
                "{\"Version\":\"2012-10-17\",\"Statement\":[]}");
        role.setDescription("d");
        role.setMaxSessionDuration(7200);
        role.setTags(Map.of("env", "prod"));
        role.setAttachedPolicyArns(List.of("arn:aws:iam::000000000000:policy/p"));
        role.setInlinePolicies(Map.of("inline", "{}"));
        role.setPermissionsBoundaryArn("arn:aws:iam::000000000000:policy/b");
        role.setServiceLinkedRole(true);
        return role;
    }

    @Test
    void aCopyCarriesEveryField() {
        IamRole source = role();

        IamRole copy = new IamRole(source);

        assertEquals(mapper.valueToTree(source), mapper.valueToTree(copy));
        assertEquals(source.getCreateDate(), copy.getCreateDate());
        assertEquals(true, copy.isServiceLinkedRole());
    }

    @Test
    void aCopyChangedAfterwardsLeavesTheSourceAsItWas() {
        IamRole source = role();
        IamRole copy = new IamRole(source);

        copy.setAttachedPolicyArns(List.of());
        copy.setInlinePolicies(Map.of());
        copy.setPermissionsBoundaryArn(null);
        copy.setMaxSessionDuration(3600);
        copy.getTags().put("owner", "ops");

        assertEquals(List.of("arn:aws:iam::000000000000:policy/p"), source.getAttachedPolicyArns());
        assertEquals(Map.of("inline", "{}"), source.getInlinePolicies());
        assertEquals("arn:aws:iam::000000000000:policy/b", source.getPermissionsBoundaryArn());
        assertEquals(7200, source.getMaxSessionDuration());
        assertEquals(Map.of("env", "prod"), source.getTags());
        assertNotSame(source.getTags(), copy.getTags());
    }
}
