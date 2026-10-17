package dev.farfield.client.monitor;

/** Event-published capability only. No tick sampling, network polling, or retained world reference. */
public final class SeedPreviewStatus {
    public enum State { UNAVAILABLE, WAITING, READY, SERVER_DISABLED, UNSUPPORTED, RADIUS_TOO_SMALL }
    private static State state=State.UNAVAILABLE;
    private SeedPreviewStatus(){}
    public static State state(){return state;}
    public static void publish(State value){state=java.util.Objects.requireNonNull(value);}
}
