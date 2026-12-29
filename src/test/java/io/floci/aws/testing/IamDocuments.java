package io.floci.aws.testing;

import org.hamcrest.FeatureMatcher;
import org.hamcrest.Matcher;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

/** Reads the policy documents IAM answers with, which are percent-encoded. */
public final class IamDocuments {

    private IamDocuments() {
    }

    public static String decoded(String document) {
        return URLDecoder.decode(document, StandardCharsets.UTF_8);
    }

    /** Matches an encoded document by what it reads as. */
    public static Matcher<String> decoded(Matcher<? super String> matcher) {
        return new FeatureMatcher<String, String>(matcher, "a policy document that reads as", "document") {
            @Override
            protected String featureValueOf(String document) {
                return decoded(document);
            }
        };
    }
}
