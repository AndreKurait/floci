package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.elbv2.model.Action;
import io.floci.aws.services.elbv2.model.Listener;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.List;

/** Actions of a listener that a request is refused for, but that a listener from an earlier version can have. */
final class StoredListenerActions {

    private StoredListenerActions() {
    }

    /** Puts an action of this type before the listener's, as a rollback gives a listener back what it had. */
    static void precede(ElbV2Service service, String account, String region, String listenerArn, String type) {
        RequestScopes.runAs(account, region, () -> {
            Listener stored = JsonMapper.shared().convertValue(
                    service.describeListeners(region, null, List.of(listenerArn)).getFirst(), Listener.class);
            Action action = new Action();
            action.setType(type);
            action.setOrder(1);
            List<Action> actions = new ArrayList<>(List.of(action));
            for (Action present : stored.getDefaultActions()) {
                present.setOrder(actions.size() + 1);
                actions.add(present);
            }
            stored.setDefaultActions(actions);
            service.restoreListenerSettings(region, listenerArn, stored);
        });
    }
}
