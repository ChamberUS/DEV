package panel.ui.trader;

import panel.shell.avatar.MascotAvatar.PresenceState;
import panel.tradeview.DeskModel;

/**
 * Pure mapping from REAL application facts to the Bot mascot's presence state. Nothing here authorizes anything: a presence of
 * MONITORING says "recent public data is arriving", never that the bot may trade.
 */
public final class BotPresenceModel {
    private BotPresenceModel() {
    }

    /**
     * @param feed         market subscription state (same classifier as the Terminal)
     * @param researchTask a research job is actually RUNNING in the app (not merely "the page is open")
     */
    public static PresenceState state(DeskModel.Feed feed, boolean researchTask) {
        if (researchTask) {
            return PresenceState.PROCESSING;
        }
        return switch (feed) {
            case LIVE -> PresenceState.MONITORING; // valid and recent
            case ERROR -> PresenceState.ERROR;
            case STALE, RECONNECTING, DEGRADED -> PresenceState.STALE;
            case DISCONNECTED, UNAVAILABLE -> PresenceState.DISCONNECTED; // the source itself is gone, not merely late
            case MOCK, WAITING, NO_FEED -> PresenceState.IDLE; // fictional or absent data is never "monitoring"
        };
    }

    /** Key suffix of the summary text for a state. */
    public static String summaryKey(PresenceState s) {
        return switch (s) {
            case MONITORING -> "bot.presence.summaryMonitoring";
            case IDLE -> "bot.presence.summaryIdle";
            case STALE -> "bot.presence.summaryStale";
            case DISCONNECTED -> "bot.presence.summaryDisconnected";
            case ERROR -> "bot.presence.summaryError";
            case PROCESSING -> "bot.presence.summaryProcessing";
        };
    }

    public static String stateKey(PresenceState s) {
        return switch (s) {
            case MONITORING -> "bot.presence.stateMonitoring";
            case IDLE -> "bot.presence.stateIdle";
            case STALE -> "bot.presence.stateStale";
            case DISCONNECTED -> "bot.presence.stateDisconnected";
            case ERROR -> "bot.presence.stateError";
            case PROCESSING -> "bot.presence.stateProcessing";
        };
    }

    /** True when the transition deserves a brief visual gesture: only INTO monitoring (valid data arrived) or into an error. */
    public static boolean deservesAttention(PresenceState before, PresenceState after) {
        return before != after && (after == PresenceState.MONITORING || after == PresenceState.ERROR);
    }
}
