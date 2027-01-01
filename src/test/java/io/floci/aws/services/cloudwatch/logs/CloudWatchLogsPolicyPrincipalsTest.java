package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.testing.KeptPrincipalFixture;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static io.floci.aws.testing.KeptPrincipalFixture.REGION;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A resource policy keeps each role or user it names by unique id ({@link KeptPrincipalFixture}). */
class CloudWatchLogsPolicyPrincipalsTest {

    @TempDir
    Path dir;

    @Test
    void aResourcePolicyKeepsItsPrincipalsByUniqueId() {
        KeptPrincipalFixture fixture = new KeptPrincipalFixture(dir);
        CloudWatchLogsService service = new CloudWatchLogsService(new InMemoryStorage<>(), new InMemoryStorage<>(),
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), 10_000,
                fixture.regionResolver());
        service.useIamService(fixture.iam());
        String policy = KeptPrincipalFixture.policy("logs:PutLogEvents", "*");
        service.putResourcePolicy("kept", policy, null, null, REGION);

        assertEquals(policy, service.policyAsKept(service.describeResourcePolicies(false, null, REGION).getFirst()));

        String kept = fixture.recreateRole(policy);
        assertEquals(kept, service.policyAsKept(service.describeResourcePolicies(false, null, REGION).getFirst()));
    }
}
