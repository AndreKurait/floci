package io.floci.aws.services.marketplace;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarketplaceServiceTest {
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final InMemoryStorage<String, JsonNode> entityEntries = new InMemoryStorage<>();
    private final InMemoryStorage<String, JsonNode> tagEntries = new InMemoryStorage<>();
    private final AccountAwareStorageBackend<JsonNode> policies = AccountAwareStorageBackend.inMemory("000000000000");
    private MarketplaceService service;

    @BeforeEach
    void setUp() {
        service = new MarketplaceService(
                mapper,
                new AccountAwareStorageBackend<>(entityEntries, null, "000000000000"),
                AccountAwareStorageBackend.inMemory("000000000000"),
                policies,
                new AccountAwareStorageBackend<>(tagEntries, null, "000000000000"),
                AccountAwareStorageBackend.inMemory("000000000000"),
                null,
                new MarketplaceSellerTesting(mapper, new MarketplaceIntegrationCalls(mapper,
                        AccountAwareStorageBackend.inMemory("000000000000"))));
    }

    /**
     * IAM reads the tags the catalog keeps on a change set or an entity by its ARN, in place in the ARN's account, a
     * pre-multi-account entry included and left where it is; nothing for another account or another service.
     */
    @Test
    void iamReadsTheTagsOfTheChangeSetOrEntityAnArnNamesInPlace() throws Exception {
        JsonNode started = service.startChangeSet(mapper.readTree("""
                {"Catalog":"AWSMarketplace","ChangeSet":[{"ChangeType":"CreateProduct",
                "Entity":{"Type":"SaaSProduct@1.0"},"DetailsDocument":{}}],
                "ChangeSetTags":[{"Key":"team","Value":"data"}]}
                """), "us-east-1");
        String changeSet = JsonNodes.asText(started.path("ChangeSetArn"));
        JsonNode described = service.describeChangeSet("AWSMarketplace", JsonNodes.asText(started.path("ChangeSetId")),
                "us-east-1");
        String entity = JsonNodes.asText(described.path("ChangeSet").get(0).path("EntityArn"));
        service.catalogTagResource(mapper.readTree("{\"ResourceArn\":\"" + entity
                + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"web\"}]}"), "us-east-1");

        assertEquals(Map.of("team", "data"), service.storedTags(changeSet));
        assertEquals(Map.of("team", "web"), service.storedTags(entity));

        String stored = tagEntries.keys().stream().filter(key -> key.endsWith(changeSet)).findFirst().orElseThrow();
        tagEntries.put(changeSet, tagEntries.get(stored).orElseThrow());
        tagEntries.delete(stored);
        Set<String> before = Set.copyOf(tagEntries.keys());
        assertEquals(Map.of("team", "data"), service.storedTags(changeSet));
        assertEquals(before, Set.copyOf(tagEntries.keys()));

        assertEquals(Map.of(), service.storedTags(changeSet.replace("000000000000", "111111111111")));
        assertEquals(Map.of(), service.storedTags(changeSet.replace(":aws-marketplace:", ":sqs:")));
    }

    /**
     * IAM reads the entity an ARN with its entity type open names, by its catalog and id, as the ARN the catalog minted
     * it with, in place in the ARN's account, a pre-multi-account entry included and left where it is; nothing for an
     * ARN naming its type, another account, another service or an id the account has no entity of.
     */
    @Test
    void iamReadsTheEntityAnArnWithItsTypeOpenNamesInPlace() throws Exception {
        JsonNode started = service.startChangeSet(mapper.readTree("""
                {"Catalog":"AWSMarketplace","ChangeSet":[{"ChangeType":"CreateProduct",
                "Entity":{"Type":"SaaSProduct@1.0"},"DetailsDocument":{}}]}
                """), "us-east-1");
        JsonNode described = service.describeChangeSet("AWSMarketplace", JsonNodes.asText(started.path("ChangeSetId")),
                "us-east-1");
        String entity = JsonNodes.asText(described.path("ChangeSet").get(0).path("EntityArn"));
        String id = entity.substring(entity.lastIndexOf('/') + 1);
        service.describeEntity("AWSMarketplace", id, "us-east-1");
        String open = "arn:aws:aws-marketplace:us-east-1:000000000000:AWSMarketplace/*/" + id;

        assertEquals(Optional.of(entity), service.storedEntityArn(open));

        String stored = entityEntries.keys().stream().filter(key -> key.endsWith(id)).findFirst().orElseThrow();
        entityEntries.put(id, entityEntries.get(stored).orElseThrow());
        entityEntries.delete(stored);
        Set<String> before = Set.copyOf(entityEntries.keys());
        assertEquals(Optional.of(entity), service.storedEntityArn(open));
        assertEquals(before, Set.copyOf(entityEntries.keys()));

        assertEquals(Optional.empty(), service.storedEntityArn(entity));
        assertEquals(Optional.empty(), service.storedEntityArn(open.replace("000000000000", "111111111111")));
        assertEquals(Optional.empty(), service.storedEntityArn(open.replace(":aws-marketplace:", ":sqs:")));
        assertEquals(Optional.empty(), service.storedEntityArn(open.replace(id, "prod-none")));
    }

    /**
     * Catches: a resource policy put on, read from and deleted from a change set. The resource policy calls take an
     * entity, so a change set's ARN answers as an ARN of no resource does, and nothing is stored under it. Its tags
     * still go by that ARN, which the tag calls take.
     */
    @Test
    void theResourcePolicyCallsRefuseAChangeSetArnAndTheTagCallsTakeIt() throws Exception {
        JsonNode started = service.startChangeSet(mapper.readTree("""
                {"Catalog":"AWSMarketplace","ChangeSet":[{"ChangeType":"CreateProduct",
                "Entity":{"Type":"SaaSProduct@1.0"},"DetailsDocument":{}}],
                "ChangeSetTags":[{"Key":"team","Value":"data"}]}
                """), "us-east-1");
        String changeSet = JsonNodes.asText(started.path("ChangeSetArn"));
        JsonNode described = service.describeChangeSet("AWSMarketplace", JsonNodes.asText(started.path("ChangeSetId")),
                "us-east-1");
        String entity = JsonNodes.asText(described.path("ChangeSet").get(0).path("EntityArn"));

        assertNotFound(() -> service.putResourcePolicy(putRequest(changeSet), "us-east-1"));
        assertNotFound(() -> service.getResourcePolicy(changeSet, "us-east-1"));
        assertNotFound(() -> service.deleteResourcePolicy(changeSet, "us-east-1"));
        assertEquals(Optional.empty(), service.storedResourcePolicy(changeSet));

        service.putResourcePolicy(putRequest(entity), "us-east-1");
        assertTrue(JsonNodes.asText(service.getResourcePolicy(entity, "us-east-1").path("Policy"))
                .contains("2012-10-17"));
        service.deleteResourcePolicy(entity, "us-east-1");
        assertEquals(Optional.empty(), service.storedResourcePolicy(entity));

        service.catalogTagResource(mapper.readTree("{\"ResourceArn\":\"" + changeSet
                + "\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"web\"}]}"), "us-east-1");
        assertEquals(Map.of("team", "web"), service.storedTags(changeSet));
    }

    /**
     * Catches: IAM reading a resource policy stored on a change set's ARN before the resource policy calls refused that
     * ARN. Nothing can take such a policy off any more, so IAM reads none there, and still reads an entity's.
     */
    @Test
    void iamReadsNoResourcePolicyOfAChangeSetsArnEvenOneStoredBeforeTheRefusal() throws Exception {
        JsonNode started = service.startChangeSet(mapper.readTree("""
                {"Catalog":"AWSMarketplace","ChangeSet":[{"ChangeType":"CreateProduct",
                "Entity":{"Type":"SaaSProduct@1.0"},"DetailsDocument":{}}]}
                """), "us-east-1");
        String changeSet = JsonNodes.asText(started.path("ChangeSetArn"));
        JsonNode described = service.describeChangeSet("AWSMarketplace", JsonNodes.asText(started.path("ChangeSetId")),
                "us-east-1");
        String entity = JsonNodes.asText(described.path("ChangeSet").get(0).path("EntityArn"));
        String policy = "{\"Version\":\"2012-10-17\"}";

        policies.put(changeSet, mapper.getNodeFactory().textNode(policy));
        service.putResourcePolicy(putRequest(entity), "us-east-1");

        assertEquals(Optional.empty(), service.storedResourcePolicy(changeSet));
        assertEquals(Optional.of(policy), service.storedResourcePolicy(entity));
    }

    private JsonNode putRequest(String arn) throws Exception {
        return mapper.readTree("{\"ResourceArn\":\"" + arn
                + "\",\"Policy\":\"{\\\"Version\\\":\\\"2012-10-17\\\"}\"}");
    }

    private static void assertNotFound(Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals("ResourceNotFoundException", refused.getErrorCode());
        assertEquals(404, refused.getHttpStatus());
    }

    @Test
    void startChangeSetRejectsUnsupportedRegion() throws Exception {
        JsonNode request = mapper.readTree("""
                {"Catalog":"AWSMarketplace","ChangeSet":[{"ChangeType":"CreateProduct",
                "Entity":{"Type":"SaaSProduct@1.0"},"DetailsDocument":{}}]}
                """);
        AwsException error = assertThrows(AwsException.class,
                () -> service.startChangeSet(request, "us-west-2"));
        assertEquals("ValidationException", error.getErrorCode());
    }

    @Test
    void idempotentRetryRequiresSameParameters() throws Exception {
        JsonNode first = mapper.readTree("""
                {"Catalog":"AWSMarketplace","ClientRequestToken":"token-1",
                "ChangeSet":[{"ChangeType":"CreateProduct","Entity":{"Type":"SaaSProduct@1.0"},
                "DetailsDocument":{"ProductTitle":"first"}}]}
                """);
        JsonNode different = mapper.readTree("""
                {"Catalog":"AWSMarketplace","ClientRequestToken":"token-1",
                "ChangeSet":[{"ChangeType":"CreateProduct","Entity":{"Type":"SaaSProduct@1.0"},
                "DetailsDocument":{"ProductTitle":"different"}}]}
                """);
        String firstId = service.startChangeSet(first, "us-east-1").path("ChangeSetId").asString();
        assertEquals(firstId, service.startChangeSet(first, "us-east-1").path("ChangeSetId").asString());
        assertThrows(AwsException.class, () -> service.startChangeSet(different, "us-east-1"));
    }

    @Test
    void listEntitiesAppliesIdFilterAndAwsDefaultSort() throws Exception {
        String first = createProduct("Zeta");
        String second = createProduct("Alpha");
        JsonNode filtered = mapper.readTree("""
                {"Catalog":"AWSMarketplace","EntityType":"SaaSProduct",
                "FilterList":[{"Name":"EntityId","ValueList":["%s"]}]}
                """.formatted(first));
        JsonNode response = service.listEntities(filtered, "us-east-1");
        assertEquals(1, response.path("EntitySummaryList").size());
        assertEquals(first, response.path("EntitySummaryList").get(0).path("EntityId").asString());
        assertNotEquals(first, second);
    }

    @Test
    void listChangeSetsAppliesStatusFilter() throws Exception {
        createProduct("One");
        JsonNode request = mapper.readTree("""
                {"Catalog":"AWSMarketplace","FilterList":[{"Name":"Status","ValueList":["SUCCEEDED"]}]}
                """);
        JsonNode response = service.listChangeSets(request, "us-east-1");
        assertTrue(response.path("ChangeSetSummaryList").size() >= 1);
        assertEquals("SUCCEEDED", response.path("ChangeSetSummaryList").get(0).path("Status").asString());
    }

    @Test
    void malformedChangeSetEntryReturnsValidationException() throws Exception {
        JsonNode request = mapper.readTree("{\"Catalog\":\"AWSMarketplace\",\"ChangeSet\":[\"bad\"]}");
        AwsException error = assertThrows(AwsException.class,
                () -> service.startChangeSet(request, "us-east-1"));
        assertEquals("ValidationException", error.getErrorCode());
    }

    /** An identifier is an entity's id and, past an {@code @}, a revision, so a change of one is a change of the entity. */
    @Test
    void aChangeNamingARevisionChangesTheEntity() throws Exception {
        String product = createProduct("First");
        JsonNode changeSet = applied(start(update("SaaSProduct@1.0", product + "@3", "Second")));

        assertEquals("SUCCEEDED", changeSet.path("Status").asString());
        assertEquals(product, changeSet.path("ChangeSet").get(0).path("Entity").path("Identifier").asString());
        assertEquals("Second", title(product));
        assertEquals(1, entityEntries.keys().size());
    }

    /** What a change names by an earlier change of its request is the entity that one makes, and of no other request. */
    @Test
    void aChangeNamesTheEntityAnEarlierOneOfItsRequestMakes() throws Exception {
        String named = "$CreateProductChange.Entity.Identifier";
        String made = named("CreateProductChange", create("First"));
        JsonNode changes = applied(start(made, update("SaaSProduct@1.0", named, "Second"))).path("ChangeSet");

        String product = changes.get(0).path("Entity").path("Identifier").asString();
        assertTrue(product.startsWith("prod-"), product);
        assertEquals(product, changes.get(1).path("Entity").path("Identifier").asString());
        assertEquals("Second", title(product));
        assertEquals(1, entityEntries.keys().size());

        assertEquals("ResourceNotFoundException", assertThrows(AwsException.class,
                () -> start(made, update("AmiProduct@1.0", named, "Third"))).getErrorCode());
        String third = update("SaaSProduct@1.0", named, "Third");
        String ofStored = named("CreateProductChange", update("SaaSProduct@1.0", product, "Third"));
        for (String[] unmade : new String[][] {{third}, {third, made}, {ofStored, third}}) {
            assertEquals("ValidationException",
                    assertThrows(AwsException.class, () -> start(unmade)).getErrorCode());
        }
        assertEquals("Second", title(product));
    }

    /** The tags a change gives the entity it makes are the entity's, and one changed later keeps its own. */
    @Test
    void anEntityHasTheTagsTheChangeMakingItGives() throws Exception {
        String tags = ",\"EntityTags\":[{\"Key\":\"team\",\"Value\":\"new\"},{\"Key\":\"empty\",\"Value\":\"\"}]}";
        String create = create("First");
        JsonNode change = applied(start(create.substring(0, create.length() - 1) + tags)).path("ChangeSet").get(0);
        String arn = change.path("EntityArn").asString();
        assertFalse(change.toString().contains("EntityTags"), change.toString());
        JsonNode expected = mapper.readTree("[{\"Key\":\"team\",\"Value\":\"new\"},{\"Key\":\"empty\",\"Value\":\"\"}]");
        assertEquals(expected, tagsOf(arn));

        String later = update("SaaSProduct@1.0", change.path("Entity").path("Identifier").asString(), "Second");
        applied(start(later.substring(0, later.length() - 1) + tags.replace("new", "other")));
        assertEquals(expected, tagsOf(arn));

        for (String invalid : new String[] {tags.replace("empty", "team"), tags.replace("\"Value\":\"new\"", "\"V\":1"),
                ",\"EntityTags\":{\"team\":\"new\"}}"}) {
            assertEquals("ValidationException", assertThrows(AwsException.class,
                    () -> start(create.substring(0, create.length() - 1) + invalid)).getErrorCode());
        }
    }

    /** A change of a product's dimensions makes the entity where it names none, so the entity has its tags too. */
    @Test
    void anEntityMadeByAChangeOfDimensionsHasItsTags() throws Exception {
        JsonNode change = applied(start("{\"ChangeType\":\"AddDimensions\",\"Entity\":{\"Type\":\"SaaSProduct@1.0\"},"
                + "\"DetailsDocument\":[{\"Key\":\"seats\",\"Types\":[\"Entitled\"]}],"
                + "\"EntityTags\":[{\"Key\":\"team\",\"Value\":\"new\"}]}")).path("ChangeSet").get(0);

        assertEquals(mapper.readTree("[{\"Key\":\"team\",\"Value\":\"new\"}]"),
                tagsOf(change.path("EntityArn").asString()));
    }

    private JsonNode tagsOf(String arn) throws Exception {
        return service.catalogListTags(mapper.createObjectNode().put("ResourceArn", arn), "us-east-1").path("Tags");
    }

    /** The type a change gives is part of the ARN of its entity, so another one than the stored entity's finds none. */
    @Test
    void aChangeGivingAnotherTypeThanTheStoredEntitysFindsNone() throws Exception {
        String product = createProduct("First");
        for (String[] changes : new String[][] {{update("AmiProduct@1.0", product, "Second")},
                {update("AmiProduct@1.0", product + "@3", "Second")},
                {update("SaaSProduct@1.0", product, "Second"), update("AmiProduct@1.0", product, "Third")},
                {update("AmiProduct@1.0", "prod-new", "Second"), update("SaaSProduct@1.0", "prod-new", "Third")}}) {
            assertEquals("ResourceNotFoundException",
                    assertThrows(AwsException.class, () -> start(changes)).getErrorCode());
        }
        assertEquals("First", title(product));
        for (String invalid : List.of("SaaSProduct/other", "@1.0")) {
            assertEquals("ValidationException", assertThrows(AwsException.class,
                    () -> start(update(invalid, product, "Second"))).getErrorCode());
        }
    }

    /** AWS refuses an identifier of another form with the pattern it is to match, which takes a dot and a slash. */
    @Test
    void anIdentifierIsOfTheFormAwsGives() throws Exception {
        for (String id : List.of("prod-1.2/a", "abc", "9-9")) {
            store(id);
            applied(start(update("SaaSProduct@1.0", id + "@12", "Named")));
            assertEquals("Named", title(id));
            String arn = "arn:aws:aws-marketplace:us-east-1:000000000000:AWSMarketplace/";
            assertEquals(Optional.of(arn + "SaaSProduct/" + id), service.storedEntityArn(arn + "*/" + id));
        }
        for (String id : List.of("bad#identifier", "", "@1", "ab", "-abc", "abc/", "a_c", "abc@", "abc@x", "*",
                "prod-*", "$Create1.Entity.Identifier", "$Create.Entity.Type")) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> start(update("SaaSProduct@1.0", id, "Second")));
            assertEquals("ValidationException", refused.getErrorCode());
            assertEquals("[Requested entity identifier '" + id + "' is invalid. It should match with "
                    + "(^[a-zA-Z0-9][.a-zA-Z0-9/-]+[a-zA-Z0-9](@\\d+)?$)|(^\\$[a-zA-Z]{1,72}\\.Entity\\.Identifier$).]",
                    refused.getMessage());
        }
        assertEquals("ValidationException", assertThrows(AwsException.class,
                () -> start(update("SaaSProduct@1.0", "a".repeat(256), "Second"))).getErrorCode());
        assertEquals(3, entityEntries.keys().size());
    }

    /** AWS changes no entity that is not there, whatever else the request changes, and starts no change set. */
    @Test
    void aChangeOfAnEntityThatIsNotThereFindsNone() throws Exception {
        String product = createProduct("First");
        JsonNode every = mapper.readTree("{\"Catalog\":\"AWSMarketplace\"}");
        int before = service.listChangeSets(every, "us-east-1").path("ChangeSetSummaryList").size();
        for (String[] changes : new String[][] {{update("SaaSProduct@1.0", "prod-none@1", "Second")},
                {update("SaaSProduct@1.0", product, "Second"), update("SaaSProduct@1.0", "prod-none", "Third")}}) {
            AwsException refused = assertThrows(AwsException.class, () -> start(changes));
            assertEquals("ResourceNotFoundException", refused.getErrorCode());
            assertEquals("Requested entity 'prod-none' does not exist.", refused.getMessage());
        }
        assertEquals(before, service.listChangeSets(every, "us-east-1").path("ChangeSetSummaryList").size());
        assertEquals("First", title(product));
        assertEquals(1, entityEntries.keys().size());
    }

    /** A change set one of whose entities has another type than when it was started fails and changes nothing. */
    @Test
    void aChangeSetFailsWhoseEntityHasAnotherTypeThanWhenItStarted() throws Exception {
        String other = createProduct("First other");
        String product = createProduct("First");
        String started = start(update("SaaSProduct@1.0", other, "Second"),
                update("SaaSProduct@1.0", product, "Second"));
        String key = entityEntries.keys().stream().filter(entry -> entry.endsWith(product)).findFirst().orElseThrow();
        entityEntries.put(key, mapper.readTree(entityEntries.get(key).orElseThrow().toString()
                .replace("SaaSProduct", "AmiProduct")));

        JsonNode failed = applied(started);
        assertEquals("FAILED", failed.path("Status").asString());
        assertEquals("CLIENT_ERROR", failed.path("FailureCode").asString());
        assertEquals("First other", title(other));
        assertEquals("First", title(product));
    }

    /** Stores a product under an id of another form than the service makes. */
    private void store(String id) throws Exception {
        String product = createProduct("First");
        String key = entityEntries.keys().stream().filter(entry -> entry.endsWith(product)).findFirst().orElseThrow();
        JsonNode entity = mapper.readTree(entityEntries.get(key).orElseThrow().toString().replace(product, id));
        entityEntries.delete(key);
        entityEntries.put(key.replace(product, id), entity);
    }

    private static String update(String type, String identifier, String title) {
        return "{\"ChangeType\":\"UpdateInformation\",\"Entity\":{\"Type\":\"" + type + "\",\"Identifier\":\""
                + identifier + "\"},\"DetailsDocument\":{\"ProductTitle\":\"" + title + "\"}}";
    }

    /** A change making a product, whose entity has no identifier yet. */
    private static String create(String title) {
        return update("SaaSProduct@1.0", "", title).replace(",\"Identifier\":\"\"", "")
                .replace("UpdateInformation", "CreateProduct");
    }

    private static String named(String name, String change) {
        return change.replace("{\"ChangeType\"", "{\"ChangeName\":\"" + name + "\",\"ChangeType\"");
    }

    private String start(String... changes) {
        return service.startChangeSet(mapper.readTree("{\"Catalog\":\"AWSMarketplace\",\"ChangeSet\":["
                + String.join(",", changes) + "]}"), "us-east-1").path("ChangeSetId").asString();
    }

    private JsonNode applied(String changeSet) {
        return service.describeChangeSet("AWSMarketplace", changeSet, "us-east-1");
    }

    private String title(String product) {
        return service.describeEntity("AWSMarketplace", product, "us-east-1").path("DetailsDocument")
                .path("ProductTitle").asString();
    }

    private String createProduct(String title) throws Exception {
        JsonNode request = mapper.readTree("""
                {"Catalog":"AWSMarketplace","ChangeSet":[{"ChangeType":"CreateProduct",
                "Entity":{"Type":"SaaSProduct@1.0"},
                "DetailsDocument":{"ProductTitle":"%s"}}]}
                """.formatted(title));
        String changeSetId = service.startChangeSet(request, "us-east-1").path("ChangeSetId").asString();
        return service.describeChangeSet("AWSMarketplace", changeSetId, "us-east-1")
                .path("ChangeSet").get(0).path("Entity").path("Identifier").asString();
    }
}
