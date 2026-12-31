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
import org.junit.jupiter.params.provider.ValueSource;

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
 * batch and of a change set, the one catalog a Discovery request leaves unnamed, and every listing or purchase option for a search.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class MarketplaceRequestResourceIamIntegrationTest {

    private static final String ACCOUNT = "000000000492";
    private static final String DISCOVERY = "arn:aws:aws-marketplace:::catalog/";
    private static final String START = "aws-marketplace:StartChangeSet";
    private static final String CHANGE_SETS = "arn:aws:aws-marketplace:us-east-1:" + ACCOUNT
            + ":AWSMarketplace/ChangeSet/*";
    private static final String NEW = "{\"ChangeType\":\"CreateProduct\",\"Entity\":{\"Type\":\"SaaSProduct@1.0\"},"
            + "\"DetailsDocument\":{}}";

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
     * AWS: "To specify granular, resource-level permissions with actions that create new change sets, you need to also
     * include a ChangeSet ARN to the list of resources." Each change is checked on its own entity, the version of its
     * type and the revision of its identifier left out, so one entity not granted refuses the request wherever it is.
     */
    @Test
    void aChangeSetIsCheckedOnTheEntityOfEachChangeAndOnTheChangeSetItMakes() {
        String mine = entity();
        String other = entity();
        String user = uniqueName("marketplace-change");
        String caller = user(user);
        String onChangeSets = statement("Allow", START, CHANGE_SETS);

        policy(user, statement("Allow", START, mine) + "," + onChangeSets);
        change(caller, on(mine)).statusCode(200);
        change(caller, on(mine).replace("\"}", "@7\"}")).statusCode(200);
        for (String[] changes : new String[][] {{on(other)}, {on(other).replace("\"}", "@7\"}")},
                {on(mine), on(other)}, {on(other), on(mine)}, {NEW}}) {
            change(caller, changes).statusCode(403).body(containsString(START));
        }

        policy(user, statement("Allow", START, "*") + "," + statement("Deny", START, other));
        change(caller, on(mine), NEW).statusCode(200);
        change(caller, on(mine), on(other)).statusCode(403);

        for (String alone : new String[] {statement("Allow", START, mine), onChangeSets}) {
            policy(user, alone);
            change(caller, on(mine)).statusCode(403).body(containsString(START));
        }
    }

    /** An entity's id may have a dot and a slash of its own, and is all of it part of the ARN it is checked on. */
    @Test
    void anEntityWhoseIdHasASlashIsCheckedOnItsOwnArn() {
        String entities = "arn:aws:aws-marketplace:us-east-1:" + ACCOUNT + ":AWSMarketplace/SaaSProduct/";
        String name = uniqueName("prod");
        String change = on(entities + name).replace(name, name + "/a.1");
        String user = uniqueName("marketplace-slash");
        String caller = user(user);
        String onChangeSets = statement("Allow", START, CHANGE_SETS);

        for (String other : new String[] {name, name + "/a", "a.1", name + "/a.1/x"}) {
            policy(user, statement("Allow", START, entities + other) + "," + onChangeSets);
            change(caller, change).statusCode(403).body(containsString(START));
        }
        policy(user, statement("Allow", START, entities + name + "/a.1") + "," + onChangeSets);
        change(caller, change).statusCode(404).body(containsString("Requested entity '" + name + "/a.1' does not exist."));
        policy(user, statement("Allow", "*", "*") + "," + statement("Deny", "aws-marketplace:*", entities + name + "/a.1"));
        change(caller, change).statusCode(403);
    }

    /** A change that makes an entity names none yet, so it is checked on every entity of the type it gives. */
    @Test
    void aChangeMakingAnEntityIsCheckedOnEveryOneOfItsType() {
        String user = uniqueName("marketplace-new");
        String caller = user(user);
        String entities = "arn:aws:aws-marketplace:us-east-1:" + ACCOUNT + ":AWSMarketplace/";

        policy(user, statement("Allow", START, entities + "SaaSProduct/*") + "," + statement("Allow", START, CHANGE_SETS));
        change(caller, NEW).statusCode(200);
        change(caller, NEW.replace("SaaSProduct", "AmiProduct")).statusCode(403);
        // A later change of the request names what this one makes by its name.
        String named = NEW.replace("{\"ChangeType\"", "{\"ChangeName\":\"CreateProductChange\",\"ChangeType\"");
        String later = on(entities + "SaaSProduct/$CreateProductChange.Entity.Identifier");
        change(caller, named, later).statusCode(200);
        change(caller, named, later.replace("SaaSProduct", "AmiProduct")).statusCode(403);

        policy(user, statement("Allow", START, entities + "SaaSProduct/prod-one") + ","
                + statement("Allow", START, CHANGE_SETS));
        change(caller, NEW).statusCode(403);
        change(caller, named, later).statusCode(403);
    }

    /** Each change is checked on its own entity with its own type, and the change set with the type of every change. */
    @Test
    void aChangeIsCheckedOnItsOwnEntityWithItsOwnType() {
        String stored = entity();
        String user = uniqueName("marketplace-each");
        String caller = user(user);
        String offers = "arn:aws:aws-marketplace:us-east-1:" + ACCOUNT + ":AWSMarketplace/Offer/*";
        String offer = "{\"ChangeType\":\"CreateOffer\",\"Entity\":{\"Type\":\"Offer@1.0\"},\"DetailsDocument\":{}}";
        String both = allowOf(stored, "UpdateInformation") + "," + allowOf(offers, "CreateOffer");

        policy(user, both + "," + statement("Allow", START, CHANGE_SETS));
        change(caller, on(stored), offer).statusCode(200);
        change(caller, offer, on(stored)).statusCode(200);
        change(caller, on(stored).replace("UpdateInformation", "AddDimensions"), offer).statusCode(403);
        change(caller, offer, on(stored), on(stored).replace("UpdateInformation", "AddDimensions")).statusCode(403);

        policy(user, both + "," + allowOf(CHANGE_SETS, "UpdateInformation"));
        change(caller, on(stored)).statusCode(200);
        change(caller, on(stored), offer).statusCode(403);
        change(caller, offer, on(stored)).statusCode(403);
    }

    /**
     * The guide's policy for creating "entities and change sets only with tags": its condition on the resource's tag
     * holds for the change set and for an entity the request makes with the tags it gives each, and for an entity that
     * is there already with that entity's own.
     */
    @Test
    void aResourceTagConditionComparesTheTagsARequestGivesWhatItMakes() {
        String user = uniqueName("marketplace-tags");
        String caller = user(user);
        policy(user, "{\"Effect\":\"Allow\",\"Action\":[\"" + START + "\",\"aws-marketplace:TagResource\"],"
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/product-team\":\"team-xyz\"}}}");
        String product = tagged(NEW, "team-xyz");

        String made = tagged(caller, "team-xyz", product).statusCode(200).extract().path("ChangeSetId");
        tagged(caller, "team-other", product).statusCode(403);
        tagged(caller, "team-xyz", tagged(NEW, "team-other")).statusCode(403);
        tagged(caller, "team-xyz", NEW).statusCode(403);
        tagged(caller, "team-xyz", product, NEW.replace("SaaSProduct", "AmiProduct")).statusCode(403);
        change(caller, product).statusCode(403);

        String own = as(ACCOUNT).get("/DescribeChangeSet?catalog=AWSMarketplace&changeSetId=" + made).then()
                .statusCode(200).extract().path("ChangeSet[0].EntityArn");
        tagged(caller, "team-xyz", on(own)).statusCode(200);
        change(caller, on(own)).statusCode(403);
        tagged(caller, "team-xyz", on(entity())).statusCode(403);

        policy(user, statement("Allow", START, "*") + "," + statement("Allow", "aws-marketplace:TagResource", "*")
                + ",{\"Effect\":\"Deny\",\"Action\":\"" + START + "\",\"Resource\":\"*\",\"Condition\":{\"StringEquals\":"
                + "{\"aws:ResourceTag/product-team\":\"team-other\"}}}");
        tagged(caller, "team-xyz", product).statusCode(200);
        tagged(caller, "team-xyz", tagged(NEW, "team-other")).statusCode(403);
        tagged(caller, "team-other", product).statusCode(403);
    }

    /**
     * A change set or an entity gets no tags sent under a name the operation does not read, so a grant for requests
     * with a tag, or for what has it, does not let either be made without.
     */
    @ParameterizedTest
    @ValueSource(strings = {"aws:RequestTag", "aws:ResourceTag"})
    void tagsUnderANameThatIsNotReadDoNotMeetAConditionOnATag(String key) {
        String user = uniqueName("marketplace-names");
        String caller = user(user);
        policy(user, "{\"Effect\":\"Allow\",\"Action\":[\"" + START + "\",\"aws-marketplace:TagResource\"],"
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"" + key + "/product-team\":\"team-xyz\"}}}");
        String sent = "{\"Catalog\":\"AWSMarketplace\",\"ChangeSetTags\":[{\"Key\":\"product-team\","
                + "\"Value\":\"team-xyz\"}],\"ChangeSet\":[" + tagged(NEW, "team-xyz") + "]}";

        as(caller).body(sent).post("/StartChangeSet").then().statusCode(200);
        as(caller).body(sent.replace("ChangeSetTags", "changeSetTags")).post("/StartChangeSet").then().statusCode(403)
                .body(containsString(START));
        as(caller).body(sent.replace("ChangeSetTags", "changeSetTags").replace("EntityTags", "entityTags"))
                .post("/StartChangeSet").then().statusCode(403).body(containsString(START));
    }

    /** An entity it makes without the tag is refused where the condition is on the resource's own. */
    @Test
    void anEntitysTagsUnderANameThatIsNotReadAreNotItsOwn() {
        String user = uniqueName("marketplace-entity-name");
        String caller = user(user);
        policy(user, "{\"Effect\":\"Allow\",\"Action\":[\"" + START + "\",\"aws-marketplace:TagResource\"],"
                + "\"Resource\":\"*\",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/product-team\":\"team-xyz\"}}}");

        tagged(caller, "team-xyz", tagged(NEW, "team-xyz")).statusCode(200);
        tagged(caller, "team-xyz", tagged(NEW, "team-xyz").replace("EntityTags", "entityTags")).statusCode(403)
                .body(containsString(START));
    }

    /** The tags a change gives an entity need the tagging action on that entity, those of the change set on it. */
    @Test
    void theTagsOfAnEntityNeedTheTaggingActionOnIt() {
        String user = uniqueName("marketplace-tagging");
        String caller = user(user);
        String entities = "arn:aws:aws-marketplace:us-east-1:" + ACCOUNT + ":AWSMarketplace/";
        String start = statement("Allow", START, "*") + ",";
        String product = tagged(NEW, "team-xyz");
        String ami = NEW.replace("SaaSProduct", "AmiProduct");

        policy(user, start + statement("Allow", "aws-marketplace:TagResource", CHANGE_SETS));
        tagged(caller, "team-xyz", NEW).statusCode(200);
        change(caller, product).statusCode(403).body(containsString("aws-marketplace:TagResource"));
        policy(user, start + statement("Allow", "aws-marketplace:TagResource", entities + "SaaSProduct/*"));
        change(caller, product).statusCode(200);
        change(caller, product, ami).statusCode(200);
        change(caller, product, tagged(ami, "team-xyz")).statusCode(403);
        tagged(caller, "team-xyz", product).statusCode(403);
    }

    /** The tags a job gives a deployment configuration need the tagging action on it, beside the job's own action. */
    @Test
    void theTagsOfADeploymentConfigurationNeedTheTaggingActionOnIt() {
        String user = uniqueName("marketplace-deploy");
        String caller = user(user);
        String product = uniqueName("prod");
        String configuration = "arn:aws:aws-marketplace:us-east-1:" + ACCOUNT + ":DeploymentConfiguration:catalogs/"
                + "AWSMarketplace/products/" + product + "/delivery-options/data-as-a-service";
        String start = statement("Allow", "aws-marketplace:StartDeploymentConfigurationJob", configuration);
        String tags = ",\"tags\":{\"product-team\":\"team-xyz\"}";

        policy(user, start);
        publish(caller, product, tags).statusCode(403).body(containsString("aws-marketplace:TagResource"));
        policy(user, start + "," + statement("Allow", "aws-marketplace:TagResource",
                configuration.replace(product, "prod-other")));
        publish(caller, product, tags).statusCode(403).body(containsString("aws-marketplace:TagResource"));
        policy(user, start + "," + statement("Allow", "aws-marketplace:TagResource", configuration));
        publish(caller, product, tags).statusCode(200);
        policy(user, start);
        publish(caller, product, "").statusCode(200);
    }

    private ValidatableResponse publish(String principal, String product, String members) {
        String configuration = "{\"configuration\":{\"dataAsAService\":{\"fulfillmentUrl\":\"https://example.com/a\"}}";
        return as(principal).body(configuration + members + "}").post("/catalogs/AWSMarketplace/products/" + product
                + "/delivery-options/data-as-a-service/deployment-configuration/jobs").then();
    }

    private static String tagged(String change, String team) {
        return change.substring(0, change.length() - 1) + ",\"EntityTags\":[{\"Key\":\"product-team\",\"Value\":\"" + team
                + "\"}]}";
    }

    private ValidatableResponse tagged(String principal, String team, String... changes) {
        return as(principal).body("{\"Catalog\":\"AWSMarketplace\",\"ChangeSetTags\":[{\"Key\":\"product-team\",\"Value\":\""
                + team + "\"}],\"ChangeSet\":[" + String.join(",", changes) + "]}").post("/StartChangeSet").then();
    }

    private static String allowOf(String resource, String changeType) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + START + "\",\"Resource\":\"" + resource
                + "\",\"Condition\":{\"StringEquals\":{\"catalog:ChangeType\":\"" + changeType + "\"}}}";
    }

    /** An entity's type is part of its ARN, so a change giving another one than it is stored with finds no entity. */
    @Test
    void aChangeGivingAnotherTypeThanItsEntityHasFindsNone() {
        String stored = entity();
        String user = uniqueName("marketplace-type");
        String caller = user(user);

        policy(user, statement("Allow", START, "arn:aws:aws-marketplace:*:*:AWSMarketplace/AmiProduct/*") + ","
                + statement("Allow", START, CHANGE_SETS));
        change(caller, on(stored)).statusCode(403);
        change(caller, on(stored).replace("SaaSProduct", "AmiProduct")).statusCode(404)
                .body(containsString("ResourceNotFoundException"));
    }

    /** A change of the entity {@code arn} names, by its type with a version and its id. */
    private static String on(String arn) {
        return "{\"ChangeType\":\"UpdateInformation\",\"Entity\":{\"Type\":\"SaaSProduct@1.0\",\"Identifier\":\""
                + id(arn) + "\"},\"DetailsDocument\":{}}";
    }

    private ValidatableResponse change(String principal, String... changes) {
        return as(principal).body("{\"Catalog\":\"AWSMarketplace\",\"ChangeSet\":[" + String.join(",", changes) + "]}")
                .post("/StartChangeSet").then();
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
                 "Entity":{"Type":"SaaSProduct@1.0"},"DetailsDocument":{}}]}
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
