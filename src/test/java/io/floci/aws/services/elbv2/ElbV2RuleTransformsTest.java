package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.elbv2.ElbV2RuleTransforms.Outcome;
import io.floci.aws.services.elbv2.model.RuleTransform;
import io.floci.aws.services.elbv2.model.RuleTransform.Rewrite;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Against "Transforms for listener rules" of the Application Load Balancers guide and its access log status codes. */
class ElbV2RuleTransformsTest {

    private static final RuleTransform HOST = host("^mywebsite-(.+).com$", "internal.dev.$1.myweb.com");
    private static final RuleTransform URL = url("^/dp/([A-Za-z0-9]+)/?$", "/product.php?id=$1");

    @Test
    void rewritesTheHostAndUrlOfTheGuidesExamples() {
        assertEquals(new Outcome("internal.dev.example.myweb.com", "/product.php?id=B09G3HRMW", "TransformSuccess"),
                apply("mywebsite-example.com", "/dp/B09G3HRMW", HOST, URL));
    }

    @Test
    void leavesARequestNoRewriteMatches() {
        Outcome outcome = apply("www.example.com", "/other", HOST, URL);

        assertEquals(new Outcome(null, null, null), outcome);
        assertFalse(outcome.failed());
        assertEquals(new Outcome(null, null, null), apply(null, null, HOST, URL));
        assertEquals(new Outcome(null, null, null), ElbV2RuleTransforms.NONE.apply("www.example.com", "/dp/1"));
    }

    @Test
    void namesNothingChangedWhereTheResultIsTheSame() {
        assertEquals(new Outcome(null, null, "TransformSuccess"), apply("a.example", "/a", url("^/a$", "/a")));
    }

    @Test
    void rewritesTheNameOfAHostAndKeepsItsPort() {
        assertEquals("internal.dev.example.myweb.com:8080", apply("mywebsite-example.com:8080", "/", HOST).host());
        assertEquals("b.example:9000", apply("a.example:8080", "/", host("^a[.]example$", "b.example:9000")).host());
        assertEquals("b.example:8080", apply("[2001:db8::8]:8080", "/", host("^\\[2001:.*$", "b.example")).host());
    }

    @Test
    void rewritesPathAndQueryStringTogether() {
        assertEquals("/v2/items?page=2",
                apply("a.example", "/items?p=2", url("^/items[?]p=(\\d+)$", "/v2/items?page=$1")).uri());
        assertEquals("/items", apply("a.example", "/items?debug=1", url("[?].*$", "")).uri());
    }

    @Test
    void replacesTheFirstMatchOfTheFirstRewriteThatMatches() {
        assertEquals("/b/a", apply("a.example", "/a/a", url("a", "b")).uri());
        assertEquals("/two", apply("a.example", "/x", new RuleTransform("url-rewrite",
                List.of(new Rewrite("^/y$", "/one"), new Rewrite("^/x$", "/two"), new Rewrite("^/", "/three")))).uri());
    }

    @ParameterizedTest
    @CsvSource({
            "^/a$, no-slash, TransformInvalidPath",
            "^/a$, /with space, TransformInvalidPath",
            "^/a$, /a#fragment, TransformInvalidPath",
            "^/a$, /$1, TransformReplaceError",
    })
    void failsAUrlThatIsNotValid(String regex, String replace, String status) {
        Outcome outcome = apply("mywebsite-example.com", "/a", HOST, url(regex, replace));

        assertEquals(new Outcome(null, null, status), outcome);
        assertTrue(outcome.failed());
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "a b", "a/b", "a\r\nX-Injected: 1", "user@b", "[::1"})
    void failsAHostThatIsNotValid(String host) {
        assertEquals(new Outcome(null, null, "TransformInvalidHost"),
                apply("a.example", "/dp/1", host("^a[.]example$", host), URL));
    }

    @Test
    void failsAResultLongerThanARequestLineCanBe() {
        assertEquals("TransformBufferTooSmall",
                apply("a.example", "/" + "a".repeat(8000), url("^(.*)$", "$1$1$1")).status());
    }

    @Test
    void takesOneTransformOfEachType() {
        assertDoesNotThrow(() -> ElbV2RuleTransforms.require(List.of(HOST, URL)));
        assertDoesNotThrow(() -> ElbV2RuleTransforms.require(null));
        assertRefused(URL, URL);
        assertRefused(new RuleTransform("path-rewrite", List.of(new Rewrite("a", "b"))));
        assertRefused(ElbV2RuleTransforms.of("url-rewrite", null, null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"(", "(?=a)", "(?<!a)b", "(a)\\1", "(?>a)", "a++", "\\p{L}"})
    void refusesWhatTheRegularExpressionsDoNotSupport(String regex) {
        assertRefused(url(regex, "/"));
    }

    @Test
    void refusesARewriteThatIsIncompleteOrTooLong() {
        assertDoesNotThrow(() -> ElbV2RuleTransforms.require(List.of(url("a".repeat(1024), "b".repeat(1024)))));
        assertRefused(url("a".repeat(1025), "/"));
        assertRefused(url("a", "b".repeat(1025)));
        assertRefused(url(null, "/"));
        assertRefused(url("a", null));
    }

    @Test
    void refusesTheConfigurationOfTheOtherType() {
        List<Rewrite> rewrites = List.of(new Rewrite("a", "b"));

        assertEquals(new RuleTransform("url-rewrite", rewrites), ElbV2RuleTransforms.of("url-rewrite", null, rewrites));
        assertThrows(AwsException.class, () -> ElbV2RuleTransforms.of("url-rewrite", rewrites, null));
        assertThrows(AwsException.class, () -> ElbV2RuleTransforms.of("host-header-rewrite", rewrites, rewrites));
    }

    private static void assertRefused(RuleTransform... transforms) {
        AwsException refused = assertThrows(AwsException.class, () -> ElbV2RuleTransforms.require(List.of(transforms)));
        assertEquals("ValidationError", refused.getErrorCode());
    }

    private static Outcome apply(String host, String uri, RuleTransform... transforms) {
        return ElbV2RuleTransforms.compile(List.of(transforms)).apply(host, uri);
    }

    private static RuleTransform host(String regex, String replace) {
        return new RuleTransform("host-header-rewrite", List.of(new Rewrite(regex, replace)));
    }

    private static RuleTransform url(String regex, String replace) {
        return new RuleTransform("url-rewrite", List.of(new Rewrite(regex, replace)));
    }
}
