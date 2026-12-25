package io.floci.aws.services.ses;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testutil.SesMailbox;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.net.URI;

import static io.floci.aws.services.ses.SesV2Requests.v2;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * The unsubscribe link needs no credentials, so with IAM enforcement on only one a message carries is followed: a
 * request somebody made up, or a link changed to another recipient, topic or account, opts nobody out.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SesUnsubscribeLinkEnforcementIntegrationTest {

    private static final String REGION = "mx-central-1";
    private static final String SENDER_ACCOUNT = "111122224444";
    private static final String OTHER_ACCOUNT = "111122225555";
    private static final String SENDER_AUTH = EnforcementFixtures.auth(SENDER_ACCOUNT, REGION, "ses");
    private static final String OTHER_AUTH = EnforcementFixtures.auth(OTHER_ACCOUNT, REGION, "ses");
    private static final String LIST = "unsub-signed-news";
    private static final String FROM = "unsub-signed-sender@floci.test";
    private static final String RECIPIENT = "unsub-signed@floci.test";
    private static final String NEIGHBOUR = "unsub-neighbour@floci.test";

    @BeforeEach
    void createSenderAndLists() {
        v2(SENDER_AUTH).body("{\"EmailIdentity\": \"" + FROM + "\"}")
        .when().post("/v2/email/identities").then().statusCode(200);
        for (String authorization : new String[] {SENDER_AUTH, OTHER_AUTH}) {
            v2(authorization).body("{\"ContactListName\": \"" + LIST + "\", \"Topics\": [{\"TopicName\": \"Sports\","
                    + "\"DisplayName\": \"Sports\", \"DefaultSubscriptionStatus\": \"OPT_IN\"}]}")
            .when().post("/v2/email/contact-lists").then().statusCode(200);
            for (String address : new String[] {RECIPIENT, NEIGHBOUR}) {
                v2(authorization).body("{\"EmailAddress\": \"" + address + "\"}")
                .when().post("/v2/email/contact-lists/" + LIST + "/contacts").then().statusCode(200);
            }
        }
    }

    @AfterEach
    void deleteSenderAndLists() {
        v2(SENDER_AUTH).when().delete("/v2/email/identities/" + FROM);
        v2(SENDER_AUTH).when().delete("/v2/email/contact-lists/" + LIST);
        v2(OTHER_AUTH).when().delete("/v2/email/contact-lists/" + LIST);
    }

    @Test
    void aMessagesLinkIsFollowedAndNoOtherIs() {
        String link = sendAndReadLink();

        assertRefused(link.replaceAll("&signature=[^&]*", ""));
        assertRefused(link.replaceAll("&signature=[^&]*", "&signature=00"));
        assertRefused(changed(link, "unsub-signed%40", "unsub-neighbour%40"));
        assertRefused(link + "&topic=Sports");
        assertRefused(changed(link, SENDER_ACCOUNT, OTHER_ACCOUNT));
        assertRefused(changed(link, "contactList=" + LIST, "contactList=absent"));
        for (String authorization : new String[] {SENDER_AUTH, OTHER_AUTH}) {
            for (String address : new String[] {RECIPIENT, NEIGHBOUR}) {
                assertUnsubscribeAll(authorization, address, false);
            }
        }

        String page = given().urlEncodingEnabled(false)
        .when().get(link).then().statusCode(200).extract().asString();
        String action = new XmlPath(XmlPath.CompatibilityMode.HTML, page).getString("html.body.form.@action");
        given().urlEncodingEnabled(false)
        .when().post("/_aws/ses/unsubscribe" + action).then().statusCode(200);

        assertUnsubscribeAll(SENDER_AUTH, RECIPIENT, true);
        assertUnsubscribeAll(SENDER_AUTH, NEIGHBOUR, false);
        assertUnsubscribeAll(OTHER_AUTH, RECIPIENT, false);
    }

    @Test
    void theKeyOfTheLinksIsInNoAnswer() {
        sendAndReadLink();

        v2(SENDER_AUTH).when().get("/v2/email/contact-lists/" + LIST)
        .then().statusCode(200).body(not(containsString("Key")));
        v2(SENDER_AUTH).when().get("/v2/email/contact-lists")
        .then().statusCode(200).body(not(containsString("LinkKey")));
    }

    private static void assertRefused(String link) {
        given().urlEncodingEnabled(false).when().post(link).then().statusCode(403);
        given().urlEncodingEnabled(false).when().get(link).then().statusCode(403);
    }

    private static String changed(String link, String part, String by) {
        String changed = link.replace(part, by);
        assertNotEquals(link, changed);
        return changed;
    }

    /** Sends to the recipient and returns the path and query of the message's List-Unsubscribe URL. */
    private static String sendAndReadLink() {
        v2(SENDER_AUTH)
                .body("""
                    {
                      "FromEmailAddress": "%s",
                      "Destination": {"ToAddresses": ["%s"]},
                      "Content": {"Simple": {"Subject": {"Data": "hi"}, "Body": {"Text": {"Data": "b"}}}},
                      "ListManagementOptions": {"ContactListName": "%s"}
                    }
                    """.formatted(FROM, RECIPIENT, LIST))
        .when().post("/v2/email/outbound-emails").then().statusCode(200);

        JsonNode messages = SesMailbox.messagesTo(SENDER_ACCOUNT, RECIPIENT);
        for (JsonNode header : messages.get(messages.size() - 1).path("Headers")) {
            if ("List-Unsubscribe".equals(header.path("Name").asString())) {
                String value = header.path("Value").asString();
                URI link = URI.create(value.substring(1, value.length() - 1));
                return link.getRawPath() + "?" + link.getRawQuery();
            }
        }
        throw new AssertionError("No List-Unsubscribe header in " + messages);
    }

    private static void assertUnsubscribeAll(String authorization, String address, boolean expected) {
        v2(authorization)
        .when().get("/v2/email/contact-lists/" + LIST + "/contacts/" + address)
        .then().statusCode(200).body("UnsubscribeAll", equalTo(expected));
    }
}
