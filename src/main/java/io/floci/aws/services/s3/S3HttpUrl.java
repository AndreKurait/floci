package io.floci.aws.services.s3;

import io.floci.aws.core.common.S3Uri;

import java.net.URI;
import java.util.Optional;

/** The bucket and key of an S3 object given by its URL, as CloudFormation's {@code TemplateURL} is. */
public final class S3HttpUrl {

    private S3HttpUrl() {
    }

    /**
     * Splits an {@code http(s)} URL into the bucket and key it addresses. The host is read as
     * {@link S3VirtualHostFilter} reads that of a request, so a URL names the bucket a request to it reaches. A host on
     * another domain is virtual-hosted too when an {@code s3} label follows its first one, which is then the bucket:
     * {@code templates.s3.example.internal}. The key is as the URL has it, not decoded.
     *
     * @param hostnameSuffix the configured {@code floci.hostname}, or the default DNS suffix
     */
    public static S3Uri parse(String url, String hostnameSuffix) {
        URI uri = URI.create(url);
        String path = uri.getRawPath();
        String rawPath = path.startsWith("/") ? path.substring(1) : path;
        String host = uri.getHost();
        String bucket = S3VirtualHostFilter.extractBucket(host, hostnameSuffix,
                S3VirtualHostFilter.buildServiceHostSuffixes(Optional.of(hostnameSuffix), Optional.empty()));
        if (bucket == null && host != null && host.contains(".s3.")) {
            bucket = host.substring(0, host.indexOf('.'));
        }
        if (bucket != null) {
            return new S3Uri(bucket, rawPath);
        }
        int slash = rawPath.indexOf('/');
        return new S3Uri(slash > 0 ? rawPath.substring(0, slash) : rawPath,
                slash > 0 ? rawPath.substring(slash + 1) : "");
    }
}
