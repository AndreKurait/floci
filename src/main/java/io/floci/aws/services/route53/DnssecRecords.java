package io.floci.aws.services.route53;

import io.floci.aws.core.common.Digests;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.util.Base64;
import java.util.HexFormat;

/**
 * The DNSKEY record of a key-signing key and the DS record a parent zone delegates to it with (RFC 4034), for the one
 * kind of key Route 53 signs with, a P-256 key (RFC 6605), and a SHA-256 digest (RFC 4509).
 *
 * @param publicKey the point on the curve without its leading 0x04, in Base64
 */
record DnssecRecords(String publicKey, int keyTag, String digest) {

    static final int FLAGS = 257;
    static final int ALGORITHM = 13;
    static final String ALGORITHM_MNEMONIC = "ECDSAP256SHA256";
    static final int DIGEST_TYPE = 2;
    static final String DIGEST_MNEMONIC = "SHA-256";

    private static final int PROTOCOL = 3;
    private static final int POINT_BYTES = 64;

    static DnssecRecords of(String zoneName, String publicKey) {
        byte[] point = Base64.getDecoder().decode(publicKey);
        byte[] key = ByteBuffer.allocate(4 + point.length)
                .putShort((short) FLAGS).put((byte) PROTOCOL).put((byte) ALGORITHM).put(point).array();
        byte[] owner = wireName(zoneName);
        byte[] digest = Digests.sha256(ByteBuffer.allocate(owner.length + key.length).put(owner).put(key).array());
        return new DnssecRecords(publicKey, keyTag(key), HexFormat.of().withUpperCase().formatHex(digest));
    }

    /** The point of the P-256 key {@code encoded}, an X.509 SubjectPublicKeyInfo in Base64, which ends in it. */
    static String point(String encoded) {
        byte[] key = Base64.getDecoder().decode(encoded);
        byte[] point = new byte[POINT_BYTES];
        System.arraycopy(key, key.length - POINT_BYTES, point, 0, POINT_BYTES);
        return Base64.getEncoder().encodeToString(point);
    }

    String dnskey() {
        return FLAGS + " " + PROTOCOL + " " + ALGORITHM + " " + publicKey;
    }

    String ds() {
        return keyTag + " " + ALGORITHM + " " + DIGEST_TYPE + " " + digest;
    }

    /** RFC 4034, appendix B. */
    private static int keyTag(byte[] key) {
        long sum = 0;
        for (int i = 0; i < key.length; i++) {
            int value = key[i] & 0xFF;
            sum += (i & 1) == 1 ? value : value << 8;
        }
        return (int) (sum + (sum >> 16) & 0xFFFF);
    }

    /** A zone's name as DNS sends it: the bytes that Route 53 writes as {@code \ooo} are one each. */
    private static byte[] wireName(String zoneName) {
        ByteArrayOutputStream name = new ByteArrayOutputStream();
        for (String label : Route53RecordName.recordName(zoneName).split("\\.")) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            for (int i = 0; i < label.length(); i++) {
                if (label.charAt(i) == '\\') {
                    bytes.write(Integer.parseInt(label.substring(i + 1, i + 4), 8));
                    i += 3;
                } else {
                    bytes.write(label.charAt(i));
                }
            }
            name.write(bytes.size());
            name.writeBytes(bytes.toByteArray());
        }
        name.write(0);
        return name.toByteArray();
    }
}
