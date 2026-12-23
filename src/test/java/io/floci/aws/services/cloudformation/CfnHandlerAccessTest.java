package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Need;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.Work;
import io.floci.aws.services.wafv2.WafV2Service;
import io.floci.aws.services.wafv2.WafV2StoredResourceArns;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeSet;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** What a stack operation needs of a resource's handler, decided over the generated tables. */
class CfnHandlerAccessTest {

    private static final String REGION = "us-east-1";
    private static final String TABLE_BUCKET = "AWS::S3Tables::TableBucket";
    private static final String NAMESPACE = "AWS::S3Tables::Namespace";
    private static final String WEB_ACL = "AWS::WAFv2::WebACL";
    private static final String BUCKET = "arn:aws:s3tables:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":bucket/";
    private static final String ACL = "arn:aws:wafv2:us-east-1:" + CfnResourceAccesses.ACCOUNT + ":regional/webacl/";

    @Test
    void aCreateNeedsTheActionThatMakesTheResource() {
        AwsException refused = assertRefused(() -> create(statement("Allow", "s3tables:PutTableBucketEncryption"),
                TABLE_BUCKET, "{\"TableBucketName\": \"sales\"}"));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getMessage().contains("is not authorized to perform: s3tables:CreateTableBucket"),
                refused.getMessage());
        assertDoesNotThrow(() -> create(statement("Allow", "s3tables:CreateTableBucket"), TABLE_BUCKET,
                "{\"TableBucketName\": \"sales\"}"));
    }

    @Test
    void aPolicyOnAnotherResourceThanTheTemplateNamesAllowsNothing() {
        String namespace = "{\"TableBucketARN\": \"" + BUCKET + "sales\", \"Namespace\": \"eu\"}";

        assertDoesNotThrow(() -> create(on("Allow", "s3tables:CreateNamespace", BUCKET + "sales"), NAMESPACE,
                namespace));
        assertRefused(() -> create(on("Allow", "s3tables:CreateNamespace", BUCKET + "other"), NAMESPACE, namespace));
    }

    /** The ARN the stack holds of a resource decides, and where it holds none nothing is refused for it. */
    @ParameterizedTest
    @CsvSource({"portal/*, true", "portal/a1b2, true", "portal/c3d4, false", "other/*, false"})
    void aDeleteIsDecidedOnTheArnTheStackHolds(String resource, boolean allowed) {
        CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                on("Allow", "wafv2:DeleteWebACL", ACL + resource)),
                new WafV2StoredResourceArns(mock(WafV2Service.class))));

        Optional<String> refusal = access.refusal(WEB_ACL, Work.DELETE, "portal|a1b2|REGIONAL",
                Map.of("Arn", ACL + "portal/a1b2"), REGION);

        assertEquals(allowed, refusal.isEmpty(), refusal::toString);
        assertEquals(Optional.empty(),
                access.refusal(WEB_ACL, Work.DELETE, "portal", Map.of(), REGION));
    }

    /** The policies the AWS WAF guide gives: only the web ACL is named, and an API's own action lets it go. */
    @Test
    void anAssociationNeedsWhatTheGuidesPoliciesGive() {
        String stage = "arn:aws:apigateway:us-east-1::/restapis/a1/stages/prod";
        String association = "AWS::WAFv2::WebACLAssociation";
        String properties = "{\"ResourceArn\": \"" + stage + "\", \"WebACLArn\": \"" + ACL + "portal/a1b2\"}";

        assertDoesNotThrow(() -> create(on("Allow", "wafv2:AssociateWebACL", ACL + "*/*"), association, properties));
        assertRefused(() -> create(on("Allow", "wafv2:AssociateWebACL", ACL + "other/*"), association, properties));
        assertRefused(() -> create(statement("Allow", "apigateway:SetWebACL"), association, properties));
        CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                on("Allow", "apigateway:SetWebACL", "arn:aws:apigateway:*::/restapis/*/stages/*"))));
        assertEquals(Optional.empty(), access.refusal(association, Work.DELETE, stage + "|" + ACL + "portal/a1b2",
                Map.of(), REGION));
    }

    /** Some types' physical IDs are not the identifier their schema names, which says nothing of the resource. */
    @Test
    void aPhysicalIdThatIsNotTheIdentifierLeavesTheResourceOpen() {
        CfnHandlerAccess access = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                on("Allow", "wafv2:DeleteLoggingConfiguration", ACL + "portal/a1b2"))));

        assertEquals(Optional.empty(),
                access.refusal("AWS::WAFv2::LoggingConfiguration", Work.DELETE, "portal", Map.of(), REGION));
        assertTrue(access.refusal("AWS::WAFv2::LoggingConfiguration", Work.DELETE, ACL + "other/c3d4", Map.of(),
                REGION).isPresent());
    }

    @Test
    void aTagTheTemplateGivesIsKnownAndOneItDoesNotGiveIsOpen() {
        String allow = """
                {"Effect": "Allow", "Action": "wafv2:CreateIPSet", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:RequestTag/team": "red"}}}""";

        assertDoesNotThrow(() -> create(allow, "AWS::WAFv2::IPSet", ipSet("red")));
        assertRefused(() -> create(allow, "AWS::WAFv2::IPSet", ipSet("blue")));
        assertDoesNotThrow(() -> create(allow, "AWS::WAFv2::IPSet", "{\"Scope\": \"REGIONAL\"}"));
    }

    @Test
    void aDenyOnWhatIsNotKnownDoesNotRefuseAndOneOnWhatIsDoes() {
        String all = statement("Allow", "*");
        String deny = """
                {"Effect": "Deny", "Action": "wafv2:CreateIPSet", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:RequestTag/team": "blue"}}}""";

        assertRefused(() -> create(all + "," + deny, "AWS::WAFv2::IPSet", ipSet("blue")));
        assertDoesNotThrow(() -> create(all + "," + deny, "AWS::WAFv2::IPSet", "{\"Scope\": \"REGIONAL\"}"));
        assertDoesNotThrow(() -> change(all + "," + on("Deny", "s3tables:*", BUCKET + "other"), Work.UPDATE));
        assertRefused(() -> change(all + "," + on("Deny", "s3tables:*", BUCKET + "sales"), Work.UPDATE));
    }

    /** A schema does not say which of the actions a change makes, so a role that may make one is let through. */
    @Test
    void anUpdateNeedsOneOfTheActionsItsHandlerMayNeed() {
        assertDoesNotThrow(() -> change(statement("Allow", "s3tables:DeleteTableBucketReplication"), Work.UPDATE));
        AwsException refused = assertRefused(() -> change(statement("Allow", "s3tables:DeleteTableBucket"),
                Work.UPDATE));
        assertTrue(refused.getMessage().contains(" At least one of these is needed: "), refused.getMessage());
        assertTrue(refused.getMessage().contains("s3tables:PutTableBucketEncryption"), refused.getMessage());
        assertRefused(() -> change(statement("Allow", "s3tables:DeleteTableBucketReplication"), Work.TAG));
        assertDoesNotThrow(() -> change(statement("Allow", "s3tables:TagResource"), Work.TAG));
    }

    /** Nothing here reads a stored resource's tags, so a condition on one decides nothing. */
    @Test
    void aTagOfAResourceNothingHoldsIsOpen() {
        assertDoesNotThrow(() -> change("""
                {"Effect": "Allow", "Action": "s3tables:*", "Resource": "*",
                 "Condition": {"StringEquals": {"aws:ResourceTag/team": "red"}}}""", Work.UPDATE));
    }

    @Test
    void aTypeWithNoTableNeedsNothing() {
        assertDoesNotThrow(() -> create(statement("Deny", "*"), "Custom::Thing", "{}"));
    }

    /** No row of the table asks for something a full policy does not give, or for nothing an empty one would. */
    @Test
    void everyNeedIsAllowedByAFullPolicyAndRefusedByAnEmptyOne() throws Exception {
        CfnHandlerAccess full = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statement("Allow", "*"))));
        CfnHandlerAccess none = new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(
                statement("Allow", "sts:GetCallerIdentity"))));
        JsonNode types = JacksonConfig.jsonMapper().readTree(
                CfnHandlerAccessTest.class.getResourceAsStream("/aws/cfn-handler-requests.json")).path("types");
        List<String> wrong = new ArrayList<>();
        int asked = 0;
        for (String type : new TreeSet<>(types.propertyNames())) {
            for (Work work : Work.values()) {
                List<Need> needs = CfnHandlerRequests.needs(type, work);
                if (needs.isEmpty()) {
                    continue;
                }
                asked++;
                full.refusal(type, work, "a|b|c", Map.of(), REGION)
                        .ifPresent(reason -> wrong.add(type + " " + work + ": " + reason));
                Optional<String> refusal = none.refusal(type, work, "a|b|c", Map.of(), REGION);
                if (needs.stream().noneMatch(need -> refusal.orElse("").contains(need.action()))) {
                    wrong.add(type + " " + work + " is not refused for its action: " + refusal);
                }
            }
        }

        assertEquals(List.of(), wrong);
        assertTrue(asked > 0);
    }

    private static void create(String statements, String type, String properties) {
        new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statements))).requireCreate(type,
                JacksonConfig.jsonMapper().readTree(properties), UnaryOperator.identity(), REGION);
    }

    private static void change(String statements, Work work) {
        new CfnHandlerAccess(CfnResourceAccesses.enforcing(policy(statements))).requireChange(TABLE_BUCKET,
                List.of(work), null, UnaryOperator.identity(), BUCKET + "sales", Map.of("TableBucketARN",
                        BUCKET + "sales"), REGION);
    }

    private static AwsException assertRefused(Executable request) {
        return assertThrows(AwsException.class, request);
    }

    private static String ipSet(String team) {
        return "{\"Scope\": \"REGIONAL\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"" + team + "\"}]}";
    }

    private static String statement(String effect, String action) {
        return on(effect, action, "*");
    }

    private static String on(String effect, String action, String resource) {
        return "{\"Effect\": \"" + effect + "\", \"Action\": \"" + action + "\", \"Resource\": \"" + resource + "\"}";
    }

    private static String policy(String statements) {
        return "{\"Version\": \"2012-10-17\", \"Statement\": [" + statements + "]}";
    }
}
