package com.floci.test;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;

final class IamInlinePolicyTestHelper {

    private IamInlinePolicyTestHelper() {
    }

    static String policyWithNonWhitespaceLength(int targetLength) {
        String prefix = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Sid\":\"";
        String suffix = "\",\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";
        return prefix + "x".repeat(targetLength - prefix.length() - suffix.length()) + suffix;
    }

    /** A policy document as IAM answers with one, percent-encoded, as the JSON text it was given as. */
    static String decoded(String policyDocument) {
        return URLDecoder.decode(policyDocument, StandardCharsets.UTF_8);
    }

    static String removeCountedWhitespace(String policyDocument) {
        return policyDocument.replace(" ", "")
                .replace("\t", "")
                .replace("\n", "")
                .replace("\r", "");
    }
}
