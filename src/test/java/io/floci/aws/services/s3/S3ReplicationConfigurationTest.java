package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.s3.S3ReplicationConfiguration.Rule;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which rules of a replication configuration an object, a delete marker or a later change matches. */
class S3ReplicationConfigurationTest {

    private static final String NO_MARKERS =
            "<DeleteMarkerReplication><Status>Disabled</Status></DeleteMarkerReplication>";
    private static final String MARKERS =
            "<DeleteMarkerReplication><Status>Enabled</Status></DeleteMarkerReplication>";
    private static final String PROD = "<Tag><Key>env</Key><Value>prod</Value></Tag>";
    private static final String BLUE = "<Tag><Key>team</Key><Value>blue</Value></Tag>";

    @Test
    void aFilterMatchesThePrefixAndEveryTag() {
        S3ReplicationConfiguration rules = configuration(
                rule("r", "<Filter><And><Prefix>data/</Prefix>" + PROD + BLUE + "</And></Filter>" + NO_MARKERS, "a"));

        assertEquals(List.of("r"), ids(rules.rulesFor(object("data/1", Map.of("env", "prod", "team", "blue")))));
        assertEquals(List.of(), ids(rules.rulesFor(object("data/1", Map.of("env", "prod")))));
        assertEquals(List.of(), ids(rules.rulesFor(object("data/1", Map.of("env", "prod", "team", "red")))));
        assertEquals(List.of(), ids(rules.rulesFor(object("logs/1", Map.of("env", "prod", "team", "blue")))));
    }

    @Test
    void anEmptyFilterAndARuleWithoutOneMatchEveryObject() {
        assertEquals(List.of("r"), ids(configuration(rule("r", "<Filter/>" + NO_MARKERS, "a"))
                .rulesFor(object("any", Map.of()))));
        assertEquals(List.of("r"), ids(configuration(rule("r", "", "a")).rulesFor(object("any", Map.of()))));
        assertEquals(List.of(), ids(configuration(rule("r", "<Prefix>x/</Prefix>", "a"))
                .rulesFor(object("any", Map.of()))));
    }

    @Test
    void aDisabledRuleMatchesNothing() {
        assertEquals(List.of(), ids(configuration(rule("r", "", "a").replace("Enabled", "Disabled"))
                .rulesFor(object("any", Map.of()))));
    }

    @Test
    void anExcludedObjectIsLeftToAnotherRuleOfTheDestination() {
        String excluding = "<Filter><And><Prefix>data/</Prefix><Not><Or><Prefix>data/tmp/</Prefix>"
                + PROD + "</Or></Not></And></Filter><Priority>9</Priority>" + NO_MARKERS;
        S3ReplicationConfiguration rules = configuration(rule("high", excluding, "a"),
                rule("low", "<Filter><Prefix>data/tmp/</Prefix></Filter><Priority>1</Priority>" + NO_MARKERS, "a"));

        assertEquals(List.of("high"), ids(rules.rulesFor(object("data/1", Map.of()))));
        assertEquals(List.of("low"), ids(rules.rulesFor(object("data/tmp/1", Map.of()))));
        assertEquals(List.of(), ids(rules.rulesFor(object("data/1", Map.of("env", "prod")))));
        assertEquals(List.of("not"), ids(configuration(
                rule("not", "<Filter><Not><Prefix>logs/</Prefix></Not></Filter>" + NO_MARKERS, "a"))
                .rulesFor(object("data/1", Map.of()))));
    }

    @Test
    void theHighestPriorityDecidesForEachDestination() {
        String all = "<Filter/>" + NO_MARKERS;
        S3ReplicationConfiguration rules = configuration(rule("a1", all + "<Priority>1</Priority>", "a"),
                rule("b3", all + "<Priority>3</Priority>", "b"), rule("a2", all + "<Priority>2</Priority>", "a"));

        assertEquals(List.of("a2", "b3"), ids(rules.rulesFor(object("any", Map.of()))));
    }

