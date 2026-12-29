package io.floci.aws.services.cloudformation;

import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.services.cloudformation.StackSetRequests.REGION;
import static io.floci.aws.services.cloudformation.StackSetRequests.SET;
import static io.floci.aws.services.cloudformation.StackSetRequests.TEMPLATE;
import static io.floci.aws.services.cloudformation.StackSetRequests.params;
import static io.floci.aws.services.cloudformation.StackSetRequests.value;
import static io.floci.aws.services.cloudformation.StackSetRequests.values;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.doReturn;

/** The status filter and the pages of the stack set listings, refused as AWS's public evaluation suite records it. */
class StackSetListingTest {

    private final StackSetRequests requests = new StackSetRequests();
    private final StackSetService service = requests.service;

    @Test
    void aStackSetIsListedByItsStatusAndStillAfterItsDeletion() {
        String kept = create("kept");
        String first = create("reused");
        service.deleteStackSet("reused");
        String second = create("reused");

        assertNotEquals(first, second);
        assertEquals(sorted(kept, second), ids("ACTIVE"));
        assertEquals(List.of(first), ids("DELETED"));
        assertEquals(sorted(kept, first, second), ids(null));
        XmlPath deleted = list("ListStackSets", "Status", "DELETED");
        assertEquals("DELETED", value(deleted, "Status"));
        assertEquals("SELF_MANAGED", value(deleted, "PermissionModel"));
        assertEquals("of reused", value(deleted, "Description"));

        requests.clock.advance(Duration.ofSeconds(30));
        assertEquals(List.of(), ids("DELETED"));
        assertEquals(sorted(kept, second), ids(null));
    }

    @Test
    void aDeletedStackSetIsListedInItsOwnAccountAndRegion() {
        String id = create("gone");
        service.deleteStackSet("gone");

        assertEquals(List.of(id), ids("DELETED"));
        doReturn("eu-west-1").when(requests.regions).getRegion();
        assertEquals(List.of(), ids("DELETED"));
        doReturn(REGION).when(requests.regions).getRegion();
        doReturn("111111111111").when(requests.regions).getAccountId();
        assertEquals(List.of(), ids("DELETED"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"PAUSED", "active"})
    void anotherStatusIsRefused(String status) {
        assertRefused("ListStackSets", "1 validation error detected: Value '" + status + "' at 'status' failed to "
                + "satisfy constraint: Member must satisfy enum value set: [ACTIVE, DELETED]", "Status", status);
    }

    @ParameterizedTest
    @CsvSource({"0,greater than or equal to 1", "101,less than or equal to 100"})
    void aPageOutsideItsBoundsIsRefused(String size, String bound) {
        create(SET);
        for (String action : List.of("ListStackSets", "ListStackInstances", "ListStackSetOperations")) {
            assertRefused(action, "1 validation error detected: Value '" + size + "' at 'maxResults' failed to "
                    + "satisfy constraint: Member must have value " + bound, "MaxResults", size);
        }
    }

    @Test
    void theTokensOfAListingReachEachOfItsMembersOnce() {
        for (String name : List.of("one", "two", "three")) {
            create(name);
        }
        assertEquals(ids("ACTIVE"), pages("ListStackSets", "StackSetId", "Status", "ACTIVE"));

        create(SET);
        List<String> accounts = List.of("111111111111", "222222222222", "333333333333");
        service.createStackInstances(SET, accounts.reversed(), List.of(REGION));
        assertEquals(accounts, pages("ListStackInstances", "Account"));

        List<String> operations = new ArrayList<>();
        operations.add(service.listStackSetOperations(SET).getFirst().getOperationId());
        for (int i = 0; i < 3; i++) {
            requests.clock.advance(Duration.ofMillis(1));
            operations.addFirst(service.updateStackSet(SET, null, null, null, null, "update " + i)
                    .getOperationId());
        }
        assertEquals(operations, pages("ListStackSetOperations", "OperationId"));
    }

    @Test
    void aTokenOfAnotherListingIsRefused() {
        for (String name : List.of("one", "two", SET)) {
            create(name);
        }
        String token = value(list("ListStackSets", "MaxResults", "1"), "NextToken");

        assertRefused("ListStackSetOperations", "Invalid NextToken.", "NextToken", token);
        assertRefused("ListStackSets", "Invalid NextToken.", "NextToken", token, "Status", "ACTIVE");
        assertRefused("ListStackSets", "Invalid NextToken.", "NextToken", "none");
    }

    private String create(String name) {
        return service.createStackSet(name, TEMPLATE, null, null, null, "of " + name).getStackSetId();
    }

    private static List<String> sorted(String... ids) {
        return List.of(ids).stream().sorted().toList();
    }

    private List<String> ids(String status) {
        XmlPath listed = status == null ? list("ListStackSets") : list("ListStackSets", "Status", status);
        return values(listed, "StackSetId");
    }

    /** What {@code member} is in each page of one, the last of which has no token. */
    private List<String> pages(String action, String member, String... params) {
        List<String> members = new ArrayList<>();
        List<String> request = new ArrayList<>(List.of(params));
        request.addAll(List.of("MaxResults", "1"));
        String token;
        do {
            XmlPath page = list(action, request.toArray(String[]::new));
            List<String> found = values(page, member);
            assertEquals(1, found.size());
            members.addAll(found);
            token = value(page, "NextToken");
            request = new ArrayList<>(List.of(params));
            request.addAll(List.of("MaxResults", "1", "NextToken", token == null ? "" : token));
        } while (token != null && !token.isEmpty());
        return members;
    }

    private XmlPath list(String action, String... params) {
        return requests.answer(action, params(params));
    }

    private void assertRefused(String action, String message, String... params) {
        requests.assertRefused(action, params(params), "ValidationError", message);
    }
}
