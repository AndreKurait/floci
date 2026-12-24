package io.floci.aws.services.marketplace;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.net.URI;
import java.util.Arrays;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasKey;

/**
 * AWS Marketplace requests are checked on what they act on where the request does not write all of it: each entity of a
 * batch, the one catalog a Discovery request leaves unnamed, and every listing or purchase option for a search.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class MarketplaceRequestResourceIamIntegrationTest {

    private static final String ACCOUNT = "000000000492";
    private static final String DISCOVERY = "arn:aws:aws-marketplace:::catalog/";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    /** Each entity of a batch is checked as {@code DescribeEntity} on its own ARN, so one not granted refuses it. */
    @Test
    void aBatchOfEntitiesIsCheckedOnEachOfThem() {
        String first = entity();
        String second = entity();
        String user = uniqueName("marketplace-batch");
        String caller = user(user);

        policy(user, statement("Allow", "aws-marketplace:DescribeEntity", first));
        describe(caller, first).statusCode(200).body("EntityDetails", hasKey(id(first)));
        describe(caller, first, second).statusCode(403).body(containsString("aws-marketplace:DescribeEntity"));
        describe(caller, second, first).statusCode(403).body(containsString("aws-marketplace:DescribeEntity"));

        policy(user, statement("Allow", "aws-marketplace:DescribeEntity", "*") + ","
                + statement("Deny", "aws-marketplace:DescribeEntity", second));
        describe(caller, first).statusCode(200);
        describe(caller, first, second).statusCode(403);

        policy(user, statement("Allow", "aws-marketplace:DescribeEntity", first) + ","
                + statement("Allow", "aws-marketplace:DescribeEntity", second));
        describe(caller, first, second).statusCode(200).body("EntityDetails", hasKey(id(second)));
    }

    /**
     * A Discovery request names no catalog, and AWS writes its resources with the one there is: a grant or a deny on
     * {@code catalog/AWSMarketplace/...} holds, and one on another catalog or another id covers nothing. No product is
     * listed here, so a request whose check passes answers that there is none.
     */
    @ParameterizedTest
    @CsvSource({"GetListing, getListing, listingId, listing/", "GetProduct, getProduct, productId, product/",
            "GetOffer, getOffer, offerId, offer/", "GetOfferSet, getOfferSet, offerSetId, offerSet/",
            "GetOfferTerms, getOfferTerms, offerId, offer/",
            "ListFulfillmentOptions, listFulfillmentOptions, productId, product/"})
    void aDiscoveryRequestIsCheckedInTheMarketplaceCatalog(String action, String path, String member, String kind) {
        String user = uniqueName("marketplace-discovery");
        String caller = user(user);
        String body = "{\"" + member + "\":\"route-mine\"}";
        String mine = DISCOVERY + "AWSMarketplace/" + kind + "route-mine";

        policy(user, statement("Allow", "aws-marketplace:" + action, mine));
        discover(caller, path, body).statusCode(404).body(containsString("ResourceNotFoundException"));
        discover(caller, path, body.replace("mine", "other")).statusCode(403);

        policy(user, statement("Allow", "aws-marketplace:" + action, DISCOVERY + "Other/" + kind + "*"));
        discover(caller, path, body).statusCode(403).body(containsString(mine));

        policy(user, statement("Allow", "aws-marketplace:" + action, "*") + ","
                + statement("Deny", "aws-marketplace:" + action, mine));
        discover(caller, path, body).statusCode(403);
        discover(caller, path, body.replace("mine", "other")).statusCode(404);
    }

    /**
     * AWS: "The SearchListings, SearchFacets, and ListPurchaseOptions operations do not support scoping to a single
     * resource", their resources are {@code catalog/<catalog-name>/listing/*} and {@code .../purchaseOption/*}.
     */
    @ParameterizedTest
    @CsvSource({"SearchListings, searchListings, listing/, purchaseOption/",
            "SearchFacets, searchFacets, listing/, purchaseOption/",
            "ListPurchaseOptions, listPurchaseOptions, purchaseOption/, listing/"})
    void aSearchIsCheckedOnEveryResourceItCovers(String action, String path, String kind, String otherKind) {
        String user = uniqueName("marketplace-search");
        String caller = user(user);
        String catalog = DISCOVERY + "AWSMarketplace/";

        policy(user, statement("Allow", "aws-marketplace:" + action, catalog + kind + "*"));
        discover(caller, path, search(action)).statusCode(200);

        for (String elsewhere : new String[] {catalog + kind + "one", catalog + otherKind + "*",
                DISCOVERY + "Other/" + kind + "*"}) {
            policy(user, statement("Allow", "aws-marketplace:" + action, elsewhere));
            discover(caller, path, search(action)).statusCode(403).body(containsString("aws-marketplace:" + action));
        }

        policy(user, statement("Allow", "aws-marketplace:" + action, "*") + ","
                + statement("Deny", "aws-marketplace:" + action, catalog + kind + "*"));
        discover(caller, path, search(action)).statusCode(403);
    }

    /** The body of a search: a purchase option listing takes a filter, a search of listings takes none. */
    private static String search(String action) {
        return "ListPurchaseOptions".equals(action)
                ? "{\"filters\":[{\"filterType\":\"VISIBILITY_SCOPE\",\"filterValues\":[\"PUBLIC\"]}]}" : "{}";
    }

    private ValidatableResponse describe(String principal, String... entities) {
        String list = Arrays.stream(entities)
                .map(entity -> "{\"Catalog\":\"AWSMarketplace\",\"EntityId\":\"" + id(entity) + "\"}")
                .collect(Collectors.joining(","));
        return as(principal).body("{\"EntityRequestList\":[" + list + "]}").post("/BatchDescribeEntities").then();
    }

    private ValidatableResponse discover(String principal, String path, String body) {
        return as(principal).body(body).post("/2026-02-05/" + path).then();
    }

    /** The ARN of a product a change set of the account creates. */
    private String entity() {
        String changeSet = as(ACCOUNT).body("""
                {"Catalog":"AWSMarketplace","ChangeSet":[{"ChangeType":"CreateProduct",
                 "Entity":{"Type":"SaaSProduct@1.0","Identifier":"@1"},"DetailsDocument":{}}]}
                """).post("/StartChangeSet").then().statusCode(200).extract().path("ChangeSetId");
        return as(ACCOUNT).get("/DescribeChangeSet?catalog=AWSMarketplace&changeSetId=" + changeSet)
                .then().statusCode(200).extract().path("ChangeSet[0].EntityArn");
    }

    private static String id(String arn) {
        return arn.substring(arn.lastIndexOf('/') + 1);
    }

    private String user(String name) {
        return EnforcementFixtures.createUser(cleanup, endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "iam"), name)
                .accessKeyId();
    }

    private void policy(String user, String statements) {
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), EnforcementFixtures.auth(ACCOUNT, "iam"), user,
                "marketplace", policyOf(statements));
    }

    private RequestSpecification as(String principal) {
        return given().port(endpoint.getPort()).contentType("application/json")
                .header("Authorization", EnforcementFixtures.auth(principal, "aws-marketplace"));
    }
}
