package io.floci.aws.services.elbv2.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class RuleCondition {

    private String field;
    private List<String> values = new ArrayList<>();

    // typed configs
    private List<String> hostHeaderValues = new ArrayList<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<String> hostHeaderRegexValues = new ArrayList<>();
    private List<String> pathPatternValues = new ArrayList<>();
    private List<String> pathPatternRegexValues = new ArrayList<>();
    private String httpHeaderName;
    private List<String> httpHeaderValues = new ArrayList<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private List<String> httpHeaderRegexValues = new ArrayList<>();
    private List<String> httpMethodValues = new ArrayList<>();
    private List<String> sourceIpValues = new ArrayList<>();
    private List<QueryStringPair> queryStringValues = new ArrayList<>();

    public RuleCondition() {}

    public String getField() { return field; }
    /** In lower case, as Elastic Load Balancing takes a field's name in any. */
    public void setField(String field) {
        this.field = field == null ? null : field.toLowerCase(Locale.ROOT);
    }

    public List<String> getValues() { return values; }
    public void setValues(List<String> values) { this.values = values; }

    public List<String> getHostHeaderValues() { return hostHeaderValues; }
    public void setHostHeaderValues(List<String> hostHeaderValues) { this.hostHeaderValues = hostHeaderValues; }

    /** {@code HostHeaderConfig.RegexValues}: regular expressions matched against the whole host name. */
    public List<String> getHostHeaderRegexValues() { return hostHeaderRegexValues; }
    public void setHostHeaderRegexValues(List<String> hostHeaderRegexValues) {
        this.hostHeaderRegexValues = hostHeaderRegexValues != null ? hostHeaderRegexValues : new ArrayList<>();
    }

    public List<String> getPathPatternValues() { return pathPatternValues; }
    public void setPathPatternValues(List<String> pathPatternValues) { this.pathPatternValues = pathPatternValues; }

    /** {@code PathPatternConfig.RegexValues}: regular expressions matched against the whole request path. */
    public List<String> getPathPatternRegexValues() { return pathPatternRegexValues; }
    public void setPathPatternRegexValues(List<String> pathPatternRegexValues) {
        this.pathPatternRegexValues = pathPatternRegexValues != null ? pathPatternRegexValues : new ArrayList<>();
    }

    public String getHttpHeaderName() { return httpHeaderName; }
    public void setHttpHeaderName(String httpHeaderName) { this.httpHeaderName = httpHeaderName; }

    public List<String> getHttpHeaderValues() { return httpHeaderValues; }
    public void setHttpHeaderValues(List<String> httpHeaderValues) { this.httpHeaderValues = httpHeaderValues; }

    /** {@code HttpHeaderConfig.RegexValues}: regular expressions matched against the whole value of the header. */
    public List<String> getHttpHeaderRegexValues() { return httpHeaderRegexValues; }
    public void setHttpHeaderRegexValues(List<String> httpHeaderRegexValues) {
        this.httpHeaderRegexValues = httpHeaderRegexValues != null ? httpHeaderRegexValues : new ArrayList<>();
    }

    public List<String> getHttpMethodValues() { return httpMethodValues; }
    public void setHttpMethodValues(List<String> httpMethodValues) { this.httpMethodValues = httpMethodValues; }

    public List<String> getSourceIpValues() { return sourceIpValues; }
    public void setSourceIpValues(List<String> sourceIpValues) { this.sourceIpValues = sourceIpValues; }

    public List<QueryStringPair> getQueryStringValues() { return queryStringValues; }
    public void setQueryStringValues(List<QueryStringPair> queryStringValues) { this.queryStringValues = queryStringValues; }

    /** The regular expressions of the configuration the condition's field takes, none for one that takes none. */
    public List<String> regexValues() {
        return switch (field) {
            case "host-header" -> hostHeaderRegexValues;
            case "path-pattern" -> pathPatternRegexValues;
            case "http-header" -> httpHeaderRegexValues;
            case null, default -> List.of();
        };
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class QueryStringPair {
        private String key;
        private String value;

        public QueryStringPair() {}

        public String getKey() { return key; }
        public void setKey(String key) { this.key = key; }

        public String getValue() { return value; }
        public void setValue(String value) { this.value = value; }
    }
}
