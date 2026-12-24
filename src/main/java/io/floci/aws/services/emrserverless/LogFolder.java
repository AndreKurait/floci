package io.floci.aws.services.emrserverless;

import io.floci.aws.core.common.S3Uri;

/**
 * The S3 folder a service writes a job's logs to, ending in a slash, and the AWS KMS key the log destination names for
 * them, null for the bucket's own encryption.
 */
public record LogFolder(String uri, String kmsKeyId) {

    /**
     * The folder {@code path} names under {@code logUri}, the S3 location a service writes its logs to, with that
     * location's key, or null when there is none: {@code path} follows {@code logUri} after one slash, whether or not
     * {@code logUri} ends in one.
     */
    public static LogFolder under(String logUri, String path, String kmsKeyId) {
        if (logUri == null || logUri.isBlank()) {
            return null;
        }
        int end = logUri.length();
        while (end > 0 && logUri.charAt(end - 1) == '/') {
            end--;
        }
        return new LogFolder(logUri.substring(0, end) + "/" + path,
                kmsKeyId == null || kmsKeyId.isBlank() ? null : kmsKeyId);
    }

    /** Its folder {@code name}, encrypted as it is. */
    public LogFolder folder(String name) {
        return new LogFolder(uri + name + "/", kmsKeyId);
    }

    public S3Uri location() {
        return S3Uri.parseAnyScheme(uri);
    }

    @Override
    public String toString() {
        return uri;
    }
}
