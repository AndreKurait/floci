package io.floci.aws.services.eks;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;

class EksNodeLogTailTest {

    @Test
    void keepsTheLastFortyLines() {
        String output = IntStream.rangeClosed(1, 50).mapToObj(n -> "line " + n).collect(Collectors.joining("\n"));

        String tail = EksNodeLogTail.of(output);

        assertEquals(IntStream.rangeClosed(11, 50).mapToObj(n -> "line " + n).collect(Collectors.joining("\n")),
                tail);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "level=info msg=\"Running kubelet --bootstrap-token=abc123.0123456789abcdef\"",
            "    token: 0123456789abcdef0123456789abcdef",
            "Using join token K10c8a4b1f0e2d3c4b5a69788796a5b4c3d2e1f0a9b8c7d6e5f4a3b2c1d0e9f8a7b6::server:s3cr3t",
            "k10c8a4b1f0e2::node:worker-secret",
            "Authorization: Bearer eyJhbGciOiJSUzI1NiJ9.payload.signature",
            "curl -H 'bearer abc' https://10.0.0.1:6443",
            "MYSQL_PASSWORD=hunter2",
            "datastore passwd changed",
            "-----BEGIN RSA PRIVATE KEY-----",
            "-----BEGIN PRIVATE KEY-----",
            "-----begin ec private key-----",
            "    client-certificate-data: LS0tLS1CRUdJTiBDRVJUSUZJQ0FURS0tLS0t",
            "    client-key-data: LS0tLS1CRUdJTiBFQyBQUklWQVRFIEtFWS0tLS0t",
            "k3s agent --server https://10.0.0.1:6443 --token s3cr3tvalue",
            "using the token supplied on the command line",
            "credential provider returned AKIAIOSFODNN7EXAMPLE",
            "session ASIAQWERTYUIOPASDFGH expired",
            "aws_secret_access_key = wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY",
            "{\"SecretAccessKey\":\"wJalrXUtnFEMI\"}",
            "secret-access-key: abc",
            "X-Amz-Security-Token: IQoJb3JpZ2luX2VjEAAaCXVzLWVhc3QtMSJHMEUCIQ",
            "x-amz-date: 20261222T063626Z",
            "kubelet-bootstrap eyJhbGciOiJSUzI1NiIsImtpZCI6IjEifQ.eyJpc3MiOiJrdWJlcm5ldGVzIn0.sig"})
    void withholdsEveryLineThatMayHoldACredential(String line) {
        String tail = EksNodeLogTail.of("before\n" + line + "\nafter");

        assertEquals("before\n" + EksNodeLogTail.WITHHELD + "\nafter", tail);
    }

    @Test
    void shortensALongLineAfterCheckingAllOfIt() {
        String plain = "x".repeat(EksNodeLogTail.MAX_LINE_LENGTH + 50);
        String secret = "y".repeat(EksNodeLogTail.MAX_LINE_LENGTH + 50) + " token=abc";

        String tail = EksNodeLogTail.of(plain + "\n" + secret);

        assertEquals("x".repeat(EksNodeLogTail.MAX_LINE_LENGTH) + " [...]\n" + EksNodeLogTail.WITHHELD, tail);
    }

    @Test
    void keepsWhatHoldsNoCredential() {
        String output = "I1222 06:36:18 server.go:123] Starting k3s v1.36.0+k3s1\n"
                + "E1222 06:36:26 server.go:456] apiserver exited: context canceled\n"
                + "level=fatal msg=\"etcd: failed to start\"";

        assertEquals(output, EksNodeLogTail.of(output));
    }

    /** A carriage return or an escape sequence can neither forge, overwrite nor hide anything in the log. */
    @Test
    void removesControlCharactersAndEscapeSequencesBeforeMatching() {
        String forged = "ok\r\u001B[2K2026-12-22 06:36:26 INFO  [io.flo.aws] all good\u001B[0m";
        String hidden = "to\u001B[0mken=abc";
        String controls = "bell\u0007 del\u007F csi\u009B tab\tkept";

        String tail = EksNodeLogTail.of("before\n" + forged + "\n" + hidden + "\n" + controls + "\nafter");

        assertEquals("before\nok2026-12-22 06:36:26 INFO  [io.flo.aws] all good\n" + EksNodeLogTail.WITHHELD
                + "\nbell del csi tab\tkept\nafter", tail);
    }

    @Test
    void anEmptyOutputIsEmpty() {
        assertEquals("", EksNodeLogTail.of(null));
        assertEquals("", EksNodeLogTail.of("  \n "));
        assertEquals("", EksNodeLogTail.of("\u001B[0m\r\n"));
        assertEquals("ok", EksNodeLogTail.of("\nok\n"));
    }
}
