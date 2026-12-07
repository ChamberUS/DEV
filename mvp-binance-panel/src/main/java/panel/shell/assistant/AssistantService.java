package panel.shell.assistant;

import java.util.concurrent.CompletableFuture;

/**
 * Contract for the future BYX assistant backend. The Panel never talks to a model directly and never holds an API key: a real implementation
 * must sit behind the local Service (authenticated channel) and return plain informational text. Until it exists,
 * {@link #unavailable()} is used and the UI says so instead of pretending.
 *
 * <p>The assistant is informational only. Whatever implements this interface MUST NOT be given any way to place or cancel orders, change
 * strategies, approve hypotheses, start/stop capture, read credentials or change sensitive settings; those capabilities are not part of
 * this contract.
 */
public interface AssistantService {
    enum Availability {
        /** No backend is connected (the state of this build). Sending is impossible. */
        PREPARING,
        AVAILABLE,
        /** A backend exists but cannot be reached now. */
        UNAVAILABLE
    }

    Availability availability();

    /**
     * Asks a question. Only called when {@link #availability()} is AVAILABLE. Completes with the answer text or exceptionally; callers run it
     * off the FX thread and must discard late results for a closed panel.
     */
    CompletableFuture<String> ask(String question);

    static AssistantService unavailable() {
        return new AssistantService() {
            @Override
            public Availability availability() {
                return Availability.PREPARING;
            }

            @Override
            public CompletableFuture<String> ask(String question) {
                return CompletableFuture.failedFuture(new IllegalStateException("assistant backend not connected"));
            }
        };
    }
}
