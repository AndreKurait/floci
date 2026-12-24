package io.floci.aws.services.swf;

import io.floci.aws.core.common.StoredResourceArns;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/** What IAM asks Simple Workflow of the resources a request names: the domain of the task a task token is for. */
@ApplicationScoped
public class SwfStoredResourceArns implements StoredResourceArns {

    private final SwfService swf;

    @Inject
    public SwfStoredResourceArns(SwfService swf) {
        this.swf = swf;
    }

    @Override
    public String namespace() {
        return "swf";
    }

    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The domain the caller's decision or activity task of the token ({@code taskToken}) is in, as a worker's answer
     * is checked on it. None for a token of no task the caller's account holds, which the request is refused for.
     */
    @Override
    public List<String> through(String member, String value, String region) {
        return "taskToken".equals(member) ? swf.findDomainArnOfTask(value).stream().toList() : List.of();
    }
}
