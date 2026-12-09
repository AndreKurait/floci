package io.floci.aws.core.common;

/** Composes an ARN resource from identifier-bearing path segments and optional fixed suffixes. */
public final class ArnResourcePath {

    private final ArnResourcePath parent;
    private final String segment;
    private final boolean hasIdentifier;
    private final int identifierCount;

    private ArnResourcePath(ArnResourcePath parent, String segment, boolean hasIdentifier) {
        this.parent = parent;
        this.segment = segment;
        this.hasIdentifier = hasIdentifier;
        this.identifierCount = (parent == null ? 0 : parent.identifierCount) + (hasIdentifier ? 1 : 0);
    }

    public static ArnResourcePath root(String prefix) {
        return new ArnResourcePath(null, prefix, true);
    }

    public ArnResourcePath child(String segment) {
        return new ArnResourcePath(this, segment, true);
    }

    public ArnResourcePath suffix(String suffix) {
        return new ArnResourcePath(this, suffix, false);
    }

    public String segment() {
        return segment;
    }

    public String resource(String kind, String... identifiers) {
        if (identifiers.length != identifierCount) {
            throw new IllegalArgumentException(kind + " requires " + identifierCount + " identifiers");
        }
        StringBuilder resource = new StringBuilder();
        append(resource, identifiers);
        return resource.toString();
    }

    private void append(StringBuilder resource, String[] identifiers) {
        if (parent != null) {
            parent.append(resource, identifiers);
        }
        resource.append(segment);
        if (hasIdentifier) {
            resource.append(identifiers[identifierCount - 1]);
        }
    }
}
