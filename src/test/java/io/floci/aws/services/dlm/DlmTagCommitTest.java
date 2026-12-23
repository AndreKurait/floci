package io.floci.aws.services.dlm;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.dlm.model.LifecyclePolicy;
import io.floci.aws.testing.ParkingStore;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.ParkingStoreAssertions.assertOperationWaitsForParkedStore;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;

/**
 * The tags of a lifecycle policy are an authorization input IAM reads from the stored policy: a store that refuses a
 * tag write must leave the tags it reads unchanged, and the policy's writers take turns, so an update that copies the
 * policy never stores tags a tag write has not yet had accepted, nor a tag write the policy an update replaced.
 */
class DlmTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::000000000000:role/dlm";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private static JsonNode request() {
        return MAPPER.readTree("""
                {"ExecutionRoleArn":"%s","Description":"daily","State":"ENABLED",
                 "Tags":{"owner":"platform","env":"prod"},
                 "PolicyDetails":{"PolicyType":"EBS_SNAPSHOT_MANAGEMENT","ResourceTypes":["VOLUME"],
                   "TargetTags":[{"Key":"backup","Value":"true"}],
                   "Schedules":[{"Name":"daily","CreateRule":{"Interval":24,"IntervalUnit":"HOURS"},
                     "RetainRule":{"Count":7},"TagsToAdd":[{"Key":"managed","Value":"dlm"}]}]}}
                """.formatted(ROLE));
    }

    @Test
    void aRefusedTagOrUntagWriteLeavesTheTagsIamReads() {
        AccountAwareStorageBackend<LifecyclePolicy> store = spy(AccountAwareStorageBackend.inMemory(ACCOUNT));
        DlmService service = new DlmService(store);
        String arn = service.createLifecyclePolicy(request(), REGION).getPolicyArn();
        Map<String, String> tags = Map.of("owner", "platform", "env", "prod");
        doThrow(new IllegalStateException("the store refused the write")).when(store).put(any(), any());

        assertThrows(IllegalStateException.class,
                () -> service.tagResource(REGION, arn, Map.of("env", "dev", "extra", "x")));
        assertEquals(tags, service.storedTags(arn));
        assertThrows(IllegalStateException.class, () -> service.untagResource(REGION, arn, List.of("owner", "env")));
        assertEquals(tags, service.storedTags(arn));

        doCallRealMethod().when(store).put(any(), any());
        service.untagResource(REGION, arn, List.of("owner"));
        assertEquals(Map.of("env", "prod"), service.storedTags(arn));
    }

    @Test
    void anUpdateKeepsTheTagsAWriteInFlightHasSetAndAnUntagWaits() throws Exception {
        ParkingStore<LifecyclePolicy> parking = new ParkingStore<>();
        DlmService service = new DlmService(new AccountAwareStorageBackend<>(parking, null, ACCOUNT));
        LifecyclePolicy created = service.createLifecyclePolicy(request(), REGION);
        String arn = created.getPolicyArn();
        parking.parkNextWrite();

        assertOperationWaitsForParkedStore(parking,
                () -> service.tagResource(REGION, arn, Map.of("env", "dev")),
                () -> service.updateLifecyclePolicy(created.getPolicyId(),
                        MAPPER.readTree("{\"Description\":\"weekly\"}"), REGION));

        assertEquals(Map.of("owner", "platform", "env", "dev"), service.storedTags(arn));
        assertEquals("weekly", service.getLifecyclePolicy(created.getPolicyId(), REGION).getDescription());
    }

    @Test
    void anUntagWaitsForATagWriteInFlight() throws Exception {
        ParkingStore<LifecyclePolicy> parking = new ParkingStore<>();
        DlmService service = new DlmService(new AccountAwareStorageBackend<>(parking, null, ACCOUNT));
        LifecyclePolicy created = service.createLifecyclePolicy(request(), REGION);
        String arn = created.getPolicyArn();
        parking.parkNextWrite();

        assertOperationWaitsForParkedStore(parking,
                () -> service.tagResource(REGION, arn, Map.of("env", "dev")),
                () -> service.untagResource(REGION, arn, List.of("owner")));

        assertEquals(Map.of("env", "dev"), service.storedTags(arn));
    }

    @Test
    void aDeleteWaitsForATagWriteInFlight() throws Exception {
        ParkingStore<LifecyclePolicy> parking = new ParkingStore<>();
        DlmService service = new DlmService(new AccountAwareStorageBackend<>(parking, null, ACCOUNT));
        LifecyclePolicy created = service.createLifecyclePolicy(request(), REGION);
        String arn = created.getPolicyArn();
        parking.parkNextWrite();

        assertOperationWaitsForParkedStore(parking,
                () -> service.tagResource(REGION, arn, Map.of("env", "dev")),
                () -> service.deleteLifecyclePolicy(created.getPolicyId(), REGION));

        assertEquals(Map.of(), service.storedTags(arn));
    }
}
