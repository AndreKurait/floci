package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.CfnStackWaits;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/** What the dispatcher asks for before a provisioner acts, and what comes of a stack that may not have it. */
class CfnResourceDispatcherHandlerAccessTest {

    private static final String TYPE = "AWS::WAFv2::RuleGroup";
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";
    private static final String PRIOR = "{\"Name\": \"one\", \"Scope\": \"REGIONAL\"}";
    private static final String RENAMED = "{\"Name\": \"two\", \"Scope\": \"REGIONAL\"}";
    private static final String DESCRIBED = "{\"Name\": \"one\", \"Scope\": \"REGIONAL\", \"Description\": \"d\"}";
    private static final String TAGGED =
            "{\"Name\": \"one\", \"Scope\": \"REGIONAL\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"red\"}]}";
    private static final String PROPAGATED =
            "{\"Key\": \"team\", \"Value\": \"red\", \"PropagateAtLaunch\": true}";
    private static final String OTHER_TAG = "{\"Key\": \"cost\", \"Value\": \"1\", \"PropagateAtLaunch\": true}";
    /** The scope as the request spells it: AWS WAF, which is not here, gives the ARN's word for it. */
    private static final String GROUPS = "arn:aws:wafv2:" + REGION + ":" + ACCOUNT + ":REGIONAL/rulegroup/";
    private static final String CREATE = "wafv2:CreateRuleGroup";
    private static final String UPDATE = "wafv2:UpdateRuleGroup";
    private static final String DELETE = "wafv2:DeleteRuleGroup";
    private static final String TAG = "wafv2:TagResource";
    private static final String UNTAG = "wafv2:UntagResource";
    private static final String QUEUE = "AWS::SQS::Queue";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final List<String> done = new ArrayList<>();
    private final List<StackEvent> events = new ArrayList<>();
    private String type = TYPE;
    private boolean gone;
    private boolean failing;
    private boolean recovers;
    private boolean finishes;
    private boolean requiresItsRequests;
    private boolean leavesName;
    private Map<String, String> given;

    @Test
    void aCreateThatIsNotAllowedNeverReachesTheProvisioner() {
        StackResource refused = create(allowed(UPDATE, DELETE, TAG));

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertTrue(refused.getStatusReason().contains(CREATE), refused.getStatusReason());
        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals(List.of(), done);
        assertEquals("CREATE_COMPLETE", create(allowed(CREATE)).getStatus());
        assertEquals(List.of("provision one"), done);
    }

    /** AWS checks a create under the name the stack generates: of a new resource and of one that replaces another. */
    @Test
    void aResourceWithoutANameIsMadeOnlyUnderANameItMayHave() {
        String unnamed = "{\"Scope\": \"REGIONAL\"}";
        CfnResourceAccess other = creatingGroups("other-*");
        CfnResourceAccess own = creatingGroups("stack-Group-*");

        assertRefused(create(other, unnamed), CREATE + " on resource: " + GROUPS + "stack-Group-");
        assertRefused(update(other, unnamed), CREATE + " on resource: " + GROUPS + "stack-Group-");
        gone = true;
        assertRefused(update(other, unnamed, unnamed.replace("}", ", \"Description\": \"d\"}")), CREATE);
        assertEquals(List.of(), done);
        gone = false;
        StackResource made = create(own, unnamed);
        assertAllowed(made);
        assertTrue(made.getPhysicalId().startsWith("stack-Group-"), made.getPhysicalId());
        assertAllowed(update(own, unnamed));
        assertEquals(2, done.size(), done.toString());
    }

    /** The request that makes a resource is decided on its name, so there is one name and it has one spelling. */
    @ParameterizedTest
    @ValueSource(strings = {"{\"Name\": \"one\", \"name\": \"two\", \"Scope\": \"REGIONAL\"}",
            "{\"name\": \"two\", \"Name\": \"one\", \"Scope\": \"REGIONAL\"}",
            "{\"NAME\": \"two\", \"Scope\": \"REGIONAL\"}"})
    void aPropertyInAnotherSpellingIsNotTakenForADecision(String properties) {
        String refused = "The type has no property " + (properties.contains("NAME") ? "NAME" : "name");
        assertRefused(create(allowed("*"), properties), refused);
        assertRefused(update(allowed("*"), properties), refused);
        gone = true;
        assertRefused(update(allowed("*"), properties), refused);
        assertEquals(List.of(), done);
        gone = false;
        assertAllowed(create(CfnResourceAccesses.unchecked(), properties));
        assertAllowed(update(CfnResourceAccesses.unchecked(), properties));
    }

    /** What a stack holds from before stays: an update leaves it, a rollback puts it back and a delete takes it. */
    @Test
    void aStoredPropertyInAnotherSpellingIsLeftPutBackAndDeleted() {
        String stored = PRIOR.replace("}", ", \"description\": \"a\", \"scope\": \"REGIONAL\"}");
        assertAllowed(update(allowed("sts:GetCallerIdentity"), stored, stored));
        assertEquals(List.of(), done);
        assertRefused(update(allowed("*"), stored, stored.replace("\"a\"", "\"b\"")), "no property");
        assertEquals(List.of(), done);

        StackResource corrected = update(allowed(UPDATE), stored, DESCRIBED);
        assertAllowed(corrected);
        rollback(allowed(UPDATE), corrected);
        done.clear();
        assertAllowed(dispatcher(allowed(UPDATE)).provisionPreviousProperties(corrected, mapper.readTree(stored),
                engine(), REGION, ACCOUNT, "stack", event -> { }, mapper.readTree(DESCRIBED), null, null, engine()));
        assertEquals(List.of("provision one"), done);
        dispatcher(allowed(DELETE)).delete(corrected, REGION);
        assertEquals(List.of("provision one", "delete one"), done);
    }

    private static CfnResourceAccess creatingGroups(String name) {
        return CfnResourceAccesses.enforcing("""
                {"Statement": [{"Effect": "Allow", "Action": "wafv2:CreateRuleGroup", "Resource": "%s"},
                  {"Effect": "Allow", "Action": "wafv2:UpdateRuleGroup", "Resource": "*"}]}""".formatted(
                GROUPS + name + "/*"));
    }

    @Test
    void anUpdateNeedsWhatItsChangesNeed() {
        assertAllowed(update(allowed(UPDATE), DESCRIBED));
        assertRefused(update(allowed(CREATE, DELETE, TAG), DESCRIBED), UPDATE);
        assertAllowed(update(allowed(TAG), TAGGED));
        assertRefused(update(allowed(CREATE, UPDATE, DELETE), TAGGED), TAG);
        assertAllowed(update(allowed(CREATE), RENAMED));
        assertRefused(update(allowed(UPDATE, DELETE, TAG), RENAMED), CREATE);
    }

    /** CloudFormation makes no call for a resource an update leaves as it is, so nothing is written or undone. */
    @Test
    void anUpdateThatChangesNothingNeedsAndDoesNothing() {
        StackResource left = update(allowed("sts:GetCallerIdentity"), PRIOR);

        assertAllowed(left);
        assertEquals("one", left.getPhysicalId());
        assertTrue(rollback(allowed("sts:GetCallerIdentity"), left));
        assertEquals(List.of(), done);
    }