    @Test
    void aKmsEncryptedObjectNeedsARuleThatSelectsIt() {
        String selecting = "<SourceSelectionCriteria><SseKmsEncryptedObjects><Status>Enabled</Status>"
                + "</SseKmsEncryptedObjects></SourceSelectionCriteria>";
        S3Object encrypted = object("any", Map.of());
        encrypted.setServerSideEncryption("aws:kms");

        assertEquals(List.of(), ids(configuration(rule("r", "", "a")).rulesFor(encrypted)));
        assertEquals(List.of("r"), ids(configuration(rule("r", selecting, "a")).rulesFor(encrypted)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"GLACIER", "DEEP_ARCHIVE"})
    void anArchivedObjectIsNotReplicated(String storageClass) {
        S3Object archived = object("any", Map.of());
        archived.setStorageClass(storageClass);

        assertEquals(List.of(), ids(configuration(rule("r", "", "a")).rulesFor(archived)));
    }

    @Test
    void aDeleteMarkerIsReplicatedWhereItsRuleSaysSo() {
        // A rule of the first schema, which has no filter, replicates them without being asked to.
        assertEquals(List.of("r"), markers(rule("r", "<Prefix>data/</Prefix>", "a")));
        assertEquals(List.of("r"), markers(rule("r", "<Filter/>" + MARKERS, "a")));
        assertEquals(List.of(), markers(rule("r", "<Filter/>" + NO_MARKERS, "a")));
        assertEquals(List.of(), markers(rule("r", "<Prefix>logs/</Prefix>", "a")));
        assertEquals(List.of(), markers(rule("r", "<Filter>" + PROD + "</Filter>" + MARKERS, "a")));
        assertEquals(List.of(), markers(rule("r", "<Filter><Not>" + PROD + "</Not></Filter>" + MARKERS, "a")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<Filter><Prefix>a</Prefix><Tag><Key>k</Key><Value>v</Value></Tag></Filter>",
            "<Filter><Or><Prefix>a</Prefix></Or></Filter>",
            "<Filter><Not/></Filter>",
            "<Filter><Not><Prefix>a</Prefix><Prefix>b</Prefix></Not></Filter>",
            "<Filter><Tag><Key>k</Key></Tag></Filter>",
            "<Priority>first</Priority>",
            "<DeleteMarkerReplication><Status>On</Status></DeleteMarkerReplication>"})
    void aRuleOutsideTheSchemaIsMalformed(String elements) {
        String document = document(rule("r", elements, "a"));

        assertEquals("MalformedXML", assertThrows(AwsException.class,
                () -> S3ReplicationConfiguration.parse(document)).getErrorCode());
        // One stored before it was refused replicates nothing, and does not fail the write of an object.
        assertTrue(S3ReplicationConfiguration.stored(document).rules().isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<Filter/>",
            "<Filter><Tag><Key>k</Key><Value>v</Value></Tag></Filter>" + MARKERS,
            "<SourceSelectionCriteria><SseKmsEncryptedObjects><Status>Enabled</Status></SseKmsEncryptedObjects>"
                    + "</SourceSelectionCriteria>"})
    void aCombinationTheUserGuideDoesNotAllowIsRefused(String elements) {
        S3ReplicationConfiguration rules = configuration(rule("r", elements, "a"));

        assertEquals("InvalidRequest", assertThrows(AwsException.class, rules::requireAllowed).getErrorCode());
    }

    @Test
    void aRuleGivesItsDestinationsSettings() {
        S3ReplicationConfiguration rules = configuration("<Rule><Status>Enabled</Status><SourceSelectionCriteria>"
                + "<SseKmsEncryptedObjects><Status>Enabled</Status></SseKmsEncryptedObjects>"
                + "</SourceSelectionCriteria><Destination><Bucket>arn:aws:s3:::d</Bucket>"
                + "<Account>111122223333</Account><StorageClass>STANDARD_IA</StorageClass>"
                + "<AccessControlTranslation><Owner>Destination</Owner></AccessControlTranslation>"
                + "<EncryptionConfiguration><UseSourceMultiRegionKey><Status>Enabled</Status></UseSourceMultiRegionKey>"
                + "</EncryptionConfiguration></Destination></Rule>");

        assertDoesNotThrow(rules::requireAllowed);
        assertEquals(new S3ReplicationConfiguration.Destination("arn:aws:s3:::d", "111122223333", "STANDARD_IA",
                true, null, true), rules.rules().getFirst().destination());
    }

    private static List<String> markers(String rule) {
        return ids(configuration(rule).rulesForDeleteMarker("data/1"));
    }

    private static List<String> ids(List<Rule> rules) {
        return rules.stream().map(Rule::id).toList();
    }

    private static S3Object object(String key, Map<String, String> tags) {
        S3Object object = new S3Object();
        object.setKey(key);
        object.setTags(new HashMap<>(tags));
        return object;
    }

    private static String rule(String id, String elements, String destination) {
        return "<Rule><ID>" + id + "</ID><Status>Enabled</Status>" + elements
                + "<Destination><Bucket>arn:aws:s3:::" + destination + "</Bucket></Destination></Rule>";
    }

    private static S3ReplicationConfiguration configuration(String... rules) {
        return S3ReplicationConfiguration.parse(document(rules));
    }

    private static String document(String... rules) {
        return "<ReplicationConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Role>"
                + "arn:aws:iam::111122223333:role/replication</Role>" + String.join("", rules)
                + "</ReplicationConfiguration>";
    }
}
