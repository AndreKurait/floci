package io.floci.aws.core.common.docker;

import com.github.dockerjava.transport.DockerHttpClient;

import java.io.IOException;
import java.util.regex.Pattern;

/**
 * Tells {@link LaunchActivity} of each request that belongs to the launch of a container. It is the outermost layer of the
 * control-plane transport, so a request that waits for a slot or for its next attempt counts as well.
 */
final class LaunchTrackingDockerHttpClient implements DockerHttpClient {

    private static final Pattern LAUNCH_ROUTE = Pattern.compile(
            "(/v[0-9.]+)?/(containers/(create|[^/]+/(start|restart))|networks/(create|[^/]+/connect))");

    private final DockerHttpClient delegate;
    private final LaunchActivity activity;

    LaunchTrackingDockerHttpClient(DockerHttpClient delegate, LaunchActivity activity) {
        this.delegate = delegate;
        this.activity = activity;
    }

    @Override
    public Response execute(Request request) {
        return belongsToLaunch(request) ? activity.track(() -> delegate.execute(request)) : delegate.execute(request);
    }

    static boolean belongsToLaunch(Request request) {
        String path = request.path();
        int query = path.indexOf('?');
        return "POST".equals(request.method())
                && LAUNCH_ROUTE.matcher(query < 0 ? path : path.substring(0, query)).matches();
    }

    @Override
    public void close() throws IOException {
        delegate.close();
    }
}