    /** DisableRollback keeps a resource whose create failed half way; the next update finishes it. */
    @Test
    void anUpdateFinishesWhatItsCreateDidNotThoughNothingChanged() {
        failing = true;
        StackResource half = dispatcher(allowed(CREATE)).provision("Group", type, mapper.readTree(PRIOR), engine(),
                REGION, ACCOUNT, "stack");
        assertEquals("CREATE_FAILED", half.getStatus());
        failing = false;
        done.clear();

        StackResource refused = again(allowed(UPDATE, TAG, DELETE), half);
        assertRefused(refused, CREATE);
        dispatcher(allowed(CREATE)).mergeFailedUpdateResourceTracking(half, refused);
        StackResource finished = again(allowed(CREATE), half);
        assertAllowed(finished);
        assertEquals(List.of("provision one"), done);
        assertFalse(leavesName);
        assertThrows(AwsException.class, () -> rollback(allowed(UPDATE, TAG, DELETE), finished));
        rollback(allowed(CREATE), finished);
        assertAllowed(again(allowed("sts:GetCallerIdentity"), finished));
        assertEquals(List.of("provision one"), done);
    }

    @Test
    void anUpdateRecoversWhatAFailedRollbackLeftThoughNothingChanged() {
        recovers = true;

        assertRefused(update(allowed(CREATE, TAG, DELETE), PRIOR), UPDATE);
        assertEquals(List.of(), done);
        assertAllowed(update(allowed(UPDATE), PRIOR));
        assertEquals(List.of("provision one"), done);
        assertFalse(leavesName);

        recovers = false;
        assertAllowed(update(allowed(UPDATE), DESCRIBED));
        assertTrue(leavesName);
    }

    @Test
    void anUpdateGivesAResourceWhoseCreateFailedAllItsPropertiesWithEnforcementOffToo() {
        CfnResourceAccess open = CfnResourceAccesses.unchecked();
        failing = true;
        StackResource half = create(open);
        failing = false;

        assertAllowed(dispatcher(open).provision("Group", type, mapper.readTree(DESCRIBED), engine(), REGION, ACCOUNT,
                "stack", half.getPhysicalId(), half.getAttributes(), event -> { }, mapper.readTree(PRIOR)));

        assertFalse(leavesName);
        assertAllowed(update(open, DESCRIBED));
        assertTrue(leavesName);
    }

    @Test
    void anUpdateWithAValueThatCannotBeReadFailsThoughNothingElseChanged() {
        String read = PRIOR.replace("}", ", \"Description\": \"{{resolve:ssm:/gone}}\"}");
        CloudFormationTemplateEngine engine = CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, "stack", mapper,
                value -> {
                    throw new AwsException("ParameterNotFound", "There is no " + value, 400);
                });

        StackResource failed = dispatcher(allowed(UPDATE)).provision("Group", type, mapper.readTree(read), engine,
                REGION, ACCOUNT, "stack", "one", Map.of("Name", "one"), event -> { }, mapper.readTree(read));

