package com.nsure.platform;

import com.nsure.finance.Subledger;
import com.nsure.integration.DomainEvent;
import com.nsure.integration.DomainEventHandler;
import java.util.Set;
import org.springframework.stereotype.Component;

/**
 * RFP-IFRS / EXT-ACT: posts the movements of approved actuarial results to the subledger through Finance's approved
 * posting rules (one event type per result type, versioned and approved like every other posting rule). A result type
 * with no approved active rule raises a financial exception instead of a journal, as any other event does.
 */
@Component
public class ActuarialPostingHandler implements DomainEventHandler {

    private final Subledger subledger;

    public ActuarialPostingHandler(Subledger subledger) {
        this.subledger = subledger;
    }

    @Override
    public String name() {
        return "finance.actuarial-results";
    }

    @Override
    public Set<String> eventTypes() {
        return Set.copyOf(ActuarialResults.POSTING_EVENTS.values());
    }

    @Override
    public void handle(DomainEvent event) {
        subledger.post(event, "system");
    }
}
