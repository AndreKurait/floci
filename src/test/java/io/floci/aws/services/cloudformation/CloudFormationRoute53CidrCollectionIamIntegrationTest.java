package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.ChangeCidrCollectionRequest;
import software.amazon.awssdk.services.route53.model.CollectionSummary;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Who may make, change and read a CIDR collection, by a stack or by the API. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationRoute53CidrCollectionIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String CREATE = "route53:CreateCidrCollection";
    private static final String CHANGE = "route53:ChangeCidrCollection";
    private static final String DELETE = "route53:DeleteCidrCollection";

    private Route53Client route53;

    @BeforeEach
    void open() {
        route53 = AwsTestClients.create(Route53Client.builder(), account, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        route53.close();
    }

    @Test
    void aStackMakesAndChangesACollectionOnlyForWhoMayDoSoDirectly() {
        assertCreateRefused(caller(STACKS_ONLY, allow(CHANGE, DELETE)), collection("10.1.0.0/16"), CREATE,
                "on resource: *");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow(CREATE, DELETE)), collection("10.1.0.0/16"), CHANGE,
                "cidrcollection");
        deleteStack(root);
        assertEquals(List.of(), route53.listCidrCollections(all -> { }).cidrCollections());

        deploy("CreateStack", caller(STACKS_ONLY, allow(CREATE)), resource("AWS::Route53::CidrCollection",
                "\"Name\":\"offices\""), "CREATE_COMPLETE");
        String id = route53.listCidrCollections(all -> { }).cidrCollections().getFirst().id();
        deploy("UpdateStack", caller(STACKS_ONLY, allow(CREATE)), collection("10.2.0.0/16"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + CHANGE));
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", CHANGE, "arn:aws:route53:::cidrcollection/" + id)),
                collection("10.2.0.0/16"), "UPDATE_COMPLETE");

        cfn("DeleteStack", caller(STACKS_ONLY, allow(DELETE))).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        assertThat(stackEvents(), containsString("is not authorized to perform: " + CHANGE));
        assertEquals(1, route53.listCidrBlocks(request -> request.collectionId(id)).cidrBlocks().size());
        deleteStack(caller(STACKS_ONLY, allow(DELETE, CHANGE)));
        assertEquals(List.of(), route53.listCidrCollections(all -> { }).cidrCollections());
    }

    @Test
    void eachRequestAsksItsOwnActionOnTheCollection() {
        String here = made("here");
        String other = made("other");
        try (Route53Client client = client(caller(statement("Allow", "route53:*",
                "arn:aws:route53:::cidrcollection/" + here)))) {
            for (String action : new String[] {"PUT", "DELETE_IF_EXISTS"}) {
                client.changeCidrCollection(change(here, action));
                assertRefused(CHANGE, () -> client.changeCidrCollection(change(other, action)));
            }
            client.listCidrBlocks(request -> request.collectionId(here));
            assertRefused("route53:ListCidrBlocks",
                    () -> client.listCidrBlocks(request -> request.collectionId(other)));
            client.listCidrLocations(request -> request.collectionId(here));
            assertRefused("route53:ListCidrLocations",
                    () -> client.listCidrLocations(request -> request.collectionId(other)));
            client.deleteCidrCollection(request -> request.id(here));
            assertRefused(DELETE, () -> client.deleteCidrCollection(request -> request.id(other)));
            assertRefused("route53:ListCidrCollections", () -> client.listCidrCollections(all -> { }));
            assertRefused(CREATE,
                    () -> client.createCidrCollection(request -> request.name("more").callerReference("more")));
        }
        assertEquals(List.of(other), route53.listCidrCollections(all -> { }).cidrCollections().stream()
                .map(CollectionSummary::id).toList());
        assertEquals(1, route53.listCidrCollections(all -> { }).cidrCollections().getFirst().version());
    }

    private String made(String name) {
        return route53.createCidrCollection(request -> request.name(name).callerReference(name)).collection().id();
    }

    private static ChangeCidrCollectionRequest change(String collection, String action) {
        return ChangeCidrCollectionRequest.builder().id(collection).changes(change -> change.locationName("office")
                .action(action).cidrList("10.1.0.0/16")).build();
    }

    private static String collection(String block) {
        return resource("AWS::Route53::CidrCollection", "\"Name\":\"offices\",\"Locations\":[{\"LocationName\":"
                + "\"office\",\"CidrList\":[\"" + block + "\"]}]");
    }

    private static void assertRefused(String action, Executable call) {
        assertThat(AwsSdkErrors.assertAwsError("AccessDenied", 403, call).getMessage(),
                containsString("is not authorized to perform: " + action));
    }

    private static Route53Client client(Map<String, String> caller) {
        String signed = caller.get("Authorization");
        String id = signed.substring(signed.indexOf("Credential=") + "Credential=".length(), signed.indexOf('/'));
        return AwsTestClients.create(Route53Client.builder(), id, Region.US_EAST_1);
    }
}