        assertRefused(failed, "/gone");
        assertEquals(List.of(), done);
    }

    @Test
    void anUpdateThatFindsTheResourceGoneNeedsTheActionThatMakesIt() {
        gone = true;

        assertRefused(update(allowed(UPDATE), DESCRIBED), CREATE);
        assertEquals(List.of(), done);
        assertAllowed(update(allowed(UPDATE, CREATE), DESCRIBED));
    }

    @Test
    void anUpdateThatGivesATagNeedsTheActionThatTagsAndOneThatTakesOneAwayTheOneThatUntags() {
        String other = TAGGED.replace("red", "blue");

        assertRefused(update(allowed(UNTAG), TAGGED), TAG);
        assertRefused(update(allowed(UNTAG), TAGGED, other), TAG);
        assertEquals(List.of(), done);
        assertAllowed(update(allowed(TAG), TAGGED, other));
        assertAllowed(update(allowed(UNTAG), TAGGED, PRIOR));
        assertRefused(update(allowed(TAG), TAGGED, PRIOR), UNTAG);
        assertRefused(update(allowed(CREATE, UPDATE, DELETE), TAGGED, PRIOR), UNTAG);
    }

    @Test
    void anUpdateThatGivesOneTagForAnotherNeedsBothActionsAndSoDoesItsUndo() {
        String other = TAGGED.replace("team", "cost");

        assertRefused(update(allowed(TAG), TAGGED, other), UNTAG);
        assertRefused(update(allowed(UNTAG), TAGGED, other), TAG);
        assertEquals(List.of(), done);
        StackResource changed = update(allowed(TAG, UNTAG), TAGGED, other);
        assertAllowed(changed);
        assertThrows(AwsException.class, () -> rollback(allowed(TAG), changed));
        assertThrows(AwsException.class, () -> rollback(allowed(UNTAG), changed));
        rollback(allowed(TAG, UNTAG), changed);
    }

    /**
     * The request that gives tags has those that are new or have another value, and may have the others the resource
     * has: "When multiple tags are passed in the request, there is one context key for each tag key-value pair", says
     * the page of AWS's global condition keys, and that {@code aws:TagKeys} compares "the tag keys in a request".
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", textBlock = """
            Deny | TagQueue | StringEquals | aws:RequestTag/team | red | - | team=red | TagQueue
            Deny | TagQueue | StringEquals | aws:RequestTag/team | red | team=blue | team=red | TagQueue
            Deny | TagQueue | StringEquals | aws:RequestTag/team | red | team=blue | team=green | -
            Deny | TagQueue | StringEquals | aws:RequestTag/team | red | team=red | team=red,cost=1 | -
            Deny | TagQueue | Null | aws:RequestTag/cost | true | - | team=red | TagQueue
            Deny | TagQueue | Null | aws:RequestTag/cost | true | - | team=red,cost=1 | -
            Deny | TagQueue | Null | aws:RequestTag/cost | true | cost=1 | team=red,cost=1 | -
            Deny | TagQueue | StringLike | aws:RequestTag/aws:cloudformation:stack-name | * | - | team=red | -
            Allow | TagQueue | StringEquals | aws:RequestTag/team | red | - | team=blue | TagQueue
            Allow | TagQueue | StringEquals | aws:RequestTag/team | red | - | team=red | -
            Allow | TagQueue | StringEquals | aws:RequestTag/team | red | - | cost=1 | TagQueue
            Allow | TagQueue | StringEquals | aws:RequestTag/team | red | team=red | team=red,cost=1 | -
            Deny | TagQueue | ForAnyValue:StringEquals | aws:TagKeys | team | - | team=red | TagQueue
            Deny | TagQueue | ForAnyValue:StringEquals | aws:TagKeys | team | - | cost=1 | -
            Allow | TagQueue | ForAllValues:StringEquals | aws:TagKeys | team | - | team=red,cost=1 | TagQueue
            Allow | TagQueue | ForAllValues:StringEquals | aws:TagKeys | team | - | team=red | -
            Deny | UntagQueue | ForAnyValue:StringEquals | aws:TagKeys | team | team=red | - | UntagQueue
            Deny | UntagQueue | ForAnyValue:StringEquals | aws:TagKeys | team | team=red,cost=1 | team=red | -
            Deny | UntagQueue | ForAllValues:StringEquals | aws:TagKeys | team | team=red | - | -
            Allow | UntagQueue | ForAllValues:StringEquals | aws:TagKeys | cost | team=red,cost=1 | - | UntagQueue
            Allow | UntagQueue | ForAllValues:StringEquals | aws:TagKeys | cost | team=red,cost=1 | team=red | -
            Allow | UntagQueue | ForAnyValue:StringEquals | aws:TagKeys | cost | team=red | - | -
            Allow | UntagQueue | StringEquals | aws:RequestTag/team | red | team=red | - | UntagQueue
            """)
    void aPolicyOnTheTagsOfARequestHoldsForThoseAnUpdateGivesAndTakes(String effect, String action, String operator,
            String key, String value, String before, String after, String refused) {
        type = QUEUE;
        CfnResourceAccess access = tagging(effect, action, operator, key, value);

        StackResource updated = update(access, queue(before), queue(after));

        if (refused == null) {
            assertAllowed(updated);
        } else {
            assertRefused(updated, CfnStackWaits.spelled("sqs:" + refused));
            assertEquals(List.of(), done);
        }
    }

    /** The rollback gives the tags back that the update changed or took, and takes those away that it gave. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", textBlock = """
            Deny | TagQueue | StringEquals | aws:RequestTag/team | red | team=red | team=blue | TagQueue
            Deny | TagQueue | StringEquals | aws:RequestTag/team | red | team=red | - | TagQueue
            Deny | TagQueue | StringEquals | aws:RequestTag/team | red | team=red,cost=1 | team=red | -
            Allow | TagQueue | StringEquals | aws:RequestTag/team | red | team=blue | - | TagQueue
            Deny | UntagQueue | ForAnyValue:StringEquals | aws:TagKeys | team | - | team=red | UntagQueue
            Deny | UntagQueue | ForAnyValue:StringEquals | aws:TagKeys | team | team=red | team=red,cost=1 | -
            """)
    void aPolicyOnTheTagsOfARequestHoldsForThoseARollbackGivesAndTakes(String effect, String action, String operator,
            String key, String value, String before, String after, String refused) {
        type = QUEUE;
        StackResource updated = update(allowed("sqs:*"), queue(before), queue(after));
        assertAllowed(updated);
        CfnResourceAccess access = tagging(effect, action, operator, key, value);

        if (refused == null) {
            rollback(access, updated);
        } else {
            AwsException denied = assertThrows(AwsException.class, () -> rollback(access, updated));
            assertTrue(denied.getMessage().contains(CfnStackWaits.spelled("sqs:" + refused)), denied.getMessage());
        }
    }

    /** All that SQS has, but for {@code action} on tags that the condition is about, or without it on those alone. */
    private static CfnResourceAccess tagging(String effect, String action, String operator, String key,
                                             String value) {
        return CfnResourceAccesses.enforcing("""
                {"Statement": [{"Effect": "Allow", "Resource": "*", "%s": "%s"},
                  {"Effect": "%s", "Resource": "*", "Action": "sqs:%s", "Condition": {"%s": {"%s": "%s"}}}]}"""
                .formatted("Deny".equals(effect) ? "Action" : "NotAction",
                        "Deny".equals(effect) ? "*" : "sqs:" + action, effect, action, operator, key, value));
    }

    private static String queue(String tags) {
        return "{\"Name\": \"one\", \"Tags\": [" + Stream.ofNullable(tags).flatMap(all -> Stream.of(all.split(",")))
                .map(tag -> tag.split("=")).map(tag -> "{\"Key\": \"" + tag[0] + "\", \"Value\": \"" + tag[1] + "\"}")
                .collect(Collectors.joining(",")) + "]}";
    }

    /** It was asked for no right to give one, so a tag that was changed outside the stack stays as it is. */
    @Test
    void anUpdateThatOnlyTakesATagAwayGivesNoOther() {
        type = "AWS::AutoScaling::AutoScalingGroup";
        String both = tags(PROPAGATED, OTHER_TAG);

        updateTags(both, tags(PROPAGATED));
        assertEquals(Map.of(), given);
        updateTags(tags(PROPAGATED), both);
        assertEquals(Map.of("team", "red", "cost", "1"), given);
        updateTags(both, tags(PROPAGATED.replace("true", "false")));
        assertEquals(Map.of("team", "red"), given);
    }

    /** An update as of a stack, which says what it changes. */
    private void updateTags(String prior, String properties) {
        JsonNode before = mapper.readTree(prior);
        JsonNode after = mapper.readTree(properties);
        assertAllowed(dispatcher(allowed("autoscaling:CreateOrUpdateTags", "autoscaling:DeleteTags")).provision(
                "Group", type, after, engine(), REGION, ACCOUNT, "stack", "one", Map.of("Name", "one"), event -> { },
                before, PropertyChanges.between(type, true, before, after)));
    }

    /** Whether the instances of a group get a tag is part of the tag, which is given again to change it. */
    @Test
    void aTagThatSaysSomethingElseThanBeforeIsGivenBesideOneThatIsTaken() {
        type = "AWS::AutoScaling::AutoScalingGroup";
        String give = "autoscaling:CreateOrUpdateTags";
        String take = "autoscaling:DeleteTags";
        String both = tags(PROPAGATED, OTHER_TAG);
        String kept = tags(PROPAGATED.replace("true", "false"));

        assertRefused(update(allowed(take), both, kept), give);
        assertRefused(update(allowed(give), both, kept), take);
        assertAllowed(update(allowed(give, take), both, kept));
        assertAllowed(update(allowed(take), both, tags(PROPAGATED)));
    }

    private static String tags(String... tags) {
        return "{\"Name\": \"one\", \"Tags\": [" + String.join(",", tags) + "]}";
    }

    @Test
    void tagsThatTheUpdateItselfWritesNeedItsAction() {
        type = "AWS::CodeBuild::Project";
        String update = "codebuild:UpdateProject";
        CfnResourceAccess others = allowed("codebuild:UpdateProjectVisibility", "codebuild:UpdateWebhook",
                "codebuild:CreateWebhook", "codebuild:DeleteWebhook");

        assertRefused(update(others, PRIOR, TAGGED), update);
        assertRefused(update(others, TAGGED, PRIOR), update);
        StackResource tagged = update(allowed(update), PRIOR, TAGGED);
        assertAllowed(tagged);
        assertThrows(AwsException.class, () -> rollback(others, tagged));
        rollback(allowed(update), tagged);
    }

    /** Any action an update may take would do for the rest of it, which says nothing of who may give access. */
    /** The tags of a capacity reservation are in the entries of a list, of which the change is one more. */
    @Test
    void anUpdateThatGivesATagInAnEntryOfAListNeedsTheActionThatTags() {
        type = "AWS::EC2::CapacityReservation";
        String one = """
                {"TagSpecifications": [{"ResourceType": "capacity-reservation", "Tags": [
                    {"Key": "team", "Value": "red"}]}]}""";
        String two = one.replace("}]}]}", """
                }]}, {"ResourceType": "capacity-reservation", "Tags": [{"Key": "cost", "Value": "1"}]}]}""");

        assertRefused(update(allowed("ec2:DeleteTags"), "{}", one), "ec2:CreateTags");
        assertRefused(update(allowed("ec2:DeleteTags"), one, two), "ec2:CreateTags");
        assertAllowed(update(allowed("ec2:CreateTags"), one, two));
        assertAllowed(update(allowed("ec2:DeleteTags"), two, one));
    }

    @Test
    void aPropertyThatSaysWhoMayUseTheResourceNeedsItsOwnAction() {
        type = "AWS::ECR::Repository";
        String open = "{\"Name\": \"one\", \"RepositoryPolicyText\": {\"Statement\": []}}";
        String other = "{\"Name\": \"one\", \"RepositoryPolicyText\": {\"Statement\": [{}]}}";
        String give = "ecr:SetRepositoryPolicy";
        String take = "ecr:DeleteRepositoryPolicy";
        CfnResourceAccess harmless = allowed("ecr:PutImageTagMutability", "ecr:CreateRepository", "ecr:TagResource");

        assertRefused(update(harmless, open), give);
        assertRefused(update(harmless, open, PRIOR), take);
        assertRefused(update(allowed(take), open), give);
        assertRefused(update(allowed(take), open, other), give);
        assertRefused(update(harmless, "{}", open), give);
        assertEquals(List.of(), done);
        assertAllowed(update(allowed(take), open, PRIOR));
        StackResource given = update(allowed(give), open);
        assertAllowed(given);
        assertThrows(AwsException.class, () -> rollback(harmless, given));
        rollback(allowed(take), given);

        recovers = true;
        assertRefused(update(harmless, open, open), give);
        assertAllowed(update(allowed(give), open, open));
    }

    private static Stream<Arguments> givenByTheUpdateItself() {
        String certificate = "\"MutualTlsAuthentication\": {\"TruststoreUri\": \"s3://a/%s\"}";
        String addCertificate = "apigateway:AddCertificateToDomain";
        return Stream.of(
                Arguments.of("AWS::ECR::RepositoryCreationTemplate", "ecr:UpdateRepositoryCreationTemplate",
                        "ecr:SetRepositoryPolicy", "\"RepositoryPolicy\": {\"Id\": \"%s\"}"),
                Arguments.of("AWS::ApiGateway::RestApi", "apigateway:PATCH", "apigateway:UpdateRestApiPolicy",
                        "\"Policy\": {\"Id\": \"%s\"}"),
                Arguments.of("AWS::ApiGateway::DomainName", "apigateway:PATCH", addCertificate, certificate),
                Arguments.of("AWS::ApiGatewayV2::DomainName", "apigateway:PATCH", addCertificate, certificate));
    }

    /** The update's own request gives the property, so the action that says who may use the resource comes on top. */
    @ParameterizedTest
    @MethodSource("givenByTheUpdateItself")
    void aPropertyThatTheUpdateItselfGivesNeedsTheActionOfTheUpdateToo(String of, String change, String give,
                                                                        String property) {
        type = of;
        String without = "{\"Name\": \"one\"}";
        String with = "{\"Name\": \"one\", " + property.formatted("a") + "}";
        String other = "{\"Name\": \"one\", " + property.formatted("b") + "}";
        String take = give.replace("AddCertificateTo", "RemoveCertificateFrom");

        assertRefused(update(allowed(give, take), without, with), change);
        assertRefused(update(allowed(give, take), with, other), change);
        assertRefused(update(allowed(give, take), with, without), change);
        assertRefused(update(allowed(change), without, with), give);
        assertRefused(update(allowed(change), with, other), give);
        assertEquals(List.of(), done);
        assertAllowed(update(allowed(change, give), without, with));
        assertAllowed(update(allowed(change, give), with, other));
        assertAllowed(update(allowed(change, take), with, without));
    }

    @ParameterizedTest
    @MethodSource("givenByTheUpdateItself")
    void theRollbackOfAPropertyThatTheUpdateItselfGivesNeedsTheActionOfTheUpdateToo(String of, String change,
                                                                                     String give, String property) {
        type = of;
        String without = "{\"Name\": \"one\"}";
        String with = "{\"Name\": \"one\", " + property.formatted("a") + "}";
        String take = give.replace("AddCertificateTo", "RemoveCertificateFrom");
        StackResource given = update(allowed(change, give), without, with);
        StackResource taken = update(allowed(change, take), with, without);

        for (StackResource undone : List.of(given, taken)) {
            assertAllowed(undone);
            AwsException refused = assertThrows(AwsException.class, () -> rollback(allowed(give, take), undone));
            assertTrue(refused.getMessage().contains(change), refused.getMessage());
            rollback(allowed(change, give, take), undone);
        }
    }

    /** A rule that was there before is not given again, whatever its place in the list or its description. */
    @Test
    void aListThatSaysWhoMayUseTheResourceNeedsTheActionForTheEntriesThatChange() {
        type = "AWS::EC2::SecurityGroup";
        String one = "{\"IpProtocol\": \"tcp\", \"CidrIp\": \"10.0.0.0/8\"}";
        String described = "{\"IpProtocol\": \"tcp\", \"CidrIp\": \"10.0.0.0/8\", \"Description\": \"office\"}";
        String two = "{\"IpProtocol\": \"udp\", \"CidrIp\": \"0.0.0.0/0\"}";
        String give = "ec2:AuthorizeSecurityGroupIngress";
        String take = "ec2:RevokeSecurityGroupIngress";
        String describe = "ec2:UpdateSecurityGroupRuleDescriptionsIngress";

        assertRefused(update(allowed(take, describe), rules(one), rules(one, two)), give);
        assertRefused(update(allowed(take, describe), rules(one), rules(two)), give);
        assertRefused(update(allowed(describe), rules(one, two), rules(one)), take);
        assertRefused(update(allowed(describe), rules(one), rules()), take);
        assertEquals(List.of(), done);
        assertAllowed(update(allowed(give), rules(one), rules(one, two)));
        assertAllowed(update(allowed(take), rules(one, two), rules(two)));
        assertAllowed(update(allowed(describe), rules(one, two), rules(two, described)));
    }

    /** A key is enabled unless its template says that it is not. */
    @ParameterizedTest
    @ValueSource(strings = {"AWS::KMS::Key", "AWS::KMS::ReplicaKey"})
    void aKeyWhoseTemplateNoLongerSaysThatItIsOffIsTurnedOn(String key) {
        type = key;
        String unsaid = "{\"Description\": \"one\"}";
        String on = "{\"Description\": \"one\", \"Enabled\": true}";
        String off = "{\"Description\": \"one\", \"Enabled\": false}";
        String enable = "kms:EnableKey";
        String disable = "kms:DisableKey";

        assertRefused(update(allowed(disable), off, unsaid), enable);
        assertRefused(update(allowed(disable), off, on), enable);
        assertRefused(update(allowed(enable), unsaid, off), disable);
        assertRefused(update(allowed(enable), on, off), disable);
        assertEquals(List.of(), done);

        assertAllowed(update(allowed(enable), off, unsaid));
        assertAllowed(update(allowed(disable), unsaid, off));
        // The provisioner turns on one that was turned off outside its stack, whichever way the template says it.
        assertRefused(update(allowed(disable), on, unsaid), enable);
        assertRefused(update(allowed(disable), unsaid, on), enable);
    }

    /** A target that is dropped is taken away, and one with another role is given again. */
    @Test
    void anEntryOfAListNeedsTheActionForWhatBecomesOfIt() {
        type = "AWS::Events::Rule";
        String queue = targets("queue", "a");
        String give = "events:PutTargets";
        String take = "events:RemoveTargets";

        assertRefused(update(allowed("events:PutRule", take), targets(), queue), give);
        assertRefused(update(allowed("events:PutRule", take), queue, targets("queue", "b")), give);
        assertRefused(update(allowed("events:PutRule", give), queue, targets()), take);
        assertRefused(update(allowed(give), queue, targets("topic", "a")), take);
        assertRefused(update(allowed(give), queue.replace("{\"Id", "{\"Arn\": \"one\", \"Id"),
                targets("topic", "a").replace("{\"Id", "{\"Arn\": \"one\", \"Id")), take);
        assertEquals(List.of(), done);

        assertAllowed(update(allowed(give), targets(), queue));
        assertAllowed(update(allowed(give), queue, targets("queue", "b")));
        assertAllowed(update(allowed(take), queue, targets()));
        assertAllowed(update(allowed(give, take), queue, targets("topic", "a")));
    }

    private static String targets(String... idAndRole) {
        return "{\"Name\": \"one\", \"Targets\": [" + (idAndRole.length == 0 ? "" : "{\"Id\": \"" + idAndRole[0]
                + "\", \"RoleArn\": \"" + idAndRole[1] + "\"}") + "]}";
    }

    /** A stream has a policy of its own, which the right to change the table's stream does not give. */
    @Test
    void aPolicyInsideAnotherPropertyNeedsItsOwnActionAndTheRestOfThatOneItsOwn() {
        type = "AWS::DynamoDB::Table";
        String plain = stream("KEYS_ONLY", "");
        String shared = stream("KEYS_ONLY", ", \"ResourcePolicy\": {\"PolicyDocument\": {\"Statement\": []}}");
        String put = "dynamodb:PutResourcePolicy";
        String delete = "dynamodb:DeleteResourcePolicy";
        String table = "dynamodb:UpdateTable";

        assertRefused(update(allowed(table, delete), plain, shared), put);
        assertRefused(update(allowed(table, put), shared, plain), delete);
        assertRefused(update(allowed(put), plain, shared.replace("KEYS_ONLY", "NEW_IMAGE")), table);
        assertEquals(List.of(), done);

        StackResource given = update(allowed(put), plain, shared);
        assertAllowed(given);
        assertThrows(AwsException.class, () -> rollback(allowed(table, put), given));
        rollback(allowed(delete), given);
        assertAllowed(update(allowed(delete), shared, plain));
        assertAllowed(update(allowed(table), shared, shared.replace("KEYS_ONLY", "NEW_IMAGE")));
        // The policy goes with the stream it is of.
        assertAllowed(update(allowed(table), shared, "{\"TableName\": \"one\"}"));
    }

    @Test
    void whatIsInsideEachEntryOfAListNeedsItsOwnAction() {
        type = "AWS::DynamoDB::GlobalTable";
        String policy = "\"ResourcePolicy\": {\"PolicyDocument\": \"a\"}";
        String prior = replicas("", policy);
        String put = "dynamodb:PutResourcePolicy";

        assertRefused(update(allowed("dynamodb:UpdateTable"), prior, replicas(policy, policy)), put);
        assertRefused(update(allowed("dynamodb:UpdateTable"), prior, replicas(policy, "")), put);
        assertRefused(update(allowed("dynamodb:UpdateTable", put), prior,
                replicas("\"PointInTimeRecoverySpecification\": {\"PointInTimeRecoveryEnabled\": true}", policy)),
                "dynamodb:UpdateContinuousBackups");
        assertRefused(update(allowed("dynamodb:UpdateTable", put), prior, replicas("", "")),
                "dynamodb:DeleteResourcePolicy");
        assertEquals(List.of(), done);
        assertAllowed(update(allowed("dynamodb:DeleteResourcePolicy"), prior, replicas("", "")));
        assertAllowed(update(allowed(put), prior, replicas(policy, policy)));
        assertAllowed(update(allowed("dynamodb:UpdateTable"), prior, replicas("\"TableClass\": \"b\"", policy)));
    }

    /** Who may set the monitoring of a cluster may not open it to the internet by that. */
    @Test
    void thePublicAccessOfAClusterNeedsTheActionForItsConnectivity() {
        type = "AWS::MSK::Cluster";
        String prior = "{\"BrokerNodeGroupInfo\": {\"InstanceType\": \"a\"}}";
        String open = "{\"BrokerNodeGroupInfo\": {\"InstanceType\": \"a\","
                + " \"ConnectivityInfo\": {\"PublicAccess\": {\"Type\": \"SERVICE_PROVIDED_EIPS\"}}}}";

        assertRefused(update(allowed("kafka:UpdateMonitoring", "kafka:UpdateBrokerType"), prior, open),
                "kafka:UpdateConnectivity");
        assertAllowed(update(allowed("kafka:UpdateConnectivity"), prior, open));
    }

    private static String stream(String view, String more) {
        return "{\"TableName\": \"one\", \"StreamSpecification\": {\"StreamViewType\": \"" + view + "\"" + more + "}}";
    }

    private static String replicas(String first, String second) {
        return "{\"TableName\": \"one\", \"Replicas\": [{\"Region\": \"us-east-1\"" + (first.isEmpty() ? "" : ", ")
                + first + "}, {\"Region\": \"us-west-2\"" + (second.isEmpty() ? "" : ", ") + second + "}]}";
    }

    /** Whoever gave a property may take it back, and only who may give it gives back one that was taken. */
    @Test
    void undoingAPropertyNeedsWhatChangingItTheOtherWayRoundNeeds() {
        type = "AWS::S3Tables::TableBucket";
        String measured = "{\"TableBucketName\": \"one\", \"MetricsConfiguration\": {\"Status\": \"Enabled\"}}";
        String unmeasured = "{\"TableBucketName\": \"one\"}";
        String give = "s3tables:PutTableBucketMetricsConfiguration";
        String take = "s3tables:DeleteTableBucketMetricsConfiguration";
        String other = "s3tables:PutTableBucketMaintenanceConfiguration";

        assertRefused(update(allowed(other, take), unmeasured, measured), give);
        StackResource set = update(allowed(give), unmeasured, measured);
        assertAllowed(set);
        assertThrows(AwsException.class, () -> rollback(allowed(other), set));
        rollback(allowed(give), set);

        StackResource unset = update(allowed(take), measured, unmeasured);
        assertAllowed(unset);
        assertThrows(AwsException.class, () -> rollback(allowed(take), unset));
        rollback(allowed(give), unset);
        // What an older version recorded of an update says only which properties it wrote.
        unset.getAttributes().put(CfnHandlerWork.WRITTEN_ATTR, "MetricsConfiguration");
        rollback(allowed(take), unset);
    }

    /** Each is taken away by a request of its own, which who may write it need not be allowed. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            AWS::CodeArtifact::Domain | PermissionsPolicyDocument | {"a": "b"} | codeartifact:PutDomainPermissionsPolicy | codeartifact:DeleteDomainPermissionsPolicy
            AWS::CodeArtifact::Repository | PermissionsPolicyDocument | {"a": "b"} | codeartifact:PutRepositoryPermissionsPolicy | codeartifact:DeleteRepositoryPermissionsPolicy
            AWS::ECR::Repository | LifecyclePolicy | {"LifecyclePolicyText": "a"} | ecr:PutLifecyclePolicy | ecr:DeleteLifecyclePolicy
            AWS::ECR::Repository | RepositoryPolicyText | {"a": "b"} | ecr:SetRepositoryPolicy | ecr:DeleteRepositoryPolicy
            AWS::KinesisFirehose::DeliveryStream | DeliveryStreamEncryptionConfigurationInput | {"KeyType": "AWS_OWNED_CMK"} | firehose:StartDeliveryStreamEncryption | firehose:StopDeliveryStreamEncryption
            AWS::KMS::Key | EnableKeyRotation | true | kms:EnableKeyRotation | kms:DisableKeyRotation
            AWS::Logs::LogGroup | KmsKeyId | "a" | logs:AssociateKmsKey | logs:DisassociateKmsKey
            AWS::Logs::LogGroup | RetentionInDays | 7 | logs:PutRetentionPolicy | logs:DeleteRetentionPolicy
            AWS::RDS::DBClusterParameterGroup | Parameters | {"a": "b"} | rds:ModifyDBClusterParameterGroup | rds:ResetDBClusterParameterGroup
            AWS::RDS::DBInstance | AutomaticBackupReplicationRegion | "us-west-2" | rds:StartDBInstanceAutomatedBackupsReplication | rds:StopDBInstanceAutomatedBackupsReplication
            AWS::Redshift::Cluster | DestinationRegion | "us-west-2" | redshift:EnableSnapshotCopy | redshift:DisableSnapshotCopy
            AWS::Redshift::Cluster | LoggingProperties | {"BucketName": "a"} | redshift:EnableLogging | redshift:DisableLogging
            AWS::SSO::PermissionSet | InlinePolicy | {"a": "b"} | sso:PutInlinePolicyToPermissionSet | sso:DeleteInlinePolicyFromPermissionSet
            AWS::SageMaker::ModelPackageGroup | ModelPackageGroupPolicy | {"a": "b"} | sagemaker:PutModelPackageGroupPolicy | sagemaker:DeleteModelPackageGroupPolicy
            AWS::APS::Scraper | ScraperLoggingConfiguration | {"a": "b"} | aps:UpdateScraperLoggingConfiguration | aps:DeleteScraperLoggingConfiguration
            AWS::APS::Workspace | AlertManagerDefinition | "a" | aps:PutAlertManagerDefinition | aps:DeleteAlertManagerDefinition
            AWS::APS::Workspace | LoggingConfiguration | {"a": "b"} | aps:UpdateLoggingConfiguration | aps:DeleteLoggingConfiguration
            AWS::APS::Workspace | QueryLoggingConfiguration | {"a": "b"} | aps:UpdateQueryLoggingConfiguration | aps:DeleteQueryLoggingConfiguration
            AWS::Backup::BackupVault | AccessPolicy | {"a": "b"} | backup:PutBackupVaultAccessPolicy | backup:DeleteBackupVaultAccessPolicy
            AWS::Backup::BackupVault | LockConfiguration | {"MinRetentionDays": 7} | backup:PutBackupVaultLockConfiguration | backup:DeleteBackupVaultLockConfiguration
            AWS::Backup::BackupVault | Notifications | {"a": "b"} | backup:PutBackupVaultNotifications | backup:DeleteBackupVaultNotifications
            AWS::Backup::LogicallyAirGappedBackupVault | AccessPolicy | {"a": "b"} | backup:PutBackupVaultAccessPolicy | backup:DeleteBackupVaultAccessPolicy
            AWS::Backup::LogicallyAirGappedBackupVault | Notifications | {"a": "b"} | backup:PutBackupVaultNotifications | backup:DeleteBackupVaultNotifications
            AWS::DSQL::Cluster | PolicyDocument | "a" | dsql:PutClusterPolicy | dsql:DeleteClusterPolicy
            AWS::DynamoDB::Table | ResourcePolicy | {"PolicyDocument": "a"} | dynamodb:PutResourcePolicy | dynamodb:DeleteResourcePolicy
            AWS::EC2::Instance | IamInstanceProfile | "a" | ec2:AssociateIamInstanceProfile | ec2:DisassociateIamInstanceProfile
            AWS::EC2::Instance | Monitoring | true | ec2:MonitorInstances | ec2:UnmonitorInstances
            AWS::EC2::VPCGatewayAttachment | InternetGatewayId | "a" | ec2:AttachInternetGateway | ec2:DetachInternetGateway
            AWS::EC2::VPCGatewayAttachment | VpnGatewayId | "a" | ec2:AttachVpnGateway | ec2:DetachVpnGateway
            AWS::EFS::FileSystem | FileSystemPolicy | {"a": "b"} | elasticfilesystem:PutFileSystemPolicy | elasticfilesystem:DeleteFileSystemPolicy
            AWS::EFS::FileSystem | ReplicationConfiguration | {"a": "b"} | elasticfilesystem:CreateReplicationConfiguration | elasticfilesystem:DeleteReplicationConfiguration
            AWS::EMR::Cluster | AutoTerminationPolicy | {"IdleTimeout": 60} | elasticmapreduce:PutAutoTerminationPolicy | elasticmapreduce:RemoveAutoTerminationPolicy
            AWS::EMR::Cluster | ManagedScalingPolicy | {"a": "b"} | elasticmapreduce:PutManagedScalingPolicy | elasticmapreduce:RemoveManagedScalingPolicy
            AWS::EMR::InstanceGroupConfig | AutoScalingPolicy | {"a": "b"} | elasticmapreduce:PutAutoScalingPolicy | elasticmapreduce:RemoveAutoScalingPolicy
            AWS::ElasticBeanstalk::Environment | OperationsRole | "a" | elasticbeanstalk:AssociateEnvironmentOperationsRole | elasticbeanstalk:DisassociateEnvironmentOperationsRole
            AWS::Kinesis::Stream | StreamEncryption | {"a": "b"} | kinesis:StartStreamEncryption | kinesis:StopStreamEncryption
            AWS::Lambda::Alias | ProvisionedConcurrencyConfig | {"a": "b"} | lambda:PutProvisionedConcurrencyConfig | lambda:DeleteProvisionedConcurrencyConfig
            AWS::Lambda::Function | CodeSigningConfigArn | "a" | lambda:PutFunctionCodeSigningConfig | lambda:DeleteFunctionCodeSigningConfig
            AWS::Lambda::Function | ReservedConcurrentExecutions | 0 | lambda:PutFunctionConcurrency | lambda:DeleteFunctionConcurrency
            AWS::Logs::LogGroup | ResourcePolicyDocument | {"a": "b"} | logs:PutResourcePolicy | logs:DeleteResourcePolicy
            AWS::PaymentCryptography::Key | Policy | "a" | payment-cryptography:PutResourcePolicy | payment-cryptography:DeleteResourcePolicy
            AWS::S3::Bucket | WebsiteConfiguration | {"a": "b"} | s3:PutBucketWebsite | s3:DeleteBucketWebsite
            AWS::S3Tables::TableBucket | EncryptionConfiguration | {"a": "b"} | s3tables:PutTableBucketEncryption | s3tables:DeleteTableBucketEncryption
            AWS::SSO::PermissionSet | PermissionsBoundary | {"a": "b"} | sso:PutPermissionsBoundaryToPermissionSet | sso:DeletePermissionsBoundaryFromPermissionSet
            """)
    void takingAPropertyAwayNeedsTheActionThatDoes(String resourceType, String property, String value, String give,
                                                   String take) {
        type = resourceType;
        String without = "{\"Name\": \"one\"}";
        String with = "{\"Name\": \"one\", \"" + property + "\": " + value + "}";

        assertRefused(update(allowed(give), with, without), take);
        StackResource taken = update(allowed(take), with, without);
        assertAllowed(taken);
        assertThrows(AwsException.class, () -> rollback(allowed(take), taken));
        rollback(allowed(give), taken);

        StackResource given = update(allowed(give), without, with);
        assertAllowed(given);
        assertThrows(AwsException.class, () -> rollback(allowed(give), given));
        rollback(allowed(take), given);
    }

    @Test
    void aSwitchThatWasOffIsNotTakenAway() {
        type = "AWS::KMS::Key";

        assertAllowed(update(allowed("kms:EnableKeyRotation"), "{\"EnableKeyRotation\": false}", "{}"));
    }

    @Test
    void undoingAnEntryOfAListNeedsTheActionForThatEntry() {
        type = "AWS::SSO::PermissionSet";
        String one = "{\"Name\": \"one\", \"ManagedPolicies\": [\"a\"]}";
        String both = "{\"Name\": \"one\", \"ManagedPolicies\": [\"a\", \"b\"]}";
        String attach = "sso:AttachManagedPolicyToPermissionSet";
        String detach = "sso:DetachManagedPolicyFromPermissionSet";

        StackResource attached = update(allowed(attach), one, both);
        assertAllowed(attached);
        assertThrows(AwsException.class, () -> rollback(allowed(attach), attached));
        rollback(allowed(detach), attached);

        StackResource detached = update(allowed(detach), both, one);
        assertAllowed(detached);
        assertThrows(AwsException.class, () -> rollback(allowed(detach), detached));
        rollback(allowed(attach), detached);
    }

    @Test
    void undoingAnUpdateNeedsNothingForWhatItLeftAsItWas() {
        type = "AWS::KMS::Key";
        String on = "{\"Description\": \"a\", \"Enabled\": true, \"EnableKeyRotation\": true}";
        String off = on.replace("\"Enabled\": true", "\"Enabled\": false");

        StackResource disabled = update(allowed("kms:DisableKey"), on, off);

        assertAllowed(disabled);
        rollback(allowed("kms:EnableKey"), disabled);
    }

    @Test
    void undoingAChangeOfATagThatWasTakenNeedsTheActionThatTags() {
        StackResource untagged = update(allowed(UNTAG), TAGGED, PRIOR);
        assertAllowed(untagged);

        assertThrows(AwsException.class, () -> rollback(allowed(UNTAG), untagged));
        rollback(allowed(TAG), untagged);
    }

    private static String rules(String... entries) {
        return "{\"Name\": \"one\", \"SecurityGroupIngress\": [" + String.join(",", entries) + "]}";
    }

    /** The table takes the action that untags for taking the new tag away again; a request needs its own beside it. */
    @Test
    void undoingARequestNeedsItsOwnAction() {
        StackResource tagged = update(allowed(TAG), TAGGED);

        AwsException refused = assertThrows(AwsException.class, () -> rollback(allowed(UNTAG), tagged));
        AwsException kept = assertThrows(AwsException.class, () -> rollback(allowed(TAG), tagged));

        assertTrue(refused.getMessage().contains(TAG), refused.getMessage());
        assertTrue(kept.getMessage().contains(UNTAG), kept.getMessage());
        rollback(allowed(TAG, UNTAG), tagged);
    }

    /** An undo that failed is tried again on the resource as it was, which has what an older update needed. */
    @Test
    void anUndoTriedAgainNeedsWhatItsOwnUpdateNeeded() {
        StackResource previous = update(allowed(UPDATE), DESCRIBED);

        dispatcher(allowed(TAG)).mergeFailedUpdateResourceTracking(previous, update(allowed(TAG), TAGGED));

        assertThrows(AwsException.class, () -> rollback(allowed(UPDATE), previous));
        rollback(allowed(TAG, UNTAG), previous);
    }

    /** Some provisioners finish the rollback of an earlier update before they go on with the next one. */
    @Test
    void anUpdateThatFinishesAnEarlierRollbackNeedsWhatThatOneDoes() {
        StackResource owed = update(allowed(TAG), TAGGED);
        done.clear();
        finishes = true;

        StackResource refused = describe(allowed(UPDATE, UNTAG), owed);
        assertRefused(refused, TAG);
        assertEquals(List.of(), done);
        assertThrows(AwsException.class, () -> rollback(allowed(UPDATE), refused));
        rollback(allowed(TAG, UNTAG), refused);

        StackResource described = describe(allowed(UPDATE, TAG, UNTAG), owed);
        assertAllowed(described);
        assertEquals(List.of("undo", "provision one"), done);
        assertThrows(AwsException.class, () -> rollback(allowed(TAG, UNTAG), described));
        rollback(allowed(UPDATE), described);
    }

    private StackResource describe(CfnResourceAccess access, StackResource resource) {
        return dispatcher(access).provision("Group", type, mapper.readTree(DESCRIBED), engine(), REGION, ACCOUNT,
                "stack", resource.getPhysicalId(), resource.getAttributes(), event -> { }, mapper.readTree(PRIOR));
    }

    @Test
    void aDeleteThatIsNotAllowedDeletesNothing() {
        CfnResourceDispatcher dispatcher = dispatcher(allowed(CREATE));
        StackResource resource = resource("one");

        AwsException refused = assertThrows(AwsException.class, () -> dispatcher.delete(resource, REGION));
        assertThrows(AwsException.class, () -> dispatcher.delete(TYPE, "one", REGION));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(dispatcher.deleteRefusal(resource, REGION).orElse("").contains(DELETE));
        assertEquals(List.of(), done);
        dispatcher(allowed(DELETE)).delete(resource, REGION);
        assertEquals(List.of("delete one"), done);
    }

    /** The one action that changes a resource changes it back. */
    @Test
    void undoingAnUpdateNeedsWhatTheUpdateNeeded() {
        StackResource updated = update(allowed(UPDATE), DESCRIBED);

        assertThrows(AwsException.class, () -> rollback(allowed(CREATE, DELETE, TAG), updated));

        rollback(allowed(UPDATE), updated);
    }

    /** CloudFormation removes new resources once the rollback is complete, so failing to does not fail it. */
    @Test
    void aReplacementThatMayNotBeDeletedStaysAndTheResourceIsPutBack() {
        StackResource replaced = update(allowed(CREATE), RENAMED);
        done.clear();

        assertTrue(rollback(allowed(CREATE), replaced));

        assertEquals("one", replaced.getPhysicalId());
        assertEquals(List.of(), done);
        assertEquals(List.of("two DELETE_FAILED"), events.stream()
                .map(event -> event.getPhysicalResourceId() + " " + event.getResourceStatus()).toList());
        assertTrue(events.getFirst().getResourceStatusReason().contains(DELETE));

        assertTrue(rollback(allowed(DELETE), update(allowed(CREATE), RENAMED)));
        assertEquals(List.of("provision two", "delete two"), done);
    }

    @Test
    void theResourceAnUpdateReplacedIsNotDeletedWithoutTheRightTo() {
        StackResource replaced = update(allowed(CREATE), RENAMED);
        done.clear();

        UpdateCleanupResult refused = dispatcher(allowed(CREATE)).completeUpdate(replaced, REGION);

        assertEquals("one", refused.previousPhysicalId());
        assertEquals(3, refused.attempts());
        assertTrue(refused.failureReason().contains(DELETE), refused.failureReason());
        assertEquals(List.of(), done);

        assertTrue(dispatcher(allowed(DELETE)).completeUpdate(update(allowed(CREATE), RENAMED), REGION).complete());
        assertEquals(List.of("provision two", "delete one"), done);
    }

    /** It knows its requests, and that it makes none for what another resource of the stack holds now. */
    @Test
    void aProvisionerThatRequiresItsRequestsIsAskedNothingMore() {
        requiresItsRequests = true;
        CfnResourceAccess nothing = allowed("sts:GetCallerIdentity");

        assertAllowed(create(nothing));
        assertAllowed(update(nothing, PRIOR));
        StackResource replaced = update(nothing, RENAMED);
        assertTrue(dispatcher(nothing).completeUpdate(replaced, REGION).complete());
        rollback(nothing, update(nothing, DESCRIBED));
        dispatcher(nothing).delete(resource("one"), REGION);

        assertEquals(List.of("provision one", "provision two", "delete one", "provision one", "delete one"), done);
    }

    /** What the provisioner would ask for is not asked either: an update that leaves the resource makes no request. */
    @Test
    void aProvisionerThatRequiresItsRequestsIsNotCalledForWhatAnUpdateLeaves() {
        requiresItsRequests = true;

        StackResource left = update(allowed("sts:GetCallerIdentity"), PRIOR);

        assertAllowed(left);
        assertEquals("one", left.getPhysicalId());
        assertTrue(rollback(allowed("sts:GetCallerIdentity"), left));
        assertEquals(List.of(), done);
        recovers = true;
        assertAllowed(update(allowed("sts:GetCallerIdentity"), PRIOR));
        assertAllowed(update(CfnResourceAccesses.unchecked(), PRIOR));
        assertEquals(List.of("provision one", "provision one"), done);
    }

    /** The request that deletes a client names its user pool, which neither its ID nor its attributes tell. */
    @Test
    void aResourceIsDeletedOnlyFromWhatItsTemplatePutItIn() {
        type = "AWS::Cognito::UserPoolClient";
        CfnResourceAccess office = CfnResourceAccesses.enforcing("""
                {"Statement": {"Effect": "Allow", "Action": "cognito-idp:*",
                  "Resource": "arn:aws:cognito-idp:us-east-1:%s:userpool/us-east-1_office"}}""".formatted(
                ACCOUNT));
        String client = "{\"Name\": \"%s\", \"UserPoolId\": \"us-east-1_%s\"}";

        StackResource resource = dispatcher(CfnResourceAccesses.unchecked()).provision("Group", type,
                mapper.readTree(client.formatted("one", "home")), engine(), REGION, ACCOUNT, "stack");
        assertAllowed(resource);
        assertTrue(dispatcher(office).deleteRefusal(resource, REGION).isPresent());

        StackResource moved = dispatcher(office).provision("Group", type,
                mapper.readTree(client.formatted("two", "office")), engine(), REGION, ACCOUNT, "stack", "one",
                resource.getAttributes(), event -> { }, mapper.readTree(client.formatted("one", "home")));
        assertAllowed(moved);
        assertEquals(Optional.empty(), dispatcher(office).deleteRefusal(moved, REGION));

        failing = true;
        StackResource failed = dispatcher(office).provision("Group", type,
                mapper.readTree(client.formatted("two", "office")), engine(), REGION, ACCOUNT, "stack");
        assertEquals("CREATE_FAILED", failed.getStatus());
        assertEquals(Optional.empty(), dispatcher(office).deleteRefusal(failed, REGION));
        assertTrue(failed.getAttributes().get(CfnHandlerAccess.IDENTIFIER_ATTR).contains("office"));
    }

    /** A security group whose template drops its name gets another one. */
    @Test
    void whatATemplateNoLongerNamesIsNotKept() {
        type = "AWS::EC2::SecurityGroup";
        String named = "{\"Name\": \"one\", \"GroupName\": \"home\"}";

        StackResource resource = dispatcher(CfnResourceAccesses.unchecked()).provision("Group", type,
                mapper.readTree(named), engine(), REGION, ACCOUNT, "stack");
        assertEquals("{\"GroupName\":\"home\"}", resource.getAttributes().get(CfnHandlerAccess.IDENTIFIER_ATTR));
        StackResource moved = dispatcher(CfnResourceAccesses.unchecked()).provision("Group", type,
                mapper.readTree("{\"Name\": \"one\"}"), engine(), REGION, ACCOUNT, "stack", "one",
                resource.getAttributes(), event -> { }, mapper.readTree(named));
        assertAllowed(moved);
        assertFalse(moved.getAttributes().containsKey(CfnHandlerAccess.IDENTIFIER_ATTR));
    }

    @Test
    void nothingIsAskedWithEnforcementOff() {
        CfnResourceAccess off = CfnResourceAccesses.unchecked();

        assertAllowed(create(off));
        StackResource replaced = update(off, RENAMED);
        assertTrue(rollback(off, replaced));

        assertEquals(List.of("provision one", "provision two", "delete two"), done);
        assertEquals(Optional.empty(), dispatcher(off).deleteRefusal(replaced, REGION));
    }

    private StackResource create(CfnResourceAccess access) {
        return create(access, PRIOR);
    }

    private StackResource create(CfnResourceAccess access, String properties) {
        return dispatcher(access).provision("Group", type, mapper.readTree(properties), engine(), REGION, ACCOUNT,
                "stack");
    }

    private StackResource update(CfnResourceAccess access, String properties) {
        return update(access, PRIOR, properties);
    }

    private StackResource update(CfnResourceAccess access, String prior, String properties) {
        return dispatcher(access).provision("Group", type, mapper.readTree(properties), engine(), REGION, ACCOUNT,
                "stack", "one", Map.of("Name", "one"), event -> { }, mapper.readTree(prior));
    }

    private StackResource again(CfnResourceAccess access, StackResource resource) {
        return dispatcher(access).provision("Group", type, mapper.readTree(PRIOR), engine(), REGION, ACCOUNT, "stack",
                resource.getPhysicalId(), resource.getAttributes(), event -> { }, mapper.readTree(PRIOR));
    }

    private boolean rollback(CfnResourceAccess access, StackResource resource) {
        return dispatcher(access).rollbackUpdate(resource, REGION, events::add);
    }

    private StackResource resource(String physicalId) {
        StackResource resource = new StackResource();
        resource.setLogicalId("Group");
        resource.setResourceType(type);
        resource.setPhysicalId(physicalId);
        return resource;
    }

    private static void assertAllowed(StackResource resource) {
        assertEquals("CREATE_COMPLETE", resource.getStatus(), resource::getStatusReason);
    }

    private void assertRefused(StackResource resource, String action) {
        assertEquals("CREATE_FAILED", resource.getStatus());
        assertTrue(resource.getStatusReason().contains(action), resource.getStatusReason());
    }

    private CloudFormationTemplateEngine engine() {
        return CloudFormationTemplateEngine.standalone(ACCOUNT, REGION, "stack", mapper, value -> value);
    }

    private static CfnResourceAccess allowed(String... actions) {
        return CfnResourceAccesses.enforcing("""
                {"Statement": {"Effect": "Allow", "Resource": "*", "Action": [%s]}}""".formatted(
                Stream.of(actions).map(action -> "\"" + action + "\"").collect(Collectors.joining(","))));
    }

    private CfnResourceDispatcher dispatcher(CfnResourceAccess access) {
        CfnResourceProvisioner groups = new CfnResourceProvisioner() {
            @Override
            public Set<String> resourceTypes() {
                return Set.of(type);
            }

            @Override
            public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
                String named = ctx.resolveOptional(properties, "Name");
                String name = named != null ? named : gone ? ctx.generatePhysicalName("Group", 0, false)
                        : ctx.changes(type, properties, null, "Group", 0, false, UnaryOperator.identity()).name();
                if (gone) {
                    ctx.requireCreate(resource, properties);
                }
                if (TYPE.equals(type) && properties.has("Tags")) {
                    ctx.requireCall(resource, "wafv2:TagResource", mapper.readTree("""
                            {"ResourceARN": "arn:aws:wafv2:us-east-1:000000000000:regional/rulegroup/one/a1",
                             "Tags": [{"Key": "team", "Value": "red"}]}"""));
                }
                if (finishes) {
                    ctx.finishUndo(resource, () -> done.add("undo"));
                }
                done.add("provision " + name);
                leavesName = ctx.leaves(type, properties, "Name");
                resource.setPhysicalId(name);
                resource.getAttributes().put("Name", name);
                given = ctx.givenTags(resource, ctx.resolveTags(properties, "Tags"));
                if (failing) {
                    throw new AwsException("WAFInternalErrorException", "Half way", 500);
                }
            }

            @Override
            public boolean requiresItsRequests(String resourceType) {
                return requiresItsRequests;
            }

            @Override
            public boolean requiresUpdateRecovery(StackResource resource) {
                return recovers;
            }

            @Override
            public void delete(String resourceType, String physicalId, String region) {
                done.add("delete " + physicalId);
            }

            @Override
            public String updateCleanupPhysicalId(StackResource resource) {
                return ReplacementCleanup.cleanupPhysicalId(resource);
            }

            @Override
            public UpdateCleanupResult completeUpdate(StackResource resource) {
                return ReplacementCleanup.complete(resource, this::delete);
            }

            @Override
            public boolean rollbackUpdate(StackResource resource) {
                return ReplacementCleanup.rollback(resource, this::delete);
            }
        };
        return new CfnResourceDispatcher(mapper, new CloudFormationResourceRegistry(List.of(groups)),
                mock(CfnDynamicReferences.class), null, access);
    }
}
