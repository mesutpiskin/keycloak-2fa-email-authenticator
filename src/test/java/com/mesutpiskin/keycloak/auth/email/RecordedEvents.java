package com.mesutpiskin.keycloak.auth.email;

import org.keycloak.events.EventBuilder;
import org.keycloak.events.EventType;
import org.keycloak.models.UserModel;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * Stands in for Keycloak's event builder and records what is sent. The real one
 * needs a running Keycloak: {@code error()} opens its own transaction.
 */
class RecordedEvents {

    record Sent(EventType type, String userId, String error, Map<String, String> details) {
    }

    final List<Sent> sent = new ArrayList<>();
    /** Details of the current event, i.e. the one Keycloak goes on to use for the login. */
    final Map<String, String> currentDetails;
    final EventBuilder current;

    RecordedEvents(EventType type) {
        currentDetails = new HashMap<>();
        current = builder(type, currentDetails);
    }

    private EventBuilder builder(EventType initialType, Map<String, String> details) {
        EventBuilder builder = mock(EventBuilder.class);
        EventType[] type = { initialType };
        String[] userId = { null };
        doAnswer(inv -> builder(type[0], new HashMap<>(details))).when(builder).clone();
        when(builder.event(any())).thenAnswer(inv -> {
            type[0] = inv.getArgument(0);
            return builder;
        });
        when(builder.user(nullable(UserModel.class))).thenAnswer(inv -> {
            userId[0] = inv.<UserModel>getArgument(0).getId();
            return builder;
        });
        when(builder.detail(anyString(), nullable(String.class))).thenAnswer(inv -> {
            String value = inv.getArgument(1);
            if (value != null && !value.isEmpty()) { // as the real builder does
                details.put(inv.getArgument(0), value);
            }
            return builder;
        });
        doAnswer(inv -> sent.add(new Sent(type[0], userId[0], null, Map.copyOf(details))))
                .when(builder).success();
        doAnswer(inv -> sent.add(new Sent(EventType.valueOf(type[0].name() + "_ERROR"), userId[0],
                inv.getArgument(0), Map.copyOf(details)))).when(builder).error(anyString());
        return builder;
    }
}
