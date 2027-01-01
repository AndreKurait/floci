package io.floci.aws.services.elbv2;

import io.netty.handler.codec.http2.DefaultHttp2Headers;
import io.netty.handler.codec.http2.Http2Headers;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ElbV2Http2AuthorityTest {

    @ParameterizedTest
    @CsvSource({
            "https,api.example.test:443,api.example.test,api.example.test",
            "https,api.example.test,api.example.test:443,api.example.test:443",
            "https,api.example.test,API.example.test,API.example.test",
            "https,[2001:db8::1]:443,[2001:db8::1],[2001:db8::1]",
            "http,api.example.test:80,api.example.test,api.example.test",
            "http,api.example.test:443,api.example.test,api.example.test:443",
            "https,api.example.test:80,api.example.test,api.example.test:80",
            "https,api.example.test:8443,api.example.test,api.example.test:8443",
            "https,api.example.test:443,api.example.test:8443,api.example.test:443",
            "https,api.example.test,other.example.test,api.example.test",
            "https,[2001:db8::1],[2001:db8::2],[2001:db8::1]"})
    void theAuthorityTakesTheSpellingOfAHostThatNamesTheSame(String scheme, String authority, String host,
                                                            String expected) {
        Http2Headers headers = new DefaultHttp2Headers().scheme(scheme).authority(authority).add("host", host);

        ElbV2Http2Authority.align(headers);

        assertEquals(expected, headers.authority().toString());
        assertEquals(host, headers.get("host").toString());
    }

    @Test
    void headersWithoutOneOfTheTwoOrWithTwoHostsAreLeftAlone() {
        Http2Headers trailers = new DefaultHttp2Headers().add("grpc-status", "0");
        ElbV2Http2Authority.align(trailers);
        assertNull(trailers.authority());

        Http2Headers alone = new DefaultHttp2Headers().scheme("https").authority("api.example.test:443");
        ElbV2Http2Authority.align(alone);
        assertEquals("api.example.test:443", alone.authority().toString());
        assertNull(alone.get("host"));

        Http2Headers two = new DefaultHttp2Headers().scheme("https").authority("api.example.test:443")
                .add("host", "api.example.test").add("host", "other.example.test");
        ElbV2Http2Authority.align(two);
        assertEquals("api.example.test:443", two.authority().toString());
    }
}
